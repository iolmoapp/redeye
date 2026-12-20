<p align="center">
  <img src="assets/banner.png" alt="RedEye — One-Click System Sleep Lock" width="820" />
</p>

<h1 align="center">RedEye</h1>

<p align="center">
  <strong>One-click hardware sleep lock for macOS, Windows, Linux &amp; Android.</strong><br/>
  Keep your system kernel awake — even with the lid closed or screen in standby — right from your top bar, Android Quick Settings (with Shizuku ADB support), or minimal toggle dashboard.
</p>

<p align="center">
  <a href="https://github.com/iolmoapp/redeye/releases/latest"><strong>Download Latest Release</strong></a>
</p>

---

## Downloads

Grab the ready-to-run package for your platform from [**GitHub Releases**](https://github.com/iolmoapp/redeye/releases/latest):

| Platform | Download | What It Runs Under the Hood |
| :--- | :--- | :--- |
| **macOS** (Apple Silicon & Intel) | `RedEye-macOS-Universal.dmg` / `.zip` | `sudo pmset -a disablesleep 1` / `0` via scoped `/etc/sudoers.d/redeye-disablesleep` |
| **Windows 10 / 11** (`x64` & `arm64`) | `RedEye-Windows-x64.exe` / `arm64.exe` | Native `powrprof.dll` (`LIDACTION`, `STANDBYIDLE`, `HIBERNATEIDLE` AC/DC → `0`, restored on off; automatic UAC fallback if restricted) + `SetThreadExecutionState` |
| **Linux** (Ubuntu / Debian) | `RedEye-Linux-x86_64.deb` / `arm64.deb` | `systemctl mask/unmask sleep.target suspend.target hibernate.target hybrid-sleep.target` + `systemd-inhibit` lid lock |
| **Linux** (Fedora / Arch / other) | `RedEye-Linux-x86_64.tar.gz` / `arm64.tar.gz` | Same `systemd` backend; run `./install.sh` inside the extracted folder |
| **Android 7.0+** (Universal) | `RedEye-Android.apk` | Quick Settings `TileService` switch + Foreground Service (`PARTIAL_WAKE_LOCK`) + **Shizuku ADB** `UserService` (`dumpsys deviceidle disable/enable` & automatic Doze whitelist) |

---

## How It Works

1. **Top Bar / System Tray Control** — Left-click the mug icon anytime to flip between **Staying Awake** (bright filled mug) and **Sleep Enabled** (dimmed outline mug). Right-click for **Open Dashboard**, **Launch at Login**, and **Quit**.
2. **Minimal Toggle Dashboard** — Opening **RedEye** shows a guided one-time permission step *only* if your system needs it (macOS/Linux scoped `sudoers.d` rule; Windows works immediately). Once set up, opening the app shows **just the mug and the Toggle Switch**.
3. **Zero Stored Passwords** — RedEye never saves your password anywhere. On macOS and Linux, the one-time setup installs a `visudo`-validated rule in `/etc/sudoers.d/redeye-disablesleep` restricted exclusively to the sleep-toggle commands.
4. **Live State Sync** — Polls your OS power state every 10 seconds (and on wake), so changes made from the terminal stay reflected in the icon and switch.

---

## Platform Setup Notes

### macOS
- Drag `RedEye.app` into **Applications** (or `~/Applications`) and open it.
- Because builds are ad-hoc signed, if macOS warns about an unidentified developer on first open, right-click `RedEye.app` → **Open**, or run:
  ```bash
  xattr -dr com.apple.quarantine /Applications/RedEye.app
  ```
- Click **Enable Sleep Control** once to authorize `/etc/sudoers.d/redeye-disablesleep`.

### Windows
- Run `RedEye-Windows-x64.exe` (or `arm64.exe`). Because the executable is unsigned, Windows Defender SmartScreen may prompt on first run (**More info → Run anyway**).
- Works with zero setup on standard Windows 10/11 machines (including desktops without a lid or machines with hibernation turned off).
- Your original AC/DC lid-close and sleep timeouts are backed up to `%LocalAppData%\RedEye\state.json` and restored whenever you toggle RedEye off.

### Linux (systemd)
- Built against Ubuntu 22.04 (`glibc 2.35`) for broad compatibility (Ubuntu 22.04/24.04, Debian 12+, Linux Mint, Pop!_OS, Fedora, Arch).
- **Ubuntu / Debian:**
  ```bash
  sudo apt install ./RedEye-Linux-x86_64.deb
  ```
- **Other distros:** Extract `RedEye-Linux-x86_64.tar.gz` and run `./install.sh` (requires `gtk3` and `libayatana-appindicator3`).
- Click **Enable Sleep Control** once (uses Polkit `pkexec` to install `/etc/sudoers.d/redeye-disablesleep`).
- **Top-bar note:** Ubuntu includes AppIndicator support out of the box; vanilla GNOME desktops (Fedora/Debian/Arch) need the *AppIndicator and KStatusNotifierItem Support* extension. Left-clicking opens the tray menu; middle-clicking toggles sleep directly.

### Android
- Download and install `RedEye-Android.apk` (allow installing unknown apps from your browser/files app if prompted).
- **Kernel-Only Standby Lock:** Just like desktop RedEye, Android lets your display turn off and lock normally while keeping the CPU/kernel awake in standby via `PARTIAL_WAKE_LOCK`.
- **Shizuku ADB Integration (Recommended):** When [Shizuku](https://shizuku.rikka.app/download/) (or Sui) is running on your device, opening **RedEye** automatically requests Shizuku permission so it can run ADB-level sleep control (`dumpsys deviceidle disable` while ON, restored via `dumpsys deviceidle enable` when OFF, plus automatic Doze whitelist and background appops exemption). Without Shizuku, RedEye falls back cleanly to a standard `PARTIAL_WAKE_LOCK` foreground service.
- **Quick Settings Switch (Command Center):** Open **RedEye** and tap **Add Quick Settings Switch** (Android 13+ pops up the native 1-tap system prompt), or pull down Quick Settings → tap the **Edit (pencil)** icon → drag **RedEye** into your active switches.
- Tap the Quick Settings mug switch anytime to toggle **Staying Awake** / **Sleep Enabled** (long-press the switch to open the dashboard).
- If you are not using Shizuku on Samsung/Xiaomi (HyperOS)/Android 14+, tap **Allow unrestricted battery** at the bottom of the app so the OS does not kill the background wake lock.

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
