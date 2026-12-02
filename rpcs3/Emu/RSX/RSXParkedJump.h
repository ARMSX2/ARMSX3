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
// So while the RSX waits with PUT pointing at a JUMP, on the acquire just before it or on an empty
// FIFO, the JUMP is noted here. If reading that same position after PUT has moved gives something
// that is not a command, the RSX runs the noted JUMP instead, as the pusher had. Any flow control
// the RSX runs clears the note, so it never outlives the wait it was taken in.
//
// RSX thread only. Kept out of RSXFIFO.h and RSXThread.h, which the SPU recompiler includes.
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
}
