<p align="center">
  <img src="assets/banner.png" alt="RedEye — One-Click System Sleep Lock" width="820" />
</p>

<h1 align="center">RedEye</h1>

<p align="center">
  <strong>One-click hardware sleep lock for macOS, Windows, Linux &amp; Android.</strong><br/>
  Keep your system kernel awake — even with the lid closed or screen in standby — with an optional <strong>Keep Screen On</strong> setting across all platforms, right from your top bar, Android Quick Settings (with Shizuku ADB support), or minimal toggle dashboard.
</p>

<p align="center">
  <a href="https://github.com/iolmoapp/redeye/releases/latest"><strong>Download Latest Release</strong></a>
</p>

---

## Downloads

Grab the ready-to-run package for your platform from [**GitHub Releases**](https://github.com/iolmoapp/redeye/releases/latest):

| Platform | Download | What It Runs Under the Hood |
| :--- | :--- | :--- |
| **macOS** (Apple Silicon & Intel) | `RedEye-macOS-Universal.dmg` / `.zip` | `sudo pmset -a disablesleep 1` / `0` via scoped `/etc/sudoers.d/redeye-disablesleep` + IOKit `PreventUserIdleDisplaySleep` + WidgetKit **Control Center toggle** (macOS 26+) & **Desktop/Notification Center widget** (macOS 14+) |
| **Windows 10 / 11** (`x64` & `arm64`) | `RedEye-Windows-x64.exe` / `arm64.exe` | Native `powrprof.dll` + `SetThreadExecutionState` + **Taskbar JumpList / Thumbnail switches** & optional **Desktop Switch Widget** |
| **Linux** (Ubuntu / Debian) | `RedEye-Linux-x86_64.deb` / `arm64.deb` | `systemctl mask/unmask` + `systemd-inhibit` + GTK/D-Bus idle inhibit + **GNOME Quick Settings toggle**, **KDE Plasma 6 widget** & XDG quick actions |
| **Linux** (Fedora / Arch / other) | `RedEye-Linux-x86_64.tar.gz` / `arm64.tar.gz` | Same `systemd` + GTK/D-Bus backend, GNOME Quick Settings extension & Plasma widget; run `./install.sh` |
| **Android 7.0+** (Universal) | `RedEye-Android.apk` | Quick Settings `TileService` switch (auto-prompted on first launch, Android 13+) + **Home Screen switch widget** (`AppWidgetProvider`) + Foreground Service & **Shizuku ADB** `UserService` |

---

## How It Works

1. **Top Bar / System Tray Control** — Left-click the mug icon anytime to flip between **Staying Awake** (bright filled mug) and **Sleep Enabled** (dimmed outline mug). Right-click for **Open Dashboard**, **Keep Screen On**, **Launch at Login**, and **Quit**.
2. **Minimal Toggle Dashboard** — Opening **RedEye** shows a guided one-time permission step *only* if your system needs it (macOS/Linux scoped `sudoers.d` rule; Windows works immediately). Once set up, opening the app shows the mug, the main **RedEye** switch, and the **Keep Screen On** setting.
3. **Optional Keep Screen On Setting** — Off by default (display can dim/turn off while the system/kernel stays awake). Toggle **Keep Screen On** in the dashboard (or desktop tray menu) to also keep the display awake whenever RedEye is enabled.
4. **Zero Stored Passwords** — RedEye never saves your password anywhere. On macOS and Linux, the one-time setup installs a `visudo`-validated rule in `/etc/sudoers.d/redeye-disablesleep` restricted exclusively to the sleep-toggle commands.
5. **Live State Sync** — Polls your OS power state every 10 seconds (and on wake), so changes made from the terminal stay reflected in the icon and switch.

---

## Platform Setup Notes

### macOS
- Drag `RedEye.app` into **Applications** (or `~/Applications`) and open it.
- Because builds are ad-hoc signed, if macOS warns about an unidentified developer on first open, right-click `RedEye.app` → **Open**, or run:
  ```bash
  xattr -dr com.apple.quarantine /Applications/RedEye.app
  ```
- Click **Enable Sleep Control** once to authorize `/etc/sudoers.d/redeye-disablesleep`.
- **Control Center & Widgets:** On **macOS 26 Tahoe+**, open **Control Center → Edit Controls** (`+`) and search **RedEye** to add the native toggle directly to Control Center or the Menu Bar. On **macOS 14+**, open **Edit Widgets** to add the interactive **RedEye** switch widget to your Desktop or Notification Center.
- **Menu Bar Visibility (macOS 26 Tahoe):** If macOS hides an ad-hoc signed status icon after updating, enable **RedEye** under **System Settings → Menu Bar → Allow in the Menu Bar**, or pin the Control Center **RedEye** toggle directly into your Menu Bar.
- Toggle **Keep Screen On** in the dashboard or menu bar to hold an IOKit `PreventUserIdleDisplaySleep` assertion while RedEye is active.

### Windows
- Run `RedEye-Windows-x64.exe` (or `arm64.exe`). Because the executable is unsigned, Windows Defender SmartScreen may prompt on first run (**More info → Run anyway**).
- Works with zero setup on standard Windows 10/11 machines (including desktops without a lid or machines with hibernation turned off).
- **Switch Widgets & Quick Controls:** Right-click the tray icon and enable **Show Desktop Switch Widget** for a draggable compact toggle pill, or right-click RedEye on the Windows Taskbar for **Quick Switches** (JumpList) and hover-preview toggle controls (`--toggle`, `--toggle-screen`, `--toggle-widget`).
- Your original AC/DC lid-close and sleep timeouts (plus the **Keep Screen On** setting) are saved to `%LocalAppData%\RedEye\state.json` and restored whenever you toggle RedEye off.

### Linux (systemd)
- Built against Ubuntu 22.04 (`glibc 2.35`) for broad compatibility (Ubuntu 22.04/24.04, Debian 12+, Linux Mint, Pop!_OS, Fedora, Arch).
- **Ubuntu / Debian:**
  ```bash
  sudo apt install ./RedEye-Linux-x86_64.deb
  ```
- **Other distros:** Extract `RedEye-Linux-x86_64.tar.gz` and run `./install.sh` (requires `gtk3` and `libayatana-appindicator3`).
- Click **Enable Sleep Control** once (uses Polkit `pkexec` to install `/etc/sudoers.d/redeye-disablesleep`).
- **Keep Screen On** uses GTK idle inhibition (GNOME / XDG Desktop Portal) + `org.freedesktop.ScreenSaver` D-Bus inhibition (KDE Plasma / XFCE / Cinnamon / MATE).
- **Native Switch Widgets:**
  - **GNOME 45–49 (Quick Settings / Control Center):** Bundled in `/usr/share/gnome-shell/extensions/redeye@iolmoapp.com` — enable with `gnome-extensions enable redeye@iolmoapp.com` (or the Extensions app).
  - **KDE Plasma 6:** Bundled in `/usr/share/plasma/plasmoids/org.iolmoapp.redeye` — right-click your Panel or Desktop → **Add Widgets** → **RedEye**.
  - **XDG / CLI:** Right-click RedEye in your dock/launcher for **Toggle Keep Awake** / **Toggle Keep Screen On**, or run `redeye --toggle` / `redeye --status`.
- **Top-bar note:** Ubuntu includes AppIndicator support out of the box; vanilla GNOME desktops (Fedora/Debian/Arch) need the *AppIndicator and KStatusNotifierItem Support* extension. Left-clicking opens the tray menu; middle-clicking toggles sleep directly.

### Android
- Download and install `RedEye-Android.apk` (allow installing unknown apps from your browser/files app if prompted).
- **Kernel-Only Standby Lock & Optional Keep Screen On:** By default, Android lets your display turn off and lock normally while keeping the CPU/kernel awake via `PARTIAL_WAKE_LOCK`. Enable **Keep Screen On** in the RedEye app to also prevent idle display timeout while RedEye is active.
- **Shizuku ADB Integration & HyperOS 4 Hardening (Recommended):** When [Shizuku](https://shizuku.rikka.app/download/) (or Sui) is running on your device, opening **RedEye** automatically requests Shizuku permission so it can:
  - Hold shell-domain (`UID 2000`) `IPowerManager` wake locks and `userActivity` heartbeats that OEM killers (such as HyperOS 4 PowerKeeper/Millet) do not strip like third-party app wake locks.
  - Disable Doze (`dumpsys deviceidle disable`) and run an active watchdog that re-asserts Doze disable, rolling temp-whitelists, active/exempted standby buckets, and AppOps exemptions for **both** RedEye and Shizuku, plus automatic rebind if the OS kills the Shizuku UserService mid-session.
  - Without Shizuku, RedEye falls back cleanly to a standard Foreground Service wake lock.
- **Power Button → Screen-Off Awake Mode (Keep Foreground Apps Running):** While RedEye + Shizuku are active, clicking the physical **Power button** (via Linux `EVIOCGRAB` on the dedicated hardware Power-key evdev node) cuts only the physical display panel (`SurfaceControl.setDisplayPowerMode(POWER_MODE_OFF)`) **without** triggering Android standby or `onPause()` — so foreground apps like WhatsApp voice recording, downloads, or streams keep running uninterrupted with zero OLED burn-in:
  - Long-press Power still triggers the power menu, and the Linux kernel automatically ungrabs on close/crash/sleep.
  - **Alt Triggers (always available):** Press **Vol↑ + Vol↓** simultaneously or tap **Screen Off** in RedEye's notification; wake instantly via **Power** or **any Volume key** (in-Shizuku restore + Android 15–17 brightness nudge) or double-tap on the optional **Pocket Touch Shield**.
  - **Failsafe Recovery:** `EVIOCGRAB` is automatically released by the kernel on fd close/process death and whenever the phone enters real sleep (`ACTION_SCREEN_OFF`), while a Binder `DeathRecipient` restores display power, shell wake locks, and Doze if the OS kills RedEye.
- **Quick Settings & Home Screen Switch Widget:** On Android 13+, **RedEye** prompts automatically once on first launch to add the Quick Settings switch (or tap **Add Quick Settings Switch** anytime). Tap **Add Home Screen Widget** (Android 8+) or open your launcher's **Widgets** drawer to place the **RedEye Switch** widget directly on your Home Screen.
- On HyperOS / Xiaomi devices, also set both **RedEye** and **Shizuku** to **Battery → No restrictions**, enable **Autostart**, and lock them in Recents for maximum resilience.

---

## Build from Source

```bash
# macOS (Universal arm64 + x86_64 .app, .dmg, .zip)
./macos/build.sh

# Windows (.NET 8 SDK required)
pwsh -File windows/build.ps1 -Runtime win-x64

# Linux (requires gcc, libgtk-3-dev, libayatana-appindicator3-dev)
./linux/build.sh

# Android (requires JDK 17, Gradle 8.10+, Android SDK platform 35)
./android/build.sh
```

## License

[MIT](LICENSE)
