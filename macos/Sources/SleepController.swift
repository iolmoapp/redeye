import Foundation
import IOKit.pwr_mgt

enum SleepError: LocalizedError {
    case commandFailed(String)
    case invalidUsername
    case setupCancelled

    var errorDescription: String? {
        switch self {
        case .commandFailed(let msg): return msg
        case .invalidUsername: return "Could not validate current macOS username."
        case .setupCancelled: return "Administrator authentication was cancelled."
        }
    }
}

final class SleepController {
    static let launchAgentLabel = "com.iolmoapp.redeye"
    static let sudoersPath = "/etc/sudoers.d/redeye-disablesleep"
    private static let keepScreenOnDefaultsKey = "keepScreenOn"

    private let queue = DispatchQueue(label: "com.iolmoapp.redeye.pmset")
    private let assertionLock = NSLock()
    private var displayAssertionID: IOPMAssertionID = 0
    private var hasDisplayAssertion: Bool = false

    deinit {
        updateDisplaySleepAssertion(active: false)
    }

    var launchAgentURL: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/LaunchAgents/\(Self.launchAgentLabel).plist")
    }

    func isLaunchAtLoginEnabled() -> Bool {
        FileManager.default.fileExists(atPath: launchAgentURL.path)
    }

    func isKeepScreenOnEnabled() -> Bool {
        UserDefaults.standard.bool(forKey: Self.keepScreenOnDefaultsKey)
    }

    func setKeepScreenOnEnabled(_ enabled: Bool) {
        UserDefaults.standard.set(enabled, forKey: Self.keepScreenOnDefaultsKey)
        CFPreferencesAppSynchronize(kCFPreferencesCurrentApplication)
    }

    /// Prevents macOS idle display sleep via IOKit without requiring extra sudo permissions.
    @discardableResult
    func updateDisplaySleepAssertion(active: Bool) -> Bool {
        assertionLock.lock()
        defer { assertionLock.unlock() }

        if active {
            if hasDisplayAssertion { return true }
            var id: IOPMAssertionID = 0
            let status = IOPMAssertionCreateWithName(
                kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString,
                IOPMAssertionLevel(kIOPMAssertionLevelOn),
                "RedEye Keep Screen On" as CFString,
                &id
            )
            if status == kIOReturnSuccess {
                displayAssertionID = id
                hasDisplayAssertion = true
                return true
            }
            return false
        } else {
            if !hasDisplayAssertion { return true }
            IOPMAssertionRelease(displayAssertionID)
            displayAssertionID = 0
            hasDisplayAssertion = false
            return true
        }
    }

    func setLaunchAtLogin(_ enabled: Bool) {
        let fm = FileManager.default
        if enabled {
            let executable = Bundle.main.executablePath ?? "/Applications/RedEye.app/Contents/MacOS/RedEye"
            let dir = launchAgentURL.deletingLastPathComponent()
            try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
            let plist: [String: Any] = [
                "Label": Self.launchAgentLabel,
                "ProgramArguments": [executable, "--background"],
                "RunAtLoad": true,
                "KeepAlive": false,
                "ProcessType": "Interactive"
            ]
            if let data = try? PropertyListSerialization.data(fromPropertyList: plist, format: .xml, options: 0) {
                try? data.write(to: launchAgentURL, options: .atomic)
            }
        } else {
            try? fm.removeItem(at: launchAgentURL)
        }
    }

    func refreshAll(completion: @escaping (_ setupComplete: Bool, _ sleepDisabled: Bool) -> Void) {
        queue.async {
            let setupOK = Self.checkSetupSync()
            let disabled = Self.querySleepDisabledSync() ?? false
            completion(setupOK, disabled)
        }
    }

    func readSleepDisabled(completion: @escaping (Bool?) -> Void) {
        queue.async {
            completion(Self.querySleepDisabledSync())
        }
    }

    func setSleepDisabled(_ disable: Bool, completion: @escaping (Result<Bool, Error>) -> Void) {
        queue.async {
            let value = disable ? "1" : "0"
            let result = Self.run("/usr/bin/sudo", arguments: ["-n", "/usr/bin/pmset", "-a", "disablesleep", value])
            if result.status != 0 {
                let message = result.stderr.isEmpty ? "pmset failed (exit \(result.status))" : result.stderr
                completion(.failure(SleepError.commandFailed(message)))
                return
            }
            let actual = Self.querySleepDisabledSync() ?? disable
            completion(.success(actual))
        }
    }

    static func buildSetupShellCommand(for user: String) throws -> String {
        let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-")
        guard !user.isEmpty, user.unicodeScalars.allSatisfy({ allowed.contains($0) }) else {
            throw SleepError.invalidUsername
        }
        let ruleLine = "\(user) ALL=(root) NOPASSWD: /usr/bin/pmset -a disablesleep 0, /usr/bin/pmset -a disablesleep 1"
        return """
        TMP=$(mktemp /tmp/redeye-sudoers.XXXXXX) && \
        trap 'rm -f "$TMP"' EXIT && \
        printf '# RedEye scoped sleep control rule\\n%s\\n' '\(ruleLine)' > "$TMP" && \
        chmod 0440 "$TMP" && \
        /usr/sbin/visudo -cf "$TMP" && \
        /usr/bin/install -o root -g wheel -m 0440 "$TMP" '\(Self.sudoersPath)' && \
        /usr/sbin/visudo -c
        """
    }

    static func runSelfCheckJSON() -> String {
        let setupOK = checkSetupSync()
        let disabled = querySleepDisabledSync() ?? false
        let iconOK = Bundle.main.url(forResource: "mug-hero", withExtension: "png") != nil
        let keepScreenOn = UserDefaults.standard.bool(forKey: keepScreenOnDefaultsKey)
        let probe = SleepController()
        let displayAssertionOK = probe.updateDisplaySleepAssertion(active: true)
        probe.updateDisplaySleepAssertion(active: false)
        let controlsExtensionOK: Bool = {
            guard let plugInsURL = Bundle.main.builtInPlugInsURL else { return false }
            let ext = plugInsURL.appendingPathComponent("RedEyeControls.appex")
            let fm = FileManager.default
            return fm.isExecutableFile(atPath: ext.appendingPathComponent("Contents/MacOS/RedEyeControls").path)
                && fm.fileExists(atPath: ext.appendingPathComponent("Contents/Info.plist").path)
                && fm.fileExists(atPath: ext.appendingPathComponent("Contents/Resources/Metadata.appintents/extract.actionsdata").path)
        }()
        return "{\"platform\":\"macos\",\"setupComplete\":\(setupOK),\"sleepDisabled\":\(disabled),\"keepScreenOn\":\(keepScreenOn),\"displayAssertionOk\":\(displayAssertionOK),\"heroIconOk\":\(iconOK),\"controlsExtensionOk\":\(controlsExtensionOK)}"
    }

    /// Prompts via native macOS administrator dialog once to install a tightly scoped sudoers rule.
    func installSudoersRule(completion: @escaping (Result<Void, Error>) -> Void) {
        queue.async {
            let shellCmd: String
            do {
                shellCmd = try Self.buildSetupShellCommand(for: NSUserName())
            } catch {
                completion(.failure(error))
                return
            }

            let escaped = shellCmd
                .replacingOccurrences(of: "\\", with: "\\\\")
                .replacingOccurrences(of: "\"", with: "\\\"")

            let script = "do shell script \"\(escaped)\" with administrator privileges with prompt \"RedEye needs one-time permission to toggle macOS sleep without future password prompts.\""
            let res = Self.run("/usr/bin/osascript", arguments: ["-e", script])

            if res.status != 0 {
                if res.stderr.contains("-128") || res.stderr.lowercased().contains("cancel") {
                    completion(.failure(SleepError.setupCancelled))
                } else {
                    completion(.failure(SleepError.commandFailed(res.stderr.isEmpty ? "Setup failed (exit \(res.status))" : res.stderr)))
                }
                return
            }

            if Self.checkSetupSync() {
                completion(.success(()))
            } else {
                completion(.failure(SleepError.commandFailed("Rule installed, but sudo verification failed.")))
            }
        }
    }

    private static func checkSetupSync() -> Bool {
        let r1 = run("/usr/bin/sudo", arguments: ["-n", "-l", "/usr/bin/pmset", "-a", "disablesleep", "1"])
        let r0 = run("/usr/bin/sudo", arguments: ["-n", "-l", "/usr/bin/pmset", "-a", "disablesleep", "0"])
        return r1.status == 0 && r0.status == 0
    }

    private static func querySleepDisabledSync() -> Bool? {
        let result = run("/usr/bin/pmset", arguments: ["-g"])
        guard result.status == 0 else { return nil }
        for line in result.stdout.split(whereSeparator: \.isNewline) {
            let parts = line.split(whereSeparator: \.isWhitespace)
            if parts.count >= 2 && parts[0] == "SleepDisabled" {
                return parts[1] == "1"
            }
        }
        return nil
    }

    private static func run(_ path: String, arguments: [String]) -> (status: Int32, stdout: String, stderr: String) {
        let process = Process()
        process.executableURL = URL(fileURLWithPath: path)
        process.arguments = arguments

        let outPipe = Pipe()
        let errPipe = Pipe()
        process.standardOutput = outPipe
        process.standardError = errPipe

        do {
            try process.run()
        } catch {
            return (-1, "", error.localizedDescription)
        }

        let outData = outPipe.fileHandleForReading.readDataToEndOfFile()
        let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()

        let stdout = String(data: outData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let stderr = String(data: errData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return (process.terminationStatus, stdout, stderr)
    }
}
