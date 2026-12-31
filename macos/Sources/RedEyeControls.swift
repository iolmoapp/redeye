import AppKit
import AppIntents
import Foundation
import IOKit
import IOKit.pwr_mgt
import SwiftUI
import WidgetKit

enum RedEyeMode: Int, Sendable, Equatable {
    case off = 0
    case kernel = 1
    case screen = 2

    var next: RedEyeMode {
        switch self {
        case .off: return .kernel
        case .kernel: return .screen
        case .screen: return .off
        }
    }

    var isAwake: Bool { self != .off }
    var keepScreenOn: Bool { self == .screen }

    var shortLabel: String {
        switch self {
        case .off: return "Sleep Enabled"
        case .kernel: return "Kernel Awake"
        case .screen: return "Kernel + Screen"
        }
    }

    var symbolName: String {
        switch self {
        case .off: return "cup.and.saucer"
        case .kernel: return "cup.and.saucer.fill"
        case .screen: return "sun.max.fill"
        }
    }

    var tintColor: Color {
        switch self {
        case .off: return .orange
        case .kernel: return .orange
        case .screen: return .yellow
        }
    }

    var notificationName: String {
        switch self {
        case .off: return RedEyeWidgetConstants.notifSetOff
        case .kernel: return RedEyeWidgetConstants.notifSetKernel
        case .screen: return RedEyeWidgetConstants.notifSetScreen
        }
    }

    var urlString: String {
        switch self {
        case .off: return "redeye://set?mode=off&background=1"
        case .kernel: return "redeye://set?mode=kernel&background=1"
        case .screen: return "redeye://set?mode=screen&background=1"
        }
    }
}

enum RedEyeWidgetConstants {
    static let controlKind = "com.iolmoapp.redeye.control.awake"
    static let widgetKind = "com.iolmoapp.redeye.widget.awake"
    static let mainBundleID = "com.iolmoapp.redeye"
    static let notifSetOff = "com.iolmoapp.redeye.control.setOff"
    static let notifSetKernel = "com.iolmoapp.redeye.control.setKernel"
    static let notifSetScreen = "com.iolmoapp.redeye.control.setScreen"

    /// Reads SleepDisabled directly from IOKit so the sandboxed WidgetKit extension never spawns subprocesses.
    static func readSleepDisabled() -> Bool {
        let service = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        guard service != 0 else { return false }
        defer { IOObjectRelease(service) }
        guard let prop = IORegistryEntryCreateCFProperty(
            service,
            "SleepDisabled" as CFString,
            kCFAllocatorDefault,
            0
        )?.takeRetainedValue() else {
            return false
        }
        return (prop as? NSNumber)?.boolValue ?? false
    }

    /// Reads Keep Screen On from live IOKit assertions when permitted, falling back to shared read-only prefs.
    static func readKeepScreenOn() -> Bool {
        var raw: Unmanaged<CFDictionary>?
        if IOPMCopyAssertionsByProcess(&raw) == kIOReturnSuccess,
           let dict = raw?.takeRetainedValue() as? [NSNumber: [[String: Any]]] {
            for (_, assertions) in dict {
                for assertion in assertions {
                    if let name = assertion["AssertName"] as? String, name == "RedEye Keep Screen On" {
                        return true
                    }
                }
            }
            return false
        }
        CFPreferencesAppSynchronize(mainBundleID as CFString)
        if let val = CFPreferencesCopyAppValue("keepScreenOn" as CFString, mainBundleID as CFString) as? NSNumber {
            return val.boolValue
        }
        return false
    }

    static func readCurrentMode() -> RedEyeMode {
        guard readSleepDisabled() else { return .off }
        return readKeepScreenOn() ? .screen : .kernel
    }

    static func dispatchMode(_ target: RedEyeMode) async {
        let running = NSRunningApplication.runningApplications(withBundleIdentifier: mainBundleID)
        if !running.isEmpty {
            DistributedNotificationCenter.default().postNotificationName(
                Notification.Name(target.notificationName),
                object: nil,
                userInfo: nil,
                deliverImmediately: true
            )
        } else if let url = URL(string: target.urlString) {
            let config = NSWorkspace.OpenConfiguration()
            config.activates = false
            config.hides = true
            _ = try? await NSWorkspace.shared.open(url, configuration: config)
        }

        // Wait briefly for RedEye.app to apply pmset + display assertion so Control Center reflects the new step.
        let deadline = Date().addingTimeInterval(running.isEmpty ? 2.5 : 1.2)
        while Date() < deadline {
            if readCurrentMode() == target {
                break
            }
            try? await Task.sleep(nanoseconds: 60_000_000)
        }

        WidgetCenter.shared.reloadTimelines(ofKind: widgetKind)
        if #available(macOS 26.0, *) {
            ControlCenter.shared.reloadControls(ofKind: controlKind)
        }
    }
}

@available(macOS 26.0, *)
struct SetRedEyeAwakeIntent: SetValueIntent {
    static var title: LocalizedStringResource = "Cycle RedEye Mode"
    static var description = IntentDescription("Cycle RedEye between Off, Kernel Awake, and Kernel + Screen.")
    static var openAppWhenRun: Bool = false

    @Parameter(title: "Keep Awake")
    var value: Bool

    init() {
        self.value = false
    }

    init(value: Bool) {
        self.value = value
    }

    func perform() async throws -> some IntentResult {
        // 3-step cycle on every Control Center click: Off -> Kernel Awake -> Kernel + Screen -> Off.
        let target = RedEyeWidgetConstants.readCurrentMode().next
        await RedEyeWidgetConstants.dispatchMode(target)
        return .result()
    }
}

@available(macOS 14.0, *)
struct ToggleRedEyeIntent: AppIntent {
    static var title: LocalizedStringResource = "Cycle RedEye Mode"
    static var description = IntentDescription("Cycle RedEye between Off, Kernel Awake, and Kernel + Screen.")
    static var openAppWhenRun: Bool = false

    init() {}

    func perform() async throws -> some IntentResult {
        let target = RedEyeWidgetConstants.readCurrentMode().next
        await RedEyeWidgetConstants.dispatchMode(target)
        return .result()
    }
}

@available(macOS 26.0, *)
struct RedEyeControlValueProvider: ControlValueProvider {
    var previewValue: RedEyeMode { .kernel }

    func currentValue() async throws -> RedEyeMode {
        RedEyeWidgetConstants.readCurrentMode()
    }
}

@available(macOS 26.0, *)
struct RedEyeControlWidget: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: RedEyeWidgetConstants.controlKind,
            provider: RedEyeControlValueProvider()
        ) { mode in
            ControlWidgetToggle(
                "RedEye",
                isOn: mode.isAwake,
                action: SetRedEyeAwakeIntent()
            ) { _ in
                Label(mode.shortLabel, systemImage: mode.symbolName)
            }
            .tint(mode.tintColor)
        }
        .displayName("RedEye")
        .description("3-step switch: Off, Kernel Awake, Kernel + Screen.")
    }
}

struct RedEyeWidgetEntry: TimelineEntry {
    let date: Date
    let mode: RedEyeMode
}

struct RedEyeTimelineProvider: TimelineProvider {
    func placeholder(in context: Context) -> RedEyeWidgetEntry {
        RedEyeWidgetEntry(date: .now, mode: .kernel)
    }

    func getSnapshot(in context: Context, completion: @escaping (RedEyeWidgetEntry) -> Void) {
        completion(RedEyeWidgetEntry(date: .now, mode: RedEyeWidgetConstants.readCurrentMode()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<RedEyeWidgetEntry>) -> Void) {
        let entry = RedEyeWidgetEntry(date: .now, mode: RedEyeWidgetConstants.readCurrentMode())
        let nextRefresh = Date().addingTimeInterval(180)
        completion(Timeline(entries: [entry], policy: .after(nextRefresh)))
    }
}

struct RedEyeDesktopWidgetView: View {
    let entry: RedEyeWidgetEntry

    private let amberLight = Color(red: 1.0, green: 0.67, blue: 0.18)
    private let amberDeep = Color(red: 0.96, green: 0.42, blue: 0.06)
    private let goldBright = Color(red: 1.0, green: 0.84, blue: 0.25)

    private var accent: Color {
        switch entry.mode {
        case .off: return Color.white.opacity(0.55)
        case .kernel: return amberLight
        case .screen: return goldBright
        }
    }

    private var thumbAlignment: Alignment {
        switch entry.mode {
        case .off: return .leading
        case .kernel: return .center
        case .screen: return .trailing
        }
    }

    var body: some View {
        Button(intent: ToggleRedEyeIntent()) {
            VStack(alignment: .leading, spacing: 0) {
                HStack(alignment: .center) {
                    ZStack {
                        Circle()
                            .fill(entry.mode.isAwake ? accent.opacity(0.22) : Color.white.opacity(0.08))
                            .frame(width: 40, height: 40)

                        Image(systemName: entry.mode.symbolName)
                            .font(.system(size: 19, weight: .semibold))
                            .foregroundStyle(accent)
                    }

                    Spacer()

                    // 3-position switch pill: Left = Off, Center = Kernel, Right = Kernel + Screen
                    ZStack(alignment: thumbAlignment) {
                        Capsule(style: .continuous)
                            .fill(
                                entry.mode == .screen
                                    ? AnyShapeStyle(LinearGradient(colors: [goldBright, amberLight], startPoint: .leading, endPoint: .trailing))
                                    : entry.mode == .kernel
                                        ? AnyShapeStyle(LinearGradient(colors: [amberLight, amberDeep], startPoint: .leading, endPoint: .trailing))
                                        : AnyShapeStyle(Color.white.opacity(0.16))
                            )
                            .frame(width: 48, height: 24)

                        Circle()
                            .fill(Color.white)
                            .frame(width: 18, height: 18)
                            .padding(3)
                    }
                }

                Spacer()

                Text("RedEye")
                    .font(.system(size: 16, weight: .semibold, design: .rounded))
                    .foregroundStyle(Color.white)

                HStack(spacing: 5) {
                    Circle()
                        .fill(entry.mode.isAwake ? accent : Color.white.opacity(0.32))
                        .frame(width: 6, height: 6)

                    Text(entry.mode.shortLabel)
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(accent)
                        .lineLimit(1)
                }
                .padding(.top, 2)
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        }
        .buttonStyle(.plain)
        .containerBackground(for: .widget) {
            ZStack {
                LinearGradient(
                    colors: [
                        Color(red: 0.11, green: 0.115, blue: 0.145),
                        Color(red: 0.065, green: 0.07, blue: 0.09)
                    ],
                    startPoint: .top,
                    endPoint: .bottom
                )
                if entry.mode.isAwake {
                    RadialGradient(
                        colors: [accent.opacity(0.24), Color.clear],
                        center: .topLeading,
                        startRadius: 4,
                        endRadius: 120
                    )
                }
            }
        }
    }
}

struct RedEyeStatusWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(
            kind: RedEyeWidgetConstants.widgetKind,
            provider: RedEyeTimelineProvider()
        ) { entry in
            RedEyeDesktopWidgetView(entry: entry)
        }
        .configurationDisplayName("RedEye")
        .description("3-step switch: Off, Kernel Awake, Kernel + Screen.")
        .supportedFamilies([.systemSmall])
    }
}

@main
struct RedEyeWidgetsBundle: WidgetBundle {
    var body: some Widget {
        RedEyeStatusWidget()
        if #available(macOS 26.0, *) {
            RedEyeControlWidget()
        }
    }
}
