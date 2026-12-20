#include "stdafx.h"
#include "rsx_replay.h"

#include "Emu/System.h"
#include "Emu/Cell/ErrorCodes.h"
#include "Emu/Cell/lv2/sys_rsx.h"
#include "Emu/Cell/lv2/sys_memory.h"
#include "Emu/RSX/RSXThread.h"
#include "Emu/RSX/Core/RSXEngLock.hpp"

#include "util/asm.hpp"

#include <thread>
#include <set>

#include "Emu/RSX/NV47/HW/context_accessors.define.h"

namespace rsx
{
	be_t<u32> rsx_replay_thread::allocate_context()
	{
		u32 buffer_size = 4;

		// run through replay commands to figure out how big command buffer needs to be
		for (const auto& rc : frame->replay_commands)
		{
			const u32 count = (rc.rsx_command.first >> 18) & 0x7ff;
			// allocate for register plus w/e number of arguments it has
			buffer_size += (count * 4) + 4;
		}

		// User memory + fifo size
		buffer_size = utils::align<u32>(buffer_size, 0x100000) + 0x10000000;
		// We are not allowed to drain all memory so add a little
		g_fxo->init<lv2_memory_container>(buffer_size + 0x1000000);

		const u32 contextAddr = vm::alloc(sizeof(rsx_context), vm::main);
		if (contextAddr == 0)
			fmt::throw_exception("Capture Replay: context alloc failed");
		const auto contextInfo = vm::ptr<rsx_context>::make(contextAddr);

		// 'fake' initialize usermemory
		sys_memory_allocate(*this, buffer_size, SYS_MEMORY_PAGE_SIZE_1M, contextInfo.ptr(&rsx_context::user_addr));
		ensure((user_mem_addr = contextInfo->user_addr) != 0);

		if (sys_rsx_device_map(*this, contextInfo.ptr(&rsx_context::dev_addr), vm::null, 0x8) != CELL_OK)
			fmt::throw_exception("Capture Replay: sys_rsx_device_map failed!");

		if (sys_rsx_memory_allocate(*this, contextInfo.ptr(&rsx_context::mem_handle), contextInfo.ptr(&rsx_context::mem_addr), 0x0F900000, 0, 0, 0, 0) != CELL_OK)
			fmt::throw_exception("Capture Replay: sys_rsx_memory_allocate failed!");

		if (sys_rsx_context_allocate(*this, contextInfo.ptr(&rsx_context::context_id), contextInfo.ptr(&rsx_context::dma_addr), contextInfo.ptr(&rsx_context::driver_info), contextInfo.ptr(&rsx_context::reports_addr), contextInfo->mem_handle, 0) != CELL_OK)
			fmt::throw_exception("Capture Replay: sys_rsx_context_allocate failed!");

		get_current_renderer()->find_context(contextInfo->context_id)->fw.main_mem_size = buffer_size;

		if (sys_rsx_context_iomap(*this, contextInfo->context_id, 0, user_mem_addr, buffer_size, 0xf000000000000800ull) != CELL_OK)
			fmt::throw_exception("Capture Replay: rsx io mapping failed!");

		return contextInfo->context_id;
	}

	namespace
	{
		// ARMSX3: entries of the capture the replay leaves out, because the recorder wrote them twice.
		//
		// The recorder writes a transform program, transform constant or 308A colour method with every
		// argument up to the end of its register window. The handler can take fewer (the FIFO data it
		// sees ends early) and the FIFO then dispatches the rest again as a new method further into the
		// window, which the recorder writes a second time. Replayed, the handler takes all of the first
		// copy, so the second lands past it: a vertex program gets a run of its instructions repeated
		// over the ones that follow (Blades of Time's palm trunks were placed with x * c0 added twice
		// and failed the depth test against their own depth pass), and constants shift to the wrong
		// slots. Each such pair is the first method followed directly by a second that ends where it
		// ends; the first method's tail is the part the live handler never took, so that is dropped.
		std::vector<bool> find_recorded_twice(const std::vector<frame_capture_data::replay_command>& commands)
		{
			std::vector<bool> skip(commands.size(), false);
			usz prev_header = umax;
			u32 prev_count = 0;
			u32 dropped = 0;

			const auto window_of = [](u32 reg) -> u32
			{
				if (reg >= (NV4097_SET_TRANSFORM_PROGRAM << 2) && reg < ((NV4097_SET_TRANSFORM_PROGRAM + 32) << 2)) return NV4097_SET_TRANSFORM_PROGRAM << 2;
				if (reg >= (NV4097_SET_TRANSFORM_CONSTANT << 2) && reg < ((NV4097_SET_TRANSFORM_CONSTANT + 32) << 2)) return NV4097_SET_TRANSFORM_CONSTANT << 2;
				if (reg >= (NV308A_COLOR << 2) && reg < ((NV308A_COLOR + 0x700) << 2)) return NV308A_COLOR << 2;
				return 0;
			};

			for (usz i = 0; i < commands.size();)
			{
				const u32 header = commands[i].rsx_command.first;
				const u32 count = std::max<u32>((header >> 18) & 0x7ff, 1);
				const u32 reg = header & 0xfffc;
				const bool increments = (header & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD;

				if (prev_header != umax && increments && window_of(reg) && count < prev_count)
				{
					const u32 prev = commands[prev_header].rsx_command.first;
					const u32 prev_reg = prev & 0xfffc;

					if ((prev & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD && window_of(prev_reg) == window_of(reg) &&
						prev_reg + (prev_count - count) * 4 == reg && prev_header + prev_count == i)
					{
						for (usz k = i - count; k < i; k++)
						{
							skip[k] = true;
						}

						dropped++;
					}
				}

				prev_header = i;
				prev_count = count;
				i += count;
			}

			if (dropped)
			{
				rsx_log.warning("Capture replay: %u method(s) were recorded twice; replaying each once", dropped);
			}

			return skip;
		}
	}

	std::vector<u32> rsx_replay_thread::alloc_write_fifo(be_t<u32> /*context_id*/) const
	{
		// copy commands into fifo buffer
		// todo: could change rsx_command to just be values to avoid this loop,
		auto fifo_addr = vm::ptr<u32>::make(user_mem_addr + 0x10000000);
		u32 count = 0;
		std::vector<u32> fifo_stops;
		u32 currentOffset = 0x10000000;
		const std::vector<bool> skip = find_recorded_twice(frame->replay_commands);
		usz command_index = 0;
		u32 skipped_args = 0;
		for (const auto& rc : frame->replay_commands)
		{
			if (skip[command_index++])
			{
				// The tail of a method recorded twice: its header was written with these taken off
				continue;
			}

			bool hasState = (!rc.memory_state.empty()) || (rc.display_buffer_state != 0) || (rc.tile_state != 0);
			if (hasState)
			{
				if (count != 0)
				{
					// todo: support memory state in the middle of incremented command
					// This shouldn't ever happen as long as captures stay in 'strict' aka non-multidraw mode
					fmt::throw_exception("capture replay: state change not supported between increment commands");
				}

				fifo_stops.emplace_back(currentOffset);
			}

			// spit out command
			if (count == 0)
			{
				count = (rc.rsx_command.first >> 18) & 0x7ff;
				skipped_args = 0;

				for (usz k = command_index - 1 + count; k > command_index && k - 1 < skip.size() && skip[k - 1]; k--)
				{
					skipped_args++;
				}

				count -= skipped_args;
				*fifo_addr = (rc.rsx_command.first & ~(0x7ffu << 18)) | (count << 18);
				fifo_addr++;
				currentOffset += 4;
			}

			if (count != 0)
			{
				*fifo_addr = rc.rsx_command.second;
				fifo_addr++;
				count--;
				currentOffset += 4;
			}
		}

		fifo_stops.emplace_back(currentOffset);
		return fifo_stops;
	}

	namespace
	{
		// ARMSX3: (command index, memory state) pairs the replay leaves alone, because the GPU already
		// drew that memory earlier in the same frame. A capture saves the bytes in guest memory when a
		// command runs, and with Write Color Buffers those are the GPU's own image read back; writing
		// them in again replaces a live render target with a copy of itself. Arkham City's 20:41 frame
		// blits its scene target 0x9fc0000 down into the bloom chain while that target is still bound:
		// the write landed on the bound target ("Cannot invalidate a currently bound render target!")
		// and the GPU hung two seconds later, every replay.
		std::set<std::pair<usz, u64>> s_gpu_drawn_blocks;

		void find_gpu_drawn_blocks(const frame_capture_data& frame)
		{
			s_gpu_drawn_blocks.clear();

			std::unordered_map<u64, const frame_capture_data::memory_block*> blocks;
			for (const auto& [block, hash] : frame.memory_map)
			{
				blocks.emplace(hash, &block);
			}

			std::unordered_map<u64, usz> sizes;
			for (const auto& [data, hash] : frame.memory_data_map)
			{
				sizes.emplace(hash, data.data.size());
			}

			std::vector<u32> r(0x10000 / 4);
			for (u32 i = 0; i < r.size(); i++)
			{
				r[i] = frame.reg_state.registers[i];
			}

			// Local memory ranges [start, end) the GPU has drawn or blitted into so far this frame
			std::vector<std::pair<u32, u32>> drawn;
			const auto add = [&](u32 offset, u32 pitch, u32 rows)
			{
				if (pitch && rows)
				{
					drawn.emplace_back(offset, offset + pitch * rows);
				}
			};

			u32 reg = 0, remaining = 0;
			bool increment = true;

			for (usz index = 0; index < frame.replay_commands.size(); index++)
			{
				const auto& rc = frame.replay_commands[index];

				for (const u64 state : rc.memory_state)
				{
					const auto it = blocks.find(state);
					if (it == blocks.end() || it->second->location != CELL_GCM_LOCATION_LOCAL)
					{
						continue;
					}

					const auto size = sizes.find(it->second->data_state);
					const u32 start = it->second->offset;
					const u32 end = start + static_cast<u32>(size == sizes.end() ? 0 : size->second);

					if (std::any_of(drawn.begin(), drawn.end(), [&](const auto& d) { return start < d.second && d.first < end; }))
					{
						s_gpu_drawn_blocks.emplace(index, state);
					}
				}

				if (remaining == 0)
				{
					const u32 header = rc.rsx_command.first;
					if ((header & RSX_METHOD_NON_METHOD_CMD_MASK) && (header & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD)
					{
						continue;
					}

					remaining = (header >> 18) & 0x7ff;
					reg = (header & 0xfffc) >> 2;
					increment = (header & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD;

					if (remaining == 0)
					{
						continue;
					}
				}

				const u32 arg = rc.rsx_command.second;
				if (reg < r.size())
				{
					r[reg] = arg;
				}

				if (reg == NV4097_SET_BEGIN_END && arg != 0)
				{
					const u32 clip_v = r[NV4097_SET_SURFACE_CLIP_VERTICAL];
					const u32 rows = (clip_v >> 16) + (clip_v & 0xffff);
					const u32 target = r[NV4097_SET_SURFACE_COLOR_TARGET];

					if (target == 1 || target == 0x13 || target == 0x17 || target == 0x1f) add(r[NV4097_SET_SURFACE_COLOR_AOFFSET], r[NV4097_SET_SURFACE_PITCH_A], rows);
					if (target == 2 || target == 0x13 || target == 0x17 || target == 0x1f) add(r[NV4097_SET_SURFACE_COLOR_BOFFSET], r[NV4097_SET_SURFACE_PITCH_B], rows);
					if (target == 0x17 || target == 0x1f) add(r[NV4097_SET_SURFACE_COLOR_COFFSET], r[NV4097_SET_SURFACE_PITCH_C], rows);
					if (target == 0x1f) add(r[NV4097_SET_SURFACE_COLOR_DOFFSET], r[NV4097_SET_SURFACE_PITCH_D], rows);
					add(r[NV4097_SET_SURFACE_ZETA_OFFSET], r[NV4097_SET_SURFACE_PITCH_Z], rows);
				}
				else if (reg == NV3089_IMAGE_IN)
				{
					// A scaled blit writes its destination surface
					add(r[NV3062_SET_OFFSET_DESTIN], r[NV3062_SET_PITCH] >> 16, (r[NV3089_IMAGE_OUT_POINT] >> 16) + (r[NV3089_IMAGE_OUT_SIZE] >> 16));
				}

				remaining--;
				if (increment)
				{
					reg++;
				}
			}

			if (!s_gpu_drawn_blocks.empty())
			{
				rsx_log.notice("Capture replay: %u memory writes left to what the GPU drew earlier in the frame", s_gpu_drawn_blocks.size());
			}
		}
	}

	void rsx_replay_thread::apply_frame_state(be_t<u32> context_id, const frame_capture_data::replay_command& replay_cmd)
	{
		const usz command_index = static_cast<usz>(&replay_cmd - frame->replay_commands.data());

		// ARMSX3: the RSX thread holds still while the GPU's copies of these ranges are dropped below.
		// The FIFO stop only means the commands were fetched; the last of them can still be running,
		// and dropping a texture under a draw from this thread stalled the replay after its first
		// second (vblank count stuck at 59, Arkham City 20:39 capture).
		std::optional<rsx::eng_lock> rsx_held;
		if (!replay_cmd.memory_state.empty())
		{
			rsx_held.emplace(get_current_renderer());
		}

		// apply memory needed for command
		for (const auto& state : replay_cmd.memory_state)
		{
			if (s_gpu_drawn_blocks.contains({command_index, state}))
			{
				continue;
			}

			auto it = std::find_if(frame->memory_map.begin(), frame->memory_map.end(), FN(x.second == state));
			if (it == frame->memory_map.end())
				fmt::throw_exception("requested memory state for command not found in memory_map");

			const auto& memblock = it->first;
			auto it_data = std::find_if(frame->memory_data_map.begin(), frame->memory_data_map.end(), FN(x.second == memblock.data_state));
			if (it_data == frame->memory_data_map.end())
				fmt::throw_exception("requested memory data state for command not found in memory_data_map");

			const auto& data_block = it_data->first;
			rsx::context* const ctx = get_current_renderer()->find_context(context_id);
			const u32 addr = get_address(ctx, memblock.offset, memblock.location);

			// ARMSX3: a block that already holds the captured bytes is left alone. The replay repeats
			// the frame, and from the second pass on almost every block is unchanged; dropping it anyway
			// threw away every texture made from it, so each pass uploaded the frame's textures again.
			// Dead Island (BLUS30790) uploads more than its 256 MB ring holds per pass, and the old
			// rings piled up until video memory ran out 14 s into the replay. Compared through the
			// unprotected alias, so a page the texture cache protects is not faulted on.
			if (!data_block.data.empty() &&
				std::memcmp(vm::get_super_ptr(addr), data_block.data.data(), data_block.data.size()) == 0)
			{
				continue;
			}

			// ARMSX3: drop what the GPU holds for this range before writing it, without reading it
			// back. The captured bytes replace the range either way, so a readback is wasted work;
			// worse, a write into a protected surface made this replay thread flush it and wait on
			// its DMA fence, which nothing submitted while the RSX thread sat idle at the FIFO stop:
			// the wait timed out and the GPU was reported lost (Arkham City BLUS30538, 20:41
			// capture, every replay).
			if (!data_block.data.empty())
			{
				if (auto backend = get_current_renderer()->renderer())
				{
					// A write that skips the readback. Not "unmap": that cause keeps the pages protected
					// because they are about to go away, and with nothing left to own the protection
					// this thread then faulted on every page for 100 ms each until the fault guard
					// gave up on it, which held the 20:39 replay on its first frame.
					constexpr u32 write_without_readback = rsx::invalidation_cause::cause_is_write | rsx::invalidation_cause::cause_skips_flush;
					backend->on_invalidate_memory_range(ctx, utils::address_range32::start_length(addr, ::size32(data_block.data)), rsx::invalidation_cause(write_without_readback));
				}
			}

			std::memcpy(vm::base(addr), data_block.data.data(), data_block.data.size());
		}

		if (replay_cmd.display_buffer_state != 0 && replay_cmd.display_buffer_state != cs.display_buffer_hash)
		{
			auto it = std::find_if(frame->display_buffers_map.begin(), frame->display_buffers_map.end(), FN(x.second == replay_cmd.display_buffer_state));
			if (it == frame->display_buffers_map.end())
				fmt::throw_exception("requested display buffer for command not found");

			const auto& dbstate = it->first;
			for (u32 i = 0; i < dbstate.count; ++i)
			{
				const auto& buf = dbstate.buffers[i];
				if (cs.display_buffer_hash != 0 && memcmp(&cs.buffer_state.buffers[i], &buf, sizeof(rsx::frame_capture_data::buffer_state)) == 0)
					continue;

				cs.buffer_state.buffers[i] = buf;
				sys_rsx_context_attribute(context_id, 0x104, i,
					u64{dbstate.buffers[i].width} << 32 | dbstate.buffers[i].height, u64{dbstate.buffers[i].pitch} << 32 | dbstate.buffers[i].offset, 0);
			}

			cs.display_buffer_hash = replay_cmd.display_buffer_state;
		}

		if (replay_cmd.tile_state != 0 && replay_cmd.tile_state != cs.tile_hash)
		{
			auto it = std::find_if(frame->tile_map.begin(), frame->tile_map.end(), FN(x.second == replay_cmd.tile_state));
			if (it == frame->tile_map.end())
				fmt::throw_exception("requested tile state command not found");

			const auto& tstate = it->first;
			for (u32 i = 0; i < limits::tiles_count; ++i)
			{
				const auto& ti = tstate.tiles[i];
				if (cs.tile_hash != 0 && memcmp(&cs.tile_state.tiles[i], &ti, sizeof(rsx::frame_capture_data::tile_info)) == 0)
					continue;

				cs.tile_state.tiles[i] = ti;
				sys_rsx_context_attribute(context_id, 0x300, i, u64{ti.tile} << 32 | ti.limit, u64{ti.pitch} << 32 | ti.format, 0);
			}

			for (u32 i = 0; i < limits::zculls_count; ++i)
			{
				const auto& zci = tstate.zculls[i];
				if (cs.tile_hash != 0 && memcmp(&cs.tile_state.zculls[i], &zci, sizeof(rsx::frame_capture_data::zcull_info)) == 0)
					continue;

				cs.tile_state.zculls[i] = zci;
				sys_rsx_context_attribute(context_id, 0x301, i, u64{zci.region} << 32 | zci.size, u64{zci.start} << 32 | zci.offset, u64{zci.status0} << 32 | zci.status1);
			}

			cs.tile_hash = replay_cmd.tile_state;
		}
	}

	void rsx_replay_thread::cpu_task()
	{
		be_t<u32> context_id = allocate_context();

		find_gpu_drawn_blocks(*frame);

		// ARMSX3: show the image the frame drew, whichever display buffer its flip names. A capture
		// holds one frame, but the game's flip can name a buffer drawn in an earlier frame (Arkham
		// City draws into 0x4a0000 and its flip shows 0x840000, last frame's buffer); in the replay
		// that buffer was never drawn, so the screen stayed black. The colour target the frame
		// writes last is its finished image: when it is one of the display buffers, every display
		// buffer is pointed at it, so any flip of this frame shows it.
		{
			u32 final_target = umax;
			u32 reg = 0, remaining = 0;
			bool increment = true;

			for (const auto& rc : frame->replay_commands)
			{
				if (remaining == 0)
				{
					const u32 header = rc.rsx_command.first;
					if ((header & RSX_METHOD_NON_METHOD_CMD_MASK) && (header & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD)
					{
						continue; // jumps, calls and returns carry no method arguments
					}

					remaining = (header >> 18) & 0x7ff;
					reg = (header & 0xfffc) >> 2;
					increment = (header & RSX_METHOD_NON_INCREMENT_CMD_MASK) != RSX_METHOD_NON_INCREMENT_CMD;

					if (remaining == 0)
					{
						continue;
					}
				}

				if (reg == NV4097_SET_SURFACE_COLOR_AOFFSET)
				{
					final_target = rc.rsx_command.second;
				}

				remaining--;
				if (increment)
				{
					reg++;
				}
			}

			for (auto& [state, hash] : frame->display_buffers_map)
			{
				auto& db = const_cast<frame_capture_data::display_buffers_state&>(state);
				const u32 count = std::min<u32>(db.count, ::size32(db.buffers));
				const bool drawn_into_one = std::any_of(db.buffers.begin(), db.buffers.begin() + count, [&](const auto& b) { return b.offset == final_target; });

				if (!drawn_into_one)
				{
					continue;
				}

				for (u32 i = 0; i < count; ++i)
				{
					if (db.buffers[i].offset != final_target)
					{
						rsx_log.notice("Capture replay: display buffer %u shows the frame's image at 0x%x (was 0x%x)", i, final_target, db.buffers[i].offset);
						db.buffers[i].offset = final_target;
					}
				}
			}
		}

		auto fifo_stops = alloc_write_fifo(context_id);

		while (thread_ctrl::state() != thread_state::aborting)
		{
			auto render = get_current_renderer();
			rsx::context* const replay_ctx = render->find_context(context_id);

			// Load registers while the RSX is still idle
			*REGS(replay_ctx) = frame->reg_state;
			replay_ctx->draw_state.pending.set(rsx::draw_state_t::group::all);
			atomic_fence_seq_cst();

			// start up fifo buffer by dumping the put ptr to first stop
			sys_rsx_context_attribute(context_id, 0x001, 0x10000000, fifo_stops[0], 0, 0);

			auto last_flip = render->display_ctrl().get_flip_index();

			// The replayed context's FIFO
			RsxDmaControl* const ctrl = replay_ctx->fifo.ctrl;

			usz stopIdx = 0;
			for (const auto& replay_cmd : frame->replay_commands)
			{
				while (Emu.IsPaused())
					thread_ctrl::wait_for(10'000);

				if (thread_ctrl::state() == thread_state::aborting)
					break;

				// Loop and hunt down our next state change that needs to be done
				if (!(!replay_cmd.memory_state.empty() || (replay_cmd.display_buffer_state != 0) || (replay_cmd.tile_state != 0)))
					continue;

				// wait until rsx idle and at our first 'stop' to apply state
				while (thread_ctrl::state() != thread_state::aborting &&
					   !render->is_fifo_idle(replay_ctx) &&
						ctrl->get != fifo_stops[stopIdx])
				{
					if (Emu.IsPaused())
						thread_ctrl::wait_for(10'000);
					else
						std::this_thread::yield();
				}

				stopIdx++;

				apply_frame_state(context_id, replay_cmd);

				// move put ptr to next stop
				if (stopIdx >= fifo_stops.size())
					fmt::throw_exception("Capture Replay: StopIdx greater than size of fifo_stops");

				ctrl->put = fifo_stops[stopIdx];
			}

			// dump put to end of stops, which should have actual end
			u32 end = fifo_stops.back();
			ctrl->put = end;

			while (!render->is_fifo_idle(replay_ctx) && thread_ctrl::state() != thread_state::aborting)
			{
				if (Emu.IsPaused())
					thread_ctrl::wait_for(10'000);
				else
					std::this_thread::yield();
			}

			// Check if the captured application used syscall instead of a gcm command to flip
			if (render->display_ctrl().get_flip_index() == last_flip)
			{
				// Capture did not include a display flip, flip manually
				render->request_emu_flip(replay_ctx, 1u);
			}

			// random pause to not destroy gpu
			thread_ctrl::wait_for(10'000);
		}

		get_current_cpu_thread()->state += (cpu_flag::exit + cpu_flag::wait);
	}
}
