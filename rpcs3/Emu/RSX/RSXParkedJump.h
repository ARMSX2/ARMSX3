#pragma once

#include "util/types.hpp"

#include <utility>

// The JUMP the RSX was waiting at when the guest moved PUT past it.
//
// The real RSX reads commands in two parts: a DMA pusher that fetches ahead and follows jumps and
// calls by itself, and a puller that executes them. Only the puller blocks on a semaphore acquire,
// and the pusher fetches everything up to PUT whatever the puller is doing. So once PUT moves past
// a JUMP, the hardware has already taken it.
//
// The emulated RSX reads a command only when it gets to it. Ridge Racer 7 double-buffers its
// command stream: each frame ends with an acquire on a label, then a JUMP to the other buffer,
// with PUT pointing at the JUMP. The game moves PUT to the end of the other buffer and soon writes
// the frame after that over the first one, JUMP included. Read after that, the JUMP's slot holds
// the middle of a texture setup command: a "possible desync", whose recovery ends in "Dead FIFO
// commands queue state". Seen at scene changes on a Dimensity 9500, where the new frames are laid
// out differently.
//
// The pusher's own GET matters as much. The game decides which buffer it may write next by where
// GET is, and the hardware's GET is in the other buffer as soon as PUT moves past the JUMP. Ours
// stays at the JUMP until the acquire before it is satisfied, so the game took the buffer the RSX
// was about to run for free, wrote its next frame into it while the RSX ran it, and the RSX
// desynced mid-frame. Those freezes were what remained once the overwritten JUMP was caught.
//
// So the semaphore acquire does the pusher's part itself: while it waits and PUT has moved past
// the command after it, a JUMP there is taken at once (take_early). The FIFO moves to its target
// and GET with it, where the hardware's is, and the run loop carries on there when the wait ends.
// Until PUT moves, the acquire and the empty FIFO wait on PUT's cache line, so the move is seen in
// microseconds instead of at the next event-stream tick, on CPUs where that wait parks.
//
// What is left is a guest overwrite that lands before the RSX sees PUT move. The Dimensity 9500
// leaves time for one: the wait on PUT's line does not park there, so the RSX sees the move at the
// next event-stream tick, up to 100us later. Ridge Racer 7 writes the frame after next over the
// buffer the RSX is leaving as soon as PUT is in the other one, and at a change of layout a texture
// command of the new frame stood where the JUMP had been: the RSX ran the half-written frame from
// its middle, and the loading screen froze while the sound went on.
//
// So while the RSX waits with PUT pointing at a JUMP, the JUMP is noted here. When the RSX reads that
// position again with PUT moved, early or after the wait, it takes the noted JUMP, as the pusher had,
// if what stands there now is not a command, or if PUT is in the frame the JUMP leads to and not just
// past the JUMP, where the commands there now would lead. A JUMP the guest wrote there that leads to
// PUT's frame runs from memory, as does anything else. The note is decided once, and cleared by any
// flow control the RSX runs, a FIFO recovery and a boot, so it never outlives the wait it was taken in.
//
// RSX thread only. Kept out of RSXFIFO.h and RSXThread.h, which the SPU recompiler includes.
namespace rsx
{
	class thread;
}

namespace rsx::parked_jump
{
	enum class source : u8
	{
		empty_fifo, // the FIFO ran dry at the JUMP, with PUT pointing at it
		semaphore,  // an acquire just before the JUMP waited, with PUT pointing at it
	};

	// Note the command at pos, where PUT points while the RSX waits. Anything but a JUMP clears
	// the note.
	void note(u32 pos, u32 word, source from);

	// The RSX ran flow control: forget the note.
	void clear();

	// The JUMP noted at pos and where it was noted, or 0. Clears the note.
	std::pair<u32, source> take(u32 pos);

	enum class early : u8
	{
		none,  // nothing to take: no JUMP there, or one the run loop handles itself
		taken, // taken: the FIFO is at the JUMP's target, with GET there
		later, // PUT is at the JUMP's target, so nothing past it to fetch yet: try again once it moves
	};

	// From a waiting semaphore acquire that ends its packet, once PUT has moved past next_cmd (the
	// command after the acquire): if a JUMP stands there, take it now, as the pusher would have, and
	// store it in jump. The copy the RSX already fetched wins over memory.
	early take_early(rsx::thread* rsx, u32 next_cmd, u32& jump);

	// The acquire that took the JUMP returns. The run loop then steps past the acquire's argument,
	// so the FIFO is put one word before the JUMP's target.
	void finish_early(rsx::thread* rsx, u32 jump);

	// The acquire that took the JUMP stops, to run again when a savestate is loaded: the FIFO goes
	// back on its argument at arg_pos, and true is returned. Not if the guest has written over the
	// argument or the JUMP since, which the acquire cannot run again from: false, and the acquire
	// has to finish instead.
	bool undo_early(rsx::thread* rsx, u32 arg_pos, u32 arg, u32 jump);
}
