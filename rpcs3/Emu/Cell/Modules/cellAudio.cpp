#include "stdafx.h"
#include "Emu/emu_callbacks.h"
#include "Emu/System.h"
#include "Emu/android_app_state.h"
#include "Emu/system_config.h"
#include "Emu/Audio/audio_utils.h"
#include "Emu/Cell/PPUModule.h"
#include "Emu/Cell/timers.hpp"
#include "Emu/Cell/lv2/sys_process.h"
#include "Emu/Cell/lv2/sys_event.h"
#include "Emu/Cell/lv2/sys_mmapper.h"
#include "Emu/Cell/lv2/sys_memory.h"
#include "Emu/Memory/vm_var.h"
#include "Emu/savestate_utils.hpp"
#include "util/asm.hpp"
#include "util/vm.hpp"
#include "sysPrxForUser.h"
#include "cellAudio.h"
#include "cellSysutilAvc2.h"
#include "util/video_provider.h"

#include <cmath>

LOG_CHANNEL(cellAudio);

extern atomic_t<recording_mode> g_recording_mode;

extern void lv2_sleep(u64 timeout, ppu_thread* ppu = nullptr);

template <>
void fmt_class_string<CellAudioError>::format(std::string& out, u64 arg)
{
	format_enum(out, arg, [](CellAudioError value)
	{
		switch (value)
		{
		STR_CASE(CELL_AUDIO_ERROR_ALREADY_INIT);
		STR_CASE(CELL_AUDIO_ERROR_AUDIOSYSTEM);
		STR_CASE(CELL_AUDIO_ERROR_NOT_INIT);
		STR_CASE(CELL_AUDIO_ERROR_PARAM);
		STR_CASE(CELL_AUDIO_ERROR_PORT_FULL);
		STR_CASE(CELL_AUDIO_ERROR_PORT_ALREADY_RUN);
		STR_CASE(CELL_AUDIO_ERROR_PORT_NOT_OPEN);
		STR_CASE(CELL_AUDIO_ERROR_PORT_NOT_RUN);
		STR_CASE(CELL_AUDIO_ERROR_TRANS_EVENT);
		STR_CASE(CELL_AUDIO_ERROR_PORT_OPEN);
		STR_CASE(CELL_AUDIO_ERROR_SHAREDMEMORY);
		STR_CASE(CELL_AUDIO_ERROR_MUTEX);
		STR_CASE(CELL_AUDIO_ERROR_EVENT_QUEUE);
		STR_CASE(CELL_AUDIO_ERROR_AUDIOSYSTEM_NOT_FOUND);
		STR_CASE(CELL_AUDIO_ERROR_TAG_NOT_FOUND);
		}

		return unknown;
	});
}


cell_audio_config::cell_audio_config()
{
	raw = audio::get_raw_config();
}

void cell_audio_config::reset(bool backend_changed)
{
	if (!backend || backend_changed)
	{
		backend.reset();
		backend = g_emu_callbacks.get_audio();
	}

	cellAudio.notice("cellAudio initializing. Backend: %s", backend->GetName());

	const AudioFreq freq = AudioFreq::FREQ_48K;
	const AudioSampleSize sample_size = raw.convert_to_s16 ? AudioSampleSize::S16 : AudioSampleSize::FLOAT;

	const auto& [req_ch_cnt, downmix] = AudioBackend::get_channel_count_and_downmixer(0); // CELL_AUDIO_OUT_PRIMARY
	f64 cb_frame_len = 0.0;
	u32 ch_cnt = 2;
	audio_channel_layout ch_layout = audio_channel_layout::stereo;

	if (backend->Open(raw.audio_device, freq, sample_size, req_ch_cnt, raw.channel_layout))
	{
		cb_frame_len = backend->GetCallbackFrameLen();
		ch_cnt = backend->get_channels();
		ch_layout = backend->get_channel_layout();
		cellAudio.notice("Opened audio backend (sampling_rate=%d, sample_size=%d, channels=%d, layout=%s)", backend->get_sampling_rate(), backend->get_sample_size(), backend->get_channels(), backend->get_channel_layout());
	}
	else
	{
		cellAudio.error("Failed to open audio backend. Make sure that no other application is running that might block audio access (e.g. Netflix).");
	}

	audio_downmix = downmix;
	backend_ch_cnt = ch_cnt;
	backend_channel_layout = ch_layout;
	audio_channels = static_cast<u32>(req_ch_cnt);
	audio_sampling_rate = static_cast<u32>(freq);
	audio_block_period = AUDIO_BUFFER_SAMPLES * 1'000'000 / audio_sampling_rate;
	audio_sample_size = static_cast<u32>(sample_size);
	audio_min_buffer_duration = cb_frame_len + u32{AUDIO_BUFFER_SAMPLES} * 2.0 / audio_sampling_rate; // Add 2 blocks to allow jitter compensation


	desired_buffer_duration = std::max(static_cast<s64>(audio_min_buffer_duration * 1000), raw.desired_buffer_duration) * 1000llu;
	buffering_enabled = raw.buffering_enabled && raw.renderer != audio_renderer::null;

	minimum_block_period = audio_block_period / 2;
	maximum_block_period = (6 * audio_block_period) / 5;

	desired_full_buffers = buffering_enabled ? static_cast<u32>(desired_buffer_duration / audio_block_period) + 3 : 2;
	num_allocated_buffers = desired_full_buffers + EXTRA_AUDIO_BUFFERS;

	fully_untouched_timeout = static_cast<u64>(audio_block_period) * 2;
	partially_untouched_timeout = static_cast<u64>(audio_block_period) * 4;

	const bool raw_time_stretching_enabled = buffering_enabled && raw.enable_time_stretching && (raw.time_stretching_threshold > 0);

	time_stretching_enabled = raw_time_stretching_enabled;
	time_stretching_threshold = raw.time_stretching_threshold / 100.0f;

	// Warn if audio backend does not support all requested features
	if (raw.buffering_enabled && !buffering_enabled)
	{
		cellAudio.error("Audio backend %s does not support buffering, this option will be ignored.", backend->GetName());

		if (raw.enable_time_stretching)
		{
			cellAudio.error("Audio backend %s does not support time stretching, this option will be ignored.", backend->GetName());
		}
	}
}

audio_ringbuffer::audio_ringbuffer(cell_audio_config& _cfg)
	: backend(_cfg.backend)
	, cfg(_cfg)
	, buf_sz(AUDIO_BUFFER_SAMPLES * _cfg.audio_channels)
{
	// Initialize buffers
	if (cfg.num_allocated_buffers > MAX_AUDIO_BUFFERS)
	{
		fmt::throw_exception("MAX_AUDIO_BUFFERS is too small");
	}

	for (u32 i = 0; i < cfg.num_allocated_buffers; i++)
	{
		buffer[i].reset(new float[buf_sz]{});
	}

	// Init audio dumper if enabled
	if (cfg.raw.dump_to_file)
	{
		m_dump.Open(static_cast<AudioChannelCnt>(cfg.audio_channels), static_cast<AudioFreq>(cfg.audio_sampling_rate), AudioSampleSize::FLOAT);
	}

	// Configure resampler
	resampler.set_params(static_cast<AudioChannelCnt>(cfg.audio_channels), static_cast<AudioFreq>(cfg.audio_sampling_rate));
	resampler.set_tempo(RESAMPLER_MAX_FREQ_VAL);

	const f64 buffer_dur_mult = [&]()
	{
		if (cfg.buffering_enabled)
		{
			// Headroom above the target, for bursts.
			//
			// 20ms leaves ~3.2 blocks of slack over a 36.7ms target, and commit_data below
			// pushes with force=false, so a block that does not fit is discarded WHOLE -- 5.33ms
			// of audio vanishing mid-waveform, which is a click. That is not a rare edge: a
			// frame stall drains the ring, the guest then refills at up to twice nominal (the
			// controller's minimum period is half nominal), and the overshoot lands past the
			// limit. Measured on device at queued=49.3ms against a 54.0ms capacity.
			//
			// Widening the headroom costs nothing in steady state -- the controller still tracks
			// the same target and the ring still drains back to it -- it only allows a transient
			// burst to be held instead of thrown away.
			return cfg.desired_buffer_duration / 1'000'000.0 + 0.06;
		}

		return cfg.audio_min_buffer_duration;
	}();

	cb_ringbuf.set_buf_size(static_cast<u32>(cfg.backend_ch_cnt * cfg.audio_sampling_rate * cfg.audio_sample_size * buffer_dur_mult));
	backend->SetWriteCallback(std::bind(&audio_ringbuffer::backend_write_callback, this, std::placeholders::_1, std::placeholders::_2));
	backend->SetStateCallback(std::bind(&audio_ringbuffer::backend_state_callback, this, std::placeholders::_1));
}

audio_ringbuffer::~audio_ringbuffer()
{
	if (get_backend_playing())
	{
		flush();
	}

	backend->Close();
}

f32 audio_ringbuffer::set_frequency_ratio(f32 new_ratio)
{
	frequency_ratio = static_cast<f32>(resampler.set_tempo(new_ratio));

	return frequency_ratio;
}

float* audio_ringbuffer::get_buffer(u32 num) const
{
	AUDIT(num < cfg.num_allocated_buffers);
	AUDIT(buffer[num]);
	return buffer[num].get();
}

u32 audio_ringbuffer::backend_write_callback(u32 size, void *buf)
{
	if (!backend_active.observe()) backend_active = true;

	return static_cast<u32>(cb_ringbuf.pop(buf, size, true));
}

void audio_ringbuffer::backend_state_callback(AudioStateEvent event)
{
	if (event == AudioStateEvent::DEFAULT_DEVICE_MAYBE_CHANGED)
	{
		backend_device_changed = true;
	}
}

u64 audio_ringbuffer::get_timestamp()
{
	return get_system_time();
}

float* audio_ringbuffer::get_current_buffer() const
{
	return get_buffer(cur_pos);
}

u64 audio_ringbuffer::get_enqueued_samples() const
{
	AUDIT(cfg.buffering_enabled);
	const u64 ringbuf_samples = cb_ringbuf.get_used_size() / (cfg.audio_sample_size * cfg.backend_ch_cnt);

	if (cfg.time_stretching_enabled)
	{
		return ringbuf_samples + resampler.samples_available();
	}

	return ringbuf_samples;
}

u64 audio_ringbuffer::get_enqueued_playtime() const
{
	AUDIT(cfg.buffering_enabled);

	return get_enqueued_samples() * 1'000'000 / cfg.audio_sampling_rate;
}

void audio_ringbuffer::enqueue(bool enqueue_silence, bool force)
{
	AUDIT(cur_pos < cfg.num_allocated_buffers);

	// Prepare buffer
	static float silence_buffer[u32{AUDIO_MAX_CHANNELS_COUNT} * u32{AUDIO_BUFFER_SAMPLES}]{};
	float* buf = silence_buffer;

	if (!enqueue_silence)
	{
		buf = buffer[cur_pos].get();
		cur_pos = (cur_pos + 1) % cfg.num_allocated_buffers;
	}

	if (!backend_active.observe() && !force)
	{
		// backend is not ready yet
		return;
	}

	// Enqueue audio
	if (cfg.time_stretching_enabled)
	{
		resampler.put_samples(buf, AUDIO_BUFFER_SAMPLES);
	}
	else
	{
		// Since time stretching step is skipped, we can commit to buffer directly
		commit_data(buf, AUDIO_BUFFER_SAMPLES);
	}
}

void audio_ringbuffer::enqueue_silence(u32 buf_count, bool force)
{
	for (u32 i = 0; i < buf_count; i++)
	{
		enqueue(true, force);
	}
}

void audio_ringbuffer::process_resampled_data()
{
	if (!cfg.time_stretching_enabled) return;

	const auto& [buffer, samples] = resampler.get_samples(static_cast<u32>(cb_ringbuf.get_free_size() / (cfg.audio_sample_size * cfg.backend_ch_cnt)));
	commit_data(buffer, samples);
}

void audio_ringbuffer::commit_data(f32* buf, u32 sample_cnt)
{
	const u32 sample_cnt_in = sample_cnt * cfg.audio_channels;
	const u32 sample_cnt_out = sample_cnt * cfg.backend_ch_cnt;

	// Dump audio if enabled
	m_dump.WriteData(buf, sample_cnt_in * static_cast<u32>(AudioSampleSize::FLOAT));

	// Record audio if enabled
	if (g_recording_mode != recording_mode::stopped)
	{
		utils::video_provider& provider = g_fxo->get<utils::video_provider>();
		provider.present_samples(reinterpret_cast<const u8*>(buf), sample_cnt, cfg.audio_channels);
	}

	// Downmix if necessary
	AudioBackend::downmix(sample_cnt_in, cfg.audio_channels, cfg.backend_channel_layout, buf, buf);

	if (cfg.backend->get_convert_to_s16())
	{
		AudioBackend::convert_to_s16(sample_cnt_out, buf, buf);
	}

	// A dropped block is audible, so it should not be invisible. push() returns 0 when the block
	// does not fit and force is false; ignoring that return is why whole blocks could disappear
	// with underruns=0 and nothing in the log to explain the crunch.
	const u64 want = sample_cnt_out * cfg.audio_sample_size;

	if (cb_ringbuf.push(buf, want) != want)
	{
		if ((m_dropped_blocks++ & 0x3f) == 0)
		{
			cellAudio.warning("Audio: dropped %u blocks that did not fit the ring (%.1f ms queued)",
				m_dropped_blocks.load(), get_enqueued_playtime() / 1000.0);
		}
	}
}

void audio_ringbuffer::play()
{
	if (playing)
	{
		return;
	}

	playing = true;
	play_timestamp = get_timestamp();
	backend->Play();
}

void audio_ringbuffer::flush()
{
	backend->Pause();
	cb_ringbuf.writer_flush();
	resampler.flush();
	backend_active = false;
	playing = false;

	if (frequency_ratio != RESAMPLER_MAX_FREQ_VAL)
	{
		frequency_ratio = set_frequency_ratio(RESAMPLER_MAX_FREQ_VAL);
	}
}

u64 audio_ringbuffer::update(bool emu_is_paused)
{
	// Check emulator pause state
	if (emu_is_paused)
	{
		// Emulator paused
		if (playing)
		{
			flush();
		}
	}
	else
	{
		// Emulator unpaused
		play();
	}

	// Prepare timestamp
	const u64 timestamp = get_timestamp();

	// Store and return timestamp
	update_timestamp = timestamp;
	return timestamp;
}

void audio_port::tag(be_t<f32>* port_buf)
{
	// This tag will be used to make sure that the game has finished writing the audio for the next audio period
	// We use -0.0f in case games check if the buffer is empty. -0.0f == 0.0f evaluates to true, but std::signbit can be used to distinguish them
	const f32 tag = -0.0f;

	const u32 tag_first_pos = num_channels == 2 ? PORT_BUFFER_TAG_FIRST_2CH : PORT_BUFFER_TAG_FIRST_8CH;
	const u32 tag_delta = num_channels == 2 ? PORT_BUFFER_TAG_DELTA_2CH : PORT_BUFFER_TAG_DELTA_8CH;

	for (u32 tag_pos = tag_first_pos, tag_nr = 0; tag_nr < PORT_BUFFER_TAG_COUNT; tag_pos += tag_delta, tag_nr++)
	{
		port_buf[tag_pos] = tag;
		last_tag_value[tag_nr] = -0.0f;
	}

	// Mark the front right channel as well, see PORT_BUFFER_MARK_CHANNEL
	if (num_channels != 2)
	{
		for (u32 tag_nr = 0; tag_nr < PORT_BUFFER_TAG_COUNT; tag_nr++)
		{
			port_buf[mark_position(tag_nr)] = tag;
		}
	}

	prev_touched_tag_nr = -1;
}

namespace
{
	void save_audio_memory(utils::serial& ar, const shared_ptr<lv2_memory>& memory)
	{
		ar(static_cast<bool>(memory));

		if (!memory)
		{
			return;
		}

		const bool registered = memory->exists || memory->key == SYS_MMAPPER_MIO_SHM_KEY;
		ar(registered);

		if (registered)
		{
			ar(memory->key);
		}
		else
		{
			memory->save_data(ar);
		}
	}

	shared_ptr<lv2_memory> load_audio_memory(utils::serial& ar)
	{
		if (!ar.pop<bool>())
		{
			return {};
		}

		if (ar.pop<bool>())
		{
			return ensure(g_fxo->get<ipc_manager<lv2_memory, u64>>().get(ar.pop<u64>()));
		}

		auto memory = make_shared<lv2_memory>(stx::exact_t<utils::serial&>(ar));
		ensure(memory->external_refs);
		ensure((g_fxo->get<ipc_manager<lv2_memory, u64>>().add(memory->key, [&] { return memory; }).first));
		return memory;
	}

	shared_ptr<lv2_memory> acquire_audio_memory(u32 id)
	{
		return idm::get<lv2_obj, lv2_memory>(id, [](lv2_memory& memory)
		{
			memory.external_refs++;
		});
	}

	void release_audio_memory(shared_ptr<lv2_memory>& memory)
	{
		if (memory)
		{
			std::lock_guard lock(id_manager::g_mutex);
			ensure(memory->external_refs--);
			memory->release_memory();
			memory.reset();
		}
	}
}

cell_audio_thread::cell_audio_thread(utils::serial& ar)
	: cell_audio_thread()
{
	ar(init, shared_area, shared_address, shared_refs, ports);

	if (!init)
	{
		return;
	}

	ar(key_count, event_period);

	keys.resize(ar.pop<u64>());

	for (key_info& k : keys)
	{
		ar(k.start_period, k.flags, k.source);
		k.port = lv2_event_queue::load_ptr(ar, k.port, "audio");
	}

	ar(free_port_count, free_ports, free_indices);
	shared_memory = load_audio_memory(ar);
	for (auto& memory : port_memories)
	{
		memory = load_audio_memory(ar);
	}
}

void cell_audio_thread::save(utils::serial& ar)
{
	USING_SERIALIZATION_VERSION(cellAudio);

	// closed ports keep their descriptor after audio quits
	ar(init, shared_area, shared_address, shared_refs, ports);

	if (!init)
	{
		return;
	}

	ar(key_count, event_period);
	ar(static_cast<u64>(keys.size()));

	for (const key_info& k : keys)
	{
		ar(k.start_period, k.flags, k.source);
		lv2_event_queue::save_ptr(ar, k.port.get());
	}

	ar(free_port_count, free_ports, free_indices);
	save_audio_memory(ar, shared_memory);
	for (const auto& memory : port_memories)
	{
		save_audio_memory(ar, memory);
	}
}

be_t<f32>* cell_audio_thread::get_buffer(const audio_port& port, s32 offset) const
{
	// caller holds the audio mutex, port_memories keeps the buffer alive after the game unmaps it
	return reinterpret_cast<be_t<f32>*>((*port_memories[port.number]->shm.observe())->get()) + port.position(offset) * port.block_size();
}

std::tuple<u32, u32, u32, u32> cell_audio_thread::count_port_buffer_tags()
{
	std::lock_guard lock(mutex);

	AUDIT(cfg.buffering_enabled);

	u32 active = 0;
	u32 in_progress = 0;
	u32 untouched = 0;
	u32 incomplete = 0;

	for (u32 port_index = 0; port_index < ports.size(); port_index++)
	{
		audio_port& port = ports[port_index];

		if (port.state != audio_port_state::started) continue;
		active++;

		if (!port.num_channels) continue;

		auto port_buf = get_buffer(port);

		// Find the last tag that has been touched
		const u32 tag_first_pos = port.num_channels == 2 ? PORT_BUFFER_TAG_FIRST_2CH : PORT_BUFFER_TAG_FIRST_8CH;
		const u32 tag_delta = port.num_channels == 2 ? PORT_BUFFER_TAG_DELTA_2CH : PORT_BUFFER_TAG_DELTA_8CH;

		u32 last_touched_tag_nr = port.prev_touched_tag_nr;
		bool retouched = false;
		bool tag_moved = false;
		for (u32 tag_pos = tag_first_pos, tag_nr = 0; tag_nr < PORT_BUFFER_TAG_COUNT; tag_pos += tag_delta, tag_nr++)
		{
			const f32 val = port_buf[tag_pos];
			f32& last_val = port.last_tag_value[tag_nr];

			if (val != last_val || (last_val == -0.0f && std::signbit(last_val) && !std::signbit(val)))
			{
				last_val = val;

				retouched |= (tag_nr <= port.prev_touched_tag_nr) && port.prev_touched_tag_nr != umax;
				last_touched_tag_nr = tag_nr;
				tag_moved = true;
			}
		}

		if (tag_moved)
		{
			// This port reaches its surround channels, so its tags track it on their own and the marks below
			// are never consulted for it.
			m_periods_without_tag[port_index] = 0;
			m_front_only_port[port_index] = false;
		}

		// Decide whether the buffer is untouched, in progress, incomplete, or complete
		if (last_touched_tag_nr == umax)
		{
			// No tag has been touched yet. That normally means the buffer is untouched, but it also happens
			// when the game filled the front channels only: no tag can ever move then, and the port would
			// stay silent forever. The marks tell the two apart. They are only consulted once this port has
			// gone long enough without moving a tag to rule out a game writing the buffer one channel at a
			// time, which looks identical in between its front right and its center pass.
			bool& front_only = m_front_only_port[port_index];

			if (!front_only && port.num_channels != 2 && m_periods_without_tag[port_index] > PORT_FRONT_ONLY_SETTLE_PERIODS)
			{
				for (u32 tag_nr = 0; tag_nr < PORT_BUFFER_TAG_COUNT; tag_nr++)
				{
					const f32 val = port_buf[port.mark_position(tag_nr)];

					if (val != -0.0f || !std::signbit(val))
					{
						front_only = true;
						break;
					}
				}

				if (front_only && !m_front_only_reported[port_index])
				{
					m_front_only_reported[port_index] = true;
					cellAudio.notice("Port %u carries front channel audio only (num_channels=%u). Its buffer tags all sit on surround channels and can never move, so the front channel marks decide whether it is silent.", port.number, port.num_channels);
				}
			}

			if (!front_only)
			{
				// nothing has been written at all, or this port has not settled yet
				untouched++;
			}
			else
			{
				// The game only ever fills the front channels of this port, so the block is as complete as it
				// is ever going to get. Incomplete is the verdict that says so, and it still gets mixed.
				incomplete++;
			}
		}
		else if (last_touched_tag_nr == PORT_BUFFER_TAG_COUNT - 1)
		{
			if (retouched)
			{
				// we retouched, so wait at least once more to make sure no more tags get touched
				in_progress++;
			}

			// buffer has been completely filled
			port.prev_touched_tag_nr = last_touched_tag_nr;
		}
		else if (last_touched_tag_nr == port.prev_touched_tag_nr)
		{
			if (retouched)
			{
				// we retouched, so wait at least once more to make sure no more tags get touched
				in_progress++;
			}
			else
			{
				// hasn't been touched since the last call
				incomplete++;
			}
		}
		else
		{
			// the touched tag changed since the last call
			in_progress++;
			port.prev_touched_tag_nr = last_touched_tag_nr;
		}
	}

	return std::make_tuple(active, in_progress, untouched, incomplete);
}

void cell_audio_thread::reset_ports(s32 offset)
{
	// Memset buffer to 0 and tag
	for (u32 port_index = 0; port_index < ports.size(); port_index++)
	{
		audio_port& port = ports[port_index];

		if (port.state != audio_port_state::started) continue;

		auto* buffer = get_buffer(port, offset);
		memset(buffer, 0, port.block_size() * sizeof(float));

		if (cfg.buffering_enabled && port.num_channels)
		{
			port.tag(buffer);

			// One period is about to elapse for this port. count_port_buffer_tags() zeroes this again as
			// soon as it sees a tag move, so it counts periods during which none did.
			if (m_periods_without_tag[port_index] < 0xFF)
			{
				m_periods_without_tag[port_index]++;
			}
		}
	}
}

void cell_audio_thread::advance(u64 timestamp)
{
	ringbuffer->process_resampled_data();

	std::unique_lock lock(mutex);

	// update ports
	reset_ports(0);

	be_t<u64>* indices = nullptr;

	for (audio_port& port : ports)
	{
		if (port.state != audio_port_state::started) continue;

		port.global_counter = m_counter;
		port.active_counter++;
		port.timestamp = timestamp;

		port.cur_pos = port.position(1);

		if (!indices)
		{
			indices = reinterpret_cast<be_t<u64>*>((*shared_memory->shm.observe())->get());
		}

		indices[port.server_index * 2] = port.cur_pos;
	}

	if (cfg.buffering_enabled)
	{
		// Calculate rolling average of enqueued playtime
		m_average_playtime = cfg.period_average_alpha * ringbuffer->get_enqueued_playtime() + (1.0f - cfg.period_average_alpha) * m_average_playtime;
	}

	m_counter++;
	m_last_period_end = timestamp;
	m_dynamic_period = 0;

	// send aftermix event (normal audio event)
	std::array<shared_ptr<lv2_event_queue>, MAX_AUDIO_EVENT_QUEUES> queues;
	u32 queue_count = 0;

	event_period++;

	for (const key_info& key_inf : keys)
	{
		if (key_inf.flags & CELL_AUDIO_EVENTFLAG_NOMIX)
		{
			continue;
		}

		if ((queues[queue_count] = key_inf.port))
		{
			u32 periods = 1;

			if (key_inf.flags & CELL_AUDIO_EVENTFLAG_DECIMATE_2)
			{
				periods *= 2;
			}

			if (key_inf.flags & CELL_AUDIO_EVENTFLAG_DECIMATE_4)
			{
				// If both flags are set periods is set to x8
				periods *= 4;
			}

			if ((event_period ^ key_inf.start_period) & (periods - 1))
			{
				// The time has not come for this key to receive event
				queues[queue_count].reset();
				continue;
			}

			event_sources[queue_count] = key_inf.source;
			event_data3[queue_count] = (key_inf.flags & CELL_AUDIO_EVENTFLAG_BEFOREMIX) ? key_inf.source : 0;
			queue_count++;
		}
	}

	lock.unlock();

	for (u32 i = 0; i < queue_count; i++)
	{
		lv2_obj::notify_all_t notify;
		queues[i]->send(event_sources[i], CELL_AUDIO_EVENT_MIX, 0, event_data3[i]);
	}
}

namespace audio
{
	cell_audio_config::raw_config get_raw_config()
	{
		return
		{
			.audio_device = g_cfg.audio.audio_device,
			.buffering_enabled = static_cast<bool>(g_cfg.audio.enable_buffering),
			.desired_buffer_duration = g_cfg.audio.desired_buffer_duration,
			.enable_time_stretching = static_cast<bool>(g_cfg.audio.enable_time_stretching),
			.time_stretching_threshold = g_cfg.audio.time_stretching_threshold,
			.convert_to_s16 = static_cast<bool>(g_cfg.audio.convert_to_s16),
			.dump_to_file = static_cast<bool>(g_cfg.audio.dump_to_file),
			.channel_layout = g_cfg.audio.channel_layout,
			.renderer = g_cfg.audio.renderer,
			.provider = g_cfg.audio.provider
		};
	}

	void configure_audio(bool force_reset)
	{
		if (g_cfg.audio.provider != audio_provider::cell_audio)
		{
			return;
		}

		if (auto& g_audio = g_fxo->get<cell_audio>(); g_fxo->is_init<cell_audio>())
		{
			// Only reboot the audio renderer if a relevant setting changed
			const cell_audio_config::raw_config new_raw = get_raw_config();

			if (const cell_audio_config::raw_config raw = g_audio.cfg.raw;
				force_reset ||
				raw.audio_device != new_raw.audio_device ||
				raw.desired_buffer_duration != new_raw.desired_buffer_duration ||
				raw.buffering_enabled != new_raw.buffering_enabled ||
				raw.time_stretching_threshold != new_raw.time_stretching_threshold ||
				raw.enable_time_stretching != new_raw.enable_time_stretching ||
				raw.convert_to_s16 != new_raw.convert_to_s16 ||
				raw.renderer != new_raw.renderer ||
				raw.dump_to_file != new_raw.dump_to_file)
			{
				std::lock_guard lock{g_audio.emu_cfg_upd_m};
				g_audio.cfg.new_raw = new_raw;
				g_audio.m_update_configuration = raw.renderer != new_raw.renderer ? audio_backend_update::ALL : audio_backend_update::PARAM;
			}
		}
	}
}

void cell_audio_thread::update_config(bool backend_changed)
{
	std::lock_guard lock(mutex);

	// Clear ringbuffer
	ringbuffer.reset();

	// Reload config
	cfg.reset(backend_changed);

	// Allocate ringbuffer
	ringbuffer.reset(new audio_ringbuffer(cfg));

	// Reset thread state
	reset_counters();
}

void cell_audio_thread::reset_counters()
{
	m_counter = 0;
	m_start_time = ringbuffer->get_timestamp();
	m_last_period_end = m_start_time;
	m_dynamic_period = 0;
	m_audio_should_restart = true;
}

cell_audio_thread::cell_audio_thread()
{
}

void cell_audio_thread::operator()()
{
	// Initialize loop variables (regardless of provider in order to initialize timestamps)
	reset_counters();

	if (cfg.raw.provider != audio_provider::cell_audio)
	{
		return;
	}

	// Init audio config
	cfg.reset();

	// Allocate ringbuffer
	ringbuffer.reset(new audio_ringbuffer(cfg));

	thread_ctrl::scoped_priority high_prio(+1);

	while (Emu.IsPausedOrReady())
	{
		thread_ctrl::wait_for(5000);
	}

	u32 untouched_expected = 0;

	// Consecutive periods the instantaneous count has sat below the baseline.
	u32 untouched_below_streak = 0;

	// Raise the baseline at once, lower it only once the lower count has held.
	//
	// A plain high-water mark (what this was) never comes back down inside a stable port
	// configuration: the fast path below runs whenever untouched == active_ports, which pins the
	// baseline at its maximum on the first fully silent period a title has. After that
	// `untouched > untouched_expected` can never be true again and the loop stops waiting for
	// late ports for the rest of the session.
	//
	// Storing the instantaneous count instead -- which is what upstream does -- is not the
	// answer either: a port a game leaves started while writing only zeros still flips the -0.0f
	// tags, so it reads as touched on the few periods a write lands in and untouched on the
	// rest. Following that dip drops the baseline, the next period looks newly untouched, and
	// the loop waits out the full timeout every flicker. Measured on H.A.W.X. 2 as an audio
	// clock at 55% of real time with the ring buffer permanently empty.
	//
	// Hysteresis covers both, because the two cases differ in duration and not in shape: the
	// flicker is one period wide, while a game that genuinely starts filling its ports stays
	// filled. Eight periods is far longer than any flicker and still a small fraction of the
	// untouched timeouts this feeds.
	constexpr u32 untouched_lower_after = 8;

	auto note_untouched = [&](u32 count, u32 ports)
	{
		// A port going away lowers it immediately -- there is nothing left to wait for.
		untouched_expected = std::min(untouched_expected, ports);

		const u32 capped = std::min(count, ports);

		if (capped >= untouched_expected || ++untouched_below_streak >= untouched_lower_after)
		{
			untouched_expected = capped;
			untouched_below_streak = 0;
		}
	};

	u32 loop_count = 0;

	// Main cellAudio loop
	while (thread_ctrl::state() != thread_state::aborting)
	{
		loop_count++;

		const audio_backend_update update_req = m_update_configuration.observe();
		if (update_req != audio_backend_update::NONE)
		{
			cellAudio.warning("Updating cell_audio_thread configuration");
			{
				std::lock_guard lock{emu_cfg_upd_m};
				cfg.raw = cfg.new_raw;
				m_update_configuration = audio_backend_update::NONE;
			}
			update_config(update_req == audio_backend_update::ALL);
		}

		const bool emu_paused = Emu.IsPaused();
		const u64 timestamp = ringbuffer->update(emu_paused || m_backend_failed);

		if (emu_paused)
		{
			m_audio_should_restart = true;
			ringbuffer->flush();
			// ARMSX3: 4 checks a second instead of 100 while the app is out of sight (#196). A
			// resume can only come after the app is back, and finds the thread within 250 ms.
			thread_ctrl::wait_for(g_android_app_backgrounded ? 250'000 : 10000);
			continue;
		}

		// TODO: (no idea how much of this is already implemented)
		// The hardware heartbeat interval of libaudio is ~5.3ms.
		// As soon as one interval starts, libaudio waits for ~2.6ms (half of the interval) before it mixes the audio.
		// There are 2 different types of games:
		// - Normal games:
		//     Once the audio was mixed, we send the CELL_AUDIO_EVENT_MIX event and the game can process audio.
		// - Latency sensitive games:
		//     If CELL_AUDIO_EVENTFLAG_BEFOREMIX is specified, we immediately send the CELL_AUDIO_EVENT_MIX event and the game can process audio.
		//     We then have to wait for a maximum of ~2.6ms for cellAudioSendAck and then mix immediately.

		const u64 time_since_last_period = timestamp - m_last_period_end;

		// Handle audio restart
		if (m_audio_should_restart)
		{
			// align to 5.(3)ms on global clock - some games seem to prefer this
			const s64 audio_period_alignment_delta = (timestamp - m_start_time) % cfg.audio_block_period;
			if (audio_period_alignment_delta > cfg.period_comparison_margin)
			{
				thread_ctrl::wait_for(audio_period_alignment_delta - cfg.period_comparison_margin);
			}

			if (cfg.buffering_enabled)
			{
				// Restart algorithm
				cellAudio.trace("restarting audio");
				ringbuffer->enqueue_silence(cfg.desired_full_buffers, true);
				finish_port_volume_stepping();
				m_average_playtime = static_cast<f32>(ringbuffer->get_enqueued_playtime());
				untouched_expected = 0;
				untouched_below_streak = 0;
			}

			m_audio_should_restart = false;
			continue;
		}

		bool operational = ringbuffer->get_operational_status();

		if (!operational && loop_count % 128 == 0)
		{
			update_config(true);
			operational = ringbuffer->get_operational_status();
		}

		if (ringbuffer->device_changed())
		{
			cellAudio.warning("Default device changed, attempting to switch...");
			update_config(false);

			if (operational != ringbuffer->get_operational_status())
			{
				continue;
			}
		}

		if (!m_backend_failed && !operational)
		{
			cellAudio.error("Backend stopped unexpectedly (likely device change). Attempting to recover...");
			m_backend_failed = true;
		}
		else if (m_backend_failed && operational)
		{
			cellAudio.success("Backend recovered");
			m_backend_failed = false;
		}

		if (!cfg.buffering_enabled)
		{
			const u64 period_end = (m_counter * cfg.audio_block_period) + m_start_time;
			const s64 time_left = period_end - timestamp;

			if (time_left > cfg.period_comparison_margin)
			{
				thread_ctrl::wait_for(time_left - cfg.period_comparison_margin);
				continue;
			}
		}
		else
		{
			const u64 enqueued_samples = ringbuffer->get_enqueued_samples();
			const f32 frequency_ratio = ringbuffer->get_frequency_ratio();
			const u64 enqueued_playtime = ringbuffer->get_enqueued_playtime();
			const u64 enqueued_buffers = enqueued_samples / AUDIO_BUFFER_SAMPLES;

			const auto tag_info = count_port_buffer_tags();
			const u32 active_ports = std::get<0>(tag_info);
			const u32 in_progress  = std::get<1>(tag_info);
			const u32 untouched    = std::get<2>(tag_info);
			const u32 incomplete   = std::get<3>(tag_info);

			// Ratio between the rolling average of the audio period, and the desired audio period.
			//
			// The denominator was audio_buffer_length, which is a SAMPLE COUNT
			// (AUDIO_BUFFER_SAMPLES * channels, 512 for stereo), while m_average_playtime is an
			// average of get_enqueued_playtime() in MICROSECONDS. The ratio was therefore
			// microseconds per sample: about 78 on a healthy stereo buffer, never below 1, so the
			// widening branch below has not executed once since it was written (upstream
			// 107107107, 2022 -- m_average_playtime has been a duration for even longer, so this
			// was never right rather than having drifted). That field had no other reader in the
			// whole tree, which is why nothing else ever caught it, and it is deleted with this
			// change so it cannot be picked up again by mistake.
			//
			// The comment names the intended denominator: the desired audio period, in the same
			// units. audio_block_period would leave the ratio near 7 and the branch just as dead.
			const f32 average_playtime_ratio = cfg.desired_buffer_duration
				? m_average_playtime / static_cast<f32>(cfg.desired_buffer_duration)
				: 1.0f;

			// Use the above average ratio to decide how much buffer we should be aiming for
			f32 desired_duration_adjusted = cfg.desired_buffer_duration + (cfg.audio_block_period / 2.0f);
			if (average_playtime_ratio < 1.0f)
			{
				desired_duration_adjusted /= std::max(average_playtime_ratio, 0.25f);
			}

			if (cfg.time_stretching_enabled)
			{
				//  1.0 means exactly as desired
				// <1.0 means not as full as desired
				// >1.0 means more full than desired
				const f32 desired_duration_rate = enqueued_playtime / desired_duration_adjusted;

				// update frequency ratio if necessary
				if (desired_duration_rate < cfg.time_stretching_threshold)
				{
					const f32 normalized_desired_duration_rate = desired_duration_rate / cfg.time_stretching_threshold;

					// change frequency ratio in steps
					const f32 req_time_stretching_step = (normalized_desired_duration_rate + frequency_ratio) / 2.0f;
					if (std::abs(req_time_stretching_step - frequency_ratio) > cfg.time_stretching_step)
					{
						ringbuffer->set_frequency_ratio(req_time_stretching_step);
					}
				}
				else if (frequency_ratio != RESAMPLER_MAX_FREQ_VAL)
				{
					ringbuffer->set_frequency_ratio(RESAMPLER_MAX_FREQ_VAL);
				}
			}

			//  1.0 means exactly as desired
			// <1.0 means not as full as desired
			// >1.0 means more full than desired
			const f32 desired_duration_rate = enqueued_playtime / desired_duration_adjusted;

			if (desired_duration_rate >= 1.0f)
			{
				// more full than desired
				const f32 multiplier = 1.0f / desired_duration_rate;
				m_dynamic_period = cfg.maximum_block_period - static_cast<u64>((cfg.maximum_block_period - cfg.audio_block_period) * multiplier);
			}
			else
			{
				// not as full as desired
				const f32 multiplier = desired_duration_rate * desired_duration_rate; // quite aggressive, but helps more times than it hurts
				m_dynamic_period = cfg.minimum_block_period + static_cast<u64>((cfg.audio_block_period - cfg.minimum_block_period) * multiplier);
			}

			// Say how much audio is queued, once every 10s.
			//
			// Progressive audio delay is reported repeatedly (#87: Guitar Hero, where the audio
			// starts synchronised and falls further behind the notes the longer a song runs, and
			// pausing resets it). Every theory about it is unfalsifiable from the logs we get,
			// because how full this ring is -- the thing that IS the delay -- was never recorded.
			// It reproduces on both Cubeb and Oboe, so it is not the backend.
			//
			// One line per 10s: enough to see the curve across a song, few enough that the log
			// volume cannot itself become the stall. Queued is the latency the player hears;
			// target is what the algorithm is aiming for; period vs the nominal block period is
			// how hard it is correcting (>100% throttles the guest, <100% hurries it).
			if (timestamp - m_last_buffer_report >= 10'000'000)
			{
				m_last_buffer_report = timestamp;

				// Underruns SINCE THE LAST LINE, not since boot: what matters is whether the
				// output is breaking up now, and a running total from a rough patch minutes ago
				// hides that. Non-zero here is crackling, measured rather than inferred.
				// A backend opened again (Oboe after ErrorDisconnected) counts from 0, so the
				// total can drop below the last one; the difference then wrapped and printed
				// underruns=18446744073709551612.
				const u64 underruns_total = cfg.backend ? cfg.backend->get_underruns() : 0;
				const u64 underruns = underruns_total >= m_last_underruns ? underruns_total - m_last_underruns : underruns_total;
				m_last_underruns = underruns_total;

				cellAudio.notice("Audio buffer: queued=%.1fms target=%.1fms (%.0f%%) period=%.0f%% "
					"blocks=%u ports=%u untouched=%u avg=%.2f ratio=%.2f underruns=%u",
					enqueued_playtime / 1000.0,
					desired_duration_adjusted / 1000.0,
					desired_duration_rate * 100.0f,
					cfg.audio_block_period ? (m_dynamic_period * 100.0 / cfg.audio_block_period) : 0.0,
					static_cast<u32>(enqueued_buffers),
					active_ports,
					untouched,
					average_playtime_ratio,
					frequency_ratio,
					underruns);
			}

			const s64 time_left = m_dynamic_period - time_since_last_period;
			if (time_left > cfg.period_comparison_margin)
			{
				thread_ctrl::wait_for(time_left - cfg.period_comparison_margin);
				continue;
			}

			// Fast path for 0 ports active
			if (active_ports == 0)
			{
				// no need to mix, just enqueue silence and advance time
				cellAudio.trace("enqueuing silence: no active ports, enqueued_buffers=%llu", enqueued_buffers);
				ringbuffer->enqueue_silence();
				untouched_expected = 0;
				untouched_below_streak = 0;
				advance(timestamp);
				continue;
			}

			// Wait until buffers have been touched
			//cellAudio.error("active=%u, in_progress=%u, untouched=%u, incomplete=%u", active_ports, in_progress, untouched, incomplete);
			if (untouched > untouched_expected)
			{
				// Games may sometimes "skip" audio periods entirely if they're falling behind (a sort of "frameskip" for audio)
				// As such, if the game doesn't touch buffers for too long we advance time hoping the game recovers
				if (
					(untouched == active_ports && time_since_last_period > cfg.fully_untouched_timeout) ||
					(time_since_last_period > cfg.partially_untouched_timeout) || g_cfg.audio.disable_sampling_skip
				   )
				{
					// There's no audio in the buffers, simply advance time and hope the game recovers
					cellAudio.trace("advancing time: untouched=%u/%u (expected=%u), enqueued_buffers=%llu", untouched, active_ports, untouched_expected, enqueued_buffers);
					note_untouched(untouched, active_ports);
					advance(timestamp);
					continue;
				}

				cellAudio.trace("waiting: untouched=%u/%u (expected=%u), enqueued_buffers=%llu", untouched, active_ports, untouched_expected, enqueued_buffers);
				thread_ctrl::wait_for(1000);
				continue;
			}

			// Fast-path for when there is no audio in the buffers
			if (untouched == active_ports)
			{
				// There's no audio in the buffers, simply advance time
				cellAudio.trace("enqueuing silence: untouched=%u/%u (expected=%u), enqueued_buffers=%llu", untouched, active_ports, untouched_expected, enqueued_buffers);
				ringbuffer->enqueue_silence();
				note_untouched(untouched, active_ports);
				advance(timestamp);
				continue;
			}

			// Wait for buffer(s) to be completely filled
			if (in_progress > 0)
			{
				cellAudio.trace("waiting: in_progress=%u/%u, enqueued_buffers=%u", in_progress, active_ports, enqueued_buffers);
				thread_ctrl::wait_for(500);
				continue;
			}

			//cellAudio.error("active=%u, untouched=%u, in_progress=%d, incomplete=%d, enqueued_buffers=%u", active_ports, untouched, in_progress, incomplete, enqueued_buffers);

			// Store number of untouched buffers for future reference.
			//
			// High-water mark rather than the instantaneous count, clamped to the number of
			// active ports so that a port going away lowers it again.
			//
			// A game can leave a port started and write nothing but zeros into it. Those
			// writes still overwrite the -0.0f tags with +0.0f, which flips the sign bit and
			// makes count_port_buffer_tags() report the buffer as touched on the periods the
			// write happens to land in. Storing the instantaneous count then drops this to 0
			// on exactly those periods, and on the next period the very same silent port
			// looks like a newly untouched buffer -- so the loop waits out the whole
			// untouched timeout for it, over and over, for as long as the port exists.
			note_untouched(untouched, active_ports);

			// Log if we enqueued untouched/incomplete buffers
			if (untouched > 0 || incomplete > 0)
			{
				cellAudio.trace("enqueueing: untouched=%u/%u (expected=%u), incomplete=%u/%u enqueued_buffers=%llu", untouched, active_ports, untouched_expected, incomplete, active_ports, enqueued_buffers);
			}
		}

		// Mix
		float* buf = ringbuffer->get_current_buffer();

		switch (cfg.audio_channels)
		{
		case 2:
			switch (cfg.audio_downmix)
			{
			case AudioChannelCnt::SURROUND_7_1:
				mix<AudioChannelCnt::STEREO, AudioChannelCnt::SURROUND_7_1>(buf);
				break;
			case AudioChannelCnt::STEREO:
				mix<AudioChannelCnt::STEREO, AudioChannelCnt::STEREO>(buf);
				break;
			case AudioChannelCnt::SURROUND_5_1:
				mix<AudioChannelCnt::STEREO, AudioChannelCnt::SURROUND_5_1>(buf);
				break;
			}
			break;

		case 6:
			switch (cfg.audio_downmix)
			{
			case AudioChannelCnt::SURROUND_7_1:
				mix<AudioChannelCnt::SURROUND_5_1, AudioChannelCnt::SURROUND_7_1>(buf);
				break;
			case AudioChannelCnt::STEREO:
				mix<AudioChannelCnt::SURROUND_5_1, AudioChannelCnt::STEREO>(buf);
				break;
			case AudioChannelCnt::SURROUND_5_1:
				mix<AudioChannelCnt::SURROUND_5_1, AudioChannelCnt::SURROUND_5_1>(buf);
				break;
			}
			break;

		case 8:
			switch (cfg.audio_downmix)
			{
			case AudioChannelCnt::SURROUND_7_1:
				mix<AudioChannelCnt::SURROUND_7_1, AudioChannelCnt::SURROUND_7_1>(buf);
				break;
			case AudioChannelCnt::STEREO:
				mix<AudioChannelCnt::SURROUND_7_1, AudioChannelCnt::STEREO>(buf);
				break;
			case AudioChannelCnt::SURROUND_5_1:
				mix<AudioChannelCnt::SURROUND_7_1, AudioChannelCnt::SURROUND_5_1>(buf);
				break;
			}
			break;

		default:
			fmt::throw_exception("Unsupported channel count in cell_audio_config: %d", cfg.audio_channels);
		}

		// Enqueue
		ringbuffer->enqueue();

		// Advance time
		advance(timestamp);
	}

	// Destroy ringbuffer
	ringbuffer.reset();

	// Destroy the audio backend on this thread (the one that created it in cfg.reset()).
	// The backend's ctor calls CoInitializeEx here on Windows; releasing it on a different
	// thread (g_fxo->clear() runs on the GUI thread during Kill()) would land the matching
	// CoUninitialize on the GUI thread, draining its OLE reference and silently breaking the
	// main window's file drag&drop. Keep COM init/teardown balanced on this thread.
	cfg.backend.reset();
}

audio_port* cell_audio_thread::open_port()
{
	if (!free_port_count)
	{
		return nullptr;
	}

	const u32 index = --free_port_count;
	auto& port = ports[free_ports[index]];
	port.server_index = free_indices[index];
	port.state = audio_port_state::opened;
	m_front_only_reported[port.number] = false;
	m_periods_without_tag[port.number] = 0;
	m_front_only_port[port.number] = false;
	return &port;
}

u32 cell_audio_thread::port_alloc_size(u32 port_size)
{
	return std::max<u32>(0x10000, utils::align(port_size, 0x10000));
}

error_code cell_audio_thread::map_port(ppu_thread& ppu, u32 port_size, audio_port_mapping& mapping)
{
	const u32 size = port_alloc_size(port_size);
	auto* ct = g_ps3_process_info.sdk_ver > 0x21ffff ? &g_fxo->get<lv2_memory_container>() : nullptr;

	for (u64 key = SYS_MMAPPER_MIO_SHM_KEY + 2;; key++)
	{
		if (g_fxo->get<ipc_manager<lv2_memory, u64>>().get(key))
		{
			continue;
		}

		const auto result = lv2_obj::create<lv2_memory>(SYS_SYNC_PROCESS_SHARED, key, SYS_SYNC_NEWLY_CREATED, [&]()
		{
			return make_shared<lv2_memory>(size, 0x10000, 0x200, key, true, ct);
		});

		if (result + 0u == CELL_EEXIST)
		{
			continue;
		}

		if (result)
		{
			return CELL_AUDIO_ERROR_SHAREDMEMORY;
		}

		const u32 memory_id = idm::last_id<lv2_memory>();
		const vm::var<u32> address;
		auto memory = acquire_audio_memory(memory_id);

		if (!memory || sys_mmapper_search_and_map(ppu, mapping.area, memory_id, 0x40000, address))
		{
			sys_mmapper_free_shared_memory(ppu, memory_id);
			release_audio_memory(memory);
			return CELL_AUDIO_ERROR_SHAREDMEMORY;
		}

		std::memset(vm::base(*address), 0, size);
		mapping.memory = std::move(memory);
		mapping.addr = *address;
		mapping.mapped = true;
		return CELL_OK;
	}
}

audio_port_mapping cell_audio_thread::detach_port(audio_port& port)
{
	audio_port_mapping mapping;
	mapping.memory = std::move(port_memories[port.number]);
	mapping.addr = port.addr.addr();
	mapping.number = port.number;
	mapping.server_index = port.server_index;
	mapping.generation = m_generation;
	// Holding the memory means it is mapped, whether the port is open or only kept it on close.
	mapping.mapped = static_cast<bool>(mapping.memory);

	// Closed before it is unmapped: the audio thread only mixes started ports, and the Add*Data
	// calls check mapped, so nothing touches the memory while unmap_port runs.
	port.state = audio_port_state::closed;
	port.mapped = false;
	return mapping;
}

bool cell_audio_thread::reuse_port_memory(audio_port& port, u32 alloc_size)
{
	const auto& memory = port_memories[port.number];

	if (!memory || memory->size < alloc_size)
	{
		return false;
	}

	// Still mapped at port.addr since the port's last close, see audio_port_mapping.
	std::memset(port.addr.get_ptr(), 0, memory->size);
	port.index = vm::cast(shared_address + port.server_index * 16);
	port.mapped = true;
	return true;
}

audio_port_mapping cell_audio_thread::take_kept_memory(audio_port& port)
{
	audio_port_mapping mapping;
	mapping.memory = std::move(port_memories[port.number]);
	mapping.addr = port.addr.addr();
	mapping.mapped = static_cast<bool>(mapping.memory);
	return mapping;
}

void cell_audio_thread::close_port(audio_port& port)
{
	// The memory stays mapped for the next open, see audio_port_mapping. Closed, and not mapped as
	// far as the Add*Data calls and cellAudioPortStart are concerned, until it is reopened.
	port.state = audio_port_state::closed;
	port.mapped = false;

	free_ports[free_port_count] = port.number;
	free_indices[free_port_count] = port.server_index;
	free_port_count++;
}

void cell_audio_thread::unmap_port(ppu_thread& ppu, audio_port_mapping& mapping)
{
	const vm::var<u32> memory_id;

	if (mapping.mapped && !sys_mmapper_unmap_shared_memory(ppu, mapping.addr, memory_id))
	{
		// an extra mapping can keep the handle alive after the port closes
		sys_mmapper_free_shared_memory(ppu, *memory_id);
	}

	mapping.mapped = false;
	release_audio_memory(mapping.memory);
}

void cell_audio_thread::return_port(const audio_port_mapping& mapping)
{
	// A cellAudioQuit in between took every port with it, and the next cellAudioInit rebuilds
	// the free list from scratch.
	if (mapping.generation != m_generation)
	{
		return;
	}

	free_ports[free_port_count] = mapping.number;
	free_indices[free_port_count] = mapping.server_index;
	free_port_count++;
}

u32 cell_audio_thread::drop_shared_ref()
{
	if (--shared_refs || !shared_address)
	{
		return 0;
	}

	return shared_address;
}

void cell_audio_thread::unmap_shared(ppu_thread& ppu, u32 address)
{
	if (!address)
	{
		return;
	}

	const vm::var<u32> memory_id;

	if (!sys_mmapper_unmap_shared_memory(ppu, address, memory_id))
	{
		sys_mmapper_free_shared_memory(ppu, *memory_id);
	}
}

template <AudioChannelCnt channels, AudioChannelCnt downmix>
void cell_audio_thread::mix(float* out_buffer, s32 offset)
{
	std::lock_guard lock(mutex);

	AUDIT(out_buffer != nullptr);

	constexpr u32 out_channels = static_cast<u32>(channels);
	constexpr u32 out_buffer_sz = out_channels * AUDIO_BUFFER_SAMPLES;

	const float master_volume = audio::get_volume();

	// Reset out_buffer
	std::memset(out_buffer, 0, out_buffer_sz * sizeof(float));

	// mixing
	for (audio_port& port : ports)
	{
		if (port.state != audio_port_state::started) continue;

		auto buf = get_buffer(port, offset);

		static constexpr float minus_3db = 0.707f; // value taken from https://www.dolby.com/us/en/technologies/a-guide-to-dolby-metadata.pdf
		float m = master_volume;

		// part of cellAudioSetPortLevel functionality
		// spread port volume changes over 13ms
		auto step_volume = [master_volume, &m](audio_port& port)
		{
			const audio_port::level_set_t param = port.level_set.load();

			if (param.inc != 0.0f)
			{
				port.level += param.inc;
				const bool dec = param.inc < 0.0f;

				if ((!dec && param.value - port.level <= 0.0f) || (dec && param.value - port.level >= 0.0f))
				{
					port.level = param.value;
					port.level_set.compare_and_swap(param, { param.value, 0.0f });
				}
			}

			m = port.level * master_volume;
		};

		if (port.num_channels == 2)
		{
			for (u32 out = 0, in = 0; out < out_buffer_sz; out += out_channels, in += 2)
			{
				step_volume(port);

				const float left  = buf[in + 0] * m;
				const float right = buf[in + 1] * m;

				out_buffer[out + 0] += left;
				out_buffer[out + 1] += right;
			}
		}
		else if (port.num_channels == 8)
		{
			for (u32 out = 0, in = 0; out < out_buffer_sz; out += out_channels, in += 8)
			{
				step_volume(port);

				const float left       = buf[in + 0] * m;
				const float right      = buf[in + 1] * m;
				const float center     = buf[in + 2] * m;
				const float low_freq   = buf[in + 3] * m;
				const float side_left  = buf[in + 4] * m;
				const float side_right = buf[in + 5] * m;
				const float rear_left  = buf[in + 6] * m;
				const float rear_right = buf[in + 7] * m;

				if constexpr (downmix == AudioChannelCnt::STEREO)
				{
					// Don't mix in the lfe as per dolby specification and based on documentation
					const float mid = center * 0.5f;
					out_buffer[out + 0] += left * minus_3db + mid + side_left * 0.5f + rear_left * 0.5f;
					out_buffer[out + 1] += right * minus_3db + mid + side_right * 0.5f + rear_right * 0.5f;
				}
				else if constexpr (downmix == AudioChannelCnt::SURROUND_5_1)
				{
					out_buffer[out + 0] += left;
					out_buffer[out + 1] += right;

					if constexpr (out_channels >= 6) // Only mix the surround channels into the output if surround output is configured
					{
						out_buffer[out + 2] += center;
						out_buffer[out + 3] += low_freq;

						if constexpr (out_channels == 6)
						{
							out_buffer[out + 4] += side_left + rear_left;
							out_buffer[out + 5] += side_right + rear_right;
						}
						else // When using 7.1 ouput, out_buffer[out + 4] and out_buffer[out + 5] are the rear channels, so the side channels need to be mixed into [out + 6] and [out + 7]
						{
							out_buffer[out + 6] += side_left + rear_left;
							out_buffer[out + 7] += side_right + rear_right;
						}
					}
				}
				else
				{
					out_buffer[out + 0] += left;
					out_buffer[out + 1] += right;

					if constexpr (out_channels >= 6) // Only mix the surround channels into the output if surround output is configured
					{
						out_buffer[out + 2] += center;
						out_buffer[out + 3] += low_freq;

						if constexpr (out_channels == 6)
						{
							out_buffer[out + 4] += side_left;
							out_buffer[out + 5] += side_right;
						}
						else
						{
							out_buffer[out + 4] += rear_left;
							out_buffer[out + 5] += rear_right;
							out_buffer[out + 6] += side_left;
							out_buffer[out + 7] += side_right;
						}
					}
				}
			}
		}
		else if (!port.num_channels)
		{
			for (u32 out = 0, in = 0; out < out_buffer_sz; out += out_channels, in++)
			{
				step_volume(port);

				const float sample = buf[in] * m;
				out_buffer[out + 0] += sample;
				out_buffer[out + 1] += sample;
			}
		}
		else
		{
			fmt::throw_exception("Unknown channel count (port=%u, channel=%d)", port.number, port.num_channels);
		}
	}

	cellSysutilAvc2MixVoice(out_buffer, AUDIO_BUFFER_SAMPLES, out_channels, master_volume);
}

void cell_audio_thread::finish_port_volume_stepping()
{
	std::lock_guard lock(mutex);

	// part of cellAudioSetPortLevel functionality
	for (audio_port& port : ports)
	{
		if (port.state != audio_port_state::started) continue;

		const audio_port::level_set_t param = port.level_set.load();
		port.level = param.value;
		port.level_set.compare_and_swap(param, { param.value, 0.0f });
	}
}

error_code cellAudioInit(ppu_thread& ppu)
{
	cellAudio.warning("cellAudioInit()");

	const std::unique_lock savestate_lock{ g_fxo->get<hle_locks_t>(), std::try_to_lock };

	if (!savestate_lock)
	{
		ppu.state += cpu_flag::again;
		return {};
	}

	auto& g_audio = g_fxo->get<cell_audio>();

	// The MIO block is mapped between two holds of the mutex, never under it: see
	// audio_port_mapping. While it is in flight init is still 0, so the rest of cellAudio answers
	// NOT_INIT, and shared_refs is already taken, so a second cellAudioInit answers TRANS_EVENT.
	bool first = false;
	u32 stale_address = 0;
	{
		std::lock_guard lock(g_audio.mutex);

		if (g_audio.init)
		{
			return CELL_AUDIO_ERROR_ALREADY_INIT;
		}

		first = !g_audio.shared_refs++;

		if (first)
		{
			g_audio.shared_address = 0;
		}
		else
		{
			stale_address = g_audio.drop_shared_ref();
		}
	}

	if (!first)
	{
		cell_audio_thread::unmap_shared(ppu, stale_address);
		return CELL_AUDIO_ERROR_TRANS_EVENT;
	}

	// Gives back the reference taken above when the mapping fails. shared_address is still 0
	// then, so there is nothing for unmap_shared to unmap.
	const auto drop_ref = [&]()
	{
		std::lock_guard lock(g_audio.mutex);
		return g_audio.drop_shared_ref();
	};

	const vm::var<u32> memory_id;
	const auto result = sys_mmapper_allocate_shared_memory(ppu, SYS_MMAPPER_MIO_SHM_KEY, 0x10000, 0x200, memory_id);

	if (result)
	{
		cell_audio_thread::unmap_shared(ppu, drop_ref());

		// mio and audio both release this on an already open handle
		if (result + 0u == CELL_EEXIST)
		{
			cell_audio_thread::unmap_shared(ppu, drop_ref());
			return CELL_AUDIO_ERROR_TRANS_EVENT;
		}

		return result;
	}

	const vm::var<u32> area;
	const vm::var<u32> address;
	auto memory = acquire_audio_memory(*memory_id);

	if (!memory)
	{
		cell_audio_thread::unmap_shared(ppu, drop_ref());
		return CELL_ESRCH;
	}

	auto mapping_result = sys_mmapper_get_shared_memory_area(ppu, 0x20full, +area);

	if (!mapping_result)
	{
		mapping_result = sys_mmapper_search_and_map(ppu, *area, *memory_id, 0x40000, address);
	}

	if (mapping_result)
	{
		sys_mmapper_free_shared_memory(ppu, *memory_id);
		release_audio_memory(memory);
		cell_audio_thread::unmap_shared(ppu, drop_ref());
		return mapping_result;
	}

	std::lock_guard lock(g_audio.mutex);

	g_audio.shared_memory = std::move(memory);
	g_audio.shared_area = *area;
	g_audio.shared_address = *address;

	const u32 port_count = g_ps3_process_info.sdk_ver <= 0x35ffff ? CELL_AUDIO_MAX_PORT : CELL_AUDIO_MAX_PORT_2;
	g_audio.free_port_count = port_count;

	for (u32 i = 0; i < AUDIO_PORT_COUNT; i++)
	{
		g_audio.ports[i].state = audio_port_state::closed;
		g_audio.ports[i].mapped = false;
		g_audio.ports[i].number = i;
		// closed ports keep their buffer fields and their slot in the new index mapping
		g_audio.ports[i].index = vm::cast(g_audio.shared_address + g_audio.ports[i].server_index * 16);

		if (i < port_count)
		{
			g_audio.free_ports[i] = port_count - i - 1;
			g_audio.free_indices[i] = port_count - i;
		}
	}

	g_audio.init = 1;
	return CELL_OK;
}

error_code cellAudioQuit(ppu_thread& ppu)
{
	cellAudio.warning("cellAudioQuit()");

	const std::unique_lock savestate_lock{ g_fxo->get<hle_locks_t>(), std::try_to_lock };

	if (!savestate_lock)
	{
		ppu.state += cpu_flag::again;
		return {};
	}

	auto& g_audio = g_fxo->get<cell_audio>();

	// Everything is detached under the mutex and unmapped after it: see audio_port_mapping.
	std::array<audio_port_mapping, AUDIO_PORT_COUNT> mappings{};
	u32 mapping_count = 0;
	u32 shared_address = 0;
	shared_ptr<lv2_memory> shared_memory;
	{
		std::lock_guard lock(g_audio.mutex);

		if (!g_audio.init)
		{
			return CELL_AUDIO_ERROR_NOT_INIT;
		}

		for (auto& port : g_audio.ports)
		{
			// Closed ports included: they keep their memory for the next open.
			if (port.state != audio_port_state::closed || g_audio.port_memories[port.number])
			{
				mappings[mapping_count++] = g_audio.detach_port(port);
			}
		}

		shared_address = g_audio.drop_shared_ref();
		shared_memory = std::move(g_audio.shared_memory);
		// NOTE: Do not clear event queues here. They are handled independently.
		g_audio.init = 0;
		g_audio.m_generation++;
	}

	for (u32 i = 0; i < mapping_count; i++)
	{
		cell_audio_thread::unmap_port(ppu, mappings[i]);
	}

	cell_audio_thread::unmap_shared(ppu, shared_address);
	release_audio_memory(shared_memory);
	return CELL_OK;
}

error_code cellAudioPortOpen(ppu_thread& ppu, vm::ptr<CellAudioPortParam> audioParam, vm::ptr<u32> portNum)
{
	cellAudio.warning("cellAudioPortOpen(audioParam=*0x%x, portNum=*0x%x)", audioParam, portNum);

	const std::unique_lock savestate_lock{ g_fxo->get<hle_locks_t>(), std::try_to_lock };

	if (!savestate_lock)
	{
		ppu.state += cpu_flag::again;
		return {};
	}

	auto& g_audio = g_fxo->get<cell_audio>();

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (!audioParam || !portNum)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	const u64 num_channels = audioParam->nChannel;
	const u64 num_blocks = audioParam->nBlock;
	const u64 attr = audioParam->attr;

	// check attributes
	if (num_channels != CELL_AUDIO_PORT_2CH &&
		num_channels != CELL_AUDIO_PORT_8CH &&
		num_channels != 0)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	if (num_blocks != 2 &&
		num_blocks != 4 &&
		num_blocks != CELL_AUDIO_BLOCK_8 &&
		num_blocks != CELL_AUDIO_BLOCK_16 &&
		num_blocks != CELL_AUDIO_BLOCK_32)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	// list unsupported flags
	if (attr & CELL_AUDIO_PORTATTR_BGM)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_BGM");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_SECONDARY)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_SECONDARY");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_PERSONAL_0)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_PERSONAL_0");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_PERSONAL_1)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_PERSONAL_1");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_PERSONAL_2)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_PERSONAL_2");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_PERSONAL_3)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_PERSONAL_3");
	}
	if (attr & CELL_AUDIO_PORTATTR_OUT_NO_ROUTE)
	{
		cellAudio.todo("cellAudioPortOpen(): CELL_AUDIO_PORTATTR_OUT_NO_ROUTE");
	}
	if (attr & 0xFFFFFFFFF0EFEFEEULL)
	{
		cellAudio.todo("cellAudioPortOpen(): unknown attributes (0x%llx)", attr);
	}

	// Waiting for VSH and doing some more things
	lv2_sleep(200);

	// Reserved and filled in under the mutex, mapped outside it, published under it again: see
	// audio_port_mapping. The game has no port number until this returns, so nothing can use the
	// port in between.
	audio_port* port = nullptr;
	audio_port_mapping mapping;
	audio_port_mapping kept;
	u32 port_size = 0;
	{
		std::lock_guard lock(g_audio.mutex);

		if (!g_audio.init)
		{
			return CELL_AUDIO_ERROR_NOT_INIT;
		}

		// Open audio port
		port = g_audio.open_port();

		if (!port)
		{
			return CELL_AUDIO_ERROR_PORT_FULL;
		}

		port->num_channels   = ::narrow<u32>(num_channels);
		port->num_blocks     = ::narrow<u32>(num_blocks);
		port->attr           = attr;
		port->size           = ::narrow<u32>(std::max<u64>(1, num_channels) * num_blocks * AUDIO_BUFFER_SAMPLES * sizeof(f32));
		port->cur_pos        = 0;
		port->global_counter = g_audio.m_counter;
		port->active_counter = 0;
		port->timestamp      = get_guest_system_time(g_audio.m_last_period_end);

		if (attr & CELL_AUDIO_PORTATTR_INITLEVEL)
		{
			port->level = audioParam->level;
		}
		else
		{
			port->level = 1.0f;
		}

		port->level_set.store({ port->level, 0.0f });

		// Reopened at the same size or smaller: the memory it kept on its last close is still
		// mapped, and there is nothing for sys_mmapper to do.
		if (g_audio.reuse_port_memory(*port, cell_audio_thread::port_alloc_size(port->size)))
		{
			*portNum = port->number;
			return CELL_OK;
		}

		// Whatever it kept is too small. Unmapped below, with the mutex released.
		kept = g_audio.take_kept_memory(*port);

		port_size = port->size;
		mapping.area = g_audio.shared_area;
		mapping.number = port->number;
		mapping.server_index = port->server_index;
		mapping.generation = g_audio.m_generation;
	}

	cell_audio_thread::unmap_port(ppu, kept);

	const error_code result = cell_audio_thread::map_port(ppu, port_size, mapping);

	{
		std::lock_guard lock(g_audio.mutex);

		// Still ours, unless a cellAudioQuit in between took every port back.
		if (mapping.generation == g_audio.m_generation && port->state == audio_port_state::opened)
		{
			if (result)
			{
				port->state = audio_port_state::closed;
				g_audio.return_port(mapping);
				return result;
			}

			g_audio.port_memories[port->number] = std::move(mapping.memory);
			port->addr = vm::cast(mapping.addr);
			port->index = vm::cast(g_audio.shared_address + port->server_index * 16);
			port->mapped = true;
			*portNum = port->number;
			return CELL_OK;
		}
	}

	cell_audio_thread::unmap_port(ppu, mapping);
	return result ? result : error_code{CELL_AUDIO_ERROR_NOT_INIT};
}

error_code cellAudioGetPortConfig(u32 portNum, vm::ptr<CellAudioPortConfig> portConfig)
{
	cellAudio.trace("cellAudioGetPortConfig(portNum=%d, portConfig=*0x%x)", portNum, portConfig);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (!portConfig || portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	audio_port& port = g_audio.ports[portNum];

	portConfig->readIndexAddr = port.index;

	switch (audio_port_state state = port.state.load())
	{
	case audio_port_state::closed:
		portConfig->status = CELL_AUDIO_STATUS_CLOSE;
		break;
	case audio_port_state::opened:
		portConfig->status = CELL_AUDIO_STATUS_READY;
		break;
	case audio_port_state::started:
		portConfig->status = CELL_AUDIO_STATUS_RUN;
		break;
	default:
		cellAudio.error("Invalid port state (%d: %d)", portNum, static_cast<u32>(state));
		return CELL_AUDIO_ERROR_AUDIOSYSTEM;
	}

	portConfig->nChannel = port.num_channels;
	portConfig->nBlock   = port.num_blocks;
	portConfig->portSize = port.size;
	portConfig->portAddr = port.addr.addr();
	return CELL_OK;
}

error_code cellAudioPortStart(u32 portNum)
{
	cellAudio.warning("cellAudioPortStart(portNum=%d)", portNum);

	auto& g_audio = g_fxo->get<cell_audio>();

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	// Waiting for VSH
	lv2_sleep(30);

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	auto& port = g_audio.ports[portNum];

	switch (audio_port_state state = port.state)
	{
	case audio_port_state::closed: return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
	case audio_port_state::started: return CELL_AUDIO_ERROR_PORT_ALREADY_RUN;
	case audio_port_state::opened:
		// Still being mapped by a cellAudioPortOpen on another thread: see audio_port_mapping.
		if (!port.mapped)
		{
			return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
		}

		std::memset(port.addr.get_ptr(), 0, port.size);
		port.state = audio_port_state::started;
		return CELL_OK;
	default: fmt::throw_exception("Invalid port state (%d: %d)", portNum, static_cast<u32>(state));
	}
}

error_code cellAudioPortClose(ppu_thread& ppu, u32 portNum)
{
	cellAudio.warning("cellAudioPortClose(portNum=%d)", portNum);

	const std::unique_lock savestate_lock{ g_fxo->get<hle_locks_t>(), std::try_to_lock };

	if (!savestate_lock)
	{
		ppu.state += cpu_flag::again;
		return {};
	}

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	auto& port = g_audio.ports[portNum];

	if (port.state == audio_port_state::closed)
	{
		return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
	}

	// Its memory stays mapped for the next open: see audio_port_mapping.
	g_audio.close_port(port);
	return CELL_OK;
}

error_code cellAudioPortStop(u32 portNum)
{
	cellAudio.warning("cellAudioPortStop(portNum=%d)", portNum);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	switch (audio_port_state state = g_audio.ports[portNum].state.compare_and_swap(audio_port_state::started, audio_port_state::opened))
	{
	case audio_port_state::closed: return CELL_AUDIO_ERROR_PORT_NOT_RUN;
	case audio_port_state::started: return CELL_OK;
	case audio_port_state::opened: return CELL_AUDIO_ERROR_PORT_NOT_RUN;
	default: fmt::throw_exception("Invalid port state (%d: %d)", portNum, static_cast<u32>(state));
	}
}

error_code cellAudioGetPortTimestamp(u32 portNum, u64 tag, vm::ptr<u64> stamp)
{
	cellAudio.trace("cellAudioGetPortTimestamp(portNum=%d, tag=0x%llx, stamp=*0x%x)", portNum, tag, stamp);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	audio_port& port = g_audio.ports[portNum];

	if (port.state == audio_port_state::closed)
	{
		return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
	}

	if (port.global_counter < tag)
	{
		return CELL_AUDIO_ERROR_TAG_NOT_FOUND;
	}

	const u64 delta_tag = port.global_counter - tag;
	const u64 delta_tag_stamp = delta_tag * g_audio.cfg.audio_block_period;

	// Apparently no error is returned if stamp is null
	*stamp = get_guest_system_time(port.timestamp - delta_tag_stamp);

	return CELL_OK;
}

error_code cellAudioGetPortBlockTag(u32 portNum, u64 blockNo, vm::ptr<u64> tag)
{
	cellAudio.trace("cellAudioGetPortBlockTag(portNum=%d, blockNo=0x%llx, tag=*0x%x)", portNum, blockNo, tag);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	audio_port& port = g_audio.ports[portNum];

	if (port.state == audio_port_state::closed)
	{
		return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
	}

	if (blockNo >= port.num_blocks)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	// Apparently no error is returned if tag is null
	*tag = port.global_counter + blockNo - port.cur_pos;

	return CELL_OK;
}

error_code cellAudioSetPortLevel(u32 portNum, float level)
{
	cellAudio.trace("cellAudioSetPortLevel(portNum=%d, level=%f)", portNum, level);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	audio_port& port = g_audio.ports[portNum];

	if (port.state == audio_port_state::closed)
	{
		return CELL_AUDIO_ERROR_PORT_NOT_OPEN;
	}

	if (level >= 0.0f)
	{
		port.level_set.exchange({ level, (port.level - level) / 624.0f });
	}
	else
	{
		cellAudio.todo("cellAudioSetPortLevel(%d): negative level value (%f)", portNum, level);
	}

	return CELL_OK;
}

static error_code AudioCreateNotifyEventQueue(ppu_thread& ppu, vm::ptr<u32> id, vm::ptr<u64> key, u32 queue_type)
{
	vm::var<sys_event_queue_attribute_t> attr;
	attr->protocol = SYS_SYNC_FIFO;
	attr->type     = queue_type;
	attr->name_u64 = 0;

	for (u64 i = 0; i < MAX_AUDIO_EVENT_QUEUES; i++)
	{
		// Create an event queue "bruteforcing" an available key
		const u64 key_value = 0x80004d494f323221ull + i;

		// This originally reads from a global sdk value set by cellAudioInit
		// So check initialization as well
		const u32 queue_depth = g_fxo->get<cell_audio>().init && g_ps3_process_info.sdk_ver <= 0x35FFFF ? 2 : 8;

		if (CellError res{sys_event_queue_create(ppu, id, attr, key_value, queue_depth) + 0u})
		{
			if (res != CELL_EEXIST)
			{
				return res;
			}
		}
		else
		{
			*key = key_value;
			return CELL_OK;
		}
	}

	return CELL_AUDIO_ERROR_EVENT_QUEUE;
}

error_code cellAudioCreateNotifyEventQueue(ppu_thread& ppu, vm::ptr<u32> id, vm::ptr<u64> key)
{
	cellAudio.warning("cellAudioCreateNotifyEventQueue(id=*0x%x, key=*0x%x)", id, key);

	return AudioCreateNotifyEventQueue(ppu, id, key, SYS_PPU_QUEUE);
}

error_code cellAudioCreateNotifyEventQueueEx(ppu_thread& ppu, vm::ptr<u32> id, vm::ptr<u64> key, u32 iFlags)
{
	cellAudio.warning("cellAudioCreateNotifyEventQueueEx(id=*0x%x, key=*0x%x, iFlags=0x%x)", id, key, iFlags);

	if (iFlags & ~CELL_AUDIO_CREATEEVENTFLAG_SPU)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	const u32 queue_type = (iFlags & CELL_AUDIO_CREATEEVENTFLAG_SPU) ? SYS_SPU_QUEUE : SYS_PPU_QUEUE;
	return AudioCreateNotifyEventQueue(ppu, id, key, queue_type);
}

error_code AudioSetNotifyEventQueue(ppu_thread& ppu, u64 key, u32 iFlags)
{
	auto& g_audio = g_fxo->get<cell_audio>();

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	// Waiting for VSH
	lv2_sleep(20, &ppu);

	// Dirty hack for sound: confirm the creation of _mxr000 event queue by _cellsurMixerMain thread
	constexpr u64 c_mxr000 = 0x8000cafe02460300;

	if (key == c_mxr000 || key == 0)
	{
		const bool has_sur_mixer_thread = idm::select<named_thread<ppu_thread>>([&](u32 id, named_thread<ppu_thread>& test_ppu)
		{
			// Confirm thread existence
			if (id == ppu.id)
			{
				return false;
			}

			const auto ptr = test_ppu.ppu_tname.load();

			if (!ptr)
			{
				return false;
			}

			return *ptr == "_cellsurMixerMain"sv;
		}).ret;

		bool was_mxr000_queue_found = false;

		for (usz count = 0; has_sur_mixer_thread && count < 100; count++)
		{
			if (lv2_event_queue::find(c_mxr000))
			{
				was_mxr000_queue_found = true;
				break;
			}

			if (ppu.is_stopped())
			{
				ppu.state += cpu_flag::again;
				return {};
			}

			(count < 3 ? cellAudio.warning : cellAudio.error)("AudioSetNotifyEventQueue(): Waiting for _mxr000. x%d", count);

			lv2_sleep(50'000, &ppu);
		}

		if (key == 0 && was_mxr000_queue_found)
		{
			// Correct key value argument
			key = c_mxr000;
		}
	}

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	auto q = lv2_event_queue::find(key);

	if (!q)
	{
		return CELL_AUDIO_ERROR_TRANS_EVENT;
	}

	for (auto i = g_audio.keys.cbegin(); i != g_audio.keys.cend();) // check for duplicates
	{
		if (i->port == q)
		{
			return CELL_AUDIO_ERROR_TRANS_EVENT;
		}

		if (!lv2_obj::check(i->port))
		{
			// Cleanup, avoid cases where there are multiple ports with the same key
			i = g_audio.keys.erase(i);
		}
		else
		{
			i++;
		}
	}

	// Set unique source associated with the key
	g_audio.keys.push_back
	({
		.start_period = g_audio.event_period,
		.flags = iFlags,
		.source = ((process_getpid() + u64{}) << 32) + lv2_event_port::id_base + (g_audio.key_count++ * lv2_event_port::id_step),
		.ack_timestamp = 0,
		.port = std::move(q)
	});

	g_audio.key_count %= lv2_event_port::id_count;

	return CELL_OK;
}

error_code cellAudioSetNotifyEventQueue(ppu_thread& ppu, u64 key)
{
	ppu.state += cpu_flag::wait;

	cellAudio.warning("cellAudioSetNotifyEventQueue(key=0x%llx)", key);

	return AudioSetNotifyEventQueue(ppu, key, 0);
}

error_code cellAudioSetNotifyEventQueueEx(ppu_thread& ppu, u64 key, u32 iFlags)
{
	ppu.state += cpu_flag::wait;

	cellAudio.todo("cellAudioSetNotifyEventQueueEx(key=0x%llx, iFlags=0x%x)", key, iFlags);

	if (iFlags & (~0u >> 5))
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	return AudioSetNotifyEventQueue(ppu, key, iFlags);
}

error_code AudioRemoveNotifyEventQueue(u64 key, u32 iFlags)
{
	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	for (auto i = g_audio.keys.cbegin(); i != g_audio.keys.cend(); i++)
	{
		if (lv2_obj::check(i->port) && i->port->key == key)
		{
			if (i->flags != iFlags)
			{
				break;
			}

			g_audio.keys.erase(i);

			return CELL_OK;
		}
	}

	return CELL_AUDIO_ERROR_TRANS_EVENT;
}

error_code cellAudioRemoveNotifyEventQueue(u64 key)
{
	cellAudio.warning("cellAudioRemoveNotifyEventQueue(key=0x%llx)", key);

	return AudioRemoveNotifyEventQueue(key, 0);
}

error_code cellAudioRemoveNotifyEventQueueEx(u64 key, u32 iFlags)
{
	cellAudio.todo("cellAudioRemoveNotifyEventQueueEx(key=0x%llx, iFlags=0x%x)", key, iFlags);

	if (iFlags & (~0u >> 5))
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	return AudioRemoveNotifyEventQueue(key, iFlags);
}

error_code cellAudioAddData(u32 portNum, vm::ptr<float> src, u32 samples, float volume)
{
	cellAudio.trace("cellAudioAddData(portNum=%d, src=*0x%x, samples=%d, volume=%f)", portNum, src, samples, volume);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT || !src || !src.aligned() || samples != CELL_AUDIO_BLOCK_SAMPLES)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	const audio_port& port = g_audio.ports[portNum];

	// Its shared memory is not mapped: the port is closed, or still opening on another thread.
	if (!port.mapped)
	{
		return CELL_OK;
	}

	if (!port.num_channels)
	{
		return CELL_OK;
	}

	const auto dst = port.get_vm_ptr();

	volume = std::isfinite(volume) ? std::clamp(volume, -16.f, 16.f) : 0.f;

	for (u32 i = 0; i < samples * port.num_channels; i++)
	{
		dst[i] += src[i] * volume; // mix all channels
	}

	return CELL_OK;
}

error_code cellAudioAdd2chData(u32 portNum, vm::ptr<float> src, u32 samples, float volume)
{
	cellAudio.trace("cellAudioAdd2chData(portNum=%d, src=*0x%x, samples=%d, volume=%f)", portNum, src, samples, volume);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT || !src || !src.aligned() || samples != CELL_AUDIO_BLOCK_SAMPLES)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	const audio_port& port = g_audio.ports[portNum];

	// Its shared memory is not mapped: the port is closed, or still opening on another thread.
	if (!port.mapped)
	{
		return CELL_OK;
	}

	const auto dst = port.get_vm_ptr();

	volume = std::isfinite(volume) ? std::clamp(volume, -16.f, 16.f) : 0.f;

	if (port.num_channels == 2)
	{
		for (u32 i = 0; i < samples; i++)
		{
			dst[i * 2 + 0] += src[i * 2 + 0] * volume; // mix L ch
			dst[i * 2 + 1] += src[i * 2 + 1] * volume; // mix R ch
		}
	}
	else if (port.num_channels == 8)
	{
		for (u32 i = 0; i < samples; i++)
		{
			dst[i * 8 + 0] += src[i * 2 + 0] * volume; // mix L ch
			dst[i * 8 + 1] += src[i * 2 + 1] * volume; // mix R ch
			//dst[i * 8 + 2] += 0.0f; // center
			//dst[i * 8 + 3] += 0.0f; // LFE
			//dst[i * 8 + 4] += 0.0f; // rear L
			//dst[i * 8 + 5] += 0.0f; // rear R
			//dst[i * 8 + 6] += 0.0f; // side L
			//dst[i * 8 + 7] += 0.0f; // side R
		}
	}
	else
	{
		cellAudio.error("cellAudioAdd2chData(portNum=%d): invalid port.channel value (%d)", portNum, port.num_channels);
	}

	return CELL_OK;
}

error_code cellAudioAdd6chData(u32 portNum, vm::ptr<float> src, float volume)
{
	cellAudio.trace("cellAudioAdd6chData(portNum=%d, src=*0x%x, volume=%f)", portNum, src, volume);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::lock_guard lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (portNum >= AUDIO_PORT_COUNT || !src || !src.aligned())
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	const audio_port& port = g_audio.ports[portNum];

	// Its shared memory is not mapped: the port is closed, or still opening on another thread.
	if (!port.mapped)
	{
		return CELL_OK;
	}

	const auto dst = port.get_vm_ptr();

	volume = std::isfinite(volume) ? std::clamp(volume, -16.f, 16.f) : 0.f;

	if (port.num_channels == 8)
	{
		for (u32 i = 0; i < CELL_AUDIO_BLOCK_SAMPLES; i++)
		{
			// Channel order in src is Front Left, Center, Front Right, Surround Left, Surround Right, LFE
			dst[i * 8 + 0] += src[i * 6 + 0] * volume; // mix L ch
			dst[i * 8 + 1] += src[i * 6 + 2] * volume; // mix R ch
			dst[i * 8 + 2] += src[i * 6 + 1] * volume; // mix center
			dst[i * 8 + 3] += src[i * 6 + 5] * volume; // mix LFE
			dst[i * 8 + 4] += src[i * 6 + 3] * volume; // mix rear L
			dst[i * 8 + 5] += src[i * 6 + 4] * volume; // mix rear R
			//dst[i * 8 + 6] += 0.0f; // side L
			//dst[i * 8 + 7] += 0.0f; // side R
		}
	}
	else
	{
		cellAudio.error("cellAudioAdd6chData(portNum=%d): invalid port.channel value (%d)", portNum, port.num_channels);
	}

	return CELL_OK;
}

error_code cellAudioMiscSetAccessoryVolume(u32 devNum, float volume)
{
	cellAudio.todo("cellAudioMiscSetAccessoryVolume(devNum=%d, volume=%f)", devNum, volume);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::unique_lock lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	// TODO

	return CELL_OK;
}

error_code cellAudioSendAck(u64 data3)
{
	cellAudio.trace("cellAudioSendAck(data3=0x%llx)", data3);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::unique_lock lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	// TODO: error checks

	for (cell_audio_thread::key_info& k : g_audio.keys)
	{
		if (k.source == data3)
		{
			k.ack_timestamp = get_system_time();
			break;
		}
	}

	return CELL_OK;
}

error_code cellAudioSetPersonalDevice(s32 iPersonalStream, s32 iDevice)
{
	cellAudio.todo("cellAudioSetPersonalDevice(iPersonalStream=%d, iDevice=%d)", iPersonalStream, iDevice);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::unique_lock lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (iPersonalStream < 0 || iPersonalStream >= 4 ||
		(iDevice != CELL_AUDIO_PERSONAL_DEVICE_PRIMARY && (iDevice < 0 || iDevice >= 5)))
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	// TODO

	return CELL_OK;
}

error_code cellAudioUnsetPersonalDevice(s32 iPersonalStream)
{
	cellAudio.todo("cellAudioUnsetPersonalDevice(iPersonalStream=%d)", iPersonalStream);

	auto& g_audio = g_fxo->get<cell_audio>();

	std::unique_lock lock(g_audio.mutex);

	if (!g_audio.init)
	{
		return CELL_AUDIO_ERROR_NOT_INIT;
	}

	if (iPersonalStream < 0 || iPersonalStream >= 4)
	{
		return CELL_AUDIO_ERROR_PARAM;
	}

	// TODO

	return CELL_OK;
}

error_code cellAudio_6E6C9CE2()
{
	cellAudio.todo("cellAudio_6E6C9CE2()");
	return CELL_OK;
}

error_code cellAudio_95E90F95()
{
	cellAudio.todo("cellAudio_95E90F95()");
	return CELL_OK;
}

error_code cellAudio_B8C3BB95()
{
	cellAudio.todo("cellAudio_B8C3BB95()");
	return CELL_OK;
}

error_code mios2_Client_Finalize()
{
	cellAudio.todo("mios2_Client_Finalize()");
	return CELL_OK;
}

error_code mios2_Client_Initialize()
{
	cellAudio.todo("mios2_Client_Initialize()");
	return CELL_OK;
}

error_code mios2_Client_Send()
{
	cellAudio.todo("mios2_Client_Send()");
	return CELL_OK;
}

error_code mios2_Client_SendAsync()
{
	cellAudio.todo("mios2_Client_SendAsync()");
	return CELL_OK;
}

error_code mios2_Client_SendAsyncWait()
{
	cellAudio.todo("mios2_Client_SendAsyncWait()");
	return CELL_OK;
}

error_code mios2_Client_SendBlocking()
{
	cellAudio.todo("mios2_Client_SendBlocking()");
	return CELL_OK;
}

error_code mios2_Client_SharedMemoryAllocate()
{
	cellAudio.todo("mios2_Client_SharedMemoryAllocate()");
	return CELL_OK;
}

error_code mios2_Client_SharedMemoryFree()
{
	cellAudio.todo("mios2_Client_SharedMemoryFree()");
	return CELL_OK;
}

error_code mios2_Client_SharedMemoryMap()
{
	cellAudio.todo("mios2_Client_SharedMemoryMap()");
	return CELL_OK;
}

error_code mios2_Client_VirtualCreate()
{
	cellAudio.todo("mios2_Client_VirtualCreate()");
	return CELL_OK;
}

error_code mios2_Client_VirtualDestroy()
{
	cellAudio.todo("mios2_Client_VirtualDestroy()");
	return CELL_OK;
}

error_code mios2_Client_1E100B60()
{
	cellAudio.todo("mios2_Client_1E100B60()");
	return CELL_OK;
}

error_code mios2_Client_496A6DCD()
{
	cellAudio.todo("mios2_Client_496A6DCD()");
	return CELL_OK;
}

error_code mios2_Client_DB53CB2C()
{
	cellAudio.todo("mios2_Client_DB53CB2C()");
	return CELL_OK;
}

DECLARE(ppu_module_manager::cellAudio)("cellAudio", []()
{
	static ppu_static_module mios2_Client("mios2_Client", []()
	{
		REG_FUNC(mios2_Client, mios2_Client_Finalize);
		REG_FUNC(mios2_Client, mios2_Client_Initialize);
		REG_FUNC(mios2_Client, mios2_Client_Send);
		REG_FUNC(mios2_Client, mios2_Client_SendAsync);
		REG_FUNC(mios2_Client, mios2_Client_SendAsyncWait);
		REG_FUNC(mios2_Client, mios2_Client_SendBlocking);
		REG_FUNC(mios2_Client, mios2_Client_SharedMemoryAllocate);
		REG_FUNC(mios2_Client, mios2_Client_SharedMemoryFree);
		REG_FUNC(mios2_Client, mios2_Client_SharedMemoryMap);
		REG_FUNC(mios2_Client, mios2_Client_VirtualCreate);
		REG_FUNC(mios2_Client, mios2_Client_VirtualDestroy);
		REG_FNID(mios2_Client, 0x1E100B60, mios2_Client_1E100B60);
		REG_FNID(mios2_Client, 0x496A6DCD, mios2_Client_496A6DCD);
		REG_FNID(mios2_Client, 0xDB53CB2C, mios2_Client_DB53CB2C);
	});

	REG_FUNC(cellAudio, cellAudioInit);
	REG_FUNC(cellAudio, cellAudioPortClose);
	REG_FUNC(cellAudio, cellAudioPortStop);
	REG_FUNC(cellAudio, cellAudioGetPortConfig);
	REG_FUNC(cellAudio, cellAudioPortStart);
	REG_FUNC(cellAudio, cellAudioQuit);
	REG_FUNC(cellAudio, cellAudioPortOpen);
	REG_FUNC(cellAudio, cellAudioSetPortLevel);
	REG_FUNC(cellAudio, cellAudioCreateNotifyEventQueue);
	REG_FUNC(cellAudio, cellAudioCreateNotifyEventQueueEx);
	REG_FUNC(cellAudio, cellAudioMiscSetAccessoryVolume);
	REG_FUNC(cellAudio, cellAudioSetNotifyEventQueue);
	REG_FUNC(cellAudio, cellAudioSetNotifyEventQueueEx);
	REG_FUNC(cellAudio, cellAudioGetPortTimestamp);
	REG_FUNC(cellAudio, cellAudioAdd2chData);
	REG_FUNC(cellAudio, cellAudioAdd6chData);
	REG_FUNC(cellAudio, cellAudioAddData);
	REG_FUNC(cellAudio, cellAudioGetPortBlockTag);
	REG_FUNC(cellAudio, cellAudioRemoveNotifyEventQueue);
	REG_FUNC(cellAudio, cellAudioRemoveNotifyEventQueueEx);
	REG_FUNC(cellAudio, cellAudioSendAck);
	REG_FUNC(cellAudio, cellAudioSetPersonalDevice);
	REG_FUNC(cellAudio, cellAudioUnsetPersonalDevice);
	REG_FNID(cellAudio, 0x6E6C9CE2, cellAudio_6E6C9CE2);
	REG_FNID(cellAudio, 0x95E90F95, cellAudio_95E90F95);
	REG_FNID(cellAudio, 0xB8C3BB95, cellAudio_B8C3BB95);
});
