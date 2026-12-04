# SPDX-License-Identifier: GPL-2.0-only
"""qt_events_aware_op from frontend_symbols.cpp, called on the main thread, runs the callables ios_dispatcher.cpp posted
there, so a shutdown that waits on the main thread sees its Kill finish before it boots again. Both files are compiled
on the host as written, with stand-ins for the two core headers, around the order of calls in GracefulShutdown when
the game ignores the exit request: the one-second exit wait that posts a Resume each round, the posted Kill, whose
join thread posts the end of the stop back to the main thread, the wait for the stop, then the boot. Skips only when
no macOS clang++ is found; it says nothing about a device."""

import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TREE = Path(os.environ.get("ARMSX3_MAIN_THREAD_WAIT_ROOT", "").strip() or str(ROOT))
FRONTEND_SYMBOLS = TREE / "ios" / "app" / "Support" / "frontend_symbols.cpp"
BRIDGE = TREE / "ios" / "bridge"

COMPILE_TIMEOUT_SECONDS = 120
RUN_TIMEOUT_SECONDS = 30

ATOMIC_STUB = r"""
#pragma once
#include <atomic>
template <typename T>
struct atomic_t
{
	std::atomic<T> value;
	constexpr atomic_t(T v = T{}) : value(v) {}
	T load() const { return value.load(); }
	T fetch_add(T v) { return value.fetch_add(v); }
	T operator++(int) { return value++; }
	atomic_t& operator=(T v) { value = v; return *this; }
	operator T() const { return value.load(); }
	bool compare_exchange(T& expected, T desired) { return value.compare_exchange_strong(expected, desired); }
	void notify_one() {}
};
"""

LOGS_STUB = r"""
#pragma once
#include <cstdio>
struct stub_channel
{
	template <typename... Args>
	void error(const char* fmt, Args&&...) const { std::fprintf(stderr, "%s\n", fmt); }
};
#define LOG_CHANNEL(name, ...) static stub_channel name
"""

# Written at run time into a temporary directory, never committed.
DRIVER = r"""
#include "host_services.h"
#include "ios_dispatcher.h"

#include <CoreFoundation/CoreFoundation.h>
#include <dispatch/dispatch.h>
#include <pthread.h>

#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <thread>

extern "C" void armsx3_stderr_witness_printf(const char* fmt, ...)
{
	va_list args;
	va_start(args, fmt);
	std::vfprintf(stderr, fmt, args);
	va_end(args);
}

@QT_EVENTS_AWARE_OP@

enum { running, stopping, stopped };
static std::atomic<int> g_state{running};
static std::atomic<int> g_resumes{0};
static armsx3::bridge::host_services g_services;

static void post(std::function<void()> cb)
{
	g_services.call_from_main_thread(std::move(cb), nullptr);
}

static void kill_vm()
{
	if (g_state != running)
		return;

	g_state = stopping;
	std::thread([]
	{
		std::this_thread::sleep_for(std::chrono::milliseconds(30));
		post([] { g_state = stopped; });
	}).detach();
}

static void reload()
{
	constexpr int kill_timeout_ms = 160;
	int elapsed_ms = 0;
	int rounds = 0;

	qt_events_aware_op(16, [&]()
	{
		if (elapsed_ms >= kill_timeout_ms)
			return true;
		post([] { g_resumes++; });
		rounds++;
		if (g_state == stopped)
			return true;
		elapsed_ms += 16;
		return false;
	});

	post([] { kill_vm(); });

	qt_events_aware_op(5, [&]() { return g_state == stopped; });

	std::printf("main=%d state=%d elapsed_ms=%d rounds=%d resumes=%d\n", pthread_main_np(), g_state.load(), elapsed_ms, rounds, g_resumes.load());
	std::exit(g_state == stopped && elapsed_ms == kill_timeout_ms && g_resumes == rounds ? 0 : 1);
}

int main()
{
	armsx3::bridge::ios_dispatcher::install(g_services);
	post(reload);
	dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 10 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
		std::printf("timeout state=%d\n", g_state.load());
		std::exit(2);
	});
	CFRunLoopRun();
	return 3;
}
"""


def extract_function(source):
    match = re.search(r"^void qt_events_aware_op\(.*?^\}\n", source, re.S | re.M)
    if match is None:
        raise AssertionError("qt_events_aware_op not found in {0}".format(FRONTEND_SYMBOLS))
    return match.group(0)


class MainThreadWaitRunsPostedWork(unittest.TestCase):
    def test_a_wait_on_the_main_thread_sees_the_stop_finish(self):
        compiler = shutil.which("clang++")
        if compiler is None or sys.platform != "darwin":
            self.skipTest("needs clang++ on macOS")

        function = extract_function(FRONTEND_SYMBOLS.read_text())

        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "util").mkdir()
            (tmp / "util" / "atomic.hpp").write_text(ATOMIC_STUB)
            (tmp / "util" / "logs.hpp").write_text(LOGS_STUB)
            driver = tmp / "driver.cpp"
            driver.write_text(DRIVER.replace("@QT_EVENTS_AWARE_OP@", function))
            binary = tmp / "driver"

            build = subprocess.run(
                [compiler, "-std=c++20", "-fexceptions", "-I", str(tmp), "-I", str(BRIDGE),
                 str(driver), str(BRIDGE / "ios_dispatcher.cpp"), "-framework", "CoreFoundation", "-o", str(binary)],
                capture_output=True, text=True, timeout=COMPILE_TIMEOUT_SECONDS)
            self.assertEqual(build.returncode, 0, build.stderr)

            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=RUN_TIMEOUT_SECONDS)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertIn("main=1 state=2", run.stdout)


if __name__ == "__main__":
    unittest.main()
