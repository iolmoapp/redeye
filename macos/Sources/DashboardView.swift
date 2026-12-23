import SwiftUI

final class AppState: ObservableObject {
    @Published var isSetupComplete: Bool = true
    @Published var isCheckingInitial: Bool = true
    @Published var isSleepDisabled: Bool = false
    @Published var keepScreenOn: Bool = false
    @Published var isBusy: Bool = false
    @Published var errorMessage: String? = nil

    var onToggleRequested: (() -> Void)?
    var onSetupRequested: (() -> Void)?
    var onKeepScreenOnToggled: ((Bool) -> Void)?
}

struct DashboardView: View {
    @ObservedObject var state: AppState

    private let bgTop = Color(red: 0.11, green: 0.115, blue: 0.14)
    private let bgBottom = Color(red: 0.065, green: 0.07, blue: 0.088)
    private let amberLight = Color(red: 1.0, green: 0.67, blue: 0.18)
    private let amberDeep = Color(red: 0.96, green: 0.42, blue: 0.06)

    var body: some View {
        ZStack {
            LinearGradient(colors: [bgTop, bgBottom], startPoint: .top, endPoint: .bottom)
                .ignoresSafeArea()

            // Ambient radial glow behind the mug when awake
            RadialGradient(
                colors: [
                    (state.isSetupComplete && state.isSleepDisabled ? amberLight.opacity(0.24) : Color.white.opacity(0.04)),
                    Color.clear
                ],
                center: UnitPoint(x: 0.5, y: 0.30),
                startRadius: 8,
                endRadius: 175
            )
            .animation(.easeInOut(duration: 0.45), value: state.isSleepDisabled)
            .ignoresSafeArea()

            VStack(spacing: 0) {
                Spacer(minLength: 24)

                MugGraphicView(isAwake: state.isSetupComplete && state.isSleepDisabled)
                    .frame(width: 126, height: 126)
                    .contentShape(Rectangle())
                    .onTapGesture {
                        if state.isSetupComplete && !state.isBusy {
                            state.onToggleRequested?()
                        }
                    }

                Spacer().frame(height: 16)

                if state.isCheckingInitial {
                    ProgressView()
                        .controlSize(.regular)
                        .tint(amberLight)
                        .padding(.top, 16)
                } else if !state.isSetupComplete {
                    setupSection
                } else {
                    toggleSection
                }

                if let err = state.errorMessage {
                    Text(err)
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundColor(Color(red: 1.0, green: 0.48, blue: 0.44))
                        .multilineTextAlignment(.center)
                        .lineLimit(3)
                        .padding(.horizontal, 24)
                        .padding(.top, 12)
                }

                Spacer(minLength: 20)
            }
            .padding(.horizontal, 24)
        }
        .frame(width: 310, height: 416)
        .preferredColorScheme(.dark)
    }

    private var statusText: String {
        if state.isSleepDisabled {
            return state.keepScreenOn ? "Staying Awake · Screen On" : "Staying Awake"
        }
        return "Sleep Enabled"
    }

    private var toggleSection: some View {
        VStack(spacing: 18) {
            VStack(spacing: 5) {
                Text("RedEye")
                    .font(.system(size: 21, weight: .semibold, design: .rounded))
                    .foregroundColor(.white)

                HStack(spacing: 6) {
                    Circle()
                        .fill(state.isSleepDisabled ? amberLight : Color.white.opacity(0.28))
                        .frame(width: 7, height: 7)
                        .shadow(color: state.isSleepDisabled ? amberLight.opacity(0.8) : .clear, radius: 4)

                    Text(statusText)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(state.isSleepDisabled ? amberLight : Color.white.opacity(0.55))
                }
                .animation(.easeInOut(duration: 0.25), value: state.isSleepDisabled)
            }

            RedEyeToggleSwitch(
                isOn: state.isSleepDisabled,
                isBusy: state.isBusy,
                amberLight: amberLight,
                amberDeep: amberDeep
            ) {
                state.onToggleRequested?()
            }
            .padding(.top, 2)

            keepScreenOnRow
        }
    }

    private var keepScreenOnRow: some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text("Keep Screen On")
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundColor(.white.opacity(0.9))

                Text("While RedEye is on")
                    .font(.system(size: 10.5))
                    .foregroundColor(.white.opacity(0.48))
            }

            Spacer(minLength: 0)

            CompactToggleSwitch(
                isOn: state.keepScreenOn,
                amberLight: amberLight,
                amberDeep: amberDeep
            ) {
                state.onKeepScreenOnToggled?(!state.keepScreenOn)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 10)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(Color.white.opacity(0.055))
                .overlay(
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.10), lineWidth: 1)
                )
        )
        .contentShape(Rectangle())
        .onTapGesture {
            state.onKeepScreenOnToggled?(!state.keepScreenOn)
        }
    }

    private var setupSection: some View {
        VStack(spacing: 14) {
            Text("RedEye")
                .font(.system(size: 21, weight: .semibold, design: .rounded))
                .foregroundColor(.white)

            Text("Grant one-time permission to toggle system sleep without password prompts.")
                .font(.system(size: 12.5))
                .foregroundColor(Color.white.opacity(0.65))
                .multilineTextAlignment(.center)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 8)

            Button(action: { state.onSetupRequested?() }) {
                HStack(spacing: 8) {
                    if state.isBusy {
                        ProgressView()
                            .controlSize(.small)
                            .tint(.black)
                    }
                    Text(state.isBusy ? "Authorizing…" : "Enable Sleep Control")
                        .font(.system(size: 13.5, weight: .semibold))
                }
                .foregroundColor(Color(red: 0.08, green: 0.06, blue: 0.04))
                .frame(maxWidth: .infinity)
                .frame(height: 40)
                .background(
                    LinearGradient(colors: [amberLight, amberDeep], startPoint: .topLeading, endPoint: .bottomTrailing)
                )
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .shadow(color: amberDeep.opacity(0.35), radius: 10, y: 4)
            }
            .buttonStyle(.plain)
            .disabled(state.isBusy)
            .padding(.top, 4)
        }
    }
}

private struct RedEyeToggleSwitch: View {
    let isOn: Bool
    let isBusy: Bool
    let amberLight: Color
    let amberDeep: Color
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            ZStack {
                Capsule(style: .continuous)
                    .fill(
                        isOn
                            ? AnyShapeStyle(LinearGradient(colors: [amberLight, amberDeep], startPoint: .leading, endPoint: .trailing))
                            : AnyShapeStyle(Color(red: 0.17, green: 0.18, blue: 0.22))
                    )
                    .overlay(
                        Capsule(style: .continuous)
                            .strokeBorder(
                                isOn ? Color.white.opacity(0.28) : Color.white.opacity(0.10),
                                lineWidth: 1
                            )
                    )
                    .shadow(color: isOn ? amberDeep.opacity(0.45) : Color.black.opacity(0.35), radius: isOn ? 14 : 6, y: 4)

                HStack {
                    if isOn { Spacer(minLength: 0) }
                    Circle()
                        .fill(Color.white)
                        .frame(width: 42, height: 42)
                        .shadow(color: Color.black.opacity(0.28), radius: 5, y: 2)
                        .overlay {
                            if isBusy {
                                ProgressView()
                                    .controlSize(.small)
                            }
                        }
                        .padding(5)
                    if !isOn { Spacer(minLength: 0) }
                }
            }
            .frame(width: 102, height: 52)
            .animation(.spring(response: 0.30, dampingFraction: 0.76), value: isOn)
        }
        .buttonStyle(.plain)
        .disabled(isBusy)
        .accessibilityLabel(isOn ? "Disable stay awake" : "Enable stay awake")
    }
}

private struct CompactToggleSwitch: View {
    let isOn: Bool
    let amberLight: Color
    let amberDeep: Color
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            ZStack {
                Capsule(style: .continuous)
                    .fill(
                        isOn
                            ? AnyShapeStyle(LinearGradient(colors: [amberLight, amberDeep], startPoint: .leading, endPoint: .trailing))
                            : AnyShapeStyle(Color(red: 0.19, green: 0.20, blue: 0.25))
                    )
                    .overlay(
                        Capsule(style: .continuous)
                            .strokeBorder(
                                isOn ? Color.white.opacity(0.25) : Color.white.opacity(0.10),
                                lineWidth: 1
                            )
                    )

                HStack {
                    if isOn { Spacer(minLength: 0) }
                    Circle()
                        .fill(Color.white)
                        .frame(width: 18, height: 18)
                        .shadow(color: Color.black.opacity(0.25), radius: 2, y: 1)
                        .padding(3)
                    if !isOn { Spacer(minLength: 0) }
                }
            }
            .frame(width: 42, height: 24)
            .animation(.spring(response: 0.24, dampingFraction: 0.8), value: isOn)
        }
        .buttonStyle(.plain)
        .accessibilityLabel(isOn ? "Allow screen sleep when RedEye is on" : "Keep screen always on when RedEye is on")
    }
}

private struct MugGraphicView: View {
    let isAwake: Bool

    private static let mugImage: NSImage? = {
        if let url = Bundle.main.url(forResource: "mug-hero", withExtension: "png"),
           let img = NSImage(contentsOf: url) {
            return img
        }
        return nil
    }()

    var body: some View {
        ZStack {
            // Subtle warm pulsing halo when awake
            Circle()
                .fill(
                    RadialGradient(
                        colors: [
                            Color(red: 1.0, green: 0.62, blue: 0.14).opacity(isAwake ? 0.38 : 0.0),
                            Color.clear
                        ],
                        center: .center,
                        startRadius: 10,
                        endRadius: 72
                    )
                )
                .scaleEffect(isAwake ? 1.12 : 0.88)

            if let nsImg = Self.mugImage {
                Image(nsImage: nsImg)
                    .resizable()
                    .interpolation(.high)
                    .aspectRatio(contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 28, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 28, style: .continuous)
                            .strokeBorder(
                                isAwake
                                    ? Color(red: 1.0, green: 0.68, blue: 0.22).opacity(0.45)
                                    : Color.white.opacity(0.10),
                                lineWidth: 1.2
                            )
                    )
                    .saturation(isAwake ? 1.12 : 0.12)
                    .brightness(isAwake ? 0.04 : -0.14)
                    .opacity(isAwake ? 1.0 : 0.62)
                    .shadow(
                        color: isAwake
                            ? Color(red: 1.0, green: 0.55, blue: 0.08).opacity(0.35)
                            : Color.black.opacity(0.45),
                        radius: isAwake ? 18 : 10,
                        y: 6
                    )
            } else {
                Image(systemName: isAwake ? "cup.and.saucer.fill" : "cup.and.saucer")
                    .resizable()
                    .scaledToFit()
                    .padding(24)
                    .foregroundColor(isAwake ? Color(red: 1.0, green: 0.67, blue: 0.18) : .white.opacity(0.4))
            }
        }
        .animation(.easeInOut(duration: 0.35), value: isAwake)
    }
}
