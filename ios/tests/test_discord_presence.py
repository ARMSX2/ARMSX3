#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-only
"""DiscordActivityPlan.swift, run alone on the Mac host, picks what Discord shows and reads friends back; static checks
keep Discord's SDK out of the app target, the bridge files MIT, the sign-in schemes in Info.plist and the hooks in place.
It does not load the SDK or reach Discord."""

import plistlib
import re
import tempfile
import unittest
from pathlib import Path

from swiftc_host import compile_and_run
from source_helpers import targets_of, without_comments, yaml_without_comments

IOS = Path(__file__).resolve().parents[1]
PLAN = IOS / "app" / "Online" / "DiscordActivityPlan.swift"
PRESENCE = IOS / "app" / "Online" / "DiscordPresence.swift"
SESSION = IOS / "app" / "Game" / "EmulatorSession.swift"
ROOT = IOS / "app" / "Shell" / "ARMSX3FrontendRoot.swift"
PROJECT_YML = IOS / "project.yml"
EMBED_YML = IOS / "discord" / "embed.yml"
INFO_PLIST = IOS / "app" / "Resources" / "Info.plist"
BRIDGE_FILES = [IOS / "discord" / "discord_bridge.cpp", IOS / "discord" / "discord_bridge.h"]

SCHEME = "discord-1534624714989764829"

DRIVER = r"""
import Foundation

func show(_ a: DiscordActivity?) -> String {
    guard let a else { return "clear" }
    return "set serial=\(a.serial) title=\(a.title) cover=\(a.coverURL) show=\(a.showGame) start=\(a.startSeconds)"
}
let started = Date(timeIntervalSince1970: 1000)
let game = DiscordGame(serial: "BLUS30443", title: "Demon's Souls", started: started)
print("out " + show(DiscordActivityPlan.wanted(signedIn: false, foreground: true, game: game, showGame: true)))
print("bg " + show(DiscordActivityPlan.wanted(signedIn: true, foreground: false, game: game, showGame: true)))
print("game " + show(DiscordActivityPlan.wanted(signedIn: true, foreground: true, game: game, showGame: true)))
print("hidden " + show(DiscordActivityPlan.wanted(signedIn: true, foreground: true, game: game, showGame: false)))
print("library " + show(DiscordActivityPlan.wanted(signedIn: true, foreground: true, game: nil, showGame: true)))
let again = DiscordActivityPlan.started(serial: "BLUS30443", title: "Demon's Souls", previous: game, at: Date(timeIntervalSince1970: 5000))
print("same \(Int(again.started.timeIntervalSince1970))")
let other = DiscordActivityPlan.started(serial: "BCES00065", title: "Other", previous: game, at: Date(timeIntervalSince1970: 5000))
print("other \(Int(other.started.timeIntervalSince1970))")
for caption in ["BLUS30443", "BLUS-30443", "Demon's Souls", "ARMSX3", "blus30443"] {
    print("caption \(caption) -> \(DiscordActivityPlan.serial(fromCaption: caption))")
}
let list = "Ann\u{1F}Demon's Souls\u{1F}\u{1F}https://a/1.png\u{1F}BLUS30443\u{1E}Bo\u{1F}In the library\u{1F}\u{1F}https://a/2.png\u{1F}ARMSX3\u{1E}\u{1F}x\u{1F}\u{1F}y\u{1F}z"
for friend in DiscordActivityPlan.friends(list) {
    print("friend \(friend.name)|\(friend.game)|\(friend.serial)|\(friend.inLibrary)|\(friend.coverURL)")
}
print("me \(DiscordActivityPlan.me("Ann\u{1F}https://a/1.png").map { $0.name + "|" + $0.avatarURL } ?? "nil")")
print("me-empty \(DiscordActivityPlan.me("") == nil)")
print("login \(DiscordActivityPlan.login("a\u{1F}r\u{1F}1700000000").map { "\($0.access)|\($0.refresh)|\($0.expiresAt)" } ?? "nil")")
print("login-empty \(DiscordActivityPlan.login("") == nil) \(DiscordActivityPlan.login("a\u{1F}r\u{1F}x") == nil)")
"""

COVER = "https://raw.githubusercontent.com/aldostools/Resources/main/COV/BLUS30443.JPG"

EXPECTED = [
    "out clear",
    "bg clear",
    "game set serial=BLUS30443 title=Demon's Souls cover={0} show=true start=1000".format(COVER),
    "hidden set serial=BLUS30443 title=Demon's Souls cover={0} show=false start=1000".format(COVER),
    "library set serial= title= cover= show=true start=0",
    "same 1000",
    "other 5000",
    "caption BLUS30443 -> BLUS30443",
    "caption BLUS-30443 -> BLUS30443",
    "caption Demon's Souls -> ",
    "caption ARMSX3 -> ",
    "caption blus30443 -> ",
    "friend Ann|Demon's Souls|BLUS30443|false|{0}".format(COVER),
    "friend Bo|||true|",
    "me Ann|https://a/1.png",
    "me-empty true",
    "login a|r|1700000000",
    "login-empty true true",
]


class DiscordActivityPlanTests(unittest.TestCase):
    def test_decisions(self):
        with tempfile.TemporaryDirectory() as tmp:
            out = compile_and_run([PLAN], DRIVER, tmp)
        self.assertEqual([line.rstrip() for line in out.strip().splitlines()], [line.rstrip() for line in EXPECTED])

    def test_plan_is_foundation_only(self):
        imports = set(re.findall(r"^\s*import\s+(\w+)", PLAN.read_text(encoding="utf-8"), re.M))
        self.assertEqual(imports, {"Foundation"})


class DiscordWiringTests(unittest.TestCase):
    def test_app_target_never_links_the_sdk(self):
        app = targets_of(yaml_without_comments(PROJECT_YML.read_text(encoding="utf-8")))
        self.assertNotIn("discord_partner_sdk", str(app.get("ARMSX3", "")))
        embed = EMBED_YML.read_text(encoding="utf-8")
        host = embed.split("\n  ARMSX3:\n", 1)
        self.assertEqual(len(host), 2, "embed.yml must add the embeds to the ARMSX3 target")
        for dependency in re.split(r"\n      - ", host[1].split("\n    dependencies:\n", 1)[1])[1:]:
            self.assertIn("link: false", dependency, "the app embeds Discord's frameworks without linking them")
        self.assertIn("enable: ${ARMSX3_DISCORD_SDK}", PROJECT_YML.read_text(encoding="utf-8"))

    def test_bridge_files_are_mit(self):
        for path in BRIDGE_FILES:
            self.assertTrue(path.read_text(encoding="utf-8").startswith("// SPDX-License-Identifier: MIT\n"), path.name)

    def test_app_sources_never_include_the_sdk(self):
        for path in (IOS / "app").rglob("*"):
            if path.suffix in {".swift", ".h", ".m", ".mm", ".cpp"}:
                self.assertNotIn("discordpp", path.read_text(encoding="utf-8", errors="ignore"), path.name)

    def test_info_plist_schemes(self):
        with INFO_PLIST.open("rb") as handle:
            info = plistlib.load(handle)
        schemes = [s for entry in info.get("CFBundleURLTypes", []) for s in entry.get("CFBundleURLSchemes", [])]
        self.assertIn(SCHEME, schemes)
        self.assertIn("discord", info.get("LSApplicationQueriesSchemes", []))

    def test_hooks(self):
        session = without_comments(SESSION.read_text(encoding="utf-8"))
        self.assertEqual(session.count("DiscordPresence.shared.gameStarted("), 2, "both boot paths report the game")
        self.assertEqual(session.count("DiscordPresence.shared.gameStopped()"), 1)
        root = without_comments(ROOT.read_text(encoding="utf-8"))
        self.assertIn("DiscordPresence.shared.setForeground(true)", root)
        self.assertIn("DiscordPresence.shared.setForeground(false)", root)
        self.assertIn("DiscordPresence.shared.launch()", root)
        receive = root[root.index("private func receive(_ url: URL)"):]
        self.assertLess(receive.index("DiscordPresence.shared.handles(url)"), receive.index("DeepLink.parse(url)"))

    def test_pump_runs_in_common_modes(self):
        presence = without_comments(PRESENCE.read_text(encoding="utf-8"))
        self.assertEqual(presence.count("forMode: .common"), 2)


if __name__ == "__main__":
    unittest.main()
