# SPDX-License-Identifier: GPL-2.0-only
"""game_exit.h, compiled on the host, latches the guest's exit request once and clears it on a read, and the sources
wire it: try_to_quit sets it, the ABI exposes the read, a boot clears it and SessionRecord skips all-zero samples.
Skips only when no c++ is on PATH; it says nothing about a device."""

import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BRIDGE = ROOT / "ios" / "bridge"

DRIVER = r"""
#include "game_exit.h"
#include <cstdio>
using armsx3::bridge::g_game_exit_requested;
int main()
{
	if (g_game_exit_requested.exchange(false)) return 1;
	g_game_exit_requested.store(true);
	if (!g_game_exit_requested.exchange(false)) return 2;
	if (g_game_exit_requested.exchange(false)) return 3;
	return 0;
}
"""


class GameExitTests(unittest.TestCase):
	def test_flag_reads_once(self):
		cxx = shutil.which("c++") or shutil.which("clang++")
		if cxx is None:
			self.skipTest("no c++ on PATH")
		with tempfile.TemporaryDirectory() as tmp:
			src = Path(tmp) / "driver.cpp"
			src.write_text(DRIVER)
			exe = Path(tmp) / "driver"
			subprocess.run([cxx, "-std=c++20", "-I", str(BRIDGE), str(src), "-o", str(exe)], check=True, timeout=120)
			self.assertEqual(subprocess.run([str(exe)], timeout=30).returncode, 0)

	def test_sources_wire_the_flag(self):
		callbacks = (BRIDGE / "callbacks.cpp").read_text()
		quit_at = callbacks.index(".try_to_quit")
		self.assertIn("g_game_exit_requested.store(true)", callbacks[quit_at:quit_at + 400])
		self.assertIn("Rpcs3IOS_TakeGameExit(int32_t* out_requested);", (BRIDGE / "rpcs3_ios_abi.h").read_text())
		lifecycle = (BRIDGE / "rpcs3_ios_abi_lifecycle.cpp").read_text()
		boot_at = lifecycle.index("Rpcs3IOS_Status boot_with(")
		self.assertIn("g_game_exit_requested.store(false)", lifecycle[boot_at:boot_at + 1200])
		self.assertIn("g_game_exit_requested.exchange(false)", lifecycle)

	def test_app_closes_on_exit_and_skips_zero_samples(self):
		screen = (ROOT / "ios/app/Game/GameScreenView.swift").read_text()
		at = screen.index("Rpcs3Bridge.takeGameExit()")
		self.assertIn("closeAfterStop()", screen[at:at + 700])
		record = (ROOT / "ios/app/Game/SessionRecord.swift").read_text()
		self.assertIn("guard status == 0, vblanks != 0 || flips != 0", record)


if __name__ == "__main__":
	unittest.main()
