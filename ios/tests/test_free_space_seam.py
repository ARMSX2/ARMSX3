#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-only
"""ios_free_space.cpp compiled and run on the Mac host: the seam never reports less than the statfs figure it is given,
passes it through for a missing path or a null path, and every free-space check on an iOS path goes through it."""

import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SEAM = ROOT / "ios" / "core" / "ios_free_space.cpp"

DRIVER = r"""
#include "ios_free_space.h"
#include <stdio.h>
#include <sys/mount.h>
int main()
{
	struct statfs s;
	statfs("/tmp", &s);
	const uint64_t raw = static_cast<uint64_t>(s.f_bavail) * s.f_bsize;
	printf("T1 %d\n", armsx3_important_free_bytes("/tmp", raw) >= raw);
	printf("T2 %d\n", armsx3_important_free_bytes("/nonexistent/folder", 1234) == 1234);
	printf("T3 %d\n", armsx3_important_free_bytes(nullptr, 99) == 99);
	printf("T4 %d\n", armsx3_important_free_bytes("/tmp", 0) > 0);
	return 0;
}
"""


class SeamOnHost(unittest.TestCase):
	def test_never_below_statfs(self):
		clang = shutil.which("clang++")
		if not clang:
			self.skipTest("no clang++")
		with tempfile.TemporaryDirectory() as tmp:
			work = Path(tmp)
			(work / "driver.cpp").write_text(DRIVER)
			exe = work / "driver"
			subprocess.run([clang, "-std=c++17", f"-I{SEAM.parent}", str(SEAM), str(work / "driver.cpp"),
				"-framework", "CoreFoundation", "-o", str(exe)], check=True, timeout=120)
			out = subprocess.run([str(exe)], check=True, capture_output=True, text=True, timeout=60).stdout
		self.assertEqual(out.split("\n")[:4], ["T1 1", "T2 1", "T3 1", "T4 1"])


class SitesUseTheSeam(unittest.TestCase):
	def test_each_check_calls_it(self):
		for rel, needle in [
			("rpcs3/Crypto/unpkg.cpp", "armsx3_important_free_bytes(m_install_path"),
			("rpcs3/Emu/System.cpp", "armsx3_important_free_bytes(vfs::get"),
			("ios/bridge/rpcs3_ios_abi_saves.cpp", "armsx3_important_free_bytes(space_path"),
		]:
			self.assertIn(needle, (ROOT / rel).read_text(), rel)
		for rel in ["rpcs3/Crypto/unpkg.cpp", "rpcs3/Emu/System.cpp"]:
			text = (ROOT / rel).read_text()
			self.assertRegex(text, r"#if TARGET_OS_IPHONE\n\t*(dev|ds)\.avail_free = armsx3_important_free_bytes")


if __name__ == "__main__":
	unittest.main()
