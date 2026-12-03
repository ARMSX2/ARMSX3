# SPDX-License-Identifier: GPL-2.0-only
"""The Apple arm of memory_decommit and memory_reset in vm_native.cpp, compiled on the host as written, keeps its
range while other threads map and unmap 64 KiB blocks. macOS hands out mmap(NULL) space first fit from the bottom,
so the range is made the lowest free 64 KiB hole, as it is once lower holes run out. A control runs the old
munmap plus hinted mmap the same way and must lose the range, which shows the stress can catch the race.
Skips only when no macOS clang++ is found; it says nothing about a device."""

import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
VM_NATIVE = ROOT / "rpcs3" / "util" / "vm_native.cpp"

COMPILE_TIMEOUT_SECONDS = 120
RUN_TIMEOUT_SECONDS = 240
ITERATIONS = 1000000

OLD_DECOMMIT = """
		ensure(::munmap(pointer, size) != -1);
		ensure(::mmap(pointer, size, PROT_NONE, MAP_ANON | MAP_PRIVATE | utils::jit_backend_reservation_flags(false, can_be_jit), -1, 0) == pointer);
"""

OLD_RESET = """
		ensure(::munmap(pointer, size) != -1);
		ensure(::mmap(pointer, size, +prot, MAP_ANON | MAP_PRIVATE | utils::jit_backend_reservation_flags(false, can_be_jit), -1, 0) == pointer);
"""

# Written at run time into a temporary directory, never committed.
DRIVER = r"""
#include <sys/mman.h>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>

static bool g_failed = false;

template <typename T>
static T ensure(T value)
{
	if (!value)
		g_failed = true;
	return value;
}

namespace utils
{
	// A device's answer: write_alias never asks for MAP_JIT.
	int jit_backend_reservation_flags(bool, bool) { return 0; }
}

struct protection_value
{
	int value;
	int operator+() const { return value; }
};

static void decommit(void* pointer, std::size_t size, bool can_be_jit)
{
@DECOMMIT@
}

static void reset(void* pointer, std::size_t size, protection_value prot, bool can_be_jit)
{
@RESET@
}

int main(int argc, char** argv)
{
	const long iterations = std::atol(argv[1]);
	const std::size_t block = 0x10000;
	const std::size_t reserved = 64ull << 20;

	char* const base = static_cast<char*>(::mmap(nullptr, reserved, PROT_NONE, MAP_ANON | MAP_PRIVATE | MAP_NORESERVE, -1, 0));
	char* const range = base + reserved / 2;

	// Fill every lower 64 KiB hole, so the range is the first fit once it is unmapped.
	for (;;)
	{
		char* const filler = static_cast<char*>(::mmap(nullptr, block, PROT_NONE, MAP_ANON | MAP_PRIVATE | MAP_NORESERVE, -1, 0));
		if (filler > base)
		{
			::munmap(filler, block);
			break;
		}
	}

	std::atomic<bool> stop{false};
	std::atomic<long> others{0};
	std::vector<std::thread> threads;
	for (int i = 0; i < 3; i++)
	{
		threads.emplace_back([&] {
			while (!stop.load(std::memory_order_relaxed))
			{
				void* const other = ::mmap(nullptr, block, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
				if (other == MAP_FAILED)
					continue;
				others.fetch_add(1, std::memory_order_relaxed);
				::munmap(other, block);
			}
		});
	}

	long lost_at = -1;
	for (long i = 0; i < iterations && lost_at < 0; i++)
	{
		if (i & 1)
			reset(range, block, {PROT_READ | PROT_WRITE}, false);
		else
			decommit(range, block, false);

		if (g_failed)
			lost_at = i;
	}

	stop = true;
	for (auto& thread : threads)
		thread.join();

	std::printf("lost_at=%ld iterations=%ld other_maps=%ld\n", lost_at, iterations, others.load());
	return 0;
}
"""


def apple_arm(source, name):
    """The statements of `name`'s Apple arm after its dual-map early return, up to the arm's #else."""
    start = source.index("\tvoid {0}(".format(name))
    arm = source.index("#if defined(__APPLE__) && defined(ARCH_ARM64)", start)
    after_dual_map = source.index("\t\t\treturn;\n\t\t}\n", arm) + len("\t\t\treturn;\n\t\t}\n")
    end = re.compile(r"^#else$", re.M).search(source, after_dual_map).start()
    return source[after_dual_map:end]


def run_driver(decommit_body, reset_body):
    driver = DRIVER.replace("@DECOMMIT@", decommit_body).replace("@RESET@", reset_body)
    with tempfile.TemporaryDirectory() as tmp:
        source, binary = Path(tmp) / "driver.cpp", Path(tmp) / "driver"
        source.write_text(driver, encoding="utf-8")
        built = subprocess.run(["xcrun", "--sdk", "macosx", "clang++", "-std=c++20", "-O2", "-o", str(binary), str(source)],
                               stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=COMPILE_TIMEOUT_SECONDS,
                               universal_newlines=True)
        if built.returncode != 0:
            raise AssertionError("clang++ failed:\n" + built.stdout)
        ran = subprocess.run([str(binary), str(ITERATIONS)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             timeout=RUN_TIMEOUT_SECONDS, universal_newlines=True)
    found = re.search(r"lost_at=(-?\d+) iterations=\d+ other_maps=(\d+)", ran.stdout)
    if ran.returncode != 0 or found is None:
        raise AssertionError("driver failed:\n" + ran.stdout)
    return int(found.group(1)), int(found.group(2)), ran.stdout.strip()


class TheAppleArmKeepsItsRange(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if shutil.which("xcrun") is None:
            raise unittest.SkipTest("no `xcrun` on PATH; a skip is not a pass")
        found = subprocess.run(["xcrun", "--sdk", "macosx", "--find", "clang++"], stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, universal_newlines=True)
        if found.returncode != 0:
            raise unittest.SkipTest("xcrun finds no macOS `clang++`; a skip is not a pass")

    def test_current_source_keeps_the_range(self):
        source = VM_NATIVE.read_text(encoding="utf-8")
        lost_at, others, out = run_driver(apple_arm(source, "memory_decommit"), apple_arm(source, "memory_reset"))
        self.assertGreater(others, 0, out)
        self.assertEqual(-1, lost_at, out)

    def test_unmap_then_hinted_map_loses_the_range(self):
        lost_at, _, out = run_driver(OLD_DECOMMIT, OLD_RESET)
        self.assertGreaterEqual(lost_at, 0, out)


if __name__ == "__main__":
    unittest.main()
