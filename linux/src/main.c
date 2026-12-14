#define _GNU_SOURCE
#include <gtk/gtk.h>
#include <libayatana-appindicator/app-indicator.h>
#include <pwd.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#define APP_ID "com.iolmoapp.redeye"
#define SUDOERS_PATH "/etc/sudoers.d/redeye-disablesleep"

typedef struct {
    GtkApplication *app;
    GtkWidget *window;
    GtkWidget *stack;
    GtkWidget *mug_frame;
    GtkWidget *mug_image;
    GtkWidget *status_label;
    GtkWidget *toggle_switch;
    GtkWidget *error_label;
    GtkWidget *setup_button;
    GtkWidget *setup_error_label;

    AppIndicator *indicator;
    GtkWidget *menu_status_item;
    GtkWidget *menu_toggle_item;
    GtkWidget *menu_autostart_item;

    char systemctl_path[256];
    char icon_dir[768];
    char exe_path[512];

    bool setup_complete;
    bool is_awake;
    bool is_busy;
    bool updating_switch;
    GPid inhibit_pid;
    guint inhibit_watch_id;
    int gui_test_exit;
} RedEyeApp;

static RedEyeApp G = {0};

static void detect_paths(void) {
    if (access("/usr/bin/systemctl", X_OK) == 0) {
        snprintf(G.systemctl_path, sizeof(G.systemctl_path), "/usr/bin/systemctl");
    } else {
        snprintf(G.systemctl_path, sizeof(G.systemctl_path), "/bin/systemctl");
    }

    ssize_t len = readlink("/proc/self/exe", G.exe_path, sizeof(G.exe_path) - 1);
    if (len > 0) {
        G.exe_path[len] = '\0';
    } else {
        snprintf(G.exe_path, sizeof(G.exe_path), "/usr/bin/redeye");
    }

    char dir_copy[512];
    snprintf(dir_copy, sizeof(dir_copy), "%s", G.exe_path);
    char *slash = strrchr(dir_copy, '/');
    if (slash) *slash = '\0';

    char candidate[640];
    snprintf(candidate, sizeof(candidate), "%s/../share/redeye/icons", dir_copy);
    if (access(candidate, R_OK) == 0) {
        snprintf(G.icon_dir, sizeof(G.icon_dir), "%s", candidate);
        return;
    }
    snprintf(candidate, sizeof(candidate), "%s/icons", dir_copy);
    if (access(candidate, R_OK) == 0) {
        snprintf(G.icon_dir, sizeof(G.icon_dir), "%s", candidate);
        return;
    }
    snprintf(G.icon_dir, sizeof(G.icon_dir), "/usr/share/redeye/icons");
}

static bool run_cmd_status(char *const argv[], char *stdout_buf, size_t stdout_sz) {
    int pipefd[2] = {-1, -1};
    if (stdout_buf && stdout_sz > 0) {
        if (pipe(pipefd) != 0) return false;
    }

    pid_t pid = fork();
    if (pid < 0) {
        if (pipefd[0] >= 0) { close(pipefd[0]); close(pipefd[1]); }
        return false;
    }
    if (pid == 0) {
        if (pipefd[1] >= 0) {
            dup2(pipefd[1], STDOUT_FILENO);
            close(pipefd[0]);
            close(pipefd[1]);
        } else {
            if (!freopen("/dev/null", "w", stdout)) { /* ignore */ }
        }
        if (!freopen("/dev/null", "w", stderr)) { /* ignore */ }
        execv(argv[0], argv);
        _exit(127);
    }

    if (pipefd[1] >= 0) close(pipefd[1]);
    if (stdout_buf && stdout_sz > 0 && pipefd[0] >= 0) {
        ssize_t n = read(pipefd[0], stdout_buf, stdout_sz - 1);
        stdout_buf[n > 0 ? n : 0] = '\0';
        close(pipefd[0]);
    }
    int status = 0;
    waitpid(pid, &status, 0);
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}

static bool check_setup_complete(void) {
    char *mask_argv[] = {
        "/usr/bin/sudo", "-n", "-l",
        G.systemctl_path, "mask",
        "sleep.target", "suspend.target", "hibernate.target", "hybrid-sleep.target",
        NULL
    };
    char *unmask_argv[] = {
        "/usr/bin/sudo", "-n", "-l",
        G.systemctl_path, "unmask",
        "sleep.target", "suspend.target", "hibernate.target", "hybrid-sleep.target",
        NULL
    };
    return run_cmd_status(mask_argv, NULL, 0) && run_cmd_status(unmask_argv, NULL, 0);
}

static bool read_sleep_disabled(void) {
    char out[128] = {0};
    char *argv[] = { G.systemctl_path, "is-enabled", "sleep.target", NULL };
    run_cmd_status(argv, out, sizeof(out));
    return strncmp(out, "masked", 6) == 0;
}

static void on_inhibit_exited(GPid pid, gint status, gpointer user_data) {
    (void)status;
    (void)user_data;
    g_spawn_close_pid(pid);
    if (G.inhibit_pid == pid) {
        G.inhibit_pid = 0;
        G.inhibit_watch_id = 0;
    }
}

static void stop_lid_inhibitor(bool synchronous_reap) {
    if (G.inhibit_pid <= 0) return;

    GPid pid = G.inhibit_pid;
    kill(pid, SIGTERM);

    if (synchronous_reap) {
        if (G.inhibit_watch_id > 0) {
            g_source_remove(G.inhibit_watch_id);
            G.inhibit_watch_id = 0;
        }
        waitpid(pid, NULL, 0);
        g_spawn_close_pid(pid);
        G.inhibit_pid = 0;
    }
    // Otherwise g_child_watch_add reaps the child cleanly when SIGTERM completes
}

static void start_lid_inhibitor(void) {
    if (G.inhibit_pid > 0) {
        if (kill(G.inhibit_pid, 0) == 0) return;
        stop_lid_inhibitor(true);
    }

    const char *inhibit_bin = access("/usr/bin/systemd-inhibit", X_OK) == 0
        ? "/usr/bin/systemd-inhibit"
        : (access("/bin/systemd-inhibit", X_OK) == 0 ? "/bin/systemd-inhibit" : NULL);
    const char *sleep_bin = access("/usr/bin/sleep", X_OK) == 0
        ? "/usr/bin/sleep"
        : (access("/bin/sleep", X_OK) == 0 ? "/bin/sleep" : NULL);

    if (!inhibit_bin || !sleep_bin) return;

    gchar *argv[] = {
        (gchar *)inhibit_bin,
        "--what=handle-lid-switch:sleep:idle",
        "--who=RedEye",
        "--why=Sleep disabled by RedEye",
        "--mode=block",
        (gchar *)sleep_bin,
        "infinity",
        NULL
    };

    GPid pid = 0;
    GError *err = NULL;
    gboolean spawned = g_spawn_async(
        NULL,
        argv,
        NULL,
        G_SPAWN_DO_NOT_REAP_CHILD | G_SPAWN_STDOUT_TO_DEV_NULL | G_SPAWN_STDERR_TO_DEV_NULL,
        NULL,
        NULL,
        &pid,
        &err
    );
    if (err) g_error_free(err);

    if (spawned && pid > 0) {
        G.inhibit_pid = pid;
        G.inhibit_watch_id = g_child_watch_add(pid, on_inhibit_exited, NULL);
    }
}

static bool set_sleep_disabled(bool disable) {
    char *argv[] = {
        "/usr/bin/sudo", "-n",
        G.systemctl_path, disable ? "mask" : "unmask",
        "sleep.target", "suspend.target", "hibernate.target", "hybrid-sleep.target",
        NULL
    };
    bool ok = run_cmd_status(argv, NULL, 0);
    if (ok) {
        if (disable) {
            start_lid_inhibitor();
        } else {
            stop_lid_inhibitor(false);
        }
    }
    return ok;
}

static void get_autostart_path(char *buf, size_t sz) {
    const char *home = getenv("HOME");
    snprintf(buf, sz, "%s/.config/autostart/redeye.desktop", home ? home : "/tmp");
}

static bool is_autostart_enabled(void) {
    char path[512];
    get_autostart_path(path, sizeof(path));
    return access(path, F_OK) == 0;
}

static void set_autostart_enabled(bool enabled) {
    char path[512];
    get_autostart_path(path, sizeof(path));
    if (enabled) {
        const char *home = getenv("HOME");
        char dir[512];
        snprintf(dir, sizeof(dir), "%s/.config", home ? home : "/tmp");
        mkdir(dir, 0755);
        snprintf(dir, sizeof(dir), "%s/.config/autostart", home ? home : "/tmp");
        mkdir(dir, 0755);

        FILE *f = fopen(path, "w");
        if (f) {
            fprintf(f,
                "[Desktop Entry]\n"
                "Type=Application\n"
                "Name=RedEye\n"
                "Comment=Keep your PC awake with one click\n"
                "Exec=%s --background\n"
                "Icon=redeye\n"
                "Terminal=false\n"
                "X-GNOME-Autostart-enabled=true\n",
                G.exe_path);
            fclose(f);
        }
    } else {
        unlink(path);
    }
}

static void update_ui(const char *error_msg) {
    bool active = G.setup_complete && G.is_awake;

    if (G.indicator) {
        app_indicator_set_icon_full(
            G.indicator,
            active ? "tray-awake" : "tray-normal",
            active ? "RedEye: Staying Awake" : "RedEye: Sleep Enabled"
        );
    }

    if (G.menu_status_item) {
        const char *label = !G.setup_complete
            ? "RedEye · Setup Required"
            : (active ? "RedEye · Staying Awake" : "RedEye · Sleep Enabled");
        gtk_menu_item_set_label(GTK_MENU_ITEM(G.menu_status_item), label);
    }

    if (G.menu_toggle_item) {
        gtk_widget_set_sensitive(G.menu_toggle_item, G.setup_complete);
        gtk_menu_item_set_label(
            GTK_MENU_ITEM(G.menu_toggle_item),
            active ? "Allow Sleep" : "Keep Awake"
        );
    }

    if (G.stack) {
        gtk_stack_set_visible_child_name(
            GTK_STACK(G.stack),
            G.setup_complete ? "dashboard" : "setup"
        );
    }

    if (G.mug_frame) {
        GtkStyleContext *ctx = gtk_widget_get_style_context(G.mug_frame);
        if (active) {
            gtk_style_context_add_class(ctx, "awake");
        } else {
            gtk_style_context_remove_class(ctx, "awake");
        }
    }

    if (G.mug_image) {
        gtk_widget_set_opacity(G.mug_image, active ? 1.0 : 0.48);
    }

    if (G.status_label) {
        gtk_label_set_text(GTK_LABEL(G.status_label), active ? "Staying Awake" : "Sleep Enabled");
        GtkStyleContext *ctx = gtk_widget_get_style_context(G.status_label);
        if (active) {
            gtk_style_context_add_class(ctx, "awake-text");
        } else {
            gtk_style_context_remove_class(ctx, "awake-text");
        }
    }

    if (G.toggle_switch) {
        G.updating_switch = true;
        gtk_switch_set_active(GTK_SWITCH(G.toggle_switch), active);
        gtk_switch_set_state(GTK_SWITCH(G.toggle_switch), active);
        G.updating_switch = false;
    }

    if (G.error_label) {
        if (error_msg && *error_msg) {
            gtk_label_set_text(GTK_LABEL(G.error_label), error_msg);
            gtk_widget_show(G.error_label);
        } else {
            gtk_widget_hide(G.error_label);
        }
    }
}

static void show_dashboard(void) {
    G.setup_complete = check_setup_complete();
    G.is_awake = read_sleep_disabled();
    if (G.is_awake) start_lid_inhibitor();
    update_ui(NULL);
    gtk_widget_show_all(G.window);
    if (!gtk_label_get_text(GTK_LABEL(G.error_label))[0]) {
        gtk_widget_hide(G.error_label);
    }
    if (!gtk_label_get_text(GTK_LABEL(G.setup_error_label))[0]) {
        gtk_widget_hide(G.setup_error_label);
    }
    gtk_window_present(GTK_WINDOW(G.window));
}

static void perform_toggle(bool target) {
    if (G.is_busy) return;
    if (!G.setup_complete) {
        show_dashboard();
        return;
    }
    G.is_busy = true;
    bool ok = set_sleep_disabled(target);
    G.is_awake = read_sleep_disabled();
    G.is_busy = false;
    update_ui(ok ? NULL : "Could not toggle sleep. Check /etc/sudoers.d/redeye-disablesleep.");
}

static gboolean on_switch_state_set(GtkSwitch *sw, gboolean state, gpointer user_data) {
    (void)sw; (void)user_data;
    if (G.updating_switch) return FALSE;
    perform_toggle(state);
    return TRUE;
}

static void on_pkexec_finished(GObject *source, GAsyncResult *res, gpointer user_data) {
    (void)user_data;
    GSubprocess *proc = G_SUBPROCESS(source);
    GError *err = NULL;
    gboolean ok = g_subprocess_wait_check_finish(proc, res, &err);
    if (err) g_error_free(err);
    g_object_unref(proc);

    G.is_busy = false;
    gtk_widget_set_sensitive(G.setup_button, TRUE);
    gtk_button_set_label(GTK_BUTTON(G.setup_button), "Enable Sleep Control");

    if (ok && check_setup_complete()) {
        G.setup_complete = true;
        G.is_awake = read_sleep_disabled();
        gtk_label_set_text(GTK_LABEL(G.setup_error_label), "");
        gtk_widget_hide(G.setup_error_label);
        update_ui(NULL);
    } else {
        gtk_label_set_text(GTK_LABEL(G.setup_error_label), "Permission cancelled or failed.");
        gtk_widget_show(G.setup_error_label);
    }
}

static void on_setup_clicked(GtkButton *btn, gpointer user_data) {
    (void)btn; (void)user_data;
    if (G.is_busy) return;

    struct passwd *pw = getpwuid(getuid());
    if (!pw || !pw->pw_name) {
        gtk_label_set_text(GTK_LABEL(G.setup_error_label), "Could not resolve username.");
        gtk_widget_show(G.setup_error_label);
        return;
    }
    const char *user = pw->pw_name;
    for (const char *p = user; *p; p++) {
        char c = *p;
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')) {
            gtk_label_set_text(GTK_LABEL(G.setup_error_label), "Unsupported characters in username.");
            gtk_widget_show(G.setup_error_label);
            return;
        }
    }

    char cmd[1200];
    snprintf(cmd, sizeof(cmd),
        "TMP=$(mktemp /tmp/redeye-sudoers.XXXXXX) && "
        "trap 'rm -f \"$TMP\"' EXIT && "
        "printf '# RedEye scoped sleep control rule\\n%s ALL=(root) NOPASSWD: %s mask sleep.target suspend.target hibernate.target hybrid-sleep.target, %s unmask sleep.target suspend.target hibernate.target hybrid-sleep.target\\n' > \"$TMP\" && "
        "chmod 0440 \"$TMP\" && "
        "visudo -cf \"$TMP\" && "
        "install -o root -g root -m 0440 \"$TMP\" '%s'",
        user, G.systemctl_path, G.systemctl_path, SUDOERS_PATH);

    GError *err = NULL;
    GSubprocess *proc = g_subprocess_new(
        G_SUBPROCESS_FLAGS_STDOUT_SILENCE | G_SUBPROCESS_FLAGS_STDERR_SILENCE,
        &err,
        "/usr/bin/pkexec", "/bin/sh", "-c", cmd,
        NULL
    );
    if (!proc) {
        gtk_label_set_text(GTK_LABEL(G.setup_error_label), err ? err->message : "pkexec failed to launch.");
        if (err) g_error_free(err);
        gtk_widget_show(G.setup_error_label);
        return;
    }

    G.is_busy = true;
    gtk_widget_hide(G.setup_error_label);
    gtk_widget_set_sensitive(G.setup_button, FALSE);
    gtk_button_set_label(GTK_BUTTON(G.setup_button), "Authorizing…");
    g_subprocess_wait_check_async(proc, NULL, on_pkexec_finished, NULL);
}

static void on_menu_open(GtkMenuItem *item, gpointer user_data) {
    (void)item; (void)user_data;
    show_dashboard();
}

static void on_menu_toggle(GtkMenuItem *item, gpointer user_data) {
    (void)item; (void)user_data;
    perform_toggle(!G.is_awake);
}

static void on_menu_autostart(GtkCheckMenuItem *item, gpointer user_data) {
    (void)user_data;
    set_autostart_enabled(gtk_check_menu_item_get_active(item));
}

static void on_menu_quit(GtkMenuItem *item, gpointer user_data) {
    (void)item; (void)user_data;
    stop_lid_inhibitor(true);
    g_application_quit(G_APPLICATION(G.app));
}

static gboolean on_poll_timer(gpointer user_data) {
    (void)user_data;
    bool awake = read_sleep_disabled();
    if (awake != G.is_awake) {
        G.is_awake = awake;
        if (awake) start_lid_inhibitor();
        else stop_lid_inhibitor(false);
        update_ui(NULL);
    }
    return G_SOURCE_CONTINUE;
}

static void apply_css(void) {
    const char *css =
        "window { background-color: #131418; color: #ffffff; }"
        ".redeye-title { font-size: 20px; font-weight: 700; color: #ffffff; }"
        ".redeye-status { font-size: 13px; color: rgba(255,255,255,0.58); }"
        ".redeye-status.awake-text { color: #ffab2e; font-weight: 600; }"
        ".redeye-desc { font-size: 12px; color: rgba(255,255,255,0.68); }"
        ".redeye-error { font-size: 11px; color: #ff7a70; }"
        ".mug-frame { border-radius: 24px; border: 2px solid rgba(255,255,255,0.10); padding: 4px; background: #1a1b22; }"
        ".mug-frame.awake { border-color: rgba(255,171,46,0.55); box-shadow: 0 0 24px rgba(255,140,20,0.35); }"
        "switch { min-width: 92px; min-height: 46px; border-radius: 23px; background: #2b2e38; border: 1px solid rgba(255,255,255,0.12); }"
        "switch:checked { background: linear-gradient(90deg, #ffab2e, #f56b0f); border-color: rgba(255,255,255,0.28); }"
        "switch slider { min-width: 38px; min-height: 38px; border-radius: 19px; background: #ffffff; margin: 3px; }"
        ".setup-btn { background: linear-gradient(135deg, #ffab2e, #f56b0f); color: #140f08; font-weight: 700; border-radius: 12px; padding: 10px 18px; border: none; }";

    GtkCssProvider *provider = gtk_css_provider_new();
    gtk_css_provider_load_from_data(provider, css, -1, NULL);
    gtk_style_context_add_provider_for_screen(
        gdk_screen_get_default(),
        GTK_STYLE_PROVIDER(provider),
        GTK_STYLE_PROVIDER_PRIORITY_APPLICATION
    );
    g_object_unref(provider);
}

static void build_ui(void) {
    apply_css();

    G.window = gtk_application_window_new(G.app);
    gtk_window_set_title(GTK_WINDOW(G.window), "RedEye");
    gtk_window_set_default_size(GTK_WINDOW(G.window), 310, 350);
    gtk_window_set_resizable(GTK_WINDOW(G.window), FALSE);
    gtk_window_set_position(GTK_WINDOW(G.window), GTK_WIN_POS_CENTER);
    g_signal_connect(G.window, "delete-event", G_CALLBACK(gtk_widget_hide_on_delete), NULL);

    char hero_path[900];
    snprintf(hero_path, sizeof(hero_path), "%s/mug-hero.png", G.icon_dir);
    GdkPixbuf *raw = gdk_pixbuf_new_from_file_at_scale(hero_path, 120, 120, TRUE, NULL);
    if (raw) {
        gtk_window_set_icon(GTK_WINDOW(G.window), raw);
    }

    GtkWidget *root = gtk_box_new(GTK_ORIENTATION_VERTICAL, 14);
    gtk_widget_set_margin_top(root, 26);
    gtk_widget_set_margin_bottom(root, 26);
    gtk_widget_set_margin_start(root, 26);
    gtk_widget_set_margin_end(root, 26);
    gtk_widget_set_halign(root, GTK_ALIGN_CENTER);
    gtk_widget_set_valign(root, GTK_ALIGN_CENTER);
    gtk_container_add(GTK_CONTAINER(G.window), root);

    G.mug_frame = gtk_box_new(GTK_ORIENTATION_VERTICAL, 0);
    gtk_widget_set_halign(G.mug_frame, GTK_ALIGN_CENTER);
    gtk_style_context_add_class(gtk_widget_get_style_context(G.mug_frame), "mug-frame");
    G.mug_image = raw ? gtk_image_new_from_pixbuf(raw) : gtk_image_new_from_icon_name("preferences-desktop-screensaver", GTK_ICON_SIZE_DIALOG);
    if (raw) g_object_unref(raw);
    gtk_container_add(GTK_CONTAINER(G.mug_frame), G.mug_image);
    gtk_box_pack_start(GTK_BOX(root), G.mug_frame, FALSE, FALSE, 0);

    GtkWidget *title = gtk_label_new("RedEye");
    gtk_style_context_add_class(gtk_widget_get_style_context(title), "redeye-title");
    gtk_box_pack_start(GTK_BOX(root), title, FALSE, FALSE, 0);

    G.stack = gtk_stack_new();
    gtk_stack_set_transition_type(GTK_STACK(G.stack), GTK_STACK_TRANSITION_TYPE_CROSSFADE);
    gtk_box_pack_start(GTK_BOX(root), G.stack, FALSE, FALSE, 0);

    GtkWidget *dash = gtk_box_new(GTK_ORIENTATION_VERTICAL, 16);
    gtk_widget_set_halign(dash, GTK_ALIGN_CENTER);

    G.status_label = gtk_label_new("Sleep Enabled");
    gtk_style_context_add_class(gtk_widget_get_style_context(G.status_label), "redeye-status");
    gtk_box_pack_start(GTK_BOX(dash), G.status_label, FALSE, FALSE, 0);

    G.toggle_switch = gtk_switch_new();
    gtk_widget_set_halign(G.toggle_switch, GTK_ALIGN_CENTER);
    g_signal_connect(G.toggle_switch, "state-set", G_CALLBACK(on_switch_state_set), NULL);
    gtk_box_pack_start(GTK_BOX(dash), G.toggle_switch, FALSE, FALSE, 4);

    G.error_label = gtk_label_new("");
    gtk_label_set_line_wrap(GTK_LABEL(G.error_label), TRUE);
    gtk_label_set_max_width_chars(GTK_LABEL(G.error_label), 32);
    gtk_style_context_add_class(gtk_widget_get_style_context(G.error_label), "redeye-error");
    gtk_box_pack_start(GTK_BOX(dash), G.error_label, FALSE, FALSE, 0);
    gtk_stack_add_named(GTK_STACK(G.stack), dash, "dashboard");

    GtkWidget *setup = gtk_box_new(GTK_ORIENTATION_VERTICAL, 12);
    gtk_widget_set_halign(setup, GTK_ALIGN_CENTER);

    GtkWidget *desc = gtk_label_new("Grant one-time permission to toggle system sleep without password prompts.");
    gtk_label_set_line_wrap(GTK_LABEL(desc), TRUE);
    gtk_label_set_justify(GTK_LABEL(desc), GTK_JUSTIFY_CENTER);
    gtk_label_set_max_width_chars(GTK_LABEL(desc), 30);
    gtk_style_context_add_class(gtk_widget_get_style_context(desc), "redeye-desc");
    gtk_box_pack_start(GTK_BOX(setup), desc, FALSE, FALSE, 0);

    G.setup_button = gtk_button_new_with_label("Enable Sleep Control");
    gtk_style_context_add_class(gtk_widget_get_style_context(G.setup_button), "setup-btn");
    g_signal_connect(G.setup_button, "clicked", G_CALLBACK(on_setup_clicked), NULL);
    gtk_box_pack_start(GTK_BOX(setup), G.setup_button, FALSE, FALSE, 4);

    G.setup_error_label = gtk_label_new("");
    gtk_style_context_add_class(gtk_widget_get_style_context(G.setup_error_label), "redeye-error");
    gtk_box_pack_start(GTK_BOX(setup), G.setup_error_label, FALSE, FALSE, 0);
    gtk_stack_add_named(GTK_STACK(G.stack), setup, "setup");

    G.indicator = app_indicator_new_with_path(
        APP_ID,
        "tray-normal",
        APP_INDICATOR_CATEGORY_APPLICATION_STATUS,
        G.icon_dir
    );
    app_indicator_set_status(G.indicator, APP_INDICATOR_STATUS_ACTIVE);

    GtkWidget *menu = gtk_menu_new();
    G.menu_status_item = gtk_menu_item_new_with_label("RedEye · Sleep Enabled");
    gtk_widget_set_sensitive(G.menu_status_item, FALSE);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), G.menu_status_item);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), gtk_separator_menu_item_new());

    GtkWidget *open_item = gtk_menu_item_new_with_label("Open Dashboard");
    g_signal_connect(open_item, "activate", G_CALLBACK(on_menu_open), NULL);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), open_item);

    G.menu_toggle_item = gtk_menu_item_new_with_label("Keep Awake");
    g_signal_connect(G.menu_toggle_item, "activate", G_CALLBACK(on_menu_toggle), NULL);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), G.menu_toggle_item);
    app_indicator_set_secondary_activate_target(G.indicator, G.menu_toggle_item);

    gtk_menu_shell_append(GTK_MENU_SHELL(menu), gtk_separator_menu_item_new());

    G.menu_autostart_item = gtk_check_menu_item_new_with_label("Launch at Login");
    gtk_check_menu_item_set_active(GTK_CHECK_MENU_ITEM(G.menu_autostart_item), is_autostart_enabled());
    g_signal_connect(G.menu_autostart_item, "toggled", G_CALLBACK(on_menu_autostart), NULL);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), G.menu_autostart_item);

    gtk_menu_shell_append(GTK_MENU_SHELL(menu), gtk_separator_menu_item_new());

    GtkWidget *quit_item = gtk_menu_item_new_with_label("Quit RedEye");
    g_signal_connect(quit_item, "activate", G_CALLBACK(on_menu_quit), NULL);
    gtk_menu_shell_append(GTK_MENU_SHELL(menu), quit_item);

    gtk_widget_show_all(menu);
    app_indicator_set_menu(G.indicator, GTK_MENU(menu));
}

static int run_self_check(void) {
    detect_paths();
    bool setup = check_setup_complete();
    bool awake = read_sleep_disabled();

    char hero[900], awake_ico[900], normal_ico[900];
    snprintf(hero, sizeof(hero), "%s/mug-hero.png", G.icon_dir);
    snprintf(awake_ico, sizeof(awake_ico), "%s/tray-awake.png", G.icon_dir);
    snprintf(normal_ico, sizeof(normal_ico), "%s/tray-normal.png", G.icon_dir);

    bool icons_ok = access(hero, R_OK) == 0 && access(awake_ico, R_OK) == 0 && access(normal_ico, R_OK) == 0;
    printf("{\"platform\":\"linux\",\"systemctl\":\"%s\",\"iconDir\":\"%s\",\"iconsOk\":%s,\"setupComplete\":%s,\"sleepDisabled\":%s}\n",
           G.systemctl_path, G.icon_dir,
           icons_ok ? "true" : "false",
           setup ? "true" : "false",
           awake ? "true" : "false");
    return icons_ok ? 0 : 2;
}

static gboolean run_gui_test_idle(gpointer user_data) {
    (void)user_data;

    bool window_visible = G.window != NULL && gtk_widget_get_visible(G.window);
    bool widgets_ok = G.mug_image != NULL && G.toggle_switch != NULL && G.status_label != NULL && G.indicator != NULL;
    bool initial_awake = read_sleep_disabled();

    // Emit the real GtkSwitch "state-set" signal to test ON -> read -> OFF through GTK + systemctl
    gboolean handled = FALSE;
    g_signal_emit_by_name(G.toggle_switch, "state-set", TRUE, &handled);
    bool after_on_awake = G.is_awake && read_sleep_disabled();
    bool on_switch_active = gtk_switch_get_active(GTK_SWITCH(G.toggle_switch));
    char on_label[64] = {0};
    snprintf(on_label, sizeof(on_label), "%s", gtk_label_get_text(GTK_LABEL(G.status_label)));

    handled = FALSE;
    g_signal_emit_by_name(G.toggle_switch, "state-set", initial_awake ? TRUE : FALSE, &handled);
    bool after_off_awake = G.is_awake || read_sleep_disabled();
    bool off_switch_active = gtk_switch_get_active(GTK_SWITCH(G.toggle_switch));
    char off_label[64] = {0};
    snprintf(off_label, sizeof(off_label), "%s", gtk_label_get_text(GTK_LABEL(G.status_label)));

    bool passed = window_visible && widgets_ok && G.setup_complete &&
                  after_on_awake && on_switch_active && strcmp(on_label, "Staying Awake") == 0 &&
                  (after_off_awake == initial_awake) && (off_switch_active == initial_awake) &&
                  strcmp(off_label, initial_awake ? "Staying Awake" : "Sleep Enabled") == 0;

    printf("{\"platform\":\"linux\",\"guiTestPassed\":%s,\"windowVisible\":%s,\"widgetsOk\":%s,\"setupComplete\":%s,\"initialAwake\":%s,\"afterOnAwake\":%s,\"afterOffAwake\":%s,\"onLabel\":\"%s\",\"offLabel\":\"%s\"}\n",
           passed ? "true" : "false",
           window_visible ? "true" : "false",
           widgets_ok ? "true" : "false",
           G.setup_complete ? "true" : "false",
           initial_awake ? "true" : "false",
           after_on_awake ? "true" : "false",
           after_off_awake ? "true" : "false",
           on_label,
           off_label);
    fflush(stdout);

    G.gui_test_exit = passed ? 0 : 3;
    stop_lid_inhibitor(true);
    g_application_quit(G_APPLICATION(G.app));
    return G_SOURCE_REMOVE;
}

static int on_command_line(GApplication *application, GApplicationCommandLine *cmdline, gpointer user_data) {
    (void)user_data;
    int argc = 0;
    char **argv = g_application_command_line_get_arguments(cmdline, &argc);
    bool background = false;
    bool check_gui = false;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--background") == 0) background = true;
        if (strcmp(argv[i], "--check-gui") == 0) check_gui = true;
    }
    g_strfreev(argv);

    if (!G.window) {
        g_application_hold(application);
        detect_paths();
        build_ui();
        G.setup_complete = check_setup_complete();
        G.is_awake = read_sleep_disabled();
        if (G.is_awake) start_lid_inhibitor();
        update_ui(NULL);
        if (!check_gui) {
            g_timeout_add_seconds(10, on_poll_timer, NULL);
        }
    }

    if (!background || check_gui) {
        show_dashboard();
    }
    if (check_gui) {
        g_idle_add(run_gui_test_idle, NULL);
    }
    return 0;
}

int main(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--check") == 0) {
            return run_self_check();
        }
    }

    G.app = gtk_application_new(APP_ID, G_APPLICATION_HANDLES_COMMAND_LINE);
    g_signal_connect(G.app, "command-line", G_CALLBACK(on_command_line), NULL);
    int status = g_application_run(G_APPLICATION(G.app), argc, argv);
    stop_lid_inhibitor(true);
    g_object_unref(G.app);
    return G.gui_test_exit != 0 ? G.gui_test_exit : status;
}
