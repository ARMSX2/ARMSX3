#pragma once

#include "util/types.hpp"

namespace rsx
{
	class thread;
}

// Ridge Racer 7 alone (BCES00009, BLJS10001, BLUS30001, NPUB30457): off for every other game.
//
// On an 8 Gen 2 the game wrote vertex data over the JUMP at the end of a command buffer while the
// RSX was still running that buffer, 340KB behind it, and the RSX desynced there (Dead FIFO). The
// game must wait for something before it reuses a buffer, and here that something came early.
// This records what the game could have waited on (labels the RSX writes, REF, rsx events, lv2
// semaphore posts, buffer switches of PUT and of the RSX) and, the moment the JUMP at the end of a
// buffer changes before the RSX has passed it, logs where the RSX was and the events before it.
namespace rsx::rr7_probe
{
	enum class kind : u32
	{
		put_switch,      // a = new PUT, b = old PUT (where the JUMP stands)
		rsx_switch,      // a = new RSX position, b = old one
		acquire_pass,    // a = address, b = value, satisfied with no wait
		acquire_wait,    // a = address, b = awaited value
		acquire_done,    // a = address, b = microseconds waited
		release_406e,    // a = address, b = value
		release_tex,     // a = address, b = value
		release_backend, // a = address, b = value
		set_ref,         // a = value
		rsx_event,       // a = event flags (low 32 bits), b = high 32 bits
		lv2_sema_post,   // a = semaphore id, b = posting PPU thread id
		parked,          // a = position, b = the word there (first, and each change)
		rescued,         // a = position, b = where the RSX went
	};

	// Set per boot, from the FIFO's constructor
	extern bool g_on;

	void record(kind k, u32 a, u32 b = 0);

	// Per boot, from the FIFO's constructor
	void boot(bool on);

	// The RSX thread, once per run loop iteration
	void step(rsx::thread* rsx);

	// The RSX thread: it waits at pos with PUT pointing there, and word stands there
	void on_parked(u32 pos, u32 word);

	// The RSX thread, after take_late: PUT left the position the RSX waited at for the other buffer,
	// with no JUMP standing there. Goes to the start of PUT's buffer; true when it did.
	bool rescue(rsx::thread* rsx);

	// The RSX thread, at a FIFO error
	void on_error(rsx::thread* rsx, u32 cmd);
}
