// SPDX-License-Identifier: GPL-2.0-only
// What ARMSX3 shows on Discord and how a friend's status reads back; Foundation only, so the host tests compile it.

import Foundation

struct DiscordGame: Equatable {
    var serial: String
    var title: String
    var started: Date
}

struct DiscordActivity: Equatable {
    var serial: String
    var title: String
    var coverURL: String
    var showGame: Bool
    var startSeconds: Int64
}

// What a sign-in or a refresh hands back. expiresAt is Unix seconds.
struct DiscordLogin: Codable, Equatable {
    var access: String
    var refresh: String
    var expiresAt: Int64
}

// A Discord friend with ARMSX3 open. An empty game means they are in the library.
struct DiscordFriend: Equatable {
    var name: String
    var game: String
    var serial: String
    var avatarURL: String
    var inLibrary: Bool { game.isEmpty }
    var coverURL: String { DiscordActivityPlan.coverURL(serial: serial) }
}

enum DiscordActivityPlan {
    // Written by Android and iOS alike for a player in the library.
    static let libraryDetails = "In the library"

    static func coverURL(serial: String) -> String {
        serial.isEmpty ? "" : "https://raw.githubusercontent.com/aldostools/Resources/main/COV/\(serial).JPG"
    }

    // Nil means clear: out of sight nothing is shown, and signed out nothing is sent.
    static func wanted(signedIn: Bool, foreground: Bool, game: DiscordGame?, showGame: Bool) -> DiscordActivity? {
        guard signedIn, foreground else { return nil }
        guard let game else {
            return DiscordActivity(serial: "", title: "", coverURL: "", showGame: showGame, startSeconds: 0)
        }
        return DiscordActivity(serial: game.serial, title: game.title, coverURL: coverURL(serial: game.serial),
                               showGame: showGame, startSeconds: Int64(game.started.timeIntervalSince1970))
    }

    // A second boot of the same title, such as a savestate load, keeps the clock running.
    static func started(serial: String, title: String, previous: DiscordGame?, at now: Date) -> DiscordGame {
        if let previous, previous.serial == serial { return previous }
        return DiscordGame(serial: serial, title: title, started: now)
    }

    // A PS3 title id such as BLUS30443 or BLUS-30443; anything else in a caption is not a serial.
    static func serial(fromCaption caption: String) -> String {
        let plain = caption.replacingOccurrences(of: "-", with: "")
        guard plain.count == 9 else { return "" }
        let letters = plain.prefix(4), digits = plain.suffix(5)
        guard letters.allSatisfy({ $0.isASCII && $0.isUppercase }), digits.allSatisfy({ $0.isASCII && $0.isNumber }) else { return "" }
        return plain
    }

    // The bridge's list: records split by \u{1E}, fields by \u{1F} (name, details, state, avatar, caption).
    static func friends(_ text: String) -> [DiscordFriend] {
        text.split(separator: "\u{1E}", omittingEmptySubsequences: true).compactMap { record in
            let fields = record.split(separator: "\u{1F}", omittingEmptySubsequences: false).map(String.init)
            guard fields.count >= 4, !fields[0].isEmpty else { return nil }
            let details = fields[1] == libraryDetails ? "" : fields[1]
            let caption = fields.count > 4 ? fields[4] : ""
            return DiscordFriend(name: fields[0], game: details, serial: serial(fromCaption: caption), avatarURL: fields[3])
        }
    }

    static func login(_ text: String) -> DiscordLogin? {
        let fields = text.split(separator: "\u{1F}", omittingEmptySubsequences: false).map(String.init)
        guard fields.count == 3, !fields[0].isEmpty, let expiresAt = Int64(fields[2]) else { return nil }
        return DiscordLogin(access: fields[0], refresh: fields[1], expiresAt: expiresAt)
    }

    static func me(_ text: String) -> (name: String, avatarURL: String)? {
        let fields = text.split(separator: "\u{1F}", omittingEmptySubsequences: false).map(String.init)
        guard fields.count == 2, !fields[0].isEmpty else { return nil }
        return (fields[0], fields[1])
    }
}
