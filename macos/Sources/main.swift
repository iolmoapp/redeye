import AppKit
import SwiftUI
import WidgetKit

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate, NSWindowDelegate {
    private static let showDashboardNotification = Notification.Name("com.iolmoapp.redeye.showDashboard")
    private static let controlSetOnNotification = Notification.Name("com.iolmoapp.redeye.control.setOn")
    private static let controlSetOffNotification = Notification.Name("com.iolmoapp.redeye.control.setOff")
    private static let controlSetKernelNotification = Notification.Name("com.iolmoapp.redeye.control.setKernel")
    private static let controlSetScreenNotification = Notification.Name("com.iolmoapp.redeye.control.setScreen")
    private static let controlToggleNotification = Notification.Name("com.iolmoapp.redeye.control.toggle")
    private static let controlKind = "com.iolmoapp.redeye.control.awake"
    private static let widgetKind = "com.iolmoapp.redeye.widget.awake"

    private enum SleepMode {
        case off
        case kernel
        case screen

        var isAwake: Bool { self != .off }
        var keepScreenOn: Bool { self == .screen }
    }

    private enum PendingControlAction {
        case setMode(SleepMode)
        case setAwake(Bool)
        case cycle
    }

    private var statusItem: NSStatusItem!
    private var dashboardWindow: NSWindow?
    private let controller = SleepController()
    private let state = AppState()
    private var pollTimer: Timer?
    private var suppressInitialDashboard = false
    private var didFinishLaunching = false
    private var pendingControlAction: PendingControlAction?

    private var currentMode: SleepMode {
        if !state.isSleepDisabled { return .off }
        return state.keepScreenOn ? .screen : .kernel
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Single-instance guard: notify existing instance to show its dashboard and exit
        if let bundleID = Bundle.main.bundleIdentifier {
            let running = NSRunningApplication.runningApplications(withBundleIdentifier: bundleID)
            if running.count > 1 {
                DistributedNotificationCenter.default().post(
                    name: Self.showDashboardNotification,
                    object: nil
                )
                NSApp.terminate(nil)
                return
            }
        }

        state.keepScreenOn = controller.isKeepScreenOnEnabled()
        state.onModeSelected = { [weak self] modeIndex in
            guard let self else { return }
            let mode: SleepMode = modeIndex == 2 ? .screen : (modeIndex == 1 ? .kernel : .off)
            self.applyMode(mode)
        }
        state.onCycleRequested = { [weak self] in
            self?.cycleMode()
        }
        state.onSetupRequested = { [weak self] in
            self?.runSetup()
        }

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        statusItem.autosaveName = "RedEyeStatusItem"
        statusItem.isVisible = true
        if let button = statusItem.button {
            button.target = self
            button.action = #selector(handleStatusClick(_:))
            button.sendAction(on: [.leftMouseUp, .rightMouseUp])
        }

        updateStatusIcon()
        didFinishLaunching = true
        refreshAllState()

        let timer = Timer(timeInterval: 10.0, repeats: true) { [weak self] _ in
            self?.refreshSleepStateOnly()
        }
        timer.tolerance = 2.0
        RunLoop.main.add(timer, forMode: .common)
        pollTimer = timer

        NSWorkspace.shared.notificationCenter.addObserver(
            self,
            selector: #selector(refreshSleepStateOnly),
            name: NSWorkspace.didWakeNotification,
            object: nil
        )

        let dnc = DistributedNotificationCenter.default()
        dnc.addObserver(
            self,
            selector: #selector(openDashboard),
            name: Self.showDashboardNotification,
            object: nil
        )
        dnc.addObserver(
            self,
            selector: #selector(handleControlSetOn),
            name: Self.controlSetOnNotification,
            object: nil
        )
        dnc.addObserver(
            self,
            selector: #selector(handleControlSetOff),
            name: Self.controlSetOffNotification,
            object: nil
        )
        dnc.addObserver(
            self,
            selector: #selector(handleControlSetKernel),
            name: Self.controlSetKernelNotification,
            object: nil
        )
        dnc.addObserver(
            self,
            selector: #selector(handleControlSetScreen),
            name: Self.controlSetScreenNotification,
            object: nil
        )
        dnc.addObserver(
            self,
            selector: #selector(handleControlToggle),
            name: Self.controlToggleNotification,
            object: nil
        )

        // Open dashboard when launched interactively by the user; stay silent on login or widget URL wakeup
        let isBackgroundLaunch = CommandLine.arguments.contains("--background") || suppressInitialDashboard
        if !isBackgroundLaunch {
            openDashboard()
        }
        reloadSystemWidgets()
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        for url in urls {
            guard url.scheme?.lowercased() == "redeye" else { continue }
            let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
            let queryItems = components?.queryItems ?? []
            let background = queryItems.first(where: { $0.name == "background" })?.value == "1"
            if background {
                suppressInitialDashboard = true
            }

            let host = (url.host ?? "").lowercased()
            let action: PendingControlAction?
            if host == "set" {
                let modeVal = queryItems.first(where: { $0.name == "mode" })?.value?.lowercased()
                let awakeVal = queryItems.first(where: { $0.name == "awake" })?.value?.lowercased()
                if modeVal == "off" {
                    action = .setMode(.off)
                } else if modeVal == "kernel" {
                    action = .setMode(.kernel)
                } else if modeVal == "screen" {
                    action = .setMode(.screen)
                } else if awakeVal == "1" || awakeVal == "true" {
                    action = .setAwake(true)
                } else if awakeVal == "0" || awakeVal == "false" {
                    action = .setAwake(false)
                } else {
                    action = nil
                }
            } else if host == "cycle" || host == "toggle" {
                action = .cycle
            } else {
                action = nil
            }

            if let action {
                if didFinishLaunching && !state.isCheckingInitial {
                    executeControlAction(action)
                } else {
                    pendingControlAction = action
                }
            } else if !background {
                openDashboard()
            }
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        controller.updateDisplaySleepAssertion(active: false)
        reloadSystemWidgets()
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        openDashboard()
        return true
    }

    @objc private func openDashboard() {
        refreshAllState()
        if dashboardWindow == nil {
            let hosting = NSHostingController(rootView: DashboardView(state: state))
            let window = NSWindow(contentViewController: hosting)
            window.title = "RedEye"
            window.styleMask = [.titled, .closable, .fullSizeContentView]
            window.titlebarAppearsTransparent = true
            window.titleVisibility = .hidden
            window.isMovableByWindowBackground = true
            window.isReleasedWhenClosed = false
            window.backgroundColor = NSColor(red: 0.08, green: 0.085, blue: 0.105, alpha: 1.0)
            window.appearance = NSAppearance(named: .darkAqua)
            window.delegate = self
            window.setContentSize(NSSize(width: 310, height: 356))
            window.center()
            dashboardWindow = window
        }

        NSApp.activate(ignoringOtherApps: true)
        dashboardWindow?.makeKeyAndOrderFront(nil)
    }

    @objc private func handleStatusClick(_ sender: Any?) {
        guard let event = NSApp.currentEvent else {
            triggerPrimaryClick()
            return
        }
        if event.type == .rightMouseUp || event.modifierFlags.contains(.control) {
            showContextMenu()
        } else {
            triggerPrimaryClick()
        }
    }

    private func triggerPrimaryClick() {
        if !state.isSetupComplete {
            openDashboard()
        } else {
            cycleMode()
        }
    }

    @objc private func handleControlSetOn() {
        applySleepTarget(true)
    }

    @objc private func handleControlSetOff() {
        applyMode(.off)
    }

    @objc private func handleControlSetKernel() {
        applyMode(.kernel)
    }

    @objc private func handleControlSetScreen() {
        applyMode(.screen)
    }

    @objc private func handleControlToggle() {
        cycleMode()
    }

    private func executeControlAction(_ action: PendingControlAction) {
        switch action {
        case .setMode(let mode):
            applyMode(mode)
        case .setAwake(let awake):
            applySleepTarget(awake)
        case .cycle:
            cycleMode()
        }
    }

    @objc private func cycleMode() {
        let next: SleepMode
        switch currentMode {
        case .off: next = .kernel
        case .kernel: next = .screen
        case .screen: next = .off
        }
        applyMode(next)
    }

    private func applyMode(_ mode: SleepMode) {
        guard !state.isBusy else { return }
        if !state.isSetupComplete {
            openDashboard()
            return
        }

        controller.setKeepScreenOnEnabled(mode.keepScreenOn)
        state.keepScreenOn = mode.keepScreenOn

        if state.isSleepDisabled == mode.isAwake {
            syncDisplayAssertion()
            updateStatusIcon()
            reloadSystemWidgets()
            return
        }

        applySleepTarget(mode.isAwake)
    }

    @objc private func toggleSleep() {
        applySleepTarget(!state.isSleepDisabled)
    }

    private func applySleepTarget(_ target: Bool) {
        guard !state.isBusy else { return }
        if !state.isSetupComplete {
            openDashboard()
            return
        }

        state.isBusy = true
        state.errorMessage = nil

        controller.setSleepDisabled(target) { [weak self] result in
            DispatchQueue.main.async {
                guard let self else { return }
                self.state.isBusy = false
                switch result {
                case .success(let actual):
                    self.state.isSleepDisabled = actual
                    self.syncDisplayAssertion()
                    self.updateStatusIcon()
                    self.reloadSystemWidgets()
                case .failure(let error):
                    self.state.errorMessage = error.localizedDescription
                    self.refreshAllState()
                    if self.dashboardWindow?.isVisible != true {
                        self.openDashboard()
                    }
                }
            }
        }
    }

    private func reloadSystemWidgets() {
        WidgetCenter.shared.reloadTimelines(ofKind: Self.widgetKind)
        if #available(macOS 26.0, *) {
            ControlCenter.shared.reloadControls(ofKind: Self.controlKind)
        }
    }

    private func setKeepScreenOn(_ enabled: Bool) {
        controller.setKeepScreenOnEnabled(enabled)
        state.keepScreenOn = enabled
        syncDisplayAssertion()
        updateStatusIcon()
        reloadSystemWidgets()
    }

    private func syncDisplayAssertion() {
        let shouldHoldDisplay = state.isSetupComplete && state.isSleepDisabled && state.keepScreenOn
        controller.updateDisplaySleepAssertion(active: shouldHoldDisplay)
    }

    private func runSetup() {
        guard !state.isBusy else { return }
        state.isBusy = true
        state.errorMessage = nil

        controller.installSudoersRule { [weak self] result in
            DispatchQueue.main.async {
                guard let self else { return }
                self.state.isBusy = false
                switch result {
                case .success:
                    self.state.isSetupComplete = true
                    self.state.errorMessage = nil
                    self.refreshAllState()
                case .failure(let error):
                    self.state.errorMessage = error.localizedDescription
                }
            }
        }
    }

    private func refreshAllState() {
        controller.refreshAll { [weak self] setupOK, disabled in
            DispatchQueue.main.async {
                guard let self else { return }
                self.state.isCheckingInitial = false
                self.state.isSetupComplete = setupOK
                self.state.isSleepDisabled = disabled
                self.syncDisplayAssertion()
                self.updateStatusIcon()
                self.reloadSystemWidgets()
                if let pending = self.pendingControlAction {
                    self.pendingControlAction = nil
                    self.executeControlAction(pending)
                }
            }
        }
    }

    @objc private func refreshSleepStateOnly() {
        controller.readSleepDisabled { [weak self] disabled in
            guard let disabled else { return }
            DispatchQueue.main.async {
                guard let self else { return }
                if self.state.isSleepDisabled != disabled {
                    self.state.isSleepDisabled = disabled
                    self.syncDisplayAssertion()
                    self.updateStatusIcon()
                    self.reloadSystemWidgets()
                }
            }
        }
    }

    private func updateStatusIcon() {
        guard let button = statusItem.button else { return }
        let mode: SleepMode = state.isSetupComplete ? currentMode : .off
        let symbolName: String
        let description: String
        switch mode {
        case .off:
            symbolName = "cup.and.saucer"
            description = "RedEye: Sleep Enabled"
        case .kernel:
            symbolName = "cup.and.saucer.fill"
            description = "RedEye: Kernel Awake"
        case .screen:
            symbolName = "sun.max.fill"
            description = "RedEye: Kernel + Screen Awake"
        }

        if let image = NSImage(systemSymbolName: symbolName, accessibilityDescription: description) {
            let config = NSImage.SymbolConfiguration(pointSize: 15, weight: .medium)
            let configured = image.withSymbolConfiguration(config) ?? image
            configured.isTemplate = true
            button.image = configured
            button.title = ""
        } else {
            button.image = nil
            button.title = mode == .off ? "ZZ" : (mode == .screen ? "SC" : "ON")
        }

        button.appearsDisabled = !mode.isAwake
        if !state.isSetupComplete {
            button.toolTip = "RedEye — Click to finish one-time setup"
        } else {
            switch mode {
            case .off:
                button.toolTip = "RedEye: Sleep Enabled — Click for Kernel Awake"
            case .kernel:
                button.toolTip = "RedEye: Kernel Awake — Click for Kernel + Screen"
            case .screen:
                button.toolTip = "RedEye: Kernel + Screen Awake — Click to allow sleep"
            }
        }
    }

    private func showContextMenu() {
        let menu = NSMenu()
        menu.delegate = self

        let statusTitle: String
        if !state.isSetupComplete {
            statusTitle = "RedEye · Setup Required"
        } else {
            switch currentMode {
            case .off: statusTitle = "RedEye · Sleep Enabled"
            case .kernel: statusTitle = "RedEye · Kernel Awake"
            case .screen: statusTitle = "RedEye · Kernel + Screen"
            }
        }
        let statusEntry = NSMenuItem(title: statusTitle, action: nil, keyEquivalent: "")
        statusEntry.isEnabled = false
        menu.addItem(statusEntry)

        menu.addItem(.separator())

        let dashItem = NSMenuItem(title: "Open Dashboard", action: #selector(openDashboard), keyEquivalent: "")
        dashItem.target = self
        menu.addItem(dashItem)

        if state.isSetupComplete {
            menu.addItem(.separator())

            let offItem = NSMenuItem(title: "Off (Allow Sleep)", action: #selector(handleControlSetOff), keyEquivalent: "")
            offItem.target = self
            offItem.state = currentMode == .off ? .on : .off
            menu.addItem(offItem)

            let kernelItem = NSMenuItem(title: "Kernel Awake", action: #selector(handleControlSetKernel), keyEquivalent: "")
            kernelItem.target = self
            kernelItem.state = currentMode == .kernel ? .on : .off
            menu.addItem(kernelItem)

            let screenItem = NSMenuItem(title: "Kernel + Screen Awake", action: #selector(handleControlSetScreen), keyEquivalent: "")
            screenItem.target = self
            screenItem.state = currentMode == .screen ? .on : .off
            menu.addItem(screenItem)
        }

        menu.addItem(.separator())

        let loginItem = NSMenuItem(title: "Launch at Login", action: #selector(toggleLaunchAtLogin(_:)), keyEquivalent: "")
        loginItem.target = self
        loginItem.state = controller.isLaunchAtLoginEnabled() ? .on : .off
        menu.addItem(loginItem)

        menu.addItem(.separator())

        let quitItem = NSMenuItem(title: "Quit RedEye", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        quitItem.target = NSApp
        menu.addItem(quitItem)

        statusItem.menu = menu
        statusItem.button?.performClick(nil)
    }

    @objc private func toggleLaunchAtLogin(_ sender: NSMenuItem) {
        let next = !controller.isLaunchAtLoginEnabled()
        controller.setLaunchAtLogin(next)
    }

    func menuDidClose(_ menu: NSMenu) {
        statusItem.menu = nil
    }
}

if CommandLine.arguments.contains("--check") {
    print(SleepController.runSelfCheckJSON())
    exit(0)
}

if CommandLine.arguments.contains("--print-setup-script") {
    do {
        let cmd = try SleepController.buildSetupShellCommand(for: NSUserName())
        print(cmd)
        exit(0)
    } catch {
        fputs("\(error.localizedDescription)\n", stderr)
        exit(1)
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let delegate = AppDelegate()
app.delegate = delegate
app.run()
