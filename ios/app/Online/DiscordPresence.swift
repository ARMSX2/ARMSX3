// SPDX-License-Identifier: GPL-2.0-only
// Discord rich presence: the sign-in, what ARMSX3 shows while playing or in the library, and the friends who have it open.

import Foundation
import Observation
import Security
import UIKit

struct DiscordAccount: Equatable {
    var name: String
    var avatarURL: String
}

@MainActor @Observable final class DiscordPresence {
    static let shared = DiscordPresence()

    enum Link: Equatable { case unavailable, signedOut, signingIn, connecting, connected }

    private(set) var link: Link
    private(set) var account: DiscordAccount?
    private(set) var friends: [DiscordFriend] = []
    // Why the last sign-in ended, shown in the pane until the next attempt.
    private(set) var notice: String?
    var showGame: Bool {
        didSet {
            UserDefaults.standard.set(showGame, forKey: Self.showGameKey)
            apply()
        }
    }

    private static let showGameKey = "discord.showGameInStatus"
    // The SDK wants draining often; it is cheap when idle.
    private static let pumpInterval: TimeInterval = 0.05
    // Long enough for the Discord app or the browser, as on Android.
    private static let signInWindow: TimeInterval = 5 * 60
    // Polls spent short of connected before the client is started again, doubling while it keeps failing.
    private static let stuckPolls = 20
    private static let stuckPollsMax = 80
    // Time given to send a clear before iOS suspends the app or the client stops.
    private static let flushTime: TimeInterval = 1.5

    private enum Sent: Equatable { case nothing, cleared, activity(DiscordActivity) }

    @ObservationIgnored private let bridge = DiscordBridge.shared
    @ObservationIgnored private var started = false
    @ObservationIgnored private var foreground = true
    @ObservationIgnored private var game: DiscordGame?
    @ObservationIgnored private var sent = Sent.nothing
    @ObservationIgnored private var signInDeadline: Date?
    @ObservationIgnored private var waitingPolls = 0
    @ObservationIgnored private var stuckLimit = DiscordPresence.stuckPolls
    @ObservationIgnored private var pumpTimer: Timer?
    @ObservationIgnored private var pollTimer: Timer?
    @ObservationIgnored private var flushTask = UIBackgroundTaskIdentifier.invalid
    @ObservationIgnored private var flushGeneration = 0

    private init() {
        showGame = UserDefaults.standard.object(forKey: Self.showGameKey) as? Bool ?? true
        link = bridge == nil ? .unavailable : .signedOut
    }

    // A saved sign-in reconnects at launch; calling it again does nothing.
    func launch() {
        guard bridge != nil, !started, link == .signedOut, let login = DiscordKeychain.load() else { return }
        begin(login)
        link = .connecting
    }

    func signIn() {
        guard let bridge, link == .signedOut else { return }
        // Signing in again right after a sign-out stops the old client now instead of after its flush.
        if started { end(.signedOut, notice: nil) }
        notice = nil
        begin(nil)
        bridge.authorize()
        link = .signingIn
        signInDeadline = Date().addingTimeInterval(Self.signInWindow)
    }

    // The clear goes out before the client stops, so friends don't keep seeing the last game.
    func signOut() {
        guard let bridge, started else { return }
        DiscordKeychain.delete()
        bridge.clearActivity()
        sent = .cleared
        link = .signedOut
        account = nil
        friends = []
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.flushTime) { [weak self] in
            guard let self, self.link == .signedOut, self.started else { return }
            self.end(.signedOut, notice: nil)
        }
    }

    func gameStarted(serial: String, title: String) {
        game = DiscordActivityPlan.started(serial: serial, title: title, previous: game, at: Date())
        apply()
    }

    func gameStopped() {
        guard game != nil else { return }
        game = nil
        apply()
    }

    // Out of sight the activity is cleared and the timers stop once the clear had time to go out.
    func setForeground(_ visible: Bool) {
        guard visible != foreground else { return }
        foreground = visible
        flushGeneration += 1
        if visible {
            endFlush()
            if started { startTimers() }
            apply()
            return
        }
        apply()
        guard started else { return }
        let generation = flushGeneration
        flushTask = UIApplication.shared.beginBackgroundTask(withName: "armsx3-discord") { [weak self] in
            self?.stopTimers()
            self?.endFlush()
        }
        DispatchQueue.main.asyncAfter(deadline: .now() + Self.flushTime) { [weak self] in
            guard let self, generation == self.flushGeneration else { return }
            self.stopTimers()
            self.endFlush()
        }
    }

    // Discord's sign-in callback, kept from the deep link parser. The SDK wraps the app delegate to catch it,
    // but a SwiftUI scene delivers URLs here, so it is handed on.
    func handles(_ url: URL) -> Bool {
        guard url.scheme?.lowercased().hasPrefix("discord-") == true else { return false }
        let app = UIApplication.shared
        _ = app.delegate?.application?(app, open: url, options: [:])
        return true
    }

    private func begin(_ login: DiscordLogin?) {
        guard let bridge else { return }
        bridge.start(login)
        started = true
        sent = .nothing
        waitingPolls = 0
        if foreground { startTimers() }
        apply()
    }

    private func end(_ next: Link, notice: String?) {
        bridge?.stop()
        started = false
        stopTimers()
        endFlush()
        sent = .nothing
        signInDeadline = nil
        stuckLimit = Self.stuckPolls
        account = nil
        friends = []
        link = next
        self.notice = notice
    }

    private func apply() {
        guard let bridge, started, link != .signedOut else { return }
        let want = DiscordActivityPlan.wanted(signedIn: true, foreground: foreground, game: game, showGame: showGame)
        if let want {
            guard sent != .activity(want) else { return }
            bridge.setActivity(want)
            sent = .activity(want)
        } else {
            guard sent != .cleared else { return }
            bridge.clearActivity()
            sent = .cleared
        }
    }

    private func startTimers() {
        guard pumpTimer == nil else { return }
        let pump = Timer(timeInterval: Self.pumpInterval, repeats: true) { _ in
            MainActor.assumeIsolated { DiscordPresence.shared.bridge?.pump() }
        }
        let poll = Timer(timeInterval: 1, repeats: true) { _ in
            MainActor.assumeIsolated { DiscordPresence.shared.poll() }
        }
        // Common modes, so a scroll or the sign-in sheet does not stall them.
        RunLoop.main.add(pump, forMode: .common)
        RunLoop.main.add(poll, forMode: .common)
        pumpTimer = pump
        pollTimer = poll
    }

    private func stopTimers() {
        pumpTimer?.invalidate()
        pollTimer?.invalidate()
        pumpTimer = nil
        pollTimer = nil
    }

    private func endFlush() {
        guard flushTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(flushTask)
        flushTask = .invalid
    }

    private func poll() {
        guard let bridge, started, link != .signedOut else { return }
        if let login = DiscordActivityPlan.login(bridge.takeToken()), !DiscordKeychain.save(login) {
            notice = String(localized: "ARMSX3 couldn't save your Discord sign-in, so you'll need to sign in again next time.")
        }

        let error = bridge.error
        if error == "token expired" {
            DiscordKeychain.delete()
            end(.signedOut, notice: String(localized: "Your Discord sign-in expired. Sign in again."))
            return
        }

        if bridge.status == 4 {
            waitingPolls = 0
            stuckLimit = Self.stuckPolls
            signInDeadline = nil
            if link != .connected {
                link = .connected
                // A fresh connection starts with no activity, so the current one goes again.
                sent = .nothing
                apply()
            }
            let me = DiscordActivityPlan.me(bridge.me).map { DiscordAccount(name: $0.name, avatarURL: $0.avatarURL) }
            if me != account { account = me }
            let current = DiscordActivityPlan.friends(bridge.friends)
            if current != friends { friends = current }
            return
        }

        if link == .signingIn {
            if !error.isEmpty || (signInDeadline.map { Date() > $0 } ?? false) {
                end(.signedOut, notice: String(localized: "Discord sign-in didn't finish. Try again."))
            }
            return
        }
        if link == .connected { link = .connecting }
        waitingPolls += 1
        if waitingPolls >= stuckLimit, let login = DiscordKeychain.load() {
            // The SDK sat on a dead or slow connection; a new client under the same sign-in repairs it.
            stuckLimit = min(stuckLimit * 2, Self.stuckPollsMax)
            bridge.stop()
            started = false
            begin(login)
        }
    }
}

// The Discord sign-in in this device's Keychain, never synced. A missing item reads as signed out.
private enum DiscordKeychain {
    private static let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
                                               kSecAttrService as String: "armsx3.discord",
                                               kSecAttrAccount as String: "login"]

    // False when the Keychain refused the write.
    static func save(_ login: DiscordLogin) -> Bool {
        guard let data = try? JSONEncoder().encode(login) else { return false }
        var add = query
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        var status = SecItemAdd(add as CFDictionary, nil)
        if status == errSecDuplicateItem {
            status = SecItemUpdate(query as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        }
        return status == errSecSuccess
    }

    static func load() -> DiscordLogin? {
        var read = query
        read[kSecReturnData as String] = true
        read[kSecMatchLimit as String] = kSecMatchLimitOne
        var found: CFTypeRef?
        guard SecItemCopyMatching(read as CFDictionary, &found) == errSecSuccess, let data = found as? Data,
              let login = try? JSONDecoder().decode(DiscordLogin.self, from: data), !login.access.isEmpty else { return nil }
        return login
    }

    static func delete() {
        SecItemDelete(query as CFDictionary)
    }
}
