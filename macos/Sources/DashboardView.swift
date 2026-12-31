import SwiftUI

final class AppState: ObservableObject {
    @Published var isSetupComplete: Bool = true
    @Published var isCheckingInitial: Bool = true
    @Published var isSleepDisabled: Bool = false
    @Published var keepScreenOn: Bool = false
    @Published var isBusy: Bool = false
    @Published var errorMessage: String? = nil

    /// 0 = Off (Sleep Enabled), 1 = Kernel Awake, 2 = Kernel + Screen
    var selectedMode: Int {
        guard isSleepDisabled else { return 0 }
        return keepScreenOn ? 2 : 1
    }

    var onModeSelected: ((Int) -> Void)?
    var onCycleRequested: (() -> Void)?
    var onSetupRequested: (() -> Void)?
}

struct DashboardView: View {
    @ObservedObject var state: AppState

    private let bgTop = Color(red: 0.11, green: 0.115, blue: 0.14)
    private let bgBottom = Color(red: 0.065, green: 0.07, blue: 0.088)
    private let amberLight = Color(red: 1.0, green: 0.67, blue: 0.18)
    private let amberDeep = Color(red: 0.96, green: 0.42, blue: 0.06)
    private let goldBright = Color(red: 1.0, green: 0.84, blue: 0.25)

    private var activeMode: Int {
        state.isSetupComplete ? state.selectedMode : 0
    }

    private var accentColor: Color {
        switch activeMode {
        case 2: return goldBright
        case 1: return amberLight
        default: return Color.white.opacity(0.55)
        }
    }

    var body: some View {
        ZStack {
            LinearGradient(colors: [bgTop, bgBottom], startPoint: .top, endPoint: .bottom)
                .ignoresSafeArea()

            // Ambient radial glow behind the mug when awake
            RadialGradient(
                colors: [
                    (activeMode == 2 ? goldBright.opacity(0.28) : activeMode == 1 ? amberLight.opacity(0.22) : Color.white.opacity(0.04)),
                    Color.clear
                ],
                center: UnitPoint(x: 0.5, y: 0.30),
                startRadius: 8,
                endRadius: 175
            )
            .animation(.easeInOut(duration: 0.4), value: activeMode)
            .ignoresSafeArea()

            VStack(spacing: 0) {
                Spacer(minLength: 26)

                MugGraphicView(mode: activeMode)
                    .frame(width: 126, height: 126)
                    .contentShape(Rectangle())
                    .onTapGesture {
                        if state.isSetupComplete && !state.isBusy {
                            state.onCycleRequested?()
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
                    modeSection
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

                Spacer(minLength: 22)
            }
            .padding(.horizontal, 22)
        }
        .frame(width: 310, height: 356)
        .preferredColorScheme(.dark)
    }

    private var statusText: String {
        switch activeMode {
        case 2: return "Kernel + Screen"
        case 1: return "Kernel Awake"
        default: return "Sleep Enabled"
        }
    }

    private var modeSection: some View {
        VStack(spacing: 18) {
            VStack(spacing: 5) {
                Text("RedEye")
                    .font(.system(size: 21, weight: .semibold, design: .rounded))
                    .foregroundColor(.white)

                HStack(spacing: 6) {
                    Circle()
                        .fill(activeMode > 0 ? accentColor : Color.white.opacity(0.28))
                        .frame(width: 7, height: 7)
                        .shadow(color: activeMode > 0 ? accentColor.opacity(0.8) : .clear, radius: 4)

                    Text(statusText)
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(accentColor)
                }
                .animation(.easeInOut(duration: 0.22), value: activeMode)
            }

            RedEyeModeSelector(
                selectedMode: activeMode,
                isBusy: state.isBusy,
                amberLight: amberLight,
                amberDeep: amberDeep,
                goldBright: goldBright
            ) { mode in
                state.onModeSelected?(mode)
            }
            .padding(.top, 4)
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

private struct RedEyeModeSelector: View {
    let selectedMode: Int
    let isBusy: Bool
    let amberLight: Color
    let amberDeep: Color
    let goldBright: Color
    let onSelect: (Int) -> Void

    private let items: [(mode: Int, label: String, symbol: String)] = [
        (0, "Off", "cup.and.saucer"),
        (1, "Kernel", "cup.and.saucer.fill"),
        (2, "+ Screen", "sun.max.fill")
    ]

    var body: some View {
        GeometryReader { geo in
            let inset: CGFloat = 4
            let innerWidth = max(geo.size.width - inset * 2, 1)
            let segWidth = innerWidth / 3.0

            ZStack(alignment: .leading) {
                Capsule(style: .continuous)
                    .fill(Color(red: 0.14, green: 0.145, blue: 0.18))
                    .overlay(
                        Capsule(style: .continuous)
                            .strokeBorder(Color.white.opacity(0.11), lineWidth: 1)
                    )

                // Sliding active segment pill
                Capsule(style: .continuous)
                    .fill(activeFill)
                    .overlay(
                        Capsule(style: .continuous)
                            .strokeBorder(Color.white.opacity(selectedMode == 0 ? 0.16 : 0.30), lineWidth: 1)
                    )
                    .shadow(
                        color: selectedMode == 2
                            ? goldBright.opacity(0.38)
                            : selectedMode == 1
                                ? amberDeep.opacity(0.42)
                                : Color.black.opacity(0.28),
                        radius: selectedMode > 0 ? 10 : 4,
                        y: 2
                    )
                    .frame(width: segWidth, height: geo.size.height - inset * 2)
                    .offset(x: inset + CGFloat(selectedMode) * segWidth)
                    .animation(.spring(response: 0.28, dampingFraction: 0.78), value: selectedMode)

                HStack(spacing: 0) {
                    ForEach(items, id: \.mode) { item in
                        let isSelected = selectedMode == item.mode
                        Button(action: { onSelect(item.mode) }) {
                            HStack(spacing: 4) {
                                if isBusy && isSelected {
                                    ProgressView()
                                        .controlSize(.mini)
                                        .tint(item.mode == 0 ? .white : .black)
                                } else {
                                    Image(systemName: item.symbol)
                                        .font(.system(size: 11, weight: .semibold))
                                }
                                Text(item.label)
                                    .font(.system(size: 12, weight: isSelected ? .semibold : .medium))
                                    .lineLimit(1)
                            }
                            .foregroundColor(
                                isSelected
                                    ? (item.mode == 0 ? Color.white : Color(red: 0.08, green: 0.06, blue: 0.03))
                                    : Color.white.opacity(0.58)
                            )
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .disabled(isBusy)
                    }
                }
                .padding(.horizontal, inset)
            }
        }
        .frame(width: 264, height: 46)
    }

    private var activeFill: AnyShapeStyle {
        switch selectedMode {
        case 2:
            return AnyShapeStyle(LinearGradient(colors: [goldBright, amberLight], startPoint: .leading, endPoint: .trailing))
        case 1:
            return AnyShapeStyle(LinearGradient(colors: [amberLight, amberDeep], startPoint: .leading, endPoint: .trailing))
        default:
            return AnyShapeStyle(Color.white.opacity(0.15))
        }
    }
}

private struct MugGraphicView: View {
    let mode: Int

    private var isAwake: Bool { mode > 0 }

    private static let mugImage: NSImage? = {
        if let url = Bundle.main.url(forResource: "mug-hero", withExtension: "png"),
           let img = NSImage(contentsOf: url) {
            return img
        }
        return nil
    }()

    var body: some View {
        ZStack {
            // Subtle warm halo when awake; brighter gold halo when + Screen is active
            Circle()
                .fill(
                    RadialGradient(
                        colors: [
                            (mode == 2
                                ? Color(red: 1.0, green: 0.80, blue: 0.22).opacity(0.46)
                                : Color(red: 1.0, green: 0.62, blue: 0.14).opacity(isAwake ? 0.36 : 0.0)),
                            Color.clear
                        ],
                        center: .center,
                        startRadius: 10,
                        endRadius: 72
                    )
                )
                .scaleEffect(mode == 2 ? 1.18 : (isAwake ? 1.10 : 0.88))

            if let nsImg = Self.mugImage {
                Image(nsImage: nsImg)
                    .resizable()
                    .interpolation(.high)
                    .aspectRatio(contentMode: .fit)
                    .clipShape(RoundedRectangle(cornerRadius: 28, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 28, style: .continuous)
                            .strokeBorder(
                                mode == 2
                                    ? Color(red: 1.0, green: 0.84, blue: 0.28).opacity(0.65)
                                    : isAwake
                                        ? Color(red: 1.0, green: 0.68, blue: 0.22).opacity(0.45)
                                        : Color.white.opacity(0.10),
                                lineWidth: 1.2
                            )
                    )
                    .saturation(isAwake ? 1.14 : 0.12)
                    .brightness(mode == 2 ? 0.08 : (isAwake ? 0.04 : -0.14))
                    .opacity(isAwake ? 1.0 : 0.62)
                    .shadow(
                        color: mode == 2
                            ? Color(red: 1.0, green: 0.72, blue: 0.14).opacity(0.42)
                            : isAwake
                                ? Color(red: 1.0, green: 0.55, blue: 0.08).opacity(0.35)
                                : Color.black.opacity(0.45),
                        radius: isAwake ? 18 : 10,
                        y: 6
                    )
            } else {
                Image(systemName: mode == 2 ? "sun.max.fill" : (isAwake ? "cup.and.saucer.fill" : "cup.and.saucer"))
                    .resizable()
                    .scaledToFit()
                    .padding(24)
                    .foregroundColor(isAwake ? Color(red: 1.0, green: 0.67, blue: 0.18) : .white.opacity(0.4))
            }
        }
        .animation(.easeInOut(duration: 0.35), value: mode)
    }
}
