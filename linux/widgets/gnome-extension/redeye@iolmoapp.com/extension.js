import Gio from 'gi://Gio';
import GLib from 'gi://GLib';
import GObject from 'gi://GObject';

import {Extension} from 'resource:///org/gnome/shell/extensions/extension.js';
import * as Main from 'resource:///org/gnome/shell/ui/main.js';
import * as QuickSettings from 'resource:///org/gnome/shell/ui/quickSettings.js';

const REDEYE_BINS = [
    '/usr/bin/redeye',
    `${GLib.get_home_dir()}/.local/bin/redeye`,
    'redeye',
];

function resolveRedEyeBin() {
    for (const candidate of REDEYE_BINS) {
        if (!candidate.startsWith('/') || GLib.file_test(candidate, GLib.FileTest.IS_EXECUTABLE)) {
            return candidate;
        }
    }
    return 'redeye';
}

const RedEyeToggle = GObject.registerClass(
class RedEyeToggle extends QuickSettings.QuickToggle {
    _init(onToggled) {
        super._init({
            title: 'RedEye',
            subtitle: 'Sleep Enabled',
            iconName: 'preferences-desktop-screensaver-symbolic',
            toggleMode: false,
        });
        this.connect('clicked', () => onToggled());
    }
});

const RedEyeIndicator = GObject.registerClass(
class RedEyeIndicator extends QuickSettings.SystemIndicator {
    _init(onToggled) {
        super._init();
        this._indicator = this._addIndicator();
        this._indicator.iconName = 'preferences-desktop-screensaver-symbolic';
        this._indicator.visible = false;

        this._toggle = new RedEyeToggle(onToggled);
        this.quickSettingsItems.push(this._toggle);
    }

    setAwakeState(awake, keepScreenOn) {
        this._toggle.checked = awake;
        this._indicator.visible = awake;
        const iconName = (awake && keepScreenOn)
            ? 'display-brightness-symbolic'
            : 'preferences-desktop-screensaver-symbolic';
        this._toggle.iconName = iconName;
        this._indicator.iconName = iconName;
        if (awake) {
            this._toggle.subtitle = keepScreenOn ? 'Kernel + Screen' : 'Kernel Awake';
        } else {
            this._toggle.subtitle = 'Sleep Enabled';
        }
    }
});

export default class RedEyeQuickSettingsExtension extends Extension {
    enable() {
        this._busy = false;
        this._indicator = new RedEyeIndicator(() => this._toggleRedEye());
        Main.panel.statusArea.quickSettings.addExternalIndicator(this._indicator);

        this._refreshStatus();
        this._pollId = GLib.timeout_add_seconds(GLib.PRIORITY_DEFAULT, 8, () => {
            this._refreshStatus();
            return GLib.SOURCE_CONTINUE;
        });
    }

    disable() {
        if (this._pollId) {
            GLib.source_remove(this._pollId);
            this._pollId = 0;
        }
        if (this._indicator) {
            this._indicator.quickSettingsItems.forEach(item => item.destroy());
            this._indicator.destroy();
            this._indicator = null;
        }
    }

    _toggleRedEye() {
        if (this._busy) return;
        this._busy = true;
        try {
            const proc = Gio.Subprocess.new(
                [resolveRedEyeBin(), '--cycle'],
                Gio.SubprocessFlags.NONE
            );
            proc.wait_async(null, () => {
                this._busy = false;
                this._refreshStatus();
            });
        } catch (_e) {
            this._busy = false;
        }
    }

    _refreshStatus() {
        if (!this._indicator) return;
        try {
            const proc = Gio.Subprocess.new(
                [resolveRedEyeBin(), '--status'],
                Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_SILENCE
            );
            proc.communicate_utf8_async(null, null, (source, res) => {
                if (!this._indicator) return;
                try {
                    const [, stdout] = source.communicate_utf8_finish(res);
                    const state = JSON.parse((stdout || '').trim());
                    this._indicator.setAwakeState(Boolean(state.awake), Boolean(state.keepScreenOn));
                } catch (_err) {
                    // Ignore transient parse failures if binary is missing or updating.
                }
            });
        } catch (_e) {
            // Ignore when binary is not yet in PATH.
        }
    }
}
