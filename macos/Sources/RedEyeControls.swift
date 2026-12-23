import AppKit
import AppIntents
import Foundation
import IOKit
import SwiftUI
import WidgetKit

enum RedEyeWidgetConstants {
    static let controlKind = "com.iolmoapp.redeye.control.awake"
    static let widgetKind = "com.iolmoapp.redeye.widget.awake"
    static let mainBundleID = "com.iolmoapp.redeye"
    static let notifSetOn = "com.iolmoapp.redeye.control.setOn"
    static let notifSetOff = "com.iolmoapp.redeye.control.setOff"
    static let notifToggle = "com.iolmoapp.redeye.control.toggle"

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

    static func dispatchControlAction(
        notificationName: String,
        urlString: String,
        expectedAwake: Bool
    ) async {
        let running = NSRunningApplication.runningApplications(withBundleIdentifier: mainBundleID)
        if !running.isEmpty {
            DistributedNotificationCenter.default().postNotificationName(
                Notification.Name(notificationName),
                object: nil,
                userInfo: nil,
                deliverImmediately: true
            )
        } else if let url = URL(string: urlString) {
            let config = NSWorkspace.OpenConfiguration()
            config.activates = false
            config.hides = true
            _ = try? await NSWorkspace.shared.open(url, configuration: config)
        }

        // Wait briefly for RedEye.app to execute pmset so Control Center / Widget reflects the confirmed state.
        let deadline = Date().addingTimeInterval(running.isEmpty ? 2.5 : 1.2)
        while Date() < deadline {
            if readSleepDisabled() == expectedAwake {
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
    static var title: LocalizedStringResource = "Keep Mac Awake"
    static var description = IntentDescription("Prevent or allow macOS sleep with RedEye.")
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
        await RedEyeWidgetConstants.dispatchControlAction(
            notificationName: value ? RedEyeWidgetConstants.notifSetOn : RedEyeWidgetConstants.notifSetOff,
            urlString: value ? "redeye://set?awake=1&background=1" : "redeye://set?awake=0&background=1",
            expectedAwake: value
        )
        return .result()
    }
}

@available(macOS 14.0, *)
struct ToggleRedEyeIntent: AppIntent {
    static var title: LocalizedStringResource = "Toggle RedEye"
    static var description = IntentDescription("Toggle RedEye sleep lock on or off.")
    static var openAppWhenRun: Bool = false

    init() {}

    func perform() async throws -> some IntentResult {
        let target = !RedEyeWidgetConstants.readSleepDisabled()
        await RedEyeWidgetConstants.dispatchControlAction(
            notificationName: target ? RedEyeWidgetConstants.notifSetOn : RedEyeWidgetConstants.notifSetOff,
            urlString: target ? "redeye://set?awake=1&background=1" : "redeye://set?awake=0&background=1",
            expectedAwake: target
        )
        return .result()
    }
}

@available(macOS 26.0, *)
struct RedEyeControlValueProvider: ControlValueProvider {
    var previewValue: Bool { true }

    func currentValue() async throws -> Bool {
        RedEyeWidgetConstants.readSleepDisabled()
    }
}

@available(macOS 26.0, *)
struct RedEyeControlWidget: ControlWidget {
    var body: some ControlWidgetConfiguration {
        StaticControlConfiguration(
            kind: RedEyeWidgetConstants.controlKind,
            provider: RedEyeControlValueProvider()
        ) { isAwake in
            ControlWidgetToggle(
                "RedEye",
                isOn: isAwake,
                action: SetRedEyeAwakeIntent()
            ) { on in
                Label(
                    on ? "Staying Awake" : "Sleep Enabled",
                    systemImage: on ? "cup.and.saucer.fill" : "cup.and.saucer"
                )
            }
            .tint(.orange)
        }
        .displayName("RedEye")
        .description("Keep your Mac awake with one click.")
    }
}

struct RedEyeWidgetEntry: TimelineEntry {
    let date: Date
    let isAwake: Bool
}

struct RedEyeTimelineProvider: TimelineProvider {
    func placeholder(in context: Context) -> RedEyeWidgetEntry {
        RedEyeWidgetEntry(date: .now, isAwake: true)
    }

    func getSnapshot(in context: Context, completion: @escaping (RedEyeWidgetEntry) -> Void) {
        completion(RedEyeWidgetEntry(date: .now, isAwake: RedEyeWidgetConstants.readSleepDisabled()))
    }

    func getTimeline(in context: Context, completion: @escaping (Timeline<RedEyeWidgetEntry>) -> Void) {
        let entry = RedEyeWidgetEntry(date: .now, isAwake: RedEyeWidgetConstants.readSleepDisabled())
        let nextRefresh = Date().addingTimeInterval(180)
        completion(Timeline(entries: [entry], policy: .after(nextRefresh)))
    }
}

struct RedEyeDesktopWidgetView: View {
    let entry: RedEyeWidgetEntry

    private let amberLight = Color(red: 1.0, green: 0.67, blue: 0.18)
    private let amberDeep = Color(red: 0.96, green: 0.42, blue: 0.06)

    var body: some View {
        Button(intent: ToggleRedEyeIntent()) {
            VStack(alignment: .leading, spacing: 0) {
                HStack(alignment: .center) {
                    ZStack {
                        Circle()
                            .fill(entry.isAwake ? amberLight.opacity(0.22) : Color.white.opacity(0.08))
                            .frame(width: 40, height: 40)

                        Image(systemName: entry.isAwake ? "cup.and.saucer.fill" : "cup.and.saucer")
                            .font(.system(size: 19, weight: .semibold))
                            .foregroundStyle(entry.isAwake ? amberLight : Color.white.opacity(0.55))
                    }

                    Spacer()

                    // Visual switch pill
                    ZStack(alignment: entry.isAwake ? .trailing : .leading) {
                        Capsule(style: .continuous)
                            .fill(
                                entry.isAwake
                                    ? AnyShapeStyle(LinearGradient(colors: [amberLight, amberDeep], startPoint: .leading, endPoint: .trailing))
                                    : AnyShapeStyle(Color.white.opacity(0.16))
                            )
                            .frame(width: 42, height: 24)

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
                        .fill(entry.isAwake ? amberLight : Color.white.opacity(0.32))
                        .frame(width: 6, height: 6)

                    Text(entry.isAwake ? "Staying Awake" : "Sleep Enabled")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(entry.isAwake ? amberLight : Color.white.opacity(0.55))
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
                if entry.isAwake {
                    RadialGradient(
                        colors: [amberLight.opacity(0.24), Color.clear],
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
        .description("One-click system sleep lock switch.")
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
