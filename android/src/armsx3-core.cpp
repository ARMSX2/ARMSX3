#include <sys/prctl.h>
#include <array>
#include <charconv>
#include <cmath>
#include <numbers>
#include <fstream>
#include <cstring>
#include "Crypto/unpkg.h"
#include "Crypto/unself.h"
#include "Crypto/aes.h"
#include "Crypto/sha1.h"
#include "Emu/arcade_log.h"
#include "Emu/Audio/Cubeb/CubebBackend.h"
#include "Emu/Cell/Modules/cellAudio.h"
#include "Emu/Cell/Modules/cellSysutilAvc2.h"
#include "Emu/Audio/audio_utils.h"
#include "Emu/RSX/VK/VKFrameGen.h"
#include "Emu/Audio/Oboe/OboeBackend.h"
#include "Emu/Audio/Null/NullAudioBackend.h"
#include "Emu/Cell/PPUAnalyser.h"
#include "Emu/Cell/SPURecompiler.h"
#include "Emu/Cell/SPUThread.h"
#include "Emu/IdManager.h"
#include "util/video_provider.h"
#include "Emu/android_app_state.h"
#include "Emu/Audio/Oboe/OboeCapture.h"
#include "Emu/Cell/lv2/sys_usbd.h"
#include "Emu/Io/Skylander.h"
#include "Emu/Io/Infinity.h"
#include "Emu/Io/Dimensions.h"
#include "Emu/Io/KeyboardHandler.h"
#include "Emu/Io/Null/NullKeyboardHandler.h"
#include "Emu/Io/Null/NullMouseHandler.h"
#include "Emu/Io/Null/NullPadHandler.h"
#include "Emu/Io/Null/null_camera_handler.h"
#include "Emu/Io/Null/null_music_handler.h"
#include "Emu/Cell/Modules/cellMusic.h"

// The game music player (cellMusic), defined with the other bridges into the app.
static std::shared_ptr<music_handler_base> armsx3_make_music_handler();
#include "Emu/Io/pad_config_types.h"
#include "Emu/RSX/Null/NullGSRender.h"
#include "Emu/RSX/Overlays/overlay_manager.h"
#include "Emu/RSX/Overlays/overlay_perf_metrics.h"
#include "Emu/RSX/Overlays/overlay_save_dialog.h"
#include "Emu/RSX/Overlays/overlay_trophy_notification.h"
#include "Emu/RSX/Overlays/overlay_utils.h"
#include "Emu/RSX/RSXThread.h"
#include "Emu/RSX/rsx_frame_dump.h"
#include "Emu/RSX/vertical_stretch.h"
#include "Emu/RSX/GL/GLGSRender.h"
#include "Emu/RSX/VK/VKGSRender.h"
#include "Emu/RSX/VK/VKProgramPipeline.h"
#include "Emu/RSX/VK/ZeroFG/VKZeroFG.h"
#include "Emu/RSX/Core/RSXRendererFactory.h"
#include "Emu/savestate_utils.hpp"
// patch_engine, needed by the precompile path before ppu_load_exec.
#include "Utilities/bin_patch.h"
#include "Emu/localized_string_id.h"
#include "Emu/emu_callbacks.h"
#include "Emu/system_config.h"
#include "Emu/NP/np_avatar.h"
#include "Emu/NP/np_handler.h"
#include "Emu/NP/rpcn_client.h"
#include "Emu/NP/rpcn_config.h"
#include <wolfssl/wolfcrypt/pwdbased.h>
#include <wolfssl/wolfcrypt/sha3.h>
#include "Emu/system_config_types.h"
#include "Emu/system_progress.hpp"
#include "Emu/system_utils.hpp"
#include "Emu/vfs_config.h"
#include "Input/ds3_pad_handler.h"
#include "Input/ds4_pad_handler.h"
#include "Input/dualsense_pad_handler.h"
#include "Input/hid_pad_handler.h"
#include "Input/pad_thread.h"
#include "Input/product_info.h"
#include "Input/virtual_keyboard_handler.h"
#include "Input/virtual_pad_handler.h"
#include "Loader/ISO.h"
#include "Loader/disc.h"
#include "Loader/PSF.h"
#include "Loader/PUP.h"
#include "Loader/TAR.h"
#include "Emu/Cell/lv2/sys_sync.h"
#include "dev/block_dev.hpp"
#include "dev/iso.hpp"
#include "hidapi_libusb.h"
#include "libusb.h"
#include "rpcs3_version.h"
#include "Emu/Cell/Modules/cellMsgDialog.h"
#include "Emu/Cell/Modules/cellSysutil.h"
#include "util/asm.hpp"
#include "Utilities/File.h"
#include "Utilities/JIT.h"
#include "Utilities/StrFmt.h"
#include "Utilities/StrUtil.h"
#include "Utilities/Thread.h"
#include "util/console.h"
#include "util/fixed_typemap.hpp"
#include "util/logs.hpp"
#include "saf_device.h"
#include "util/serialization.hpp"
#include "util/sysinfo.hpp"
#include <Emu/Io/pad_config.h>
#include <Emu/RSX/GSFrameBase.h>
#include <Emu/System.h>
#include <Emu/Cell/Modules/cellSaveData.h>
#include <Emu/Cell/Modules/sceNpTrophy.h>

#include <algorithm>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <filesystem>
#include <functional>
#include <iterator>
#include <jni.h>
#include <mutex>
#include <optional>
#include <span>
#include <string>
#include <sys/resource.h>
#include <thread>
#include <vector>
#include <random>

#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wreturn-type-c-linkage"

struct AtExit {
  std::function<void()> cb;
  ~AtExit() { cb(); }
};

static bool g_initialized;
static std::atomic<ANativeWindow *> g_native_window;

// The surface size Android last reported, packed as (width << 32 | height) so the RSX
// thread reads both halves from one atomic and can never see a width from one orientation
// paired with a height from the next.
//
// SurfaceHolder.Callback::surfaceChanged is the only authoritative source for this. The
// activity handles orientation itself (configChanges in the manifest), so rotating keeps
// the same Surface and the same ANativeWindow -- there is no new handle to notice, and
// ANativeWindow_getWidth on a window a swapchain is already connected to answers about the
// buffers, not the window. Both of those made the renderer keep drawing at the size the
// game booted in.
static std::atomic<u64> g_native_window_size;

// Set when losing the surface is what paused the emulator, so getting it back resumes only
// the pause we caused.
static std::atomic<bool> g_paused_by_surface_loss;

// Bumped every time g_native_window starts pointing somewhere else. See
// GSFrameBase::display_epoch: a new Surface with the same dimensions as the old one is otherwise
// undetectable by the renderer, and boot-then-immediately-open-a-game is exactly when the
// emulation SurfaceView is replaced under a swapchain that has already been built.
static std::atomic<u64> g_native_window_epoch;
extern std::string g_android_executable_dir;
extern std::string g_android_config_dir;
extern std::string g_android_cache_dir;
// Exact SoC identity as reported by Android (Build.SOC_MANUFACTURER/SOC_MODEL),
// handed in through _armsx3_setSocInfo. MIDRs cannot identify the SoC.
static std::string g_android_soc_info;
static std::mutex g_virtual_pad_mutex;
// One per PS3 pad port. This was a single pad, which silently capped local
// co-op at one player: every port above the first registered a Pad the app
// could never address, so its input was assembled and then dropped.
static std::array<std::shared_ptr<Pad>, CELL_PAD_MAX_PORT_NUM> g_virtual_pads;

// Analog pressure for the twelve pressure-capable buttons, per port, 1..255.
//
// 0 means "nothing analog is driving this one, use the digital value". That is a
// safe sentinel rather than a lost level: a button that is not pressed already
// reports 0 below, so a pressed button whose pressure is 0 cannot occur, and the
// zero-initialised array is exactly the pre-existing all-digital behaviour.
//
// Kept beside the pad rather than pushed through _armsx3_overlayPadData because
// that export's signature is frozen: the core is dlopen()ed and can be updated
// independently of the JNI glue, so widening an existing export would make older
// glue call it with a garbage argument. Glue that predates _armsx3_overlayPadPressure
// simply never calls it and every button keeps its old digital behaviour.
//
// Indexed by press offset minus CELL_PAD_BTN_OFFSET_PRESS_RIGHT, so the array
// order is the one pad_types.h already defines (offsets 8..19, contiguous).
inline constexpr int PRESSURE_COUNT =
    CELL_PAD_BTN_OFFSET_PRESS_R2 - CELL_PAD_BTN_OFFSET_PRESS_RIGHT + 1;
static std::array<std::array<std::atomic<int>, PRESSURE_COUNT>,
                  CELL_PAD_MAX_PORT_NUM>
    g_virtual_pad_pressure;

// Digital button -> its press-value slot. The pairing is cellPad's own, from the
// switch that copies m_value into output.button[CELL_PAD_BTN_OFFSET_PRESS_*].
// Returns -1 for buttons the PS3 pad reports with no pressure (Select, Start,
// L3, R3 and the PS button).
static int pressure_index_for(u32 offset, u32 outKeyCode) {
  const auto slot = [](int press_offset) {
    return press_offset - CELL_PAD_BTN_OFFSET_PRESS_RIGHT;
  };

  if (offset == CELL_PAD_BTN_OFFSET_DIGITAL1) {
    switch (outKeyCode) {
    case CELL_PAD_CTRL_RIGHT: return slot(CELL_PAD_BTN_OFFSET_PRESS_RIGHT);
    case CELL_PAD_CTRL_LEFT:  return slot(CELL_PAD_BTN_OFFSET_PRESS_LEFT);
    case CELL_PAD_CTRL_UP:    return slot(CELL_PAD_BTN_OFFSET_PRESS_UP);
    case CELL_PAD_CTRL_DOWN:  return slot(CELL_PAD_BTN_OFFSET_PRESS_DOWN);
    default: return -1;
    }
  }

  if (offset == CELL_PAD_BTN_OFFSET_DIGITAL2) {
    switch (outKeyCode) {
    case CELL_PAD_CTRL_TRIANGLE: return slot(CELL_PAD_BTN_OFFSET_PRESS_TRIANGLE);
    case CELL_PAD_CTRL_CIRCLE:   return slot(CELL_PAD_BTN_OFFSET_PRESS_CIRCLE);
    case CELL_PAD_CTRL_CROSS:    return slot(CELL_PAD_BTN_OFFSET_PRESS_CROSS);
    case CELL_PAD_CTRL_SQUARE:   return slot(CELL_PAD_BTN_OFFSET_PRESS_SQUARE);
    case CELL_PAD_CTRL_L1:       return slot(CELL_PAD_BTN_OFFSET_PRESS_L1);
    case CELL_PAD_CTRL_R1:       return slot(CELL_PAD_BTN_OFFSET_PRESS_R1);
    case CELL_PAD_CTRL_L2:       return slot(CELL_PAD_BTN_OFFSET_PRESS_L2);
    case CELL_PAD_CTRL_R2:       return slot(CELL_PAD_BTN_OFFSET_PRESS_R2);
    default: return -1;
    }
  }

  return -1;
}

std::string g_input_config_override;
cfg_input_configurations g_cfg_input_configs;

LOG_CHANNEL(armsx3_android, "ANDROID");

#ifdef ARMSX3_PGO_GENERATE
#include <unistd.h>
#include <cstdio>

// PGO instrumentation support. Present only in a -DARMSX3_PGO=generate build.
//
// The profile runtime defaults to writing "default.profraw" relative to the
// process working directory, which on Android is / and is not writable, so an
// instrumented build otherwise plays a whole session and produces nothing.
// One file per process, named by pid, so several runs do not overwrite each other.
extern "C" void __llvm_profile_set_filename(const char*);
extern "C" int __llvm_profile_write_file(void);

static std::mutex g_pgo_mutex;
static std::string g_pgo_dir;

static void pgo_set_output_path()
{
    std::lock_guard lock(g_pgo_mutex);
    g_pgo_dir = g_android_cache_dir + "pgo";
    fs::create_path(g_pgo_dir);
    armsx3_android.success("PGO: writing profiles to %s/armsx3-%d.profraw", g_pgo_dir, ::getpid());
}

// Counters live in memory until the runtime writes them, and that normally
// happens at exit. This process is routinely killed rather than exited (the OOM
// killer took it repeatedly during this work), so waiting for exit loses the
// session. Flushed when the app is backgrounded instead, which is a point the
// user reaches deliberately and which happens before any kill, and every minute
// from a thread of its own, so a crash or a kill costs a minute at most.
//
// Every write goes to a fresh temporary file that then replaces the profile.
// Writing to the profile itself would add to it: the runtime opens it for
// appending ("ab" in compiler-rt's getFileObject) and truncates it only once,
// when the name is first set, so each write would append another snapshot of
// all the counters so far, and merging sums everything a file holds. Everything
// before the last write would count once per write. The mutex keeps the
// backgrounding flush and the timer off the file at the same time.
//
// The backgrounding flush runs on the UI thread, so it passes wait = false and
// skips its write when the timer's write is still going: a write that never
// finishes would otherwise freeze the screen as well.
static void pgo_flush(bool quiet = false, bool wait = true)
{
    std::unique_lock lock(g_pgo_mutex, std::defer_lock);

    if (wait)
    {
        lock.lock();
    }
    else if (!lock.try_lock())
    {
        armsx3_android.warning("PGO: a profile write is already running, skipped this one");
        return;
    }

    if (g_pgo_dir.empty())
    {
        return;
    }

    const std::string path = fmt::format("%s/armsx3-%d.profraw", g_pgo_dir, ::getpid());
    const std::string temp = path + ".tmp";

    ::unlink(temp.c_str());
    __llvm_profile_set_filename(temp.c_str());

    if (__llvm_profile_write_file() == 0 && ::rename(temp.c_str(), path.c_str()) == 0)
    {
        if (!quiet)
        {
            armsx3_android.success("PGO: profile written to %s", path);
        }
    }
    else
    {
        armsx3_android.error("PGO: failed to write profile %s", path);
    }
}

static void pgo_start_periodic_flush()
{
    static std::once_flag s_started;
    std::call_once(s_started, []
    {
        std::thread([]
        {
            while (true)
            {
                std::this_thread::sleep_for(std::chrono::minutes(1));
                pgo_flush(true);
            }
        }).detach();
    });
}
#endif

// Severity threshold for the logcat mirror. Defaults to warning: notice/trace still reach
// ARMSX3.log, they just stop costing a logd round trip each. Lower it at runtime when
// actively debugging on a device.
static std::atomic<int> g_logcat_min_level{static_cast<int>(logs::level::warning)};

// The reason the first game thread to die of a fatal error gave, until the app takes it
// (_armsx3_takeGameError). The game stops where it was when one does, and on screen that is a freeze
// with nothing said: one tester's "stuck at SPU compile" was a network thread killed for wanting
// RPCN, which only the log showed.
static std::mutex s_game_error_mutex;
static std::string s_game_error;

struct LogListener : logs::listener {
  LogListener() { logs::listener::add(this); }

  void log(u64 stamp, const logs::message &msg, std::string_view prefix,
           std::string_view text) override {
    int prio = 0;
    switch (static_cast<logs::level>(msg)) {
    case logs::level::always:
      prio = ANDROID_LOG_INFO;
      break;
    case logs::level::fatal:
      prio = ANDROID_LOG_FATAL;
      break;
    case logs::level::error:
      prio = ANDROID_LOG_ERROR;
      break;
    case logs::level::todo:
      prio = ANDROID_LOG_WARN;
      break;
    case logs::level::success:
      prio = ANDROID_LOG_INFO;
      break;
    case logs::level::warning:
      prio = ANDROID_LOG_WARN;
      break;
    case logs::level::notice:
      prio = ANDROID_LOG_DEBUG;
      break;
    case logs::level::trace:
      prio = ANDROID_LOG_VERBOSE;
      break;
    }

    if (static_cast<logs::level>(msg) == logs::level::fatal) {
      constexpr std::string_view died = "Thread terminated due to fatal error: ";
      if (text.starts_with(died)) {
        std::lock_guard lock(s_game_error_mutex);
        if (s_game_error.empty()) s_game_error.assign(text.substr(died.size()));
      }
    }

    // Mirroring EVERY message to logcat is not free: each one is a heap allocation plus a
    // SYNCHRONOUS IPC round trip to logd. A game that logs thousands of lines a second
    // (LittleBigPlanet 2 does) then spends real frame time inside logd -- measured on device
    // at 5-7 fps, which is why "silence all logs" appears to be a performance setting.
    //
    // It should not have to be. The FILE log is the artifact that gets attached to a bug
    // report; logcat is a live-debugging convenience for whoever is holding the device. So
    // mirror only what that person needs -- warnings and worse -- and let the rest go to the
    // file alone, which is buffered and cheap. Nothing is lost from ARMSX3.log.
    //
    // Severity is INVERTED in logs::level (always=0 .. trace=7), so '>' drops the noisy end.
    if (static_cast<int>(static_cast<logs::level>(msg)) >
        g_logcat_min_level.load(std::memory_order_relaxed)) {
      return;
    }

    // text is a string_view (upstream changed the listener signature) and string_view is not
    // guaranteed null-terminated, so it cannot go straight to a C API. Reuse a per-thread
    // buffer rather than allocating a fresh std::string for every line.
    thread_local std::string line;
    line.assign(text);
    __android_log_write(prio, "ARMSX3", line.c_str());
  }
} static g_androidLogListener;

// ---------------------------------------------------------------------------
// Save slot thumbnails.
//
// The most recently captured frame, downscaled, held until a save asks for it.
//
// It has to be cached rather than captured on demand. A save kills the VM, and the point
// where the state is known to be on disk is after_kill_callback, by which time there is no
// renderer left to ask for a picture. So the save requests a screenshot on its way in, this
// catches whatever the renderer produces, and the capture step writes it out afterwards.
//
// Stored small (long edge ~320px) because it is only ever drawn as a tile, and because the
// alternative is parking several megabytes of full-resolution frame per save.
// ---------------------------------------------------------------------------

// Owned by RSXThread.cpp. Setting it makes the next present hand its frame to
// GSFrameBase::take_screenshot.
extern atomic_t<bool> g_user_asked_for_screenshot;

// Owned by RSXThread.cpp. Setting it makes the next present write the Vulkan driver pipeline
// cache to disk; the generation counts completed writes.
extern atomic_t<bool> g_flush_pipeline_cache_requested;
extern atomic_t<u64> g_pipeline_cache_flush_generation;

// Set while _armsx3_pause() is on its way into a pause, which the cache write below can stretch
// to over half a second, so the surface-loss worker does not take that pause for its own.
static std::atomic<bool> g_app_pause_in_flight;

// The driver pipeline cache is otherwise only written when the renderer is destroyed, which a
// process killed while in the background (swiped away from recents, reclaimed for memory) never
// reaches: every pipeline compiled in that session then has to be compiled again next time,
// which is stutter. Ask the running renderer to write it at its next flip, before pausing, and
// wait a bounded time for it. Not serviced in time, the request stays armed for the next flip.
// Vulkan only: no other renderer services the request. Contributed by k1r4ct (PR #220).
static void flush_pipeline_cache_before_pause(int max_wait_ms) {
  if (!Emu.IsRunning() || g_cfg.video.renderer != video_renderer::vulkan) {
    return;
  }

  const u64 before = g_pipeline_cache_flush_generation;
  g_flush_pipeline_cache_requested = true;

  for (int waited = 0; waited < max_wait_ms && g_pipeline_cache_flush_generation == before;
       waited += 5) {
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
  }
}

static constexpr u32 kThumbMaxEdge = 320;

// How long a save waits for the renderer to hand over a frame for the slot preview. Two
// frames at 30fps plus slack: long enough that a drawing game always lands one, short enough
// that a game which is not drawing does not visibly delay the save.
static constexpr int kThumbWaitMs = 250;

// The same wait, on the way into a pause. Shorter because it sits between the user's tap and
// the menu appearing, and a missed preview costs a picture where a longer hitch costs every
// pause. Four frames at 30fps.
static constexpr int kPauseThumbWaitMs = 140;

static shared_mutex g_thumb_mutex;
static std::vector<u8> g_thumb_rgba; // tightly packed RGBA8
static u32 g_thumb_width = 0;
static u32 g_thumb_height = 0;

// Bumped every time a frame lands. The save path waits on this rather than assuming one
// arrived, because asking for a screenshot only marks the NEXT rendered frame and the kill
// that follows can beat it there.
static atomic_t<u64> g_thumb_generation{0};

static void armsx3_store_thumbnail(const std::vector<u8> &src, u32 width,
                                   u32 height, bool is_bgra) {
  if (src.empty() || width == 0 || height == 0 ||
      src.size() < static_cast<usz>(width) * height * 4) {
    return;
  }

  // Integer step nearest-neighbour. Point sampling is more than enough at tile size, and it
  // reads only the pixels it keeps rather than walking the whole frame.
  const u32 step = std::max<u32>(1, (std::max(width, height) + kThumbMaxEdge - 1) / kThumbMaxEdge);
  const u32 out_w = std::max<u32>(1, width / step);
  const u32 out_h = std::max<u32>(1, height / step);

  std::vector<u8> out(static_cast<usz>(out_w) * out_h * 4);

  for (u32 y = 0; y < out_h; y++) {
    const u8 *row = src.data() + static_cast<usz>(y) * step * width * 4;
    u8 *dst = out.data() + static_cast<usz>(y) * out_w * 4;

    for (u32 x = 0; x < out_w; x++) {
      const u8 *px = row + static_cast<usz>(x) * step * 4;

      // Normalised to RGBA here so the Kotlin side never has to care which backend or
      // surface format produced the frame.
      dst[0] = is_bgra ? px[2] : px[0];
      dst[1] = px[1];
      dst[2] = is_bgra ? px[0] : px[2];
      dst[3] = 0xff; // the frame's alpha is not meaningful for a preview
      dst += 4;
    }
  }

  {
    std::lock_guard lock(g_thumb_mutex);
    g_thumb_rgba = std::move(out);
    g_thumb_width = out_w;
    g_thumb_height = out_h;
  }

  g_thumb_generation++;
}

// "AX3T", u32 width, u32 height, then width*height RGBA8. A private format on purpose:
// encoding a PNG here would mean a compressor in the core for a picture that is decoded
// two centimetres away by code that can build a Bitmap from raw pixels directly.
static bool armsx3_write_thumbnail(const std::string &path) {
  std::lock_guard lock(g_thumb_mutex);

  if (g_thumb_rgba.empty()) {
    return false;
  }

  fs::file out(path, fs::rewrite);

  if (!out) {
    return false;
  }

  const u32 header[2] = {g_thumb_width, g_thumb_height};
  out.write("AX3T", 4);
  out.write(header, sizeof(header));
  out.write(g_thumb_rgba.data(), g_thumb_rgba.size());
  return true;
}

// The last frame handed over, at its own size, for a screenshot: the slot preview above is cut
// down to tile size. Moved in rather than copied, and only turned into RGBA when written out.
static shared_mutex g_frame_mutex;
static std::vector<u8> g_frame_pixels;
static u32 g_frame_width = 0;
static u32 g_frame_height = 0;
static bool g_frame_bgra = false;
static atomic_t<u64> g_frame_generation{0};

// How long a screenshot waits for a running game's next frame. Nothing is waiting on the picture
// but the user, so this can be generous next to the save path's wait.
static constexpr int kShotWaitMs = 1000;

static void armsx3_keep_frame(std::vector<u8> &&src, u32 width, u32 height, bool is_bgra) {
  if (width == 0 || height == 0 || src.size() < static_cast<usz>(width) * height * 4) {
    return;
  }

  {
    std::lock_guard lock(g_frame_mutex);
    g_frame_pixels = std::move(src);
    g_frame_width = width;
    g_frame_height = height;
    g_frame_bgra = is_bgra;
  }

  g_frame_generation++;
}

// The kept frame as "AX3T" like a slot preview, at full size, for the app to make a PNG of.
static bool armsx3_write_frame(const std::string &path) {
  std::lock_guard lock(g_frame_mutex);

  if (g_frame_pixels.empty()) {
    return false;
  }

  const usz count = static_cast<usz>(g_frame_width) * g_frame_height;
  std::vector<u8> rgba(count * 4);
  const u8 *src = g_frame_pixels.data();
  u8 *dst = rgba.data();

  for (usz i = 0; i < count; i++, src += 4, dst += 4) {
    dst[0] = g_frame_bgra ? src[2] : src[0];
    dst[1] = src[1];
    dst[2] = g_frame_bgra ? src[0] : src[2];
    dst[3] = 0xff;
  }

  fs::file out(path, fs::rewrite);

  if (!out) {
    return false;
  }

  const u32 header[2] = {g_frame_width, g_frame_height};
  out.write("AX3T", 4);
  out.write(header, sizeof(header));
  out.write(rgba.data(), rgba.size());
  return true;
}

// Every frame the game has presented (GraphicsFrame::flip), the frames RPCS3's performance overlay
// counts for its framerate. Only ever counts up: the app takes the frames between two of its own
// readings over the time between them, as the overlay does, for the second screen's FPS.
static std::atomic<u64> g_presented_frames{0};

// Whether the frame being presented is the game's own (RSXDisplayEngine.cpp)
extern atomic_t<bool> g_rsx_presenting_guest_frame;

struct GraphicsFrame : GSFrameBase {
  mutable ANativeWindow *activeNativeWindow = nullptr;
  mutable int width = 0;
  mutable int height = 0;

  ~GraphicsFrame() {
    if (activeNativeWindow != nullptr) {
      ANativeWindow_release(activeNativeWindow);
    }
  }

  ANativeWindow *getNativeWindow() const {
    ANativeWindow *result;

    // Waiting here is normal for a moment at boot -- the RSX thread usually starts before the
    // SurfaceView has been laid out. Waiting here FOREVER is not, and used to be completely
    // silent: surfaceChanged is a one-shot, so a single missed delivery parked this loop for the
    // rest of the session. The symptom was a black game area at 0% CPU with the log stopping dead
    // just after Vulkan device creation and nothing at all to say why. Say so instead.
    u32 waited_ms = 0;
    u32 next_report_ms = 3000;

    while ((result = g_native_window.load()) == nullptr) [[unlikely]] {
      if (Emu.IsStopped()) {
        return activeNativeWindow;
      }

      // Out of sight the surface is gone on purpose and comes back with the app, so wait in
      // longer steps and say nothing: this line every 3 s kept the log writer busy for as long
      // as the device stayed locked (#196).
      const u32 step_ms = g_android_app_backgrounded ? 250 : 100;
      std::this_thread::sleep_for(std::chrono::milliseconds(step_ms));
      waited_ms += step_ms;

      if (waited_ms >= next_report_ms) {
        next_report_ms = waited_ms + 3000;

        if (!g_android_app_backgrounded) {
          armsx3_android.error("Still waiting for a Surface after %u ms -- the renderer cannot start "
                              "until surfaceChanged reaches native.", waited_ms);
        }
      }
    }

    if (result != activeNativeWindow) [[unlikely]] {
      ANativeWindow_acquire(result);

      if (activeNativeWindow != nullptr) {
        ANativeWindow_release(activeNativeWindow);
      }

      activeNativeWindow = result;
    }

    // Fallback size only, for the window we have never been told a size for. The real
    // one arrives through surfaceChanged; see client_width().
    width = ANativeWindow_getWidth(result);
    height = ANativeWindow_getHeight(result);

    return result;
  }

  void close() override {}
  void reset() override {}

  // Whichever renderer is configured right now, not the one this frame was made for: the frame is
  // not tied to a backend. Vulkan only takes handle(), and the GL hooks below check the setting
  // when they run. Answering this way makes a renderer swap reuse the frame through reset()
  // instead of asking for a replacement, which Android has no second window to provide.
  video_renderer renderer() const override { return g_cfg.video.renderer; }
  bool shown() override { return true; }
  void hide() override {}
  void show() override {}
  void toggle_fullscreen() override {}

  // The Vulkan backend never touches these - it takes handle() and builds its
  // own surface and swapchain. The OpenGL backend does the opposite: it expects
  // the frame to own the context entirely (GLGSRender::on_init_thread calls
  // make_context, then set_current, and GLPresent calls flip). So all four are
  // real on the GL path and inert on the VK one.
  //
  // Sharing matters here. GLGSRender asks for one extra context per async
  // shader-compiler thread and every one of them has to share objects with the
  // primary, so the first context created is remembered and handed to
  // gl::es::create_context as the share group for all the rest.
  mutable void *primaryGlContext = nullptr;

  // RSX_GLES is a COMPILE-time flag: it says this build contains the GL backend,
  // not that the GL backend is the one running. Gating on it alone made every
  // hook below fire on Vulkan boots too, because GSRender::on_init_thread calls
  // make_context()/set_current() for whichever renderer is active.
  //
  // That was not harmless. set_current() runs eglCreateWindowSurface on the same
  // ANativeWindow the Vulkan swapchain already owns, and a native window can only
  // be connected to one consumer at a time -- so every Vulkan boot logged a fatal
  // "eglCreateWindowSurface failed (0x3003)" (EGL_BAD_ALLOC) and left a stray GLES
  // context behind.
  static bool usingGlRenderer() {
    return g_cfg.video.renderer == video_renderer::opengl;
  }

  void delete_context(draw_context_t ctx) override {
#ifdef RSX_GLES
    // By the context, not the setting. A swap from GL to Vulkan changes the setting before the
    // GL backend tears down, and skipping this left its EGL surface connected to the window, where
    // Vulkan cannot attach a swapchain. On a Vulkan boot ctx is null: make_context never made one.
    if (!ctx) {
      return;
    }

    if (ctx == primaryGlContext) {
      primaryGlContext = nullptr;
    }

    gl::es::destroy_context(ctx);
#endif
  }

  draw_context_t make_context() override {
#ifdef RSX_GLES
    if (!usingGlRenderer()) {
      return nullptr;
    }

    void *ctx = gl::es::create_context(getNativeWindow(), primaryGlContext);
    if (ctx != nullptr && primaryGlContext == nullptr) {
      primaryGlContext = ctx;
    }

    return ctx;
#else
    return nullptr;
#endif
  }

  void set_current(draw_context_t ctx) override {
#ifdef RSX_GLES
    if (!usingGlRenderer()) {
      return;
    }

    // The window only for the primary context, which the render thread presents with. The others
    // belong to shader-compiler threads, and a window surface cannot be current on two threads.
    gl::es::make_current(ctx, ctx == primaryGlContext ? getNativeWindow() : nullptr);
#endif
  }

  void flip(draw_context_t ctx, bool skip_frame = false) override {
    // Count frames here, because nothing else does.
    //
    // The overlay draws a framerate and testers send LOGS, so the one number a performance
    // report turns on has never been in one, ours or theirs. Across two Guitar Hero logs from
    // a reporter and three of our own, every match for "fps" is the window title format string
    // in the config dump or a coincidental substring in an SPU function hash.
    //
    // flip() is the guest's own present, so this is the rate the GAME is achieving, which is
    // the question. Guitar Hero 5 (#120) desyncs with the audio getting ahead while the notes
    // lag, and healthy audio plus a slow guest is exactly that shape; the audio side is already
    // visible in the buffer line and looks fine, so the guest rate is the missing half.
    //
    // The range goes with the average because a title holding 60 and one averaging 60 by
    // alternating 50 and 70 are different problems, and for a rhythm game very different ones.
    // Popups and overlays present the last picture again to animate: not the game's frames either.
    if (g_rsx_presenting_guest_frame.observe()) {
      const u64 now = get_system_time();

      m_frames_since_log++;
      // While the game is paused (the in-game menu, the sidebar) the core keeps presenting the
      // last frame and the overlay, which are not the game's frames: counting them made the FPS
      // jump while nothing ran.
      if (!Emu.IsPaused()) {
        g_presented_frames.fetch_add(1, std::memory_order_relaxed);
      }

      if (!m_fps_window_start) {
        m_fps_window_start = now;
      } else if (now - m_fps_window_start >= 5'000'000) {
        const double secs = (now - m_fps_window_start) / 1'000'000.0;
        const double fps = m_frames_since_log / secs;

        // warning, so Android's logcat sink keeps it.
        armsx3_android.warning("Framerate: %.1f fps (%u frames in %.1fs)", fps,
                              m_frames_since_log, secs);

        m_fps_window_start = now;
        m_frames_since_log = 0;
      }
    }

#ifdef RSX_GLES
    if (!usingGlRenderer()) {
      return;
    }

    // Android replaces the window under a running game (rotation, a trip to the background). The
    // surface follows it here, at the flip, the way the Vulkan backend rebuilds its swapchain.
    // A null ctx is the shader-loading dialog's flip, which presents with whatever is current.
    if (ctx && !gl::es::present_window(ctx, getNativeWindow(), display_epoch())) {
      return;
    }

    if (!skip_frame) {
      gl::es::swap_buffers();
    }
#endif
  }

private:
  u64 m_fps_window_start = 0;
  u32 m_frames_since_log = 0;

public:
  // These two drive the resize check in VKGSRender::present_frame, so a stale value here does not
  // make the picture late, it makes it wrong: the swapchain keeps the extent it had and
  // the present framebuffer is built to match, whatever shape the window is now.
  //
  // Take the size Android reported for the surface. Falling back to the window is for the
  // window that has arrived but not yet been measured, which only happens before the first
  // surfaceChanged.
  int client_width() override {
    if (const u64 packed = g_native_window_size.load()) {
      return static_cast<int>(packed >> 32);
    }

    getNativeWindow();
    return width;
  }
  int client_height() override {
    if (const u64 packed = g_native_window_size.load()) {
      return static_cast<int>(packed & 0xffffffffu);
    }

    getNativeWindow();
    return height;
  }
  f64 client_display_rate() override { return 30.f; }
  bool has_alpha() override {
    return ANativeWindow_getFormat(getNativeWindow()) ==
           WINDOW_FORMAT_RGBA_8888;
  }

  display_handle_t handle() const override { return getNativeWindow(); }

  u64 display_epoch() const override { return g_native_window_epoch.load(); }

  // The recording hook, as the Qt gs_frame forwards it. Its only user here is remote play
  // (remote_play.cpp); with nothing recording, can_consume_frame stays false.
  bool can_consume_frame() const override {
    return g_fxo->get<utils::video_provider>().can_consume_frame();
  }

  // Upstream takes the buffer by rvalue ref (it moves it); the earlier fork's lvalue-ref
  // signature no longer overrides, which left GraphicsFrame abstract.
  void present_frame(std::vector<u8> &&data, u32 pitch, u32 width, u32 height,
                     bool is_bgra) const override {
    g_fxo->get<utils::video_provider>().present_frame(std::move(data), pitch, width,
                                                      height, is_bgra);
  }
  // Save slot thumbnails. RPCS3 already renders and hands over the finished frame here
  // whenever a screenshot is requested; this used to drop it, which is why the slot picker
  // had nothing to show. Kept as the most recent frame rather than written straight out:
  // the save that wants it happens later, after the VM has been killed, and there is no
  // frame to ask for by then.
  void take_screenshot(std::vector<u8> &&sshot_data, u32 sshot_width,
                       u32 sshot_height, bool is_bgra) override {
    armsx3_store_thumbnail(sshot_data, sshot_width, sshot_height, is_bgra);
    armsx3_keep_frame(std::move(sshot_data), sshot_width, sshot_height, is_bgra);
  }
  // Added upstream after the earlier fork split off. Never called here: the only caller is the Qt
  // gs_frame, and rpcs3qt is not built for Android. Framerate is counted in flip() instead.
  void update_title(double fps = 0.0) override {}
};

void jit_announce(uptr, usz, std::string_view);

[[noreturn]] void report_fatal_error(std::string_view _text,
                                     bool is_html = false,
                                     bool include_help_text = true) {
  std::string buf;

  buf = std::string(_text);

  // Check if thread id is in string
  if (_text.find("\nThread id = "sv) == umax && !thread_ctrl::is_main()) {
    // Append thread id if it isn't already, except on main thread
    fmt::append(buf, "\n\nThread id = %u.", thread_ctrl::get_tid());
  }

  if (!g_tls_serialize_name.empty()) {
    fmt::append(buf, "\nSerialized Object: %s", g_tls_serialize_name);
  }

  const system_state state = Emu.GetStatus(false);

  if (state == system_state::stopped) {
    fmt::append(buf, "\nEmulation is stopped");
  } else {
    const std::string &name = Emu.GetTitleAndTitleID();
    fmt::append(buf, "\nTitle: \"%s\" (emulation is %s)",
                name.empty() ? "N/A" : name.data(),
                state == system_state::stopping ? "stopping" : "running");
  }

  fmt::append(buf, "\nBuild: \"%s\"", rpcs3::get_verbose_version());
  fmt::append(buf, "\nDate: \"%s\"", std::chrono::system_clock::now());

  __android_log_write(ANDROID_LOG_FATAL, "RPCS3", buf.c_str());

  jit_announce(0, 0, "");
  utils::trap();
  std::abort();
  std::terminate();
}

void qt_events_aware_op(int repeat_duration_ms,
                        std::function<bool()> wrapped_op) {
  /// ?????
}

static std::string unwrap(JNIEnv *env, jstring string) {
  auto resultBuffer = env->GetStringUTFChars(string, nullptr);
  std::string result(resultBuffer);
  env->ReleaseStringUTFChars(string, resultBuffer);
  return result;
}
static jstring wrap(JNIEnv *env, const std::string &string) {
  return env->NewStringUTF(string.c_str());
}
static jstring wrap(JNIEnv *env, const char *string) {
  return env->NewStringUTF(string);
}

static std::string fix_dir_path(std::string string) {
  if (!string.empty() && !string.ends_with('/')) {
    string += '/';
  }

  return string;
}

enum class FileType {
  Unknown,
  Pup,
  Pkg,
  Edat,
  Rap,
  Iso,
};

static FileType getFileType(const fs::file &file) {
  file.seek(0);
  if (PUPHeader pupHeader; file.read(pupHeader)) {
    if (pupHeader.magic == "SCEUF\0\0\0"_u64) {
      return FileType::Pup;
    }
  }

  file.seek(0);
  if (PKGHeader pkgHeader; file.read(pkgHeader)) {
    if (pkgHeader.pkg_magic == std::bit_cast<le_t<u32>>("\x7FPKG"_u32)) {
      return FileType::Pkg;
    }
  }

  file.seek(0);
  if (NPD_HEADER npdHeader; file.read(npdHeader)) {
    if (npdHeader.magic == "NPD\0"_u32) {
      return FileType::Edat;
    }
  }

  if (file.size() == 16) {
    return FileType::Rap;
  }

  if (iso_dev::open(std::make_unique<file_view_block_dev>(file))) {
    return FileType::Iso;
  }

  return FileType::Unknown;
}

#define MAKE_STRING(id, x) [int(localized_string_id::id)] = {x, U##x}

static std::pair<std::string, std::u32string> g_strings[] = {
    MAKE_STRING(INVALID, "Invalid"),
    MAKE_STRING(RSX_OVERLAYS_SPINNER_NO_TEXT, ""),
    MAKE_STRING(RSX_OVERLAYS_TROPHY_BRONZE,
                "You have earned a bronze trophy.\n%0"),
    MAKE_STRING(RSX_OVERLAYS_TROPHY_SILVER,
                "You have earned a silver trophy.\n%0"),
    MAKE_STRING(RSX_OVERLAYS_TROPHY_GOLD, "You have earned a gold trophy.\n%0"),
    MAKE_STRING(RSX_OVERLAYS_TROPHY_PLATINUM,
                "You have earned a platinum trophy.\n%0"),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SHADERS, "Compiling shaders"),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SHADERS_TITLE, "Shader Compilation"),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SHADERS_VULKAN, "Building base variant %0..."),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SHADERS_OPENGL_BUILD, "Building variant %0..."),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SHADERS_OPENGL_LINK, "Linking variant %0..."),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_PPU_MODULES, "Compiling PPU Modules"),
    MAKE_STRING(RSX_OVERLAYS_COMPILING_SPU_CODE, "Compiling SPU Code"),
    MAKE_STRING(RSX_OVERLAYS_MSG_DIALOG_YES, "Yes"),
    MAKE_STRING(RSX_OVERLAYS_MSG_DIALOG_NO, "No"),
    MAKE_STRING(RSX_OVERLAYS_MSG_DIALOG_CANCEL, "Back"),
    MAKE_STRING(RSX_OVERLAYS_MSG_DIALOG_OK, "OK"),
    MAKE_STRING(RSX_OVERLAYS_SAVE_DIALOG_TITLE, "Save Dialog"),
    MAKE_STRING(RSX_OVERLAYS_SAVE_DIALOG_DELETE, "Delete Save"),
    MAKE_STRING(RSX_OVERLAYS_SAVE_DIALOG_LOAD, "Load Save"),
    MAKE_STRING(RSX_OVERLAYS_SAVE_DIALOG_SAVE, "Save"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_ACCEPT, "Enter"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_CANCEL, "Back"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_SPACE, "Space"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_BACKSPACE, "Backspace"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_SHIFT, "Shift"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_ENTER_TEXT, "[Enter Text]"),
    MAKE_STRING(RSX_OVERLAYS_OSK_DIALOG_ENTER_PASSWORD, "[Enter Password]"),
    MAKE_STRING(RSX_OVERLAYS_MEDIA_DIALOG_TITLE, "Select media"),
    MAKE_STRING(RSX_OVERLAYS_MEDIA_DIALOG_TITLE_PHOTO_IMPORT,
                "Select photo to import"),
    MAKE_STRING(RSX_OVERLAYS_MEDIA_DIALOG_EMPTY, "No media found."),
    MAKE_STRING(RSX_OVERLAYS_LIST_SELECT, "Enter"),
    MAKE_STRING(RSX_OVERLAYS_LIST_CANCEL, "Back"),
    MAKE_STRING(RSX_OVERLAYS_LIST_DENY, "Deny"),
    MAKE_STRING(RSX_OVERLAYS_PRESSURE_INTENSITY_TOGGLED_OFF,
                "Pressure intensity mode of player %0 disabled"),
    MAKE_STRING(RSX_OVERLAYS_PRESSURE_INTENSITY_TOGGLED_ON,
                "Pressure intensity mode of player %0 enabled"),
    MAKE_STRING(RSX_OVERLAYS_ANALOG_LIMITER_TOGGLED_OFF,
                "Analog limiter of player %0 disabled"),
    MAKE_STRING(RSX_OVERLAYS_ANALOG_LIMITER_TOGGLED_ON,
                "Analog limiter of player %0 enabled"),
    MAKE_STRING(RSX_OVERLAYS_MOUSE_AND_KEYBOARD_EMULATED,
                "Mouse and keyboard are now used as emulated devices."),
    MAKE_STRING(RSX_OVERLAYS_MOUSE_AND_KEYBOARD_PAD,
                "Mouse and keyboard are now used as pad."),
    MAKE_STRING(
        CELL_GAME_ERROR_BROKEN_GAMEDATA,
        "ERROR: Game data is corrupted. The application will continue."),
    MAKE_STRING(
        CELL_GAME_ERROR_BROKEN_HDDGAME,
        "ERROR: HDD boot game is corrupted. The application will continue."),
    MAKE_STRING(
        CELL_GAME_ERROR_BROKEN_EXIT_GAMEDATA,
        "ERROR: Game data is corrupted. The application will be terminated."),
    MAKE_STRING(CELL_GAME_ERROR_BROKEN_EXIT_HDDGAME,
                "ERROR: HDD boot game is corrupted. The application will be "
                "terminated."),
    MAKE_STRING(CELL_GAME_ERROR_NOSPACE,
                "ERROR: Not enough available space. The application will "
                "continue.\nSpace needed: %0 KB"),
    MAKE_STRING(CELL_GAME_ERROR_NOSPACE_EXIT,
                "ERROR: Not enough available space. The application will be "
                "terminated.\nSpace needed: %0 KB"),
    MAKE_STRING(CELL_GAME_ERROR_DIR_NAME, "Directory name: %0"),
    MAKE_STRING(CELL_GAME_DATA_EXIT_BROKEN,
                "There has been an error!\n\nPlease remove the game data for "
                "this title."),
    MAKE_STRING(
        CELL_HDD_GAME_EXIT_BROKEN,
        "There has been an error!\n\nPlease reinstall the HDD boot game."),
    MAKE_STRING(
        CELL_HDD_GAME_CHECK_NOSPACE,
        "Not enough space to create HDD boot game.\nSpace Needed: %0 KB"),
    MAKE_STRING(CELL_HDD_GAME_CHECK_BROKEN, "HDD boot game %0 is corrupt!"),
    MAKE_STRING(CELL_HDD_GAME_CHECK_NODATA,
                "HDD boot game %0 could not be found!"),
    MAKE_STRING(CELL_HDD_GAME_CHECK_INVALID, "Error: %0"),
    MAKE_STRING(CELL_GAMEDATA_CHECK_NOSPACE,
                "Not enough space to create game data.\nSpace Needed: %0 KB"),
    MAKE_STRING(CELL_GAMEDATA_CHECK_BROKEN, "The game data in %0 is corrupt!"),
    MAKE_STRING(CELL_GAMEDATA_CHECK_NODATA,
                "The game data in %0 could not be found!"),
    MAKE_STRING(CELL_GAMEDATA_CHECK_INVALID, "Error: %0"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_DEFAULT, "An error has occurred.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010001,
                "The resource is temporarily unavailable.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010002,
                "Invalid argument or flag.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010003,
                "The feature is not yet implemented.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010004,
                "Memory allocation failed.\n(%0)"),
    MAKE_STRING(
        CELL_MSG_DIALOG_ERROR_80010005,
        "The resource with the specified identifier does not exist.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010006,
                "The file does not exist.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010007,
                "The file is in an unrecognized format / The file is not a "
                "valid ELF file.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010008,
                "Resource deadlock is avoided.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010009,
                "Operation not permitted.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001000A,
                "The device or resource is busy.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001000B,
                "The operation is timed out.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001000C,
                "The operation is aborted.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001000D, "Invalid memory access.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001000F,
                "State of the target thread is invalid.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010010, "Alignment is invalid.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010011,
                "Shortage of the kernel resources.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010012,
                "The file is a directory.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010013, "Operation cancelled.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010014, "Entry already exists.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010015,
                "Port is already connected.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010016, "Port is not connected.\n(%0)"),
    MAKE_STRING(
        CELL_MSG_DIALOG_ERROR_80010017,
        "Failure in authorizing SELF. Program authentication fail.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010018, "The file is not MSELF.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010019, "System version error.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001A,
                "Fatal system error occurred while authorizing SELF. SELF auth "
                "failure.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001B, "Math domain violation.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001C, "Math range violation.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001D,
                "Illegal multi-byte sequence in input.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001E, "File position error.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001001F,
                "Syscall was interrupted.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010020, "File too large.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010021, "Too many links.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010022, "File table overflow.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010023,
                "No space left on device.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010024, "Not a TTY.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010025, "Broken pipe.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010026, "Read-only filesystem.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010027, "Illegal seek.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010028, "Arg list too long.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010029, "Access violation.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002A,
                "Invalid file descriptor.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002B,
                "Filesystem mounting failed.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002C, "Too many files open.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002D, "No device.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002E, "Not a directory.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001002F, "No such device or IO.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010030,
                "Cross-device link error.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010031, "Bad Message.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010032, "In progress.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010033, "Message size error.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010034, "Name too long.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010035, "No lock.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010036, "Not empty.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010037, "Not supported.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010038,
                "File-system specific error.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_80010039, "Overflow occurred.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001003A,
                "Filesystem not mounted.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001003B, "Not SData.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001003C,
                "Incorrect version in sys_load_param.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001003D, "Pointer is null.\n(%0)"),
    MAKE_STRING(CELL_MSG_DIALOG_ERROR_8001003E, "Pointer is null.\n(%0)"),
    MAKE_STRING(CELL_OSK_DIALOG_TITLE, "On Screen Keyboard"),
    MAKE_STRING(
        CELL_OSK_DIALOG_BUSY,
        "The Home Menu can't be opened while the On Screen Keyboard is busy!"),
    MAKE_STRING(CELL_SAVEDATA_CB_BROKEN, "Error - Save data corrupted"),
    MAKE_STRING(CELL_SAVEDATA_CB_FAILURE, "Error - Failed to save or load"),
    MAKE_STRING(CELL_SAVEDATA_CB_NO_DATA, "Error - Save data cannot be found"),
    MAKE_STRING(CELL_SAVEDATA_CB_NO_SPACE,
                "Error - Insufficient free space\n\nSpace needed: %0 KB"),
    MAKE_STRING(CELL_SAVEDATA_NO_DATA, "There is no saved data."),
    MAKE_STRING(CELL_SAVEDATA_NEW_SAVED_DATA_TITLE, "New Saved Data"),
    MAKE_STRING(CELL_SAVEDATA_NEW_SAVED_DATA_SUB_TITLE,
                "Select to create a new entry"),
    MAKE_STRING(CELL_SAVEDATA_SAVE_CONFIRMATION,
                "Do you want to save this data?"),
    MAKE_STRING(CELL_SAVEDATA_SAVE, "Do you want to save this data?\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_DELETE_CONFIRMATION,
                "Do you really want to delete this data?\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_DELETE_SUCCESS,
                "Successfully removed data!\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_DELETE, "Delete this data?\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_LOAD, "Load this data?\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_OVERWRITE,
                "Do you want to overwrite the saved data?\n\n%0"),
    MAKE_STRING(CELL_SAVEDATA_AUTOSAVE, "Saving..."),
    MAKE_STRING(CELL_SAVEDATA_AUTOLOAD, "Loading..."),
    MAKE_STRING(CELL_CROSS_CONTROLLER_MSG,
                "Start [%0] on the PS Vita system.\nIf you have not installed "
                "[%0], go to [Remote Play] on the PS Vita system and start "
                "[Cross-Controller] from the LiveArea™ screen."),
    MAKE_STRING(
        CELL_CROSS_CONTROLLER_FW_MSG,
        "If your system software version on the PS Vita system is earlier than "
        "1.80, you must update the system software to the latest version."),
    MAKE_STRING(CELL_NP_RECVMESSAGE_DIALOG_TITLE, "Select Message"),
    MAKE_STRING(CELL_NP_RECVMESSAGE_DIALOG_TITLE_INVITE, "Select Invite"),
    MAKE_STRING(CELL_NP_RECVMESSAGE_DIALOG_TITLE_ADD_FRIEND, "Add Friend"),
    MAKE_STRING(CELL_NP_RECVMESSAGE_DIALOG_FROM, "From:"),
    MAKE_STRING(CELL_NP_RECVMESSAGE_DIALOG_SUBJECT, "Subject:"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_TITLE, "Select Message To Send"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_TITLE_INVITE, "Send Invite"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_TITLE_ADD_FRIEND, "Add Friend"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_CONFIRMATION,
                "Send message to %0 ?\n\nSubject:"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_CONFIRMATION_INVITE,
                "Send invite to %0 ?\n\nSubject:"),
    MAKE_STRING(CELL_NP_SENDMESSAGE_DIALOG_CONFIRMATION_ADD_FRIEND,
                "Send friend request to %0 ?\n\nSubject:"),
    MAKE_STRING(CELL_NP_MESSAGE_INVITE_RECEIVED, "Received an invite from %0"),
    MAKE_STRING(CELL_NP_MESSAGE_OTHER_RECEIVED, "Received a message from %0"),
    MAKE_STRING(RECORDING_ABORTED, "Recording aborted!"),
    MAKE_STRING(RPCN_NO_ERROR, "RPCN: No Error"),
    MAKE_STRING(RPCN_ERROR_INVALID_INPUT,
                "RPCN: Invalid Input (Wrong Host/Port)"),
    MAKE_STRING(RPCN_ERROR_WOLFSSL, "RPCN Connection Error: WolfSSL Error"),
    MAKE_STRING(RPCN_ERROR_RESOLVE, "RPCN Connection Error: Resolve Error"),
    MAKE_STRING(RPCN_ERROR_BINDING,
                "RPCN Connection Error: Failed to bind to given binding IP"),
    MAKE_STRING(RPCN_ERROR_CONNECT, "RPCN Connection Error"),
    MAKE_STRING(RPCN_ERROR_LOGIN_ERROR,
                "RPCN Login Error: Identification Error"),
    MAKE_STRING(RPCN_ERROR_ALREADY_LOGGED,
                "RPCN Login Error: User Already Logged In"),
    MAKE_STRING(RPCN_ERROR_INVALID_LOGIN, "RPCN Login Error: Invalid Username"),
    MAKE_STRING(RPCN_ERROR_INVALID_PASSWORD,
                "RPCN Login Error: Invalid Password"),
    MAKE_STRING(RPCN_ERROR_INVALID_TOKEN, "RPCN Login Error: Invalid Token"),
    MAKE_STRING(RPCN_ERROR_INVALID_PROTOCOL_VERSION,
                "RPCN Misc Error: Protocol Version Error (outdated RPCS3?)"),
    MAKE_STRING(RPCN_ERROR_UNKNOWN, "RPCN: Unknown Error"),
    MAKE_STRING(RPCN_SUCCESS_LOGGED_ON, "Successfully logged on RPCN!"),
    MAKE_STRING(RPCN_FRIEND_REQUEST_RECEIVED,
                "RPCN: Received friend request: %0"),
    MAKE_STRING(RPCN_FRIEND_ADDED, "RPCN: Friend added: %0"),
    MAKE_STRING(RPCN_FRIEND_LOST, "RPCN: Friend removed: %0"),
    MAKE_STRING(RPCN_FRIEND_LOGGED_IN, "RPCN: %0 logged in"),
    MAKE_STRING(RPCN_FRIEND_LOGGED_OUT, "RPCN: %0 logged out"),
    MAKE_STRING(HOME_MENU_TITLE, "Home Menu"),
    MAKE_STRING(HOME_MENU_EXIT_GAME, "Exit Game"),
    MAKE_STRING(HOME_MENU_RESTART, "Restart Game"),
    MAKE_STRING(HOME_MENU_RESUME, "Resume Game"),
    MAKE_STRING(HOME_MENU_FRIENDS, "Friends"),
    MAKE_STRING(HOME_MENU_FRIENDS_REQUESTS, "Pending Friend Requests"),
    MAKE_STRING(HOME_MENU_FRIENDS_GAME_INVITES, "Game Invitations"),
    MAKE_STRING(HOME_MENU_FRIENDS_BLOCKED, "Blocked Users"),
    MAKE_STRING(HOME_MENU_FRIENDS_STATUS_ONLINE, "Online"),
    MAKE_STRING(HOME_MENU_FRIENDS_STATUS_OFFLINE, "Offline"),
    MAKE_STRING(HOME_MENU_FRIENDS_STATUS_BLOCKED, "Blocked"),
    MAKE_STRING(HOME_MENU_FRIENDS_REQUEST_SENT, "You sent a friend request"),
    MAKE_STRING(HOME_MENU_FRIENDS_REQUEST_RECEIVED,
                "Sent you a friend request"),
    MAKE_STRING(HOME_MENU_FRIENDS_BLOCK_USER_MSG, "Block this user?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_UNBLOCK_USER_MSG, "Unblock this user?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_REMOVE_USER_MSG, "Remove this user?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_ACCEPT_REQUEST_MSG, "Accept Request?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_CANCEL_REQUEST_MSG, "Cancel Request?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_REJECT_REQUEST_MSG, "Reject Request?\n\n%0"),
    MAKE_STRING(HOME_MENU_FRIENDS_REJECT_REQUEST, "Reject Request"),
    MAKE_STRING(HOME_MENU_FRIENDS_ACCEPT_GAME_INVITE_MSG,
                "Accept game invitation from %0?"),
    MAKE_STRING(HOME_MENU_FRIENDS_REJECT_GAME_INVITE_MSG,
                "Reject game invitation from %0?"),
    MAKE_STRING(HOME_MENU_FRIENDS_REJECT_GAME_INVITE, "Reject Invitation"),
    MAKE_STRING(HOME_MENU_FRIENDS_NEXT_LIST, "Next list"),
    MAKE_STRING(HOME_MENU_VOICE_CHAT, "Voice Chat"),
    MAKE_STRING(HOME_MENU_VOICE_CHAT_ENABLE, "Enable Voice Chat"),
    MAKE_STRING(HOME_MENU_VOICE_CHAT_MIC_VOLUME, "Microphone Volume"),
    MAKE_STRING(HOME_MENU_VOICE_CHAT_MUTE_PLAYER, "Mute %0"),
    MAKE_STRING(HOME_MENU_VOICE_CHAT_NO_PLAYERS, "No other players in the voice chat"),
    MAKE_STRING(HOME_MENU_SETTINGS, "Settings"),
    MAKE_STRING(HOME_MENU_SETTINGS_SAVE, "Save custom configuration?"),
    MAKE_STRING(HOME_MENU_SETTINGS_SAVE_BUTTON, "Save"),
    MAKE_STRING(HOME_MENU_SETTINGS_DISCARD,
                "Discard the current settings' changes?"),
    MAKE_STRING(HOME_MENU_SETTINGS_DISCARD_BUTTON, "Discard"),
    MAKE_STRING(HOME_MENU_SETTINGS_RESET_BUTTON, "To default"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO, "Audio"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_MASTER_VOLUME, "Master Volume"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_BACKEND, "Audio Backend"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_BUFFERING, "Enable Buffering"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_BUFFER_DURATION,
                "Desired Audio Buffer Duration"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_TIME_STRETCHING,
                "Enable Time Stretching"),
    MAKE_STRING(HOME_MENU_SETTINGS_AUDIO_TIME_STRETCHING_THRESHOLD,
                "Time Stretching Threshold"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO, "Video"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_RENDERER, "Graphics Renderer"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_VSYNC, "VSync"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_FRAME_LIMIT, "Frame Limit"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_ANISOTROPIC_OVERRIDE,
                "Anisotropic Filter Override"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_OUTPUT_SCALING, "Output Scaling"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_RCAS_SHARPENING,
                "FidelityFX CAS Sharpening Intensity"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_RESOLUTION_SCALE_PERCENT,
                "Resolution Scale"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_RESOLUTION_SCALE_THRESHOLD,
                "Resolution Scale Threshold"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_STRETCH_TO_DISPLAY,
                "Stretch To Display Area"),
    MAKE_STRING(HOME_MENU_SETTINGS_VIDEO_STEREO_MODE, "Stereo Mode"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT, "Input"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_BACKGROUND_INPUT,
                "Background Input Enabled"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_KEEP_PADS_CONNECTED,
                "Keep Pads Connected"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_SHOW_PS_MOVE_CURSOR,
                "Show PS Move Cursor"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_CAMERA_FLIP, "Camera Flip"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_PAD_MODE, "Pad Handler Mode"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_PAD_SLEEP, "Pad Handler Sleep"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_FAKE_MOVE_ROTATION_CONE_H,
                "Fake PS Move Rotation Cone (Horizontal)"),
    MAKE_STRING(HOME_MENU_SETTINGS_INPUT_FAKE_MOVE_ROTATION_CONE_V,
                "Fake PS Move Rotation Cone (Vertical)"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED, "Advanced"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_PREFERRED_SPU_THREADS,
                "Preferred SPU Threads"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_MAX_CPU_PREEMPTIONS,
                "Max Power Saving CPU-Preemptions"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_ACCURATE_RSX_RESERVATION_ACCESS,
                "Accurate RSX reservation access"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_SLEEP_TIMERS_ACCURACY,
                "Sleep Timers Accuracy"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_RSX_MEMORY_TILING,
                "Handle RSX Memory Tiling"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_MAX_SPURS_THREADS,
                "Max SPURS Threads"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_PPU_EVENT_WAKE_UP_DELAY,
                "PPU Event Wake-Up Delay"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_DRIVER_WAKE_UP_DELAY,
                "Driver Wake-Up Delay"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_VBLANK_FREQUENCY,
                "VBlank Frequency"),
    MAKE_STRING(HOME_MENU_SETTINGS_ADVANCED_VBLANK_NTSC, "VBlank NTSC Fixup"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS, "Overlays"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_TROPHY_POPUPS,
                "Show Trophy Popups"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_RPCN_POPUPS,
                "Show RPCN Popups"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_SHADER_COMPILATION_HINT,
                "Show Shader Compilation Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_PPU_COMPILATION_HINT,
                "Show PPU Compilation Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_SPU_COMPILATION_HINT,
                "Show SPU Compilation Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_AUTO_SAVE_LOAD_HINT,
                "Show Autosave/Autoload Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_PRESSURE_INTENSITY_TOGGLE_HINT,
                "Show Pressure Intensity Toggle Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_ANALOG_LIMITER_TOGGLE_HINT,
                "Show Analog Limiter Toggle Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_MOUSE_AND_KB_TOGGLE_HINT,
                "Show Mouse And Keyboard Toggle Hint"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_SHOW_FATAL_ERROR_HINTS,
                "Show Fatal Error Hints"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_RECORD_WITH_OVERLAYS,
                "Record With Overlays"),
    MAKE_STRING(HOME_MENU_SETTINGS_OVERLAYS_PLAY_MUSIC_DURING_BOOT,
                "Play music during boot sequence."),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY, "Performance Overlay"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_ENABLE,
                "Enable Performance Overlay"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_ENABLE_FRAMERATE_GRAPH,
                "Enable Framerate Graph"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_ENABLE_FRAMETIME_GRAPH,
                "Enable Frametime Graph"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_DETAIL_LEVEL,
                "Detail level"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_FRAMERATE_DETAIL_LEVEL,
                "Framerate Graph Detail Level"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_FRAMETIME_DETAIL_LEVEL,
                "Frametime Graph Detail Level"),
    MAKE_STRING(
        HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_FRAMERATE_DATAPOINT_COUNT,
        "Framerate Datapoints"),
    MAKE_STRING(
        HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_FRAMETIME_DATAPOINT_COUNT,
        "Frametime Datapoints"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_UPDATE_INTERVAL,
                "Metrics Update Interval"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_POSITION, "Position"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_CENTER_X,
                "Center Horizontally"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_CENTER_Y,
                "Center Vertically"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_MARGIN_X,
                "Horizontal Margin"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_MARGIN_Y,
                "Vertical Margin"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_FONT_SIZE, "Font Size"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_OPACITY, "Opacity"),
    MAKE_STRING(HOME_MENU_SETTINGS_PERFORMANCE_OVERLAY_USE_WINDOW_SPACE,
                "Use Window Space"),
    MAKE_STRING(HOME_MENU_SETTINGS_DEBUG, "Debug"),
    MAKE_STRING(HOME_MENU_SETTINGS_DEBUG_OVERLAY, "Debug Overlay"),
    MAKE_STRING(HOME_MENU_SETTINGS_DEBUG_INPUT_OVERLAY, "Input Debug Overlay"),
    MAKE_STRING(HOME_MENU_SETTINGS_MOUSE_DEBUG_INPUT_OVERLAY,
                "Mouse Debug Overlay"),
    MAKE_STRING(HOME_MENU_SETTINGS_DEBUG_DISABLE_VIDEO_OUTPUT,
                "Disable Video Output"),
    MAKE_STRING(HOME_MENU_SETTINGS_DEBUG_TEXTURE_LOD_BIAS,
                "Texture LOD Bias Addend"),
    MAKE_STRING(HOME_MENU_SCREENSHOT, "Take Screenshot"),
    MAKE_STRING(HOME_MENU_SAVESTATE, "SaveState"),
    MAKE_STRING(HOME_MENU_SAVESTATE_SAVE, "Save Emulation State"),
    MAKE_STRING(HOME_MENU_SAVESTATE_AND_EXIT, "Save Emulation State And Exit"),
    MAKE_STRING(HOME_MENU_RELOAD_SAVESTATE, "Reload Last Emulation State"),
    MAKE_STRING(HOME_MENU_RELOAD_SECOND_SAVESTATE,
                "Reload Second-To-Last Emulation State"),
    MAKE_STRING(HOME_MENU_RELOAD_THIRD_SAVESTATE,
                "Reload Third-To-Last Emulation State"),
    MAKE_STRING(HOME_MENU_RELOAD_FOURTH_SAVESTATE,
                "Reload Fourth-To-Last Emulation State"),
    MAKE_STRING(HOME_MENU_TOGGLE_FULLSCREEN, "Toggle Fullscreen"),
    MAKE_STRING(HOME_MENU_RECORDING, "Start/Stop Recording"),
    MAKE_STRING(HOME_MENU_TROPHIES, "Trophies"),
    MAKE_STRING(HOME_MENU_TROPHY_LIST_TITLE, "Trophy Progress: %0"),
    MAKE_STRING(HOME_MENU_TROPHY_LOCKED_TITLE, "Locked trophy: %0"),
    MAKE_STRING(HOME_MENU_TROPHY_HIDDEN_TITLE, "Hidden trophy"),
    MAKE_STRING(HOME_MENU_TROPHY_HIDDEN_DESCRIPTION, "This trophy is hidden"),
    MAKE_STRING(HOME_MENU_TROPHY_SHOW_HIDDEN_TROPHIES, "Show hidden trophies"),
    MAKE_STRING(HOME_MENU_TROPHY_HIDE_HIDDEN_TROPHIES, "Hide hidden trophies"),
    MAKE_STRING(HOME_MENU_TROPHY_PLATINUM_RELEVANT, "Platinum relevant"),
    MAKE_STRING(HOME_MENU_TROPHY_GRADE_BRONZE, "Bronze"),
    MAKE_STRING(HOME_MENU_TROPHY_GRADE_SILVER, "Silver"),
    MAKE_STRING(HOME_MENU_TROPHY_GRADE_GOLD, "Gold"),
    MAKE_STRING(HOME_MENU_TROPHY_GRADE_PLATINUM, "Platinum"),
    MAKE_STRING(HOME_MENU_TROPHY_SORT_GAME_DEFAULT, "Sort: Game Default"),
    MAKE_STRING(HOME_MENU_TROPHY_SORT_NOT_EARNED, "Sort: Not Earned"),
    MAKE_STRING(HOME_MENU_TROPHY_SORT_EARNED_DATE, "Sort: Earned Date"),
    MAKE_STRING(HOME_MENU_TROPHY_SORT_GRADE, "Sort: Grade"),
    MAKE_STRING(AUDIO_MUTED, "Audio muted"),
    MAKE_STRING(AUDIO_UNMUTED, "Audio unmuted"),
    MAKE_STRING(VOICE_CHAT_MIC_MUTED, "Voice chat microphone muted"),
    MAKE_STRING(VOICE_CHAT_MIC_UNMUTED, "Voice chat microphone unmuted"),
    MAKE_STRING(AUDIO_CHANGED, "Volume changed to %0"),
    MAKE_STRING(PROGRESS_DIALOG_PROGRESS, "Progress:"),
    MAKE_STRING(PROGRESS_DIALOG_PROGRESS_ANALYZING, "Progress: analyzing..."),
    MAKE_STRING(PROGRESS_DIALOG_REMAINING, "remaining"),
    MAKE_STRING(PROGRESS_DIALOG_DONE, "done"),
    MAKE_STRING(PROGRESS_DIALOG_FILE, "file"),
    MAKE_STRING(PROGRESS_DIALOG_MODULE, "module"),
    MAKE_STRING(PROGRESS_DIALOG_OF, "of"),
    MAKE_STRING(PROGRESS_DIALOG_PLEASE_WAIT, "Please wait"),
    MAKE_STRING(PROGRESS_DIALOG_STOPPING_PLEASE_WAIT,
                "Stopping. Please wait..."),
    MAKE_STRING(PROGRESS_DIALOG_SAVESTATE_PLEASE_WAIT,
                "Creating savestate. Please wait..."),
    MAKE_STRING(PROGRESS_DIALOG_SCANNING_PPU_EXECUTABLE,
                "Scanning PPU Executable..."),
    MAKE_STRING(PROGRESS_DIALOG_ANALYZING_PPU_EXECUTABLE,
                "Analyzing PPU Executable..."),
    MAKE_STRING(PROGRESS_DIALOG_SCANNING_PPU_MODULES,
                "Scanning PPU Modules..."),
    MAKE_STRING(PROGRESS_DIALOG_LOADING_PPU_MODULES, "Loading PPU Modules..."),
    MAKE_STRING(PROGRESS_DIALOG_COMPILING_PPU_MODULES,
                "Compiling PPU Modules..."),
    MAKE_STRING(PROGRESS_DIALOG_LINKING_PPU_MODULES, "Linking PPU Modules..."),
    MAKE_STRING(PROGRESS_DIALOG_APPLYING_PPU_CODE, "Applying PPU Code..."),
    MAKE_STRING(PROGRESS_DIALOG_BUILDING_SPU_CACHE, "Building SPU Cache..."),
    MAKE_STRING(EMULATION_PAUSED_RESUME_WITH_START,
                "Press and hold the START button to resume"),
    MAKE_STRING(EMULATION_RESUMING, "Resuming...!"),
    MAKE_STRING(EMULATION_FROZEN,
                "The PS3 application has likely crashed, you can close it."),
    MAKE_STRING(SAVESTATE_FAILED_DUE_TO_VDEC,
                "SaveState failed: VDEC-based video/cutscenes are in order, "
                "wait for them to end or enable libvdec.sprx."),
    MAKE_STRING(
        SAVESTATE_FAILED_DUE_TO_SAVEDATA,
        "SaveState failed: Game saving is in progress, wait until finished."),
    // Upstream's desktop advice is to switch the SPU decoder to ASMJIT, which ARM64 builds
    // do not have (System.cpp swaps it back at boot), so it sent people after a setting that
    // cannot help. The other one names the setting as the Performance tab shows it.
    //
    // Do not promise that retrying works. An SPU is unsavable while it sits inside an atomic
    // MFC command (GETLLAR, PUTLLC, PUTLLUC) run from compiled code, whatever Allow save
    // states says, and the lock gives up at once when one has been parked there for five
    // seconds. A game that keeps an SPU waiting on a line that rarely changes fails every
    // time: Guitar Hero World Tour did, on every attempt, after this said "try again in a
    // moment". Some games pass a second later, others never do, and the game's own save
    // works either way.
    MAKE_STRING(SAVESTATE_FAILED_DUE_TO_SPU,
                "SaveState failed: the game's SPUs are in a state that can't be "
                "saved. Some games stay that way, so if it keeps failing, use the "
                "game's own save instead."),
    MAKE_STRING(SAVESTATE_FAILED_DUE_TO_MISSING_SPU_SETTING,
                "SaveState failed: turn on Allow save states in the Performance "
                "settings, then try again."),
    // Upstream's home menu and Big Picture Mode strings. Neither screen is reached on Android today,
    // but an id left out of this table reads as an empty string wherever it does turn up.
    MAKE_STRING(HOME_MENU_SETTINGS_SYSTEM_START_BIG_PICTURE_MODE, "Open Big Picture Mode On Boot"),
    MAKE_STRING(HOME_MENU_TROPHY_SYNC_TROPHIES, "Sync trophies"),
    MAKE_STRING(HOME_MENU_TROPHY_SYNCING_TROPHIES, "Syncing..."),
    MAKE_STRING(HOME_MENU_TROPHY_SYNC_SUCCESS, "Synced!"),
    MAKE_STRING(HOME_MENU_TROPHY_SYNC_FAILED, "Sync failed"),
    MAKE_STRING(BIG_PICTURE_MODE_TITLE, "Big Picture Mode"),
    MAKE_STRING(BIG_PICTURE_MENU_GAMES, "Games"),
    MAKE_STRING(BIG_PICTURE_MENU_EXIT, "Exit Big Picture Mode"),
    MAKE_STRING(BIG_PICTURE_NO_GAMES_FOUND, "No games found.\nAdd games to ARMSX3's library first."),
    MAKE_STRING(BIG_PICTURE_LOADING, "Loading games..."),
    MAKE_STRING(BIG_PICTURE_GAME_DETAILS_START, "Start"),
    MAKE_STRING(BIG_PICTURE_HINT_BACK, "Back"),
    MAKE_STRING(BIG_PICTURE_HINT_SELECT, "Select"),
};

#undef MAKE_STRING

// One index per enum entry, so an id upstream adds is a hole in the middle of
// the table rather than a shift, and both show up here instead of in a blank
// dialog on a phone.
static_assert(
    std::size(g_strings) ==
        std::size_t(
            localized_string_id::BIG_PICTURE_HINT_SELECT) +
            1,
    "localized_string_id grew: add the new string(s) to g_strings and move "
    "this to the new last id");

// The desktop frontend hands the string to QString::arg(), which replaces the
// lowest numbered "%N" place marker wherever it appears. Every string the core
// passes an argument to uses %0 and passes exactly one, so that reduces to
// this. Dropping the argument is why the save-data prompt showed no entry
// title, date or size, and why every cellMsgDialog error arrived without its
// error code.
template <typename T>
static std::basic_string<T> substitute_arg(std::basic_string<T> text,
                                           std::basic_string_view<T> arg) {
  const T marker[] = {T('%'), T('0'), T(0)};

  for (std::size_t pos = text.find(marker); pos != text.npos;
       pos = text.find(marker, pos + arg.size())) {
    text.replace(pos, 2, arg);
  }

  return text;
}

static const std::pair<std::string, std::u32string> *
find_localized_string(localized_string_id id) {
  const std::size_t index = std::size_t(id);

  if (index >= std::size(g_strings)) {
    armsx3_android.error("No localized string for id %d", int(id));
    return nullptr;
  }

  // RSX_OVERLAYS_SPINNER_NO_TEXT is deliberately empty; anything else empty is
  // a hole.
  if (g_strings[index].first.empty() &&
      id != localized_string_id::RSX_OVERLAYS_SPINNER_NO_TEXT) {
    armsx3_android.error("Localized string %d is missing from g_strings",
                        int(id));
    return nullptr;
  }

  return &g_strings[index];
}

enum GameFlags {
  kGameFlagLocked = 1 << 0,
  kGameFlagTrial = 1 << 1,
};

struct GameInfo {
  std::string path;
  std::string name;
  std::string iconPath;
  int flags = 0;
};

class Progress {
  JNIEnv *env;
  jlong progressId;
  jclass progressRepositoryClass;
  jmethodID onProgressEventMethodId;

public:
  // Every JNI object handed back to native code is a LOCAL reference, and local
  // references are only reclaimed when the frame that made them returns to Java.
  // The frames this runs on do not return: MainThreadProcessor::process and the
  // compilation queue are infinite loops inside a single JNI call, so anything
  // taken here is held for the life of the process.
  //
  // FindClass and NewStringUTF were both leaking, once per Progress and once per
  // report(). The progress dialog server pushes several updates per tick and a
  // firmware precompile emits thousands of ticks, so ART's local reference table
  // (512 entries) filled and the runtime aborted with "local reference table
  // overflow". Time-proportional, which is why it showed up on slow devices during
  // long installs and not on fast ones.
  Progress(JNIEnv *env, jlong progressId) : env(env), progressId(progressId) {
    progressRepositoryClass =
        ensure(env->FindClass("com/armsx3/core/ProgressRepository"));
    onProgressEventMethodId = env->GetStaticMethodID(
        progressRepositoryClass, "onProgressEvent", "(JJJLjava/lang/String;)Z");
  }

  ~Progress() {
    if (progressRepositoryClass != nullptr) {
      env->DeleteLocalRef(progressRepositoryClass);
    }
  }

  // Owns a local reference, so it cannot be copied: the second destructor would
  // delete a reference the first already released.
  Progress(const Progress &) = delete;
  Progress &operator=(const Progress &) = delete;

  bool report(jlong value, jlong max, const std::string &message = {}) {
    jstring text = message.empty() ? nullptr : wrap(env, message);

    const bool result = env->CallStaticBooleanMethod(
        progressRepositoryClass, onProgressEventMethodId, progressId, value,
        max, text);

    if (text != nullptr) {
      env->DeleteLocalRef(text);
    }

    return result;
  }

  void failure(const std::string &message = {}) { report(-1, 0, message); }

  void success(jlong value, const std::string &message = {}) {
    value = std::max<jlong>(value, 1);
    report(value, value, message);
  }

  jlong getProgressId() const { return progressId; }
};

static void sendFirmwareInstalled(JNIEnv *env, const std::string &version) {
  auto fwRepositoryClass =
      ensure(env->FindClass("com/armsx3/core/FirmwareRepository"));
  auto methodId = ensure(env->GetStaticMethodID(
      fwRepositoryClass, "onFirmwareInstalled", "(Ljava/lang/String;)V"));

  env->CallStaticVoidMethod(fwRepositoryClass, methodId, wrap(env, version));
}

static void sendFirmwareCompiled(JNIEnv *env, const std::string &version) {
  auto fwRepositoryClass =
      ensure(env->FindClass("com/armsx3/core/FirmwareRepository"));
  auto methodId = ensure(env->GetStaticMethodID(
      fwRepositoryClass, "onFirmwareCompiled", "(Ljava/lang/String;)V"));

  env->CallStaticVoidMethod(fwRepositoryClass, methodId, wrap(env, version));
}

static void sendGameInfo(JNIEnv *env, jlong progressId,
                         std::span<const GameInfo> infos) {
  auto gameRepositoryClass = ensure(env->FindClass("com/armsx3/core/GameRepository"));
  auto addMethodId = ensure(env->GetStaticMethodID(
      gameRepositoryClass, "add", "([Lcom/armsx3/core/GameInfo;J)V"));
  auto gameClass = ensure(env->FindClass("com/armsx3/core/GameInfo"));

  jmethodID gameConstructor = ensure(env->GetMethodID(
      gameClass, "<init>",
      "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)V"));

  std::vector<jobject> objects;
  objects.reserve(infos.size());

  for (const auto &info : infos) {
    auto path = g_emu_callbacks.resolve_path(info.path);
    if (path.ends_with('/')) {
      path.resize(path.size() - 1);
    }

    objects.push_back(env->NewObject(
        gameClass, gameConstructor, wrap(env, path), wrap(env, info.name),
        wrap(env, g_emu_callbacks.resolve_path(info.iconPath)),
        jint(info.flags)));
  }

  auto result = env->NewObjectArray(objects.size(), gameClass, nullptr);

  for (std::size_t i = 0; i < objects.size(); ++i) {
    env->SetObjectArrayElement(result, i, objects[i]);
  }

  env->CallStaticVoidMethod(gameRepositoryClass, addMethodId, result,
                            progressId);
}

static void sendVshBootable(JNIEnv *env, jlong progressId) {
  auto dev_flash = g_cfg_vfs.get_dev_flash();

  sendGameInfo(
      env, progressId,
      {{GameInfo{
          .path = dev_flash + "/vsh/module/vsh.self",
          .name = "VSH",
          .iconPath = dev_flash + "vsh/resource/explore/icon/icon_home.png",
      }}});
}

// The title id inside a content id: XXYYYY-TITLEID00_00-LABEL, so the nine characters after
// the first dash. Empty for anything that is not shaped like one.
static std::string_view contentIdTitle(std::string_view id) {
  return id.size() == 36 && id[6] == '-' && id[19] == '-' ? id.substr(7, 9)
                                                         : std::string_view{};
}

// A trial that is not a C00 trial: its EBOOT is free and carries the trial's own content id,
// while PARAM.SFO carries the full game's licence id instead. Bomberman ULTRA: EBOOT
// UP0555-NPUB30051_00-BMANTRIALGAME001, PARAM.SFO UP0555-NPUB30051_00-BMANLICENSEGAME1. The game
// unlocks itself by asking sceNpDrmVerifyUpgradeLicense about the PARAM.SFO id, which RPCS3
// answers from exdata/<that id>.edat alone (rpcs3::utils::verify_c00_unlock_edat).
static bool isLicenceIdTrial(std::string_view ebootId, bool ebootIsFree,
                             std::string_view sfoId) {
  return ebootIsFree && ebootId != sfoId && !contentIdTitle(sfoId).empty() &&
         contentIdTitle(sfoId) == contentIdTitle(ebootId);
}

static bool tryUnlockGame(const psf::registry &psf) {
  auto contentId = psf::get_string(psf, "CONTENT_ID");

  if (contentId.empty()) {
    return true;
  }

  const auto licenseDir = fmt::format(
      "%shome/%s/exdata/", rpcs3::utils::get_hdd0_dir(), Emu.GetUsr());

  const auto licenseFile = fmt::format("%s%s", licenseDir, contentId);
  if (std::filesystem::is_regular_file(licenseFile + ".rap")) {
    return true;
  }

  if (std::filesystem::is_regular_file(licenseFile + ".edat")) {
    return true;
  }

  return false;
}

static void collectGamePaths(std::vector<std::string> &paths,
                             const std::string &rootDir) {
  std::error_code ec;

  // Installed games are one folder per title with its PARAM.SFO at the top, so only those are
  // looked at. Walking every file inside them took over 20 s on an SD card holding 150,000 of
  // them, and the library scan waits for this.
  if (const std::filesystem::path root(rootDir);
      root.filename() == "game" && root.parent_path().filename() == "dev_hdd0") {
    for (std::filesystem::directory_iterator it(root, ec), end; !ec && it != end; it.increment(ec)) {
      std::error_code sfo_ec;
      if (std::filesystem::is_regular_file(it->path() / "PARAM.SFO", sfo_ec)) {
        paths.push_back(it->path().string());
      }
    }
    return;
  }

  std::vector<std::filesystem::path> workList;
  workList.reserve(32);
  if (!std::filesystem::is_directory(rootDir)) {
    auto rootPath = std::filesystem::path(rootDir).parent_path();
    if (rootPath.filename() == "USRDIR") {
      rootPath = rootPath.parent_path();
    }
    if (rootPath.filename() == "PS3_GAME") {
      rootPath = rootPath.parent_path();
    }

    workList.push_back(rootPath);
  } else {
    workList.push_back(rootDir);
  }

  while (!workList.empty()) {
    auto dir = std::move(workList.back());
    workList.pop_back();

    for (auto &entry : std::filesystem::directory_iterator(dir, ec)) {
      if (entry.is_directory()) {
        if (entry.path().filename() != "C00") {
          workList.push_back(entry.path());
        }

        continue;
      }

      if (entry.is_regular_file() && entry.path().filename() == "PARAM.SFO") {
        paths.push_back(entry.path().parent_path().string());
        continue;
      }
    }
  }
}

static std::string locateEbootPath(std::string_view root) {
  if (std::filesystem::is_regular_file(root)) {
    return std::string(root);
  }

  for (auto suffix : {
           "/EBOOT.BIN",
           "/USRDIR/EBOOT.BIN",
           "/USRDIR/ISO.BIN.EDAT",
           "/PS3_GAME/USRDIR/EBOOT.BIN",
       }) {
    auto tryPath = std::string(root);
    tryPath += suffix;

    if (std::filesystem::is_regular_file(tryPath)) {
      return tryPath;
    }
  }

  return {};
}

static std::string locateParamSfoPath(std::string_view root) {
  if (std::filesystem::is_regular_file(root)) {
    return std::string(root);
  }

  for (auto suffix : {
           "/PARAM.SFO",
           "/PS3_GAME/PARAM.SFO",
       }) {
    auto tryPath = std::string(root);
    tryPath += suffix;

    if (std::filesystem::is_regular_file(tryPath)) {
      return tryPath;
    }
  }

  return {};
}

static std::optional<GameInfo>
fetchGameInfo(const psf::registry &psf,
              std::filesystem::path psfRootPath = {}) {
  auto titleId = std::string(psf::get_string(psf, "TITLE_ID"));
  auto name = std::string(psf::get_string(psf, "TITLE"));
  auto bootable = psf::get_integer(psf, "BOOTABLE", 0);
  auto category = psf::get_string(psf, "CATEGORY");

  if (!bootable || titleId.empty()) {
    return {};
  }

  bool isDiscGame = category == "DG";

  std::string path;

  if (!isDiscGame) {
    path = rpcs3::utils::get_hdd0_dir() + "game/" + titleId + "/";
  } else {
    if (psfRootPath.empty()) {
      path = fs::get_config_dir() + "games/" + titleId + "/";
    } else {
      // Locate game root path
      if (psfRootPath.filename() == "USRDIR") {
        psfRootPath = psfRootPath.parent_path();
      }

      if (psfRootPath.filename() == "PS3_GAME") {
        psfRootPath = psfRootPath.parent_path();
      }

      path = psfRootPath;
      if (!path.ends_with('/')) {
        path += '/';
      }
    }
  }

  auto dataPath = isDiscGame ? path + "PS3_GAME/" : path;
  auto iconPath = dataPath + "ICON0.PNG";
  auto moviePath = dataPath + "ICON1.PAM";

  int flags = 0;

  if (!isDiscGame) {
    auto ebootPath = locateEbootPath(path);

    bool isLocked = false;
    std::string ebootContentId;
    bool ebootIsFree = false;

    if (!ebootPath.empty()) {
      if (fs::file eboot{ebootPath};
          eboot && eboot.size() >= 4 && eboot.read<u32>() == "SCE\0"_u32) {
        // The NPD header comes back even when the licence is missing, which is what lets a
        // locked game still name the content id it wants.
        SelfAdditionalInfo selfInfo;
        isLocked = !decrypt_self(eboot, nullptr, &selfInfo);

        for (auto &supplemental : selfInfo.supplemental_hdr) {
          if (supplemental.type == 3) {
            const auto &npd = supplemental.PS3_npdrm_header.npd;
            ebootContentId = npd.get_content_id();
            ebootIsFree = npd.license == 3; // unself.cpp: 3 is a free licence
            break;
          }
        }
      }
    }

    if (isLocked) {
      flags |= kGameFlagLocked;
      armsx3_android.warning("game %s is locked", path);
    }

    auto c00Path = path + "/C00";

    bool isTrial = std::filesystem::is_directory(c00Path);

    if (isTrial) {
      if (!tryUnlockGame(psf)) {
        flags |= kGameFlagTrial;
        armsx3_android.warning("game %s is trial", path);
      } else {
        auto c00IconPath = c00Path + "/ICON0.PNG";
        if (std::filesystem::is_regular_file(c00IconPath)) {
          iconPath = c00IconPath;
        }

        auto c00SfoPath = c00Path + "/PARAM.SFO";

        if (std::filesystem::is_regular_file(c00IconPath)) {
          auto c00Sfo = psf::load_object(c00SfoPath);
          titleId = psf::get_string(c00Sfo, "TITLE_ID", titleId);
          name = psf::get_string(c00Sfo, "TITLE", name);
        }
      }
    } else if (const auto sfoId = psf::get_string(psf, "CONTENT_ID");
               isLicenceIdTrial(ebootContentId, ebootIsFree, sfoId) &&
               !rpcs3::utils::verify_c00_unlock_edat(sfoId, true)) {
      // Only the C00 kind was ever flagged, so this one showed as an ordinary game with
      // nothing to say it was a trial or what would unlock it. Unlocked means what RPCS3
      // checks at run time: the upgrade EDAT is in exdata.
      flags |= kGameFlagTrial;
      armsx3_android.warning("game %s is a trial: EBOOT %s, full game %s", path,
                            ebootContentId, sfoId);
    }
  }

  return GameInfo{
      .path = std::move(path),
      .name = std::move(name),
      .iconPath = std::move(iconPath),
      .flags = flags,
  };
}

static void collectGameInfo(JNIEnv *env, jlong progressId,
                            const std::vector<std::string> &rootDirs) {
  std::vector<std::string> paths;
  for (auto &&rootDir : rootDirs) {
    collectGamePaths(paths, rootDir);

    armsx3_android.notice("collectGameInfo: processed %s", rootDir);
  }

  armsx3_android.notice("collectGameInfo: found %d paths", paths.size());

  Progress progress(env, progressId);
  progress.report(0, paths.size());

  std::vector<GameInfo> gameInfos;
  gameInfos.reserve(10);
  std::size_t processed = 0;

  auto submit = [&] {
    if (gameInfos.empty()) {
      return;
    }

    sendGameInfo(env, progressId, gameInfos);
    progress.report(processed, paths.size());
    gameInfos.clear();
  };

  for (auto &&path : paths) {
    processed++;

    if (!std::filesystem::is_regular_file(path + "/PARAM.SFO")) {
      continue;
    }

    const auto psf = psf::load_object(path + "/PARAM.SFO");

    armsx3_android.notice("collectGameInfo: sfo at %s", path);

    if (auto gameInfo = fetchGameInfo(psf, path)) {
      gameInfos.push_back(std::move(*gameInfo));

      if (gameInfos.size() >= 10) {
        submit();
      }
    }
  }

  submit();

  progress.success(processed);
}

class MainThreadProcessor {
  std::mutex mutex;
  std::condition_variable cv;
  std::deque<std::pair<std::function<void(JNIEnv *)>, atomic_t<u32> *>> queue;

public:
  void push(std::function<void(JNIEnv *)> cb, atomic_t<u32> *wakeUp = nullptr) {
    std::lock_guard lock(mutex);
    queue.push_back({std::move(cb), wakeUp});
    cv.notify_one();
  }

  void push(std::function<void()> cb, atomic_t<u32> *wakeUp = nullptr) {
    push([cb = std::move(cb)](JNIEnv *) { cb(); }, wakeUp);
  }

  void process(JNIEnv *env) {
    while (true) {
      std::function<void(JNIEnv *)> cb;
      atomic_t<u32> *wakeUp = nullptr;

      {
        std::unique_lock lock(mutex);
        if (queue.empty()) {
          cv.wait(lock);
          continue;
        }

        auto item = std::move(queue.front());
        queue.pop_front();

        cb = std::move(item.first);
        wakeUp = item.second;
      }

      cb(env);
      if (wakeUp) {
        *wakeUp = true;
        wakeUp->notify_all();
      }
    }
  }
} static g_mainThreadProcessor;

static void invokeAsync(std::function<void(JNIEnv *)> cb) {
  g_mainThreadProcessor.push(std::move(cb));
}

static void invokeSync(std::function<void(JNIEnv *)> cb) {
  atomic_t<u32> wakeup{false};
  g_mainThreadProcessor.push(std::move(cb), &wakeup);

  while (wakeup.load() == false) {
    wakeup.wait(false);
  }
}

struct ProgressMessageDialog : MsgDialogBase {
  jlong progressId;
  jlong value = 0;
  jlong max = 0;

  ProgressMessageDialog(jlong progressId) : progressId(progressId) {}

  void Create(const std::string &msg, const std::string &title) override {
    armsx3_android.warning("ProgressMessageDialog::Create(%s, %s)", msg, title);
    max = 100;
    invokeSync([this, &msg](JNIEnv *env) {
      Progress progress(env, progressId);
      progress.report(0, 0, msg);
    });
  }

  jlong getValue() const {
    return value == max && max != 0 ? value - 1 : value;
  }

  void Close(bool success) override {
    armsx3_android.warning("ProgressMessageDialog::Close(%s)", success);
    invokeSync([this](JNIEnv *env) {
      Progress progress(env, progressId);
      progress.report(0, 0);
    });

    //   Progress progress(env, progressId);
    //   if (success) {
    //     progress.success(0);
    //   } else {
    //     progress.failure();
    //   }
    // });
  }

  void SetMsg(const std::string &msg) override {
    armsx3_android.warning("ProgressMessageDialog::SetMsg(%s)", msg);
    invokeSync([this, msg](JNIEnv *env) {
      Progress(env, progressId).report(getValue(), max, msg);
    });
  }

  void ProgressBarSetMsg(u32 progressBarIndex,
                         const std::string &msg) override {
    armsx3_android.warning("ProgressMessageDialog::ProgressBarSetMsg(%d, %s)",
                          progressBarIndex, msg);
    if (progressBarIndex != 0) {
      report_fatal_error("Unexpected progress index in progress dialog");
    }

    invokeSync([this, msg](JNIEnv *env) {
      Progress(env, progressId).report(getValue(), max, msg);
    });
  }

  void ProgressBarReset(u32 progressBarIndex) override {
    armsx3_android.warning("ProgressMessageDialog::ProgressBarReset(%d)",
                          progressBarIndex);

    if (progressBarIndex != 0) {
      report_fatal_error("Unexpected progress index in progress dialog");
    }

    value = 0;
    invokeSync(
        [this](JNIEnv *env) { Progress(env, progressId).report(value, max); });
  }

  void ProgressBarInc(u32 progressBarIndex, u32 delta) override {
    armsx3_android.warning("ProgressMessageDialog::ProgressBarInc(%d, %d)",
                          progressBarIndex, delta);

    if (progressBarIndex != 0) {
      report_fatal_error("Unexpected progress index in progress dialog");
    }

    value += delta;

    invokeSync([this](JNIEnv *env) {
      Progress(env, progressId).report(getValue(), max);
    });
  }

  void ProgressBarSetValue(u32 progressBarIndex, u32 value) override {
    armsx3_android.warning("ProgressMessageDialog::ProgressBarSetValue(%d, %d)",
                          progressBarIndex, value);

    if (progressBarIndex != 0) {
      report_fatal_error("Unexpected progress index in progress dialog");
    }

    this->value = value;

    invokeSync([this](JNIEnv *env) {
      Progress(env, progressId).report(getValue(), max);
    });
  }
  void ProgressBarSetLimit(u32 index, u32 limit) override {
    armsx3_android.warning("ProgressMessageDialog::ProgressBarSetLimit(%d, %d)",
                          index, limit);

    if (index != 0) {
      report_fatal_error("Unexpected progress index in progress dialog");
    }

    max = limit;

    invokeSync([this](JNIEnv *env) {
      Progress(env, progressId).report(getValue(), max);
    });
  }
};

struct UiMessageDialog : MsgDialogBase {
  // FIXME: implement

  void Create(const std::string &msg, const std::string &title) override {}
  void Close(bool success) override {}
  void SetMsg(const std::string &msg) override {}
  void ProgressBarSetMsg(u32 progressBarIndex,
                         const std::string &msg) override {}
  void ProgressBarReset(u32 progressBarIndex) override {}
  void ProgressBarInc(u32 progressBarIndex, u32 delta) override {}
  void ProgressBarSetValue(u32 progressBarIndex, u32 value) override {}
  void ProgressBarSetLimit(u32 index, u32 limit) override {}
};

struct MessageDialog : MsgDialogBase {
  std::unique_ptr<MsgDialogBase> impl = nullptr;

  void Create(const std::string &msg, const std::string &title) override {
    auto progressId = s_pendingProgressId.load();

    armsx3_android.warning("MessageDialog::Create(%s, %s): source %s, id %d",
                          msg, title, source, progressId);

    if (progressId != -1) {
      impl = std::make_unique<ProgressMessageDialog>(progressId);
    } else {
      impl = std::make_unique<UiMessageDialog>();
    }

    impl->type = type;
    impl->source = source;
    impl->Create(msg, title);
  }

  void Close(bool success) override { impl->Close(success); }

  void SetMsg(const std::string &msg) override { impl->SetMsg(msg); }

  void ProgressBarSetMsg(u32 progressBarIndex,
                         const std::string &msg) override {
    impl->ProgressBarSetMsg(progressBarIndex, msg);
  }

  void ProgressBarReset(u32 progressBarIndex) override {
    impl->ProgressBarReset(progressBarIndex);
  }

  void ProgressBarInc(u32 progressBarIndex, u32 delta) override {
    impl->ProgressBarInc(progressBarIndex, delta);
  }

  void ProgressBarSetValue(u32 progressBarIndex, u32 value) override {
    impl->ProgressBarSetValue(progressBarIndex, value);
  }

  void ProgressBarSetLimit(u32 index, u32 limit) override {
    impl->ProgressBarSetLimit(index, limit);
  }

  static void pushPendingProgressId(jlong id) {
    jlong value = -1;

    while (!s_pendingProgressId.compare_exchange_weak(value, id)) {
      s_pendingProgressId.wait(value);
      value = -1;
    }
  }

  static bool popPendingProgressId(jlong id) {
    return s_pendingProgressId.compare_exchange_strong(id, -1);
  }

private:
  static std::atomic<jlong> s_pendingProgressId;
};

struct OverlaySaveDialog : SaveDialogBase {
  s32 ShowSaveDataList(const std::string &base_dir,
                       std::vector<SaveDataEntry> &save_entries, s32 focused,
                       u32 op, vm::ptr<CellSaveDataListSet> listSet,
                       bool enable_overlay) override {
    armsx3_android.notice("ShowSaveDataList(save_entries=%d, focused=%d, "
                         "op=0x%x, listSet=*0x%x, enable_overlay=%d)",
                         save_entries.size(), focused, op, listSet,
                         enable_overlay);

    bool use_end = sysutil_send_system_cmd(CELL_SYSUTIL_DRAWING_BEGIN, 0) >= 0;

    auto atExit = AtExit([&] {
      if (use_end) {
        sysutil_send_system_cmd(CELL_SYSUTIL_DRAWING_END, 0);
      }
    });

    if (!use_end) {
      armsx3_android.error(
          "ShowSaveDataList(): Not able to notify DRAWING_BEGIN callback "
          "because one has already been sent!");
    }

    if (auto manager = g_fxo->try_get<rsx::overlays::display_manager>()) {
      armsx3_android.notice("ShowSaveDataList: Showing native UI dialog");

      s32 result = manager->create<rsx::overlays::save_dialog>()->show(
          base_dir, save_entries, focused, op, listSet, enable_overlay);

      if (result != rsx::overlays::user_interface::selection_code::error) {
        armsx3_android.notice(
            "ShowSaveDataList: Native UI dialog returned with selection %d",
            result);

        return result;
      }

      armsx3_android.error("ShowSaveDataList: Native UI dialog returned error");
    }

    return -2;
  }
};

class OverlayTrophyNotification : public TrophyNotificationBase {
public:
  s32 ShowTrophyNotification(
      const SceNpTrophyDetails &trophy,
      const std::vector<uchar> &trophy_icon_buffer) override {
    if (auto manager = g_fxo->try_get<rsx::overlays::display_manager>()) {
      auto popup = std::make_shared<rsx::overlays::trophy_notification>();
      return manager->add(popup, false)->show(trophy, trophy_icon_buffer);
    }

    return 0;
  }
};

std::atomic<jlong> MessageDialog::s_pendingProgressId = -1;

struct CompilationWorkload {
  jlong progressId;
  std::string path;
};

extern bool ppu_load_exec(const ppu_exec_object &, bool virtual_load,
                          const std::string &, utils::serial * = nullptr);
extern void spu_load_exec(const spu_exec_object &);
extern void spu_load_rel_exec(const spu_rel_object &);
// Upstream gained a third parameter (is_fast_compilation) after the earlier fork split off.
extern void ppu_precompile(std::vector<std::string> &dir_queue,
                           std::vector<ppu_module<lv2_obj> *> *loaded_prx,
                           bool is_fast_compilation);
extern bool ppu_initialize(const ppu_module<lv2_obj> &, bool check_only = false,
                           u64 file_size = 0);
extern void ppu_finalize(const ppu_module<lv2_obj> &);
extern bool ppu_load_rel_exec(const ppu_rel_object &);

class CompilationQueue {
  std::atomic<std::uint64_t> nextWorkTag{0};
  std::uint64_t lastProcessedTag = 0;
  std::mutex queueMutex;
  std::deque<CompilationWorkload> queue;

public:
  void push(CompilationWorkload workload) {
    {
      std::lock_guard lock(queueMutex);
      queue.push_back(std::move(workload));
    }

    nextWorkTag.fetch_add(1);
  }

  void push(Progress &progress, std::string path) {
    progress.report(0, 0);

    push({
        .progressId = progress.getProgressId(),
        .path = std::move(path),
    });
  }

  void process(JNIEnv *env) {
    while (true) {
      auto nextWorkTagValue = nextWorkTag.load();

      if (nextWorkTagValue == lastProcessedTag) {
        nextWorkTag.wait(lastProcessedTag);
      }

      if (nextWorkTagValue == lastProcessedTag || queue.empty()) {
        continue;
      }

      CompilationWorkload workload;

      {
        std::lock_guard lock(queueMutex);

        if (queue.empty()) {
          continue;
        }

        workload = std::move(queue.front());
        queue.pop_front();
      }

      impl(env, std::move(workload));
      lastProcessedTag++;
    }
  }

private:
  void impl(JNIEnv *env, CompilationWorkload workload) {
    if (workload.path.empty()) {
      Progress(env, workload.progressId).success(0);
      return;
    }

    armsx3_android.error("Creating cache initiated, state %d",
                        (int)Emu.GetStatus(false));

    while (true) {
      auto state = Emu.GetStatus(false);

      if (state == system_state::stopped || state == system_state::ready) {
        break;
      }

      armsx3_android.error("Creating cache wait, state %d", (int)state);
      std::this_thread::sleep_for(std::chrono::seconds(1));
    }

    bool is_vsh = workload.path.ends_with("/vsh.self");

    Emu.SetState(system_state::running);

    MessageDialog::pushPendingProgressId(workload.progressId);

    g_fxo->init<named_thread<progress_dialog_server>>();
    g_fxo->init<main_ppu_module<lv2_obj>>();

    // patch_engine must exist BEFORE ppu_load_exec, which calls
    // g_fxo->get<patch_engine>().apply() on every segment. g_fxo->get() on an
    // object that was never created hands back raw uninitialised storage, so the
    // patch map's hash table is garbage and apply() segfaults.
    //
    // need<> rather than init<>: it creates only if absent, so it stays correct
    // when several modules are compiled in a row. init<> would return null the
    // second time and the ensure() would abort.
    //
    // Emulator::Load() does exactly this at System.cpp:1766, well before it
    // loads anything.
    g_fxo->need<patch_engine>();
    g_fxo->get<patch_engine>().append_global_patches();

    // Map the PS3 address space.
    //
    // Emulator::Init() does NOT do this -- only the boot paths in
    // Emulator::Load() do, and precompilation deliberately never boots. Without
    // it vm::get() has no blocks, so vm::alloc() returns 0, ppu_register_range()
    // is handed address 0, and its ensure(vm::page_protect(...)) aborts the
    // process with SIGTRAP the moment firmware finishes installing.
    //
    // Load() calls this immediately before ppu_load_exec for the same reason.
    vm::init();
    auto rootPath = std::filesystem::path(workload.path);

    if (is_vsh) {
      rootPath = g_cfg_vfs.get_dev_flash() + "sys/external/";
    } else {
      if (!std::filesystem::is_directory(rootPath)) {
        rootPath = rootPath.parent_path();
        if (rootPath.filename() == "USRDIR") {
          rootPath = rootPath.parent_path();
        }
      }
    }

    auto &_main = *ensure(g_fxo->try_get<main_ppu_module<lv2_obj>>());

    if (fs::is_file(workload.path)) {
      if (!is_vsh) {
        auto sfoPath = locateParamSfoPath(std::string(rootPath));

        if (!sfoPath.empty()) {
          const auto psf = psf::load_object(sfoPath);
          armsx3_android.warning("title id is %s",
                                psf::get_string(psf, "TITLE_ID"));

          Emu.SetTitleID(std::string(psf::get_string(psf, "TITLE_ID")));
        } else {
          armsx3_android.warning("param.sfo not found");
        }
      }

      // Compile binary first
      armsx3_android.notice("Trying to load binary: %s", workload.path);

      fs::file src{workload.path};
      src = decrypt_self(src);

      const ppu_exec_object obj = src;

      if (obj == elf_error::ok && ppu_load_exec(obj, true, workload.path)) {
        _main.path = workload.path;
      } else {
        armsx3_android.error("Failed to load binary '%s' (%s)", workload.path,
                            obj.get_error());
      }
    }

    // Bulk-init the fixed objects AFTER loading, which is the order
    // Emulator::Load() uses (ppu_load_exec at System.cpp:2603, then
    // g_fxo->init(false) at :2618).
    //
    // Doing it first looks harmless and is not: ppu_load_exec ->
    // ppu_initialize_modules does its own `ensure(g_fxo->init<hle_vars_save>())`,
    // and g_fxo->init returns NULL when the object already exists. So a bulk
    // init beforehand makes that ensure() abort the process.
    g_fxo->init(false, nullptr);

    std::vector<std::string> dir_queue;
    dir_queue.push_back(rootPath.string());

    for (auto &entry :
         std::filesystem::recursive_directory_iterator(rootPath)) {
      if (entry.is_directory()) {
        dir_queue.push_back(entry.path().string());
      }
    }

    std::vector<ppu_module<lv2_obj> *> mod_list;
    armsx3_android.error("Going to analyze executable");

    // FIXME: split states
    if (!is_vsh) {
      if (_main.analyse(0, _main.elf_entry, _main.seg0_code_end,
                        _main.applied_patches, std::vector<u32>{})) {
        Emu.ConfigurePPUCache();
        Emu.SetTestMode();
        armsx3_android.error("Going to precompile main PPU module");
        ppu_initialize(_main);
        mod_list.emplace_back(&_main);
      }
    }

    ppu_precompile(dir_queue, mod_list.empty() ? nullptr : &mod_list, false);

    armsx3_android.error("Finalization");
    g_fxo->reset();

    // Pairs with the vm::init() above. Nothing else unmaps it, since vm::close()
    // is only reached from Emu.Stop() and precompilation never boots, so the
    // blocks this pass mapped outlive it and stay valid.
    //
    // The next vm::init(), either the next workload or Emulator::Load() booting
    // a game, assigns over g_locations. That destroys blocks that are still
    // valid and aborts the process in ~block_t()'s ensure(!is_valid()).
    //
    // Has to come after g_fxo->reset(): vm::close() requires each block to be
    // uniquely owned, and _unmap_block throws "External memory usage at block"
    // if anything still holds one of its shm references.
    vm::close();

    Emu.SetState(system_state::stopped);

    MessageDialog::popPendingProgressId(workload.progressId);

    Progress(env, workload.progressId).success(0);
  }
} static g_compilationQueue;

// Runs the callbacks Emu posts to the main thread.
//
// CallFromMainThread with no wake_up is a POST, not a call: upstream hands it to the GUI
// thread and returns immediately. Running it inline instead executes it under whatever
// locks the caller happens to hold, and lv2_obj::sleep_unlocked posts one while holding
// lv2_obj::g_mutex -- the comment upstream put on that call site says to run it on the main
// thread for exactly that reason. The callback is FinalizeRunRequest, the wake for a
// restored savestate, so it took g_mutex against itself and every thread stopped there:
// loading a state, and saving one (a save stops and restarts into the state), parked with
// the SPUs spinning and the progress overlay frozen on the figure it last drew.
//
// Callers that pass wake_up are synchronising on completion (BlockingCallFromMainThread
// waits on it), so those keep running inline exactly as before.
static struct main_thread_dispatcher {
  std::mutex mutex;
  std::condition_variable cv;
  std::deque<std::function<void()>> queue;
  std::thread worker;
  bool started = false;

  void post(std::function<void()> cb) {
    std::unique_lock lock(mutex);

    if (!started) {
      started = true;
      worker = std::thread([this] { run(); });
      worker.detach();
    }

    queue.push_back(std::move(cb));
    cv.notify_one();
  }

  void run() {
    pthread_setname_np(pthread_self(), "Main Callbacks");

    for (;;) {
      std::function<void()> cb;

      {
        std::unique_lock lock(mutex);
        cv.wait(lock, [this] { return !queue.empty(); });
        cb = std::move(queue.front());
        queue.pop_front();
      }

      // One callback throwing must not take the dispatcher with it: everything posted
      // after it would be dropped, including the savestate wake.
      try {
        cb();
      } catch (const std::exception &e) {
        armsx3_android.error("Main-thread callback threw: %s", e.what());
      } catch (...) {
        armsx3_android.error("Main-thread callback threw an unknown exception");
      }
    }
  }
} g_mainThreadDispatcher;
// Defined further down, next to the JNI bridge it needs. Declared here because the callback
// table below is assembled before it.
static void armsx3_play_sound(const std::string &path, std::optional<f32> volume);


// Defined below, next to the rest of the config helpers.
static std::string armsx3_strip_config_keys(const std::string &yaml, const std::vector<std::string> &keys, std::string &skipped);

// Whether the running game will take a disc swap right now, exactly as the core reports it.
// A game has to register disc-change callbacks first and very few do (SingStar is the usual
// one), and ejecting under one that did not trips an ensure() in disc_change_manager. Eject is
// on while a disc is in, insert while the tray is empty. Both used to be thrown away here, so
// Swap Disc could not tell a game that swaps from one that does not. See _armsx3_changeDisc.
static std::atomic<bool> g_disc_eject_enabled{false};
static std::atomic<bool> g_disc_insert_enabled{false};


// Remote play (remote_play.cpp): keeps a stream on a game that restarts itself.
void remote_play_on_run();

static void setupCallbacks() {
  g_emu_callbacks = emu_callbacks{
      .call_from_main_thread =
          [](std::function<void()> cb, atomic_t<u32> *wake_up) {
            if (wake_up) {
              // The caller is waiting on this one; running it here is what it
              // already did and is what BlockingCallFromMainThread expects.
              cb();
              *wake_up = true;
              wake_up->notify_one();
              return;
            }

            g_mainThreadDispatcher.post(std::move(cb));
          },
      .on_run = [](auto...) { remote_play_on_run(); },
      .on_pause = [](auto...) {},
      .on_resume = [](auto...) {},
      .on_stop = [](auto...) {},
      .on_ready = [](auto...) {},
      .on_missing_fw = [](auto...) {},
      // RPCS3's stop watchdog calls this when shutting the VM down has taken about 10
      // seconds, and again later if it is still going. It was a no-op, so the one thing
      // upstream does about a deadlocked stop -- tell somebody -- did not happen here: the
      // join thread went on spinning, the progress overlay sat at its last figure, and the
      // app looked frozen with nothing in the log to say why.
      //
      // Reported, not aborted. The desktop build offers to terminate, but it asks first, and
      // a stop that is merely slow is not the same as one that is stuck: a savestate write
      // was measured here taking 71 seconds legitimately. Killing the process on a timer
      // would trade a hang for a corrupted save, so this says what is happening and leaves
      // the choice to the user, who can still close the app.
      .on_emulation_stop_no_response =
          [](std::shared_ptr<atomic_t<bool>> closed_successfully,
             int seconds_waiting_already) {
            if (closed_successfully && *closed_successfully) {
              return;
            }

            armsx3_android.error(
                "Emulation has not stopped after %d seconds. A thread is not "
                "responding to the stop request; the app will stay on the last "
                "frame until it does.",
                seconds_waiting_already);

            // Name the threads that have not stopped, and their state flags.
            //
            // This is the whole diagnosis and it cannot be recovered from outside: by the
            // time the hang can be looked at, /proc shows a sleeping thread with no CPU time
            // and nothing about WHY. The flags say whether it was ever told to exit
            // (cpu_flag::exit), whether it is parked waiting (cpu_flag::wait), or whether it
            // never left its initial stopped state, which is what a thread with no CPU time
            // at all suggests.
            idm::select<named_thread<spu_thread>>([](u32 id, spu_thread &spu) {
              armsx3_android.error("  SPU 0x%x has not stopped, state = %s", id,
                                  spu.state.load());
            });
          },
      .on_save_state_progress = [](auto...) {},
      .enable_disc_eject = [](bool enabled) { g_disc_eject_enabled = enabled; },
      .enable_disc_insert = [](bool enabled) { g_disc_insert_enabled = enabled; },
      .handle_taskbar_progress = [](auto...) {},
      .init_kb_handler =
          [](auto...) {
            // Was hardcoded to the null handler, so cellKb reported no keyboard
            // attached no matter what the UI said. Games that want a keyboard --
            // EverQuest Online Adventures, in-game text chat, the debug menus some
            // titles put behind one -- saw nothing at all.
            switch (g_cfg.io.keyboard.get()) {
            case keyboard_handler::null:
              ensure(g_fxo->init<KeyboardHandlerBase, NullKeyboardHandler>(
                  Emu.DeserialManager()));
              break;
            case keyboard_handler::basic:
              ensure(g_fxo->init<KeyboardHandlerBase, virtual_keyboard_handler>(
                  Emu.DeserialManager()));
              break;
            }
          },
      .init_mouse_handler =
          [](auto...) {
            ensure(g_fxo->init<MouseHandlerBase, NullMouseHandler>(
                Emu.DeserialManager()));
          },
      .init_pad_handler =
          [](auto...) {
            ensure(g_fxo->init<named_thread<pad_thread>>(nullptr, nullptr, ""));
          },
      .update_emu_settings = [](auto...) {},
      .save_emu_settings =
          [](auto...) {
            Emulator::SaveSettings(g_cfg.to_string(), Emu.GetTitleID());
          },
      // These five were never set, so they were empty std::functions. Emulator::Load
      // invokes enable_gamemode and get_database_config unconditionally, which
      // aborted the process with
      //   "bad_function_call was thrown in -fno-exceptions mode"
      // the moment anything booted -- including Boot XMB.
      //
      // GameMode is a Linux desktop daemon and has no Android equivalent, so it is
      // a no-op.
      .enable_gamemode = [](bool) {},
      // Recommended settings for this title, as a config YAML string.
      //
      // This used to return a PATH, which was simply the wrong thing: Emulator::Load
      // takes the return value as the config CONTENT and hands it to BootGame as
      // db_config, so what it actually got was a filename that failed to parse and was
      // discarded. The feature has therefore never done anything here.
      //
      // Desktop reaches api.rpcs3.net through Qt's downloader and parses the JSON with
      // QJsonDocument, neither of which exists in this build. The app fetches and splits
      // the database instead (see ConfigDatabase.kt), leaving one YAML per title on disk,
      // so all that is needed here is to read it back.
      // Drop the keys the user owns for this title from a database entry, so what is left can
      // be applied without overwriting a setting they chose themselves. Keys arrive as
      // "Section@@Key" and cover the block they name, matching the app's own path format.
      .get_database_config =
          [](const std::string &title_id) -> std::string {
            if (title_id.empty()) {
              return {};
            }

            const std::string path =
                fs::get_config_dir(true) + "config_db/" + title_id + ".yml";

            if (!fs::is_file(path)) {
              return {};
            }

            fs::file config{path};
            if (!config) {
              return {};
            }

            std::string yaml = config.to_string();

            // Settings this title's own configuration owns, one "Section@@Key" per line,
            // written by the app before boot.
            //
            // The core applies a database entry OVER the user's config (Emulator::Load only
            // skips it for a custom config FILE, which this port does not write), so without
            // this a per-game choice could never win against a database entry for the same
            // key. Reported as Helldivers running on the PPU interpreter with the settings
            // screen showing the recompiler: the database sets the decoder, and nothing said so.
            std::vector<std::string> owned;

            if (fs::file keys{fs::get_config_dir(true) + "config_db_user/" + title_id + ".keys"})
            {
              std::string text = keys.to_string();

              for (usz pos = 0; pos < text.size();)
              {
                const usz eol = text.find('\n', pos);
                std::string line = text.substr(pos, (eol == umax ? text.size() : eol) - pos);
                pos = (eol == umax ? text.size() : eol + 1);

                while (!line.empty() && (line.back() == '\r' || line.back() == ' '))
                {
                  line.pop_back();
                }

                if (!line.empty())
                {
                  owned.push_back(std::move(line));
                }
              }
            }

            if (!owned.empty())
            {
              std::string skipped;
              yaml = armsx3_strip_config_keys(yaml, owned, skipped);

              if (!skipped.empty())
              {
                armsx3_android.success("database config for %s: skipped %s (set for this game)",
                                      title_id, skipped);
              }
            }

            // At success level, which reaches logcat, where notice does not. This is the only
            // record that a title booted with settings the user never chose, and without it a
            // bad database entry is indistinguishable from an emulator regression: it is
            // per-title, so it breaks exactly the game it was meant to help. Naming the keys
            // makes the first question on any "this got slower" report answerable by grep.
            std::string keys;
            usz listed = 0;

            for (usz pos = 0; pos < yaml.size() && listed < 24;) {
              const usz eol = yaml.find('\n', pos);
              const std::string_view line(yaml.data() + pos,
                                          (eol == umax ? yaml.size() : eol) - pos);
              pos = (eol == umax ? yaml.size() : eol + 1);

              const usz start = line.find_first_not_of(" \t-");
              const usz colon = line.find(':');

              if (start == umax || colon == umax || colon <= start || line[start] == '#') {
                continue;
              }

              if (!keys.empty()) {
                keys += ", ";
              }

              keys += std::string(line.substr(start, colon - start));
              listed++;
            }

            armsx3_android.success("database config applied to %s: %s", title_id,
                                  keys.empty() ? "(empty)" : keys.c_str());
            return yaml;
          },
      .get_photo_path = [](std::string_view) { return std::string{}; },
      .try_to_quit = [](bool, std::function<void()> on_exit) {
        if (on_exit) on_exit();
        return true;
      },
      .make_video_source = []() -> std::unique_ptr<video_source> { return nullptr; },
      .close_gs_frame = [](auto...) {},
      .get_gs_frame = [] { return std::make_unique<GraphicsFrame>(); },
      .get_camera_handler =
          [](auto...) { return std::make_shared<null_camera_handler>(); },
      // A game's own music player (cellMusic: custom soundtracks from dev_hdd0/music) plays
      // through the app's media player. "Null" in the core settings keeps it silent.
      .get_music_handler =
          [](auto...) -> std::shared_ptr<music_handler_base> {
            if (g_cfg.audio.music == music_handler::null) {
              return std::make_shared<null_music_handler>();
            }
            return armsx3_make_music_handler();
          },
      // ARMSX3: the earlier fork injected a pad-handler FACTORY here via a
      // `create_pad_handler` callback that no longer exists -- upstream's
      // EmuCallbacks only has `init_pad_handler(std::string_view title_id)`,
      // and pad_thread::GetHandler() owns construction now. The Android-only
      // virtual_pad case lives there instead (guarded by __ANDROID__, matching
      // the enum in Emu/Io/pad_config_types.h), so upstream keeps ownership of
      // the switch and we do not have to re-list every handler it gains.
      .init_gs_render =
          [](utils::serial *ar) {
            // ARMSX3: the GL backend targets OpenGL ES 3.2 (see
            // Emu/RSX/GL/OpenGL_ES.hpp). It is also the only path that can run on
            // ANGLE, which is why it exists on a Vulkan-capable platform at all.
            rsx::create_render_thread(ar);
          },
      .get_audio =
          [](auto...) {
            std::shared_ptr<AudioBackend> result;

            switch (g_cfg.audio.renderer.get()) {
            case audio_renderer::null:
              result = std::make_shared<NullAudioBackend>();
              break;

            case audio_renderer::oboe:
              result = std::make_shared<OboeBackend>();
              break;

            case audio_renderer::cubeb:
            default:
              result = std::make_shared<CubebBackend>();
              break;
            }

            if (!result->Initialized()) {
              armsx3_android.error(
                  "Audio renderer %s could not be initialized, using a Null "
                  "renderer instead. Make sure that no other application is "
                  "running that might block audio access (e.g. Netflix).",
                  result->GetName());
              result = std::make_shared<NullAudioBackend>();
            }
            return result;
          },
      .get_audio_enumerator = [](auto...) { return nullptr; },
      .get_msg_dialog = [] { return std::make_shared<MessageDialog>(); },
      .get_osk_dialog = [](auto...) { return nullptr; },
      .get_save_dialog =
          [](auto...) { return std::make_unique<OverlaySaveDialog>(); },
      .get_sendmessage_dialog = [](auto...) { return nullptr; },
      .get_recvmessage_dialog = [](auto...) { return nullptr; },
      .get_trophy_notification_dialog =
          [](auto...) { return std::make_unique<OverlayTrophyNotification>(); },
      .get_localized_string = [](localized_string_id id,
                                 const char *args) -> std::string {
        const auto *entry = find_localized_string(id);
        if (!entry) {
          return "";
        }
        return substitute_arg<char>(entry->first, args ? args : "");
      },
      .get_localized_u32string = [](localized_string_id id,
                                    const char *args) -> std::u32string {
        const auto *entry = find_localized_string(id);
        if (!entry) {
          return U"";
        }
        // Trophy names reach this one, so the argument has to be decoded rather
        // than widened byte by byte.
        const std::u32string arg = utf8_to_u32string(args ? args : "");
        return substitute_arg<char32_t>(entry->second, arg);
      },
      .get_localized_setting = [](auto...) { return ""; },
      .play_sound = armsx3_play_sound,
      .get_image_info = [](auto...) { return false; },
      .get_scaled_image = [](auto...) { return false; },
      .resolve_path =
          [](std::string_view arg) {
            std::error_code ec;
            auto result =
                std::filesystem::weakly_canonical(
                    std::filesystem::path(fmt::replace_all(arg, "\\", "/")), ec)
                    .string();
            return ec ? std::string(arg) : result;
          },
      .get_font_dirs = [](auto...) { return std::vector<std::string>(); },
      .on_install_pkgs =
          [](const std::vector<std::string> &pkgs, bool from_optical_drive) {
            for (const std::string &pkg : pkgs) {
              if (!rpcs3::utils::install_pkg(pkg, from_optical_drive)) {
                armsx3_android.error("cd install pkgs: failed to install %s",
                                    pkg);
                return false;
              }
            }
            return true;
          },
      .add_breakpoint = [](auto...) {},
      .display_sleep_control_supported = [](auto...) { return false; },
      .enable_display_sleep = [](auto...) {},
      .check_microphone_permissions = [](auto...) {},
  };
}

static bool initVirtualPad(const std::shared_ptr<Pad> &pad) {
  u32 pclass_profile = 0;

  // What KIND of controller this claims to be.
  //
  // This was hardcoded to STANDARD, so every port always answered "ordinary pad" to
  // cellPadPeriphGetInfo. Instrument titles ask exactly that question and will not start
  // without the right answer, which put the whole genre -- Guitar Hero, Rock Band, DJ Hero,
  // dance mats -- out of reach with no way for a user to say otherwise. The value has always
  // existed per port in the input config; nothing here read it.
  u32 class_type = CELL_PAD_PCLASS_TYPE_STANDARD;
  u16 vendor_id = 0;
  u16 product_id = 0;
  u32 capabilities = CELL_PAD_CAPABILITY_PS3_CONFORMITY |
                     CELL_PAD_CAPABILITY_PRESS_MODE |
                     CELL_PAD_CAPABILITY_HP_ANALOG_STICK |
                     CELL_PAD_CAPABILITY_ACTUATOR | CELL_PAD_CAPABILITY_SENSOR_MODE;

  if (pad->m_player_id < g_cfg_input.player.size()) {
    if (const cfg_player *player_config = g_cfg_input.player[pad->m_player_id]) {
      class_type = player_config->config.device_class_type;

      // A class alone is not enough: these games identify the instrument by vendor and
      // product, so reporting a guitar with no identity answers half the question. Upstream
      // matches a configured vendor/product pair against the class list; a virtual pad has
      // no such pair, so adopt the first real product of the chosen class and report its
      // profile and capabilities with it.
      if (class_type != CELL_PAD_PCLASS_TYPE_STANDARD) {
        const std::vector<input::product_info> products =
            input::get_products_by_class(class_type);

        if (!products.empty()) {
          pclass_profile = products.front().pclass_profile;
          capabilities = products.front().capabilites;
          vendor_id = products.front().vendor_id;
          product_id = products.front().product_id;
        }
      }
    }
  }

  // Only player 1 starts CONNECTED. Ports 2-7 exist but report nothing plugged in until a device
  // actually drives them (see the hot-plug in _armsx3_overlayPadData).
  //
  // Claiming all seven ports for the virtual handler is what lets a second controller work at all,
  // but "the port exists" and "a controller is plugged into it" are different things, and Init
  // conflated them: every port came up CONNECTED, so games saw SEVEN pads permanently attached.
  // Reported on LittleBigPlanet 2, which reacts to the connected count -- it behaved as though
  // 4+ controllers were present at all times.
  //
  // Namco light-gun arcade games (USIO "Shooter Games") send their gun recoil to pads 3 and 4 with
  // cellPadSetActDirect, which drops it for a pad that is not connected. Those two report connected
  // for those games, so the recoil reaches _armsx3_getPadRumble, which folds it into pad 1.
  // (Arcade support ported from cAmSX3 by Psy3d.)
  const bool arcade_gun_pad = g_cfg.io.usio_mode == usio_handler_mode::shooter_games &&
                              (pad->m_player_id == 2 || pad->m_player_id == 3);
  const u32 initial_status =
      (pad->m_player_id == 0 || arcade_gun_pad) ? CELL_PAD_STATUS_CONNECTED : 0;

  // Say what this port is about to claim to be.
  //
  // warning, not notice: Android's logcat sink drops anything below it, and this is exactly
  // the line someone needs when an instrument title still will not start. There is no other
  // way to tell whether the class reached the core: the value the app stores, the value in
  // Default.yml and the value a pad reports can all disagree, and only the last one matters.
  armsx3_android.warning(
      "pad: port %u reports class %u (vendor %04x product %04x profile %u)",
      pad->m_player_id, class_type, vendor_id, product_id, u32{pclass_profile});

  pad->Init(initial_status, capabilities, CELL_PAD_DEV_TYPE_STANDARD, class_type,
            pclass_profile, vendor_id, product_id, 50);

  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_UP);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_DOWN);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_LEFT);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_RIGHT);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_CROSS);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_SQUARE);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_CIRCLE);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_TRIANGLE);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_L1);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_L2);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_L3);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_R1);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL2, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_R2);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_R3);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_START);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_SELECT);
  pad->m_buttons.emplace_back(CELL_PAD_BTN_OFFSET_DIGITAL1, std::vector<std::set<u32>>{},
                              CELL_PAD_CTRL_PS);

  pad->m_sticks[0] = AnalogStick(CELL_PAD_BTN_OFFSET_ANALOG_LEFT_X, {}, {});
  pad->m_sticks[1] = AnalogStick(CELL_PAD_BTN_OFFSET_ANALOG_LEFT_Y, {}, {});
  pad->m_sticks[2] = AnalogStick(CELL_PAD_BTN_OFFSET_ANALOG_RIGHT_X, {}, {});
  pad->m_sticks[3] = AnalogStick(CELL_PAD_BTN_OFFSET_ANALOG_RIGHT_Y, {}, {});

  pad->m_sensors[0] =
      AnalogSensor(CELL_PAD_BTN_OFFSET_SENSOR_X, 0, 0, 0, DEFAULT_MOTION_X);
  pad->m_sensors[1] =
      AnalogSensor(CELL_PAD_BTN_OFFSET_SENSOR_Y, 0, 0, 0, DEFAULT_MOTION_Y);
  pad->m_sensors[2] =
      AnalogSensor(CELL_PAD_BTN_OFFSET_SENSOR_Z, 0, 0, 0, DEFAULT_MOTION_Z);
  pad->m_sensors[3] =
      AnalogSensor(CELL_PAD_BTN_OFFSET_SENSOR_G, 0, 0, 0, DEFAULT_MOTION_G);

  pad->m_vibrate_motors[0] = VibrateMotor(true);
  pad->m_vibrate_motors[1] = VibrateMotor(false);

  if (pad->m_player_id < g_virtual_pads.size()) {
    std::lock_guard lock(g_virtual_pad_mutex);
    g_virtual_pads[pad->m_player_id] = pad;
  }
  return true;
}

// pad_thread::open_home_menu() does not return until the menu is dismissed, and the menu is
// drawn by the renderer. Two rules follow from that, and every caller here was breaking one:
//
//  - It must not run on a thread that dismissing the menu depends on. The pad-data path below
//    is one: opening the menu inline stopped the very button events that would have closed it
//    from ever reaching the pad.
//  - It must not be opened when there is no surface to draw on. A menu nobody can see is a menu
//    nobody can dismiss, and it has already taken pad input away from the game. That is what
//    "the game freezes but the audio is still playing" turned out to be.
//
// So: refuse it without a window, and always run it detached.
static void open_home_menu_async() {
  if (g_native_window.load() == nullptr) {
    armsx3_android.warning("home menu requested with no surface to draw it on; ignoring");
    return;
  }

  std::thread([] {
    if (auto padThread = pad::get_pad_thread(true)) {
      padThread->open_home_menu();
    }
  }).detach();
}

// Remove named keys, and any block they open, from a config YAML.
//
// Two spaces per level, which is what both RPCS3 writes and the database ships. A key's path is
// its section names and its own name joined with "@@", the same spelling the app uses for a
// config node, so the two sides need no translation table. Section headers left with nothing
// under them are dropped too: the core reports a section that is no longer a map as an error.
static std::string armsx3_strip_config_keys(const std::string &yaml,
                                           const std::vector<std::string> &keys,
                                           std::string &skipped) {
  std::vector<std::string> lines;
  std::vector<std::string> path;
  int skip_indent = -1;

  for (usz pos = 0; pos < yaml.size();) {
    const usz eol = yaml.find('\n', pos);
    std::string line = yaml.substr(pos, (eol == umax ? yaml.size() : eol) - pos);
    pos = (eol == umax ? yaml.size() : eol + 1);

    const usz first = line.find_first_not_of(' ');
    const bool blank = first == umax || line[first] == '#';
    const int indent = blank ? 0 : static_cast<int>(first / 2);

    if (skip_indent >= 0) {
      if (blank || indent > skip_indent) {
        continue;
      }

      skip_indent = -1;
    }

    if (!blank) {
      const usz colon = line.find(':', first);

      if (colon != umax) {
        path.resize(std::min<usz>(path.size(), static_cast<usz>(indent)));
        path.push_back(line.substr(first, colon - first));

        std::string full;

        for (const auto &part : path) {
          if (!full.empty()) {
            full += "@@";
          }

          full += part;
        }

        if (std::find(keys.begin(), keys.end(), full) != keys.end()) {
          if (!skipped.empty()) {
            skipped += ", ";
          }

          skipped += full;
          skip_indent = indent;
          continue;
        }
      }
    }

    lines.push_back(std::move(line));
  }

  std::string out;

  for (usz i = 0; i < lines.size(); i++) {
    const std::string &line = lines[i];
    const usz first = line.find_first_not_of(' ');
    const bool header = first != umax && line.back() == ':';

    if (header) {
      const int indent = static_cast<int>(first / 2);
      bool has_children = false;

      for (usz j = i + 1; j < lines.size(); j++) {
        const usz next = lines[j].find_first_not_of(' ');

        if (next == umax) {
          continue;
        }

        has_children = static_cast<int>(next / 2) > indent;
        break;
      }

      if (!has_children) {
        continue;
      }
    }

    out += line;
    out += '\n';
  }

  return out;
}

u64 cellpad_read_count(u32 port_no);
extern atomic_t<bool> g_usio_input_active; // usio.cpp

// How many times the game has read this pad port (cellPadGetData and friends), for the input
// layer's pacing: a button change is held until the game has read it once. -1 for a bad port.
extern "C" long long _armsx3_padReadCount(int port) {
  if (port < 0 || port >= CELL_PAD_MAX_PORT_NUM) {
    return -1;
  }

  // The arcade games read the I/O board, so cellPad reads say nothing about what they have seen.
  // -1 keeps the fixed 40 ms hold for them. (From cAmSX3 by Psy3d.)
  if (g_usio_input_active) {
    return -1;
  }

  return static_cast<long long>(cellpad_read_count(static_cast<u32>(port)));
}

extern "C" bool _armsx3_overlayPadData(int port, int digital1, int digital2,
                                      int leftStickX, int leftStickY,
                                      int rightStickX, int rightStickY) {

  if (port < 0 || static_cast<usz>(port) >= g_virtual_pads.size()) {
    return false;
  }

  auto pad = [port] {
    std::shared_ptr<Pad> result;
    std::lock_guard lock(g_virtual_pad_mutex);
    result = g_virtual_pads[port];
    return result;
  }();

  if (pad == nullptr) {
    return false;
  }

  // Hot-plug: this port is being driven, so report it connected from now on. Ports 2-7 start
  // disconnected precisely so a game is not told about controllers nobody has.
  if (!(pad->m_port_status & CELL_PAD_STATUS_CONNECTED)) {
    pad->m_port_status |= CELL_PAD_STATUS_CONNECTED | CELL_PAD_STATUS_ASSIGN_CHANGES;
  }

  const auto &pressure = g_virtual_pad_pressure[port];

  // Namco arcade games read their stick through the I/O board as four switches, which usio.yml puts
  // on the D-pad; Android's analog sticks never reach those bindings. So in the arcade games that
  // are not gun games (Tekken, TTT2, Dragon Ball, Gundam, Taiko), the left stick also presses the
  // D-pad, on both players' controllers, like an arcade lever.
  // Gundam Extreme Vs. Full Boost goes further, as the desktop "Gundam" pad profile does: the stick
  // then reads as centred, and R3 presses R2. (Arcade support ported from cAmSX3 by Psy3d.)
  if ((port == 0 || port == 1) && g_cfg.io.usio_mode != usio_handler_mode::shooter_games &&
      arcade_log::is_game(Emu.GetTitleID())) {
    constexpr int lever_threshold = 64; // stick values are 0..255, 128 = centre
    if (leftStickX < 128 - lever_threshold) digital1 |= CELL_PAD_CTRL_LEFT;
    if (leftStickX > 128 + lever_threshold) digital1 |= CELL_PAD_CTRL_RIGHT;
    if (leftStickY < 128 - lever_threshold) digital1 |= CELL_PAD_CTRL_UP;
    if (leftStickY > 128 + lever_threshold) digital1 |= CELL_PAD_CTRL_DOWN;
    if (Emu.GetTitleID() == "EXVSFB000") {
      leftStickX = 128;
      leftStickY = 128;
      if (digital1 & CELL_PAD_CTRL_R3) {
        digital1 &= ~CELL_PAD_CTRL_R3;
        digital2 |= CELL_PAD_CTRL_R2;
      }
    }
  }

  for (auto &btn : pad->m_buttons) {
    if (btn.m_offset == CELL_PAD_BTN_OFFSET_DIGITAL1) {
      btn.m_pressed = (digital1 & btn.m_outKeyCode) != 0;

      if (btn.m_outKeyCode == CELL_PAD_CTRL_PS && btn.m_pressed) {
        open_home_menu_async();
      }

    } else if (btn.m_offset == CELL_PAD_BTN_OFFSET_DIGITAL2) {
      btn.m_pressed = (digital2 & btn.m_outKeyCode) != 0;
    }

    // A pressed button was worth exactly 255, which is what cellPad copies into
    // the press byte a game reads for analog buttons -- so every pressure-capable
    // button on this port was fully digital no matter what the hardware sent. A
    // physical L2/R2 went 0 to 100 with no half-press (reported on Iron Man's
    // hover tutorial, which cannot be passed without one), and the touch overlay's
    // pressure modifier set a value that was discarded here.
    const int idx = pressure_index_for(btn.m_offset, btn.m_outKeyCode);
    const int analog = idx < 0 ? 0 : pressure[idx].load(std::memory_order_relaxed);

    // 0 means no analog source is driving this button -- every button on a pad
    // without analog buttons -- so the digital answer stays the default.
    btn.m_value = !btn.m_pressed ? 0 : (analog <= 0 ? 255 : analog);
  }

  pad->m_sticks[0].m_value = leftStickX;
  pad->m_sticks[1].m_value = leftStickY;
  pad->m_sticks[2].m_value = rightStickX;
  pad->m_sticks[3].m_value = rightStickY;

  // The stick angle, as every desktop pad handler sets it (PadHandlerBase::get_mapping). The arcade
  // I/O board turns its change into wheel rotation: Deadstorm Pirates' ship wheel is turned by
  // spinning a stick in circles, and without it the wheel never moved. Same math as
  // ConvertToSquirclePoint + ConvertAngleToU8, on the stick values before the Y flip the desktop
  // handlers apply (y = 255 - m_sticks[odd]). (Arcade support ported from cAmSX3 by Psy3d.)
  const auto stick_angle = [](int x_value, int y_value) -> u8 {
    constexpr f32 radius = 127.5f;
    const f32 x = (static_cast<f32>(x_value) - radius) / radius;
    const f32 y = (static_cast<f32>(255 - y_value) - radius) / radius;
    if (std::sqrt(x * x + y * y) < 0.5f) {
      return 0;
    }
    constexpr f32 two_pi = std::numbers::pi_v<f32> * 2;
    f32 angle = -std::atan2(y, x);
    if (angle < 0) {
      angle += two_pi;
    }
    return static_cast<u8>(std::round(angle / two_pi * 0x100));
  };
  pad->m_angles[0] = stick_angle(leftStickX, leftStickY);
  pad->m_angles[1] = stick_angle(rightStickX, rightStickY);
  return true;
}

// Analog pressure for this port's pressure-capable buttons. `values` is in press
// offset order (CELL_PAD_BTN_OFFSET_PRESS_RIGHT..PRESS_R2), each 1..255, or 0 to
// leave that button digital.
//
// Separate from _armsx3_overlayPadData so the pressure survives a snapshot push
// that does not carry it: the caller sets pressure when a trigger moves and pushes
// the whole pad on every input event, and the two orders must both work.
extern "C" bool _armsx3_overlayPadPressure(int port, const int *values,
                                          int count) {
  if (port < 0 || static_cast<usz>(port) >= g_virtual_pad_pressure.size() ||
      values == nullptr) {
    return false;
  }

  // Tolerate a shorter or longer array than this core knows about, so glue and
  // core can be updated independently without one truncating the other's pad.
  const int n = std::min(count, PRESSURE_COUNT);

  for (int i = 0; i < n; i++) {
    g_virtual_pad_pressure[port][i].store(std::clamp(values[i], 0, 255),
                                          std::memory_order_relaxed);
  }

  return true;
}

// One key transition from the UI, for the emulated PS3 keyboard.
//
// androidKeyCode is an android.view.KeyEvent keycode; unicode is what
// KeyEvent.getUnicodeChar() produced for it (0 when the key has no character, and
// the overlay consumer is the only thing that reads it -- cellKb derives its own
// character from the raw code plus the live modifier state).
//
// Returns false when nothing consumed the key: no game running, the keyboard
// handler set to Null, or a key the PS3 keyboard has no equivalent of. The caller
// uses that to decide whether to let the key fall through to the front end.
extern "C" bool _armsx3_keyboardKey(int androidKeyCode, int unicode, bool pressed,
                                   bool repeat) {
  return handle_android_key(androidKeyCode, static_cast<char32_t>(unicode),
                            pressed, repeat);
}

// ---------------------------------------------------------------------------
// RPCN
//
// The core has had a complete RPCN client all along -- rpcn_client, rpcn_config and the
// localized login/creation error strings are all compiled into this library. What it never
// had on Android was a way in: "PSN status" was surfaced as a BOOLEAN that could only pick
// Disconnected or Simulated, so np_psn_status::psn_rpcn had no writer anywhere in the app,
// and there was no screen to enter an NPID, a password or a server. Online was not broken
// here, it was unreachable.
//
// These are separate exports rather than extra parameters on an existing one for the reason
// given above _armsx3_setSocInfo: the core is dlopen()ed and updated independently of the JNI
// glue, so widening a shipped export makes older glue call it with garbage.
//
// Every one of these blocks on the network. They are called from a background thread on the
// Kotlin side; nothing here may run on the UI thread.

// The config, as JSON, so one call carries the whole account rather than five.
// Server descriptions are free text the user typed, so they can contain the two characters
// that would otherwise end the field and hand the parser garbage.
static std::string json_escape(std::string_view in) {
  std::string out;
  out.reserve(in.size());

  for (const char c : in) {
    switch (c) {
    case '"': out += "\\\""; break;
    case '\\': out += "\\\\"; break;
    case '\n': out += "\\n"; break;
    case '\r': out += "\\r"; break;
    case '\t': out += "\\t"; break;
    default:
      // Anything below 0x20 is illegal unescaped in JSON; nothing here needs it.
      if (static_cast<unsigned char>(c) >= 0x20) out += c;
      break;
    }
  }

  return out;
}

extern "C" const char *_armsx3_rpcnGetConfig() {
  static thread_local std::string result;

  g_cfg_rpcn.load();

  std::string hosts;
  for (const auto &[desc, addr] : g_cfg_rpcn.get_hosts()) {
    if (!hosts.empty()) hosts += ",";
    fmt::append(hosts, R"({"desc":"%s","host":"%s"})", json_escape(desc),
                json_escape(addr));
  }

  // hasPassword, not the password: cfg_rpcn stores it in PLAINTEXT in rpcn.yml
  // (set_password is a straight from_string), so there is nothing safe to hand back and
  // no reason to -- the UI only ever needs to know whether one is set.
  result = fmt::format(
      R"({"host":"%s","npid":"%s","hasPassword":%s,"hasToken":%s,"ipv6":%s,"hosts":[%s]})",
      json_escape(g_cfg_rpcn.get_host()), json_escape(g_cfg_rpcn.get_npid()),
      g_cfg_rpcn.get_password().empty() ? "false" : "true",
      g_cfg_rpcn.get_token().empty() ? "false" : "true",
      g_cfg_rpcn.get_ipv6_support() ? "true" : "false", hosts);

  return result.c_str();
}

// Save whatever is non-empty. Empty means "leave alone", so the UI can save a host without
// resending a password it never displayed.
// RPCN is never given the password a player types. RPCS3 derives one from it (derive_password in
// rpcn_settings_dialog.cpp: PBKDF2 with SHA3-256 over this salt, as 64 hex digits), makes its
// accounts with that and signs in with that, so an account made in RPCS3 only signs in here the
// same way. ARMSX3 used to send the password as typed, and players got in by pasting the derived
// string out of RPCS3's rpcn.yml instead.
static std::string derive_rpcn_password(std::string_view typed) {
  static constexpr std::string_view salt = "No matter where you go, everybody's connected.";

  u8 digest[WC_SHA3_256_DIGEST_SIZE];

  if (wc_PBKDF2(digest, reinterpret_cast<const u8 *>(typed.data()), ::narrow<s32>(typed.size()),
                reinterpret_cast<const u8 *>(salt.data()), ::narrow<s32>(salt.size()), 200'000,
                WC_SHA3_256_DIGEST_SIZE, WC_SHA3_256) != 0) {
    return {};
  }

  constexpr auto hex = "0123456789ABCDEF";
  std::string derived(WC_SHA3_256_DIGEST_SIZE * 2, '0');

  for (usz i = 0; i < WC_SHA3_256_DIGEST_SIZE; i++) {
    derived[i * 2] = hex[digest[i] >> 4];
    derived[i * 2 + 1] = hex[digest[i] & 15];
  }

  return derived;
}

// Already derived: what RPCS3 keeps in rpcn.yml, pasted in by players who found that worked.
static bool is_derived_rpcn_password(std::string_view text) {
  return text.size() == WC_SHA3_256_DIGEST_SIZE * 2 &&
         std::all_of(text.begin(), text.end(),
                     [](char c) { return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F'); });
}

// The forms of a typed password to offer RPCN, in order: derived, as RPCS3 does, then as typed,
// which is what an account made with an older ARMSX3 was made with.
static std::vector<std::string> rpcn_password_forms(std::string_view typed) {
  if (is_derived_rpcn_password(typed)) {
    return {std::string(typed)};
  }

  std::vector<std::string> forms;

  if (std::string derived = derive_rpcn_password(typed); !derived.empty()) {
    forms.push_back(std::move(derived));
  }

  forms.emplace_back(typed);
  return forms;
}

extern "C" void _armsx3_rpcnSetConfig(std::string_view host, std::string_view npid,
                                     std::string_view password, std::string_view token) {
  g_cfg_rpcn.load();

  if (!host.empty()) g_cfg_rpcn.set_host(host);
  if (!npid.empty()) g_cfg_rpcn.set_npid(npid);
  if (!password.empty()) g_cfg_rpcn.set_password(password);
  if (!token.empty()) g_cfg_rpcn.set_token(token);

  g_cfg_rpcn.save();
}

// Everything below reports failure as a human sentence, empty meaning success.
//
// Returning ErrorType/rpcn_state integers would mean a second copy of both enums on the
// Kotlin side, kept in step by hand across a dlopen boundary that is explicitly allowed to
// version-skew. The strings are the contract instead.
static thread_local std::string s_rpcn_result;

static const char *rpcn_ok() {
  s_rpcn_result.clear();
  return s_rpcn_result.c_str();
}

static const char *rpcn_fail(std::string message) {
  s_rpcn_result = std::move(message);
  armsx3_android.error("RPCN: %s", s_rpcn_result);
  return s_rpcn_result.c_str();
}

static std::string rpcn_describe(rpcn::ErrorType error) {
  switch (error) {
  case rpcn::ErrorType::NoError: return {};
  case rpcn::ErrorType::CreationExistingUsername:
    return "An account with that username already exists.";
  case rpcn::ErrorType::CreationExistingEmail:
    return "An account with that email address already exists.";
  case rpcn::ErrorType::CreationBannedEmailProvider:
    return "That email provider is not accepted by the server.";
  case rpcn::ErrorType::CreationError:
    return "The server refused to create the account.";
  case rpcn::ErrorType::InvalidInput:
    return "The server rejected those details. Usernames are 3-16 characters, "
           "letters, numbers, - and _ only.";
  case rpcn::ErrorType::TooSoon:
    return "Too soon since the last attempt. Wait a few minutes and try again.";
  case rpcn::ErrorType::LoginInvalidUsername: return "Unknown username.";
  case rpcn::ErrorType::LoginInvalidPassword: return "Wrong password.";
  case rpcn::ErrorType::LoginInvalidToken:
    return "That activation code is missing or wrong. Enter the code from the email, or send a new one.";
  case rpcn::ErrorType::LoginAlreadyLoggedIn:
    return "That account is already logged in somewhere else.";
  case rpcn::ErrorType::LoginError: return "The server refused the login.";

  // These three were reaching users as "Server error 1" and the like, which says nothing about
  // what to do. Malformed in particular is OUR fault, not the server's: it means a required
  // field was sent empty, which is exactly what Reset password did when the email box was
  // hidden outside account creation.
  case rpcn::ErrorType::Malformed:
    return "The request was incomplete -- a required field was empty. This is a bug; please "
           "report which button you pressed.";
  case rpcn::ErrorType::Invalid:
    return "The server rejected that request as out of order. Sign in first, then try again.";
  default: return fmt::format("Unexpected server error %d.", static_cast<int>(error));
  }
}

// What the account screen shows on entry, so "did it remember me?" has an answer without
// pressing anything.
//
// RPCN has no persistent session: every connection re-authenticates from the saved
// credentials, and the client is destroyed as soon as the last shared_ptr to it goes. So
// "logged in" is not a thing that survives a restart -- the ACCOUNT is what persists, and
// that is what this reports. Live connection state is included when a client happens to
// exist (a game is online), via peek_instance so that asking does not create one.
extern "C" const char *_armsx3_rpcnStatus() {
  static thread_local std::string result;

  g_cfg_rpcn.load();

  const std::string npid = g_cfg_rpcn.get_npid();
  const bool configured = !npid.empty() && !g_cfg_rpcn.get_password().empty();

  bool connected = false, authentified = false;
  std::string online_name;

  if (const auto rpcn = rpcn::rpcn_client::peek_instance()) {
    connected = rpcn->is_connected();
    authentified = rpcn->is_authentified();
    if (authentified) online_name = rpcn->get_online_name();
  }

  result = fmt::format(
      R"({"configured":%s,"npid":"%s","connected":%s,"authentified":%s,"onlineName":"%s"})",
      configured ? "true" : "false", json_escape(npid),
      connected ? "true" : "false", authentified ? "true" : "false",
      json_escape(online_name));

  return result.c_str();
}

// Whether an RPCN session is signed in right now, polled while a game runs so the app can keep
// that session reachable in the background (OnlineSession). Unlike _armsx3_rpcnStatus it does not
// reload rpcn.yml, which logs a line each time, and like it never creates a client.
extern "C" bool _armsx3_rpcnSignedIn() {
  const auto rpcn = rpcn::rpcn_client::peek_instance();
  return rpcn && rpcn->is_authentified();
}

// The phone's microphones, for the one picked in Audio settings: one "<Android device id>\t<name>" per
// line, where the name is what the settings store. Android lists input devices to Java only, and a
// device gets a new id each time it is plugged in, so the app sends the list again before a game
// starts (oboe_capture).
extern "C" void _armsx3_setMicDevices(std::string_view list) {
  std::vector<std::pair<std::string, s32>> devices;

  for (const std::string &line : fmt::split(list, {"\n"})) {
    const usz tab = line.find('\t');
    s32 id = 0;

    if (tab == std::string::npos ||
        std::from_chars(line.data(), line.data() + tab, id).ec != std::errc{}) {
      continue;
    }

    devices.emplace_back(line.substr(tab + 1), id);
  }

  oboe_capture::set_devices(std::move(devices));
}

// The microphone test in Audio settings: the capture a game gets (oboe_capture, at the rate and channel
// count cellMic asks for most), reduced to how loud it is
static std::mutex s_mic_test_mutex;
static std::unique_ptr<oboe_capture> s_mic_test;
static float s_mic_test_level = 0.0f;

extern "C" bool _armsx3_micTestStart(std::string_view device) {
  std::lock_guard lock(s_mic_test_mutex);

  s_mic_test = std::make_unique<oboe_capture>();
  s_mic_test_level = 0.0f;

  if (!s_mic_test->open(std::string(device), 48000, 1) || !s_mic_test->start()) {
    s_mic_test.reset();
    return false;
  }

  return true;
}

// How loud what arrived since the last call was, 0 to 1 over -60 to 0 dBFS; -1 with no test running
extern "C" float _armsx3_micTestLevel() {
  std::lock_guard lock(s_mic_test_mutex);

  if (!s_mic_test) {
    return -1.0f;
  }

  std::array<s16, 2400> buf;
  u64 count = 0;
  f64 sum = 0;

  while (true) {
    const u32 read = s_mic_test->read(buf.data(), ::size32(buf));

    for (u32 i = 0; i < read; i++) {
      sum += static_cast<f64>(buf[i]) * buf[i];
    }

    count += read;

    if (read < buf.size()) {
      break;
    }
  }

  // Nothing new since the last call: keep the last reading rather than flicker to silence
  if (count) {
    const f64 rms = std::sqrt(sum / count) / 32768.0;
    s_mic_test_level = static_cast<float>(std::clamp((20.0 * std::log10(std::max(rms, 1e-6)) + 60.0) / 60.0, 0.0, 1.0));
  }

  return s_mic_test_level;
}

extern "C" void _armsx3_micTestStop() {
  std::lock_guard lock(s_mic_test_mutex);
  s_mic_test.reset();
}

// ---- Skylanders portal and USB passthrough ------------------------------------------------------
//
// The emulated portal is always attached (sys_usbd adds it unless a real one is passed through), and
// these put figure files on it and take them off, as RPCS3's Skylanders manager does: the game sees a
// figure placed or lifted. The portal keeps the file open and writes the game's changes to the figure
// (experience, gold, upgrades) back into it, as a real toy keeps them.

static std::mutex s_sky_mutex;
// Which of the portal's 8 places hold a figure. load_skylander ensure()s a free one, which RPCS3's own
// manager guarantees with its 8 slots; here a ninth figure is refused instead of aborting the emulator.
static std::array<bool, 8> s_sky_used{};

// The place the figure took, -1 when the file is not a figure (1024 bytes), -2 when all 8 are taken
extern "C" s32 _armsx3_skylanderLoad(std::string_view path) {
  std::lock_guard lock(s_sky_mutex);

  if (std::all_of(s_sky_used.begin(), s_sky_used.end(), [](bool used) { return used; })) {
    return -2;
  }

  fs::file file(std::string(path), fs::read + fs::write + fs::lock);
  std::array<u8, 0x40 * 0x10> data{};

  if (!file || file.size() < data.size() || file.read(data.data(), data.size()) != data.size()) {
    return -1;
  }

  const u8 slot = g_skyportal.load_skylander(data, std::move(file));
  s_sky_used[slot] = true;
  return slot;
}

// The colour the game lit the portal, 0xRRGGBB; 0 until it sets one. Skylanders games light it for
// the element of the character in play, which the Portal panel's drawing shows.
extern "C" s32 _armsx3_skylanderLight() {
  const auto [r, g, b] = g_skyportal.get_leds();
  return (s32{r} << 16) | (s32{g} << 8) | s32{b};
}

extern "C" bool _armsx3_skylanderRemove(s32 slot) {
  std::lock_guard lock(s_sky_mutex);

  if (slot < 0 || slot >= static_cast<s32>(s_sky_used.size()) ||
      !g_skyportal.remove_skylander(static_cast<u8>(slot))) {
    return false;
  }

  s_sky_used[slot] = false;
  return true;
}

// Disney Infinity base and Lego Dimensions toy pad: the same, at a position the player picks. Positions
// are RPCS3's dialogs' own. Infinity 0 to 8: play set or power disc, power discs two and three, then
// each player and their two abilities; 320-byte figures. Dimensions 0 to 6, the pad following from the
// index as in its dialog (1 the centre pad, 0, 3 and 4 the left, 2, 5 and 6 the right); 180-byte
// figures. A taken position is cleared first, as those dialogs do. False when the file is not a figure.
static std::array<bool, 9> s_infinity_used{};
static std::array<bool, 7> s_dimensions_used{};

static u8 dimensions_pad(s32 index) {
  return index == 1 ? 1 : (index == 0 || index == 3 || index == 4) ? 2 : 3;
}

template <usz Size>
static bool read_figure(std::string_view path, fs::file &file, std::array<u8, Size> &data) {
  file = fs::file(std::string(path), fs::read + fs::write + fs::lock);
  return file && file.read(data.data(), data.size()) == data.size();
}

extern "C" bool _armsx3_infinityLoad(std::string_view path, s32 position) {
  std::lock_guard lock(s_sky_mutex);

  fs::file file;
  std::array<u8, 0x14 * 0x10> data{};

  if (position < 0 || position >= static_cast<s32>(s_infinity_used.size()) || !read_figure(path, file, data)) {
    return false;
  }

  if (s_infinity_used[position]) {
    g_infinitybase.remove_figure(static_cast<u8>(position));
  }

  g_infinitybase.load_figure(data, std::move(file), static_cast<u8>(position));
  s_infinity_used[position] = true;
  return true;
}

extern "C" bool _armsx3_infinityRemove(s32 position) {
  std::lock_guard lock(s_sky_mutex);

  if (position < 0 || position >= static_cast<s32>(s_infinity_used.size()) || !s_infinity_used[position]) {
    return false;
  }

  g_infinitybase.remove_figure(static_cast<u8>(position));
  s_infinity_used[position] = false;
  return true;
}

extern "C" bool _armsx3_dimensionsLoad(std::string_view path, s32 index) {
  std::lock_guard lock(s_sky_mutex);

  fs::file file;
  std::array<u8, 0x2D * 0x04> data{};

  if (index < 0 || index >= static_cast<s32>(s_dimensions_used.size()) || !read_figure(path, file, data)) {
    return false;
  }

  if (s_dimensions_used[index]) {
    g_dimensionstoypad.remove_figure(dimensions_pad(index), static_cast<u8>(index), true, true);
  }

  g_dimensionstoypad.load_figure(data, std::move(file), dimensions_pad(index), static_cast<u8>(index), true);
  s_dimensions_used[index] = true;
  return true;
}

extern "C" bool _armsx3_dimensionsRemove(s32 index) {
  std::lock_guard lock(s_sky_mutex);

  if (index < 0 || index >= static_cast<s32>(s_dimensions_used.size()) || !s_dimensions_used[index]) {
    return false;
  }

  g_dimensionstoypad.remove_figure(dimensions_pad(index), static_cast<u8>(index), true, true);
  s_dimensions_used[index] = false;
  return true;
}

// ---- New figures, made as RPCS3's portal managers make them (rpcs3qt/*_dialog.cpp) ------------
//
// For players without dumps of their own toys: a blank figure of any character the game knows,
// which the game sets up the first time it is placed. Each writes a new file and never replaces one.
static bool write_new_figure(std::string_view path, const u8* data, usz size) {
  fs::file file(std::string(path), fs::write + fs::create + fs::excl);
  return file && file.write(data, size) == size;
}

// skylander_creator_dialog: block permissions, a serial made from the id and variant, then the id,
// the variant and a CRC-16/CCITT of the first 0x1E bytes (skylander_crc16)
extern "C" bool _armsx3_skylanderCreate(std::string_view path, s32 id, s32 variant) {
  std::array<u8, 0x40 * 0x10> buf{};
  write_to_ptr<le_t<u32>>(buf, 0x36, 0x690F0F0F);
  for (u32 index = 1; index < 0x10; index++) {
    write_to_ptr<le_t<u32>>(buf, (index * 0x40) + 0x36, 0x69080F7F);
  }
  write_to_ptr<le_t<u16>>(buf, static_cast<u16>((id | variant) + 1));
  write_to_ptr<le_t<u16>>(buf, 0x10, static_cast<u16>(id));
  write_to_ptr<le_t<u16>>(buf, 0x1C, static_cast<u16>(variant));

  u16 crc = 0xFFFF;
  for (u32 i = 0; i < 0x1E; i++) {
    crc ^= static_cast<u16>(buf[i] << 8);
    for (int bit = 0; bit < 8; bit++) {
      crc = (crc & 0x8000) ? static_cast<u16>((crc << 1) ^ 0x1021) : static_cast<u16>(crc << 1);
    }
  }
  write_to_ptr<le_t<u16>>(buf, 0x1E, crc);

  return write_new_figure(path, buf.data(), buf.size());
}

// figure_creator_dialog::create_blank_figure: a random tag id, then the figure number, series and the
// series' release date with a CRC-32 (infinity_crc32), encrypted with a key made from the tag id
extern "C" bool _armsx3_infinityCreate(std::string_view path, s32 figure, s32 series) {
  static constexpr std::array<u8, 32> sha1_constant = {
      0xAF, 0x62, 0xD2, 0xEC, 0x04, 0x91, 0x96, 0x8C, 0xC5, 0x2A, 0x1A, 0x71, 0x65, 0xF8, 0x65, 0xFE,
      0x28, 0x63, 0x29, 0x20, 0x44, 0x69, 0x73, 0x6e, 0x65, 0x79, 0x20, 0x32, 0x30, 0x31, 0x33};

  // Standard NFC read/write permissions
  std::array<u8, 0x14 * 0x10> file_data{};
  constexpr u32 first_block = 0x17878E;
  constexpr u32 other_blocks = 0x778788;
  for (u8 i = 0; i < 3; i++) {
    file_data[0x36 + i] = u8((first_block >> (2 - i) * 8) & 0xFF);
  }
  for (u32 index = 1; index < 5; index++) {
    for (u8 i = 0; i < 3; i++) {
      file_data[((index * 0x40) + 0x36) + i] = u8((other_blocks >> (2 - i) * 8) & 0xFF);
    }
  }

  std::vector<u8> sha1_calc = {sha1_constant.begin(), sha1_constant.end() - 1};
  std::array<u8, 16> uid_data = {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x89, 0x44, 0x00, 0xC2};
  std::mt19937 rng(std::random_device{}());
  std::uniform_int_distribution<int> random_byte(0, 254); // rand() % 255 there
  for (u8 i = 0; i < 7; i++) {
    const u8 random = static_cast<u8>(random_byte(rng));
    sha1_calc.push_back(random);
    uid_data[i] = random;
  }

  std::array<u8, 16> figure_data = {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                                    0x00, static_cast<u8>(series), 0xD1, 0x1F};
  figure_data[1] = u8((figure >> 16) & 0xFF);
  figure_data[2] = u8((figure >> 8) & 0xFF);
  figure_data[3] = u8(figure & 0xFF);

  // Manufacture date, YY/MM/DD: the series' release
  if (series == 1) {
    figure_data[4] = 0x0D, figure_data[5] = 0x08, figure_data[6] = 0x12;
  } else if (series == 2) {
    figure_data[4] = 0x0E, figure_data[5] = 0x09, figure_data[6] = 0x12;
  } else if (series == 3) {
    figure_data[4] = 0x0F, figure_data[5] = 0x08, figure_data[6] = 0x1C;
  }

  u32 crc = 0;
  for (u32 i = 0; i < 12; i++) {
    crc ^= figure_data[i];
    for (int bit = 0; bit < 8; bit++) {
      crc = (crc & 1) ? (crc >> 1) ^ 0xEDB88320u : crc >> 1;
    }
  }
  for (s8 i = 0; i < 4; i++) {
    figure_data[12 + i] = u8((crc >> (3 - i) * 8) & 0xFF);
  }

  if (figure_data[1] == 0) {
    return false;
  }

  sha1_context ctx;
  u8 output[20];
  sha1_starts(&ctx);
  sha1_update(&ctx, sha1_calc.data(), sha1_calc.size());
  sha1_finish(&ctx, output);

  u8 key[0x10];
  for (int i = 0; i < 4; i++) {
    for (int x = 0; x < 4; x++) {
      key[x + (i * 4)] = output[(3 - x) + (i * 4)];
    }
  }

  aes_context aes;
  aes_setkey_enc(&aes, key, 128);
  const std::array<u8, 16> blank_block{};
  std::array<u8, 16> encrypted_block{};
  std::array<u8, 16> encrypted_blank{};
  aes_crypt_ecb(&aes, AES_ENCRYPT, figure_data.data(), encrypted_block.data());
  aes_crypt_ecb(&aes, AES_ENCRYPT, blank_block.data(), encrypted_blank.data());

  std::memcpy(&file_data[0], uid_data.data(), uid_data.size());
  std::memcpy(&file_data[16], encrypted_block.data(), encrypted_block.size());
  for (const u32 block : {0x04u, 0x08u, 0x0Cu, 0x0Du}) {
    std::memcpy(&file_data[16 * block], encrypted_blank.data(), encrypted_blank.size());
  }

  return write_new_figure(path, file_data.data(), file_data.size());
}

// minifig_creation_dialog: the core's own blank tag for the character
extern "C" bool _armsx3_dimensionsCreate(std::string_view path, s32 id) {
  std::array<u8, 0x2D * 0x04> file_data{};
  dimensions_toypad::create_blank_character(file_data, static_cast<u16>(id));
  return write_new_figure(path, file_data.data(), file_data.size());
}

// The real toy portals the app opened for a game, as comma-separated file descriptors
// (usb_android_set_devices). Before the game boots: its USB scan runs once, then.
extern "C" void _armsx3_usbSetPassthrough(std::string_view fds) {
  std::vector<int> list;

  for (const std::string &item : fmt::split(fds, {","})) {
    int fd = -1;

    if (std::from_chars(item.data(), item.data() + item.size(), fd).ec == std::errc{} && fd >= 0) {
      list.push_back(fd);
    }
  }

  usb_android_set_devices(std::move(list));
}

// Why a game thread died of a fatal error since the last call, or "". Its first line is the reason
// RPCS3 gave; the lines under it are where, for the log.
extern "C" const char *_armsx3_takeGameError() {
  static thread_local std::string result;
  std::lock_guard lock(s_game_error_mutex);
  result = std::exchange(s_game_error, {});
  return result.c_str();
}

// True once, the first time a game pipeline fails on Qualcomm's own driver (VKProgramPipeline.cpp,
// program::try_link): its draws are skipped, and the app suggests a Turnip driver, which creates
// them. Once per app run. Takes no lock.
extern "C" bool _armsx3_takeDriverHint() {
  static std::atomic<bool> given = false;
  return vk::g_driver_hint_pending.exchange(false, std::memory_order_relaxed) &&
         !given.exchange(true, std::memory_order_relaxed);
}

// True once ZeroFG, switched on, cannot run this session (VKZeroFG::Unavailable): the app then
// stops asking the display for its highest refresh. Takes no lock.
extern "C" bool _armsx3_zeroFgUnavailable() { return VKZeroFG::Unavailable(); }

// Which real portals the game's USB scan took, as bits (1 Skylanders, 2 Infinity, 4 Dimensions): the
// Portal panel shows the emulated one for any the app opened that the core could not take.
extern "C" s32 _armsx3_usbPassedThrough() {
  return static_cast<s32>(usb_android_passed_through());
}

// ---- Saved servers -------------------------------------------------------------------
//
// The list already exists in the core (cfg_rpcn "Hosts", "desc|host" entries joined by
// "|||") and get_hosts() restores the default whenever the list ends up empty, so this is
// a view onto it rather than a second store. add_host/del_host do NOT save, so every one
// of these has to.

extern "C" const char *_armsx3_rpcnAddHost(std::string_view desc, std::string_view host) {
  g_cfg_rpcn.load();

  const std::string s_desc{desc}, s_host{host};

  if (s_desc.empty() || s_host.empty()) {
    return rpcn_fail("A saved server needs both a name and an address.");
  }

  if (!g_cfg_rpcn.add_host(s_desc, s_host)) {
    return rpcn_fail("That server is already saved.");
  }

  g_cfg_rpcn.save();
  return rpcn_ok();
}

extern "C" const char *_armsx3_rpcnDelHost(std::string_view desc, std::string_view host) {
  g_cfg_rpcn.load();

  const std::string s_desc{desc}, s_host{host};

  // del_host returns true without removing anything for the official server, which is
  // deliberate upstream -- it is what stops the list being emptied of the one address that
  // is known to work. Report that rather than claiming a delete that did not happen.
  if (s_desc == "Official RPCN Server" && s_host == "np.rpcs3.net") {
    return rpcn_fail("The official server cannot be removed.");
  }

  if (!g_cfg_rpcn.del_host(s_desc, s_host)) {
    return rpcn_fail("That server is not in the list.");
  }

  g_cfg_rpcn.save();
  return rpcn_ok();
}

// Back to the shipped list and the official address, for when a custom server has been
// typed over the top of it and the working one is no longer to hand.
extern "C" void _armsx3_rpcnResetHosts() {
  g_cfg_rpcn.load();
  g_cfg_rpcn.hosts.from_default();
  g_cfg_rpcn.set_host("np.rpcs3.net");
  g_cfg_rpcn.save();
}

extern "C" void _armsx3_rpcnSetIpv6(bool enabled) {
  g_cfg_rpcn.load();
  g_cfg_rpcn.set_ipv6_support(enabled);
  g_cfg_rpcn.save();
}

// Connect first; a connection failure has to read differently from an operation failure,
// because one is the user's network and the other is their input.
static const char *rpcn_with_connection(
    const std::function<rpcn::ErrorType(rpcn::rpcn_client &)> &op) {
  const auto rpcn = rpcn::rpcn_client::get_instance(0);

  if (!rpcn) {
    return rpcn_fail("Could not create the RPCN client.");
  }

  if (const auto state = rpcn->wait_for_connection();
      state != rpcn::rpcn_state::failure_no_failure) {
    return rpcn_fail(fmt::format("Could not reach the RPCN server: %s",
                                 rpcn::rpcn_state_to_string(state)));
  }

  if (auto message = rpcn_describe(op(*rpcn)); !message.empty()) {
    return rpcn_fail(std::move(message));
  }

  return rpcn_ok();
}

// Friend operations need an AUTHENTICATED session, not merely a connected one.
//
// rpcn_with_connection is enough for account creation, password resets and token resends --
// those are what the server accepts from an anonymous connection. Adding a friend is not: the
// server has to know who is asking. So sign in with the saved credentials first, which is also
// what makes this usable outside a running game, where nothing else would have logged in.
//
// wait_for_authentified() is called only AFTER login(), because it blocks forever otherwise --
// there is nothing in flight for it to wait on.
static const char *rpcn_with_auth(
    const std::function<bool(rpcn::rpcn_client &)> &op) {
  const auto rpcn = rpcn::rpcn_client::get_instance(0);

  if (!rpcn) {
    return rpcn_fail("Could not create the RPCN client.");
  }

  if (const auto state = rpcn->wait_for_connection();
      state != rpcn::rpcn_state::failure_no_failure) {
    return rpcn_fail(fmt::format("Could not reach the RPCN server: %s",
                                 rpcn::rpcn_state_to_string(state)));
  }

  if (!rpcn->is_authentified()) {
    // The client signs itself in from rpcn.yml -- connect() and login() are both private, and
    // its own thread drives them. So there is nothing to call here but the wait, and no
    // credentials to pass: this only reports whether that worked.
    g_cfg_rpcn.load();

    if (g_cfg_rpcn.get_npid().empty() || g_cfg_rpcn.get_password().empty()) {
      return rpcn_fail("Sign in to RPCN first.");
    }

    if (const auto state = rpcn->wait_for_authentified();
        state != rpcn::rpcn_state::failure_no_failure) {
      return rpcn_fail(fmt::format("RPCN sign-in failed: %s",
                                   rpcn::rpcn_state_to_string(state)));
    }
  }

  if (!op(*rpcn)) {
    return rpcn_fail("The server rejected that request.");
  }

  return rpcn_ok();
}

extern "C" const char *_armsx3_rpcnAddFriend(std::string_view npid) {
  const std::string name{npid};

  if (name.empty()) {
    return rpcn_fail("Enter a username to add.");
  }

  return rpcn_with_auth([&](rpcn::rpcn_client &client) {
    const auto err = client.add_friend(name);

    // add_friend returns an optional error rather than a bool: empty means it went through.
    if (!err) {
      return true;
    }

    return *err == rpcn::ErrorType::NoError;
  });
}

extern "C" const char *_armsx3_rpcnRemoveFriend(std::string_view npid) {
  const std::string name{npid};

  if (name.empty()) {
    return rpcn_fail("Enter a username to remove.");
  }

  return rpcn_with_auth([&](rpcn::rpcn_client &client) {
    return client.remove_friend(name);
  });
}

// The friend list and the requests waiting on either side, as JSON:
//   {"signedIn":true,"friends":[{"npid":"a","online":true,"title":"...","status":"...","comment":"..."}],
//    "received":["b"],"sent":["c"]}
// title, status and comment are the friend's presence as their game sets it: what RPCN has about
// a friend beyond their name and whether they are online. It sends no pictures of other users.
// and signedIn false with empty lists when no session is signed in.
//
// Requests are half of it: on RPCN two people are friends only once both have added each other,
// and until then the request sits in requests_received on one side and requests_sent on the
// other. A game's invite list offers friends only, so a request nobody can see was an invite
// nobody could send.
//
// Deliberately does NOT sign in, nor even create a client (peek_instance): this is polled to draw
// a list, and a screen that silently opens a network session just by being looked at is not what
// anyone expects. The session is a running game's, or the one _armsx3_rpcnFriendsSession holds
// open while a friends list is showing.
extern "C" const char *_armsx3_rpcnGetFriends() {
  static thread_local std::string result;

  const auto rpcn = rpcn::rpcn_client::peek_instance();

  if (!rpcn || !rpcn->is_authentified()) {
    result = R"({"signedIn":false,"friends":[],"received":[],"sent":[]})";
    return result.c_str();
  }

  // One copy under the client's lock, so the three lists agree with each other.
  rpcn::friend_data data;
  rpcn->get_friends(data);

  std::string friends;

  for (const auto &[npid, presence] : data.friends) {
    if (!friends.empty()) friends += ",";

    fmt::append(friends, R"({"npid":"%s","online":%s,"title":"%s","status":"%s","comment":"%s"})",
                json_escape(npid), presence.online ? "true" : "false",
                json_escape(presence.pr_title), json_escape(presence.pr_status),
                json_escape(presence.pr_comment));
  }

  const auto names = [](const std::set<std::string> &npids) {
    std::string out;

    for (const auto &npid : npids) {
      if (!out.empty()) out += ",";
      fmt::append(out, R"("%s")", json_escape(npid));
    }

    return out;
  };

  result = fmt::format(R"({"signedIn":true,"friends":[%s],"received":[%s],"sent":[%s]})",
                       friends, names(data.requests_received), names(data.requests_sent));
  return result.c_str();
}

// In-game voice chat (cellSysutilAvc2 over RPCN P2P, upstream #19883 by FlexBy420), for the in-game
// menus: the other players a game's voice chat has, and muting them or our own microphone. Upstream
// does this in the RSX home menu, which this app does not show.
//
// The players as JSON: [{"npid":"a","muted":false}]. Empty when no game is running or the game has
// no voice chat going.
extern "C" const char *_armsx3_voiceChatMembers() {
  static thread_local std::string result;
  result = "[";

  if (!Emu.IsStopped()) {
    for (const auto &member : cellSysutilAvc2GetVoiceChatMembers()) {
      if (result.size() > 1) result += ",";
      fmt::append(result, R"({"npid":"%s","muted":%s})", json_escape(member.npid),
                  member.muted ? "true" : "false");
    }
  }

  result += "]";
  return result.c_str();
}

extern "C" void _armsx3_voiceChatSetMemberMuted(const char *npid, bool muted) {
  if (npid && !Emu.IsStopped()) cellSysutilAvc2SetVoiceChatMemberMuting(npid, muted);
}

// Whether our microphone is muted for voice chat. Lasts while the game runs, as upstream's shortcut.
extern "C" bool _armsx3_voiceChatMicMuted() {
  if (Emu.IsStopped()) return false;
  const auto fxo = g_fxo->try_get<audio::audio_fxo>();
  return fxo && fxo->voice_chat_mic_muted;
}

// Flips it, with upstream's "microphone muted/unmuted" message on screen. Returns the new state.
extern "C" bool _armsx3_voiceChatToggleMic() {
  if (Emu.IsStopped() || !g_fxo->try_get<audio::audio_fxo>()) return false;
  audio::toggle_voice_chat_mic_mute();
  return _armsx3_voiceChatMicMuted();
}

// Game invites received and not yet used, as JSON: [{"id":1,"from":"a","subject":"...","body":"..."}].
//
// A game sends an invite through RPCN with its own session data in it (only the game can make one,
// which is why inviting is the game's own menu), and the receiving game takes it when the system
// says one was selected. On a PS3 that is the XMB's friends list; RPCS3's is the friends page of its
// home menu, which nothing in this app opens. Read from the session already signed in, never
// creating one: an invite is only any use to a game that is running.
//
// Only invites for the game that is running and online, as RPCS3's home menu lists them: the game
// registers its NP communication id with its basic handler, and an invite carries the id of the
// game that sent it. Handed to any other game (a single-player one, another title) an invite does
// nothing useful and is used up all the same; listed only here, it waits for its own game.
static std::optional<SceNpCommunicationId> running_game_np_context() {
  if (Emu.IsStopped()) {
    return std::nullopt;
  }

  auto *nph = g_fxo->try_get<named_thread<np::np_handler>>();

  if (!nph || !nph->basic_handler_registered) {
    return std::nullopt;
  }

  return nph->get_basic_handler_context();
}

static bool invite_is_for(const message_data &message, const SceNpCommunicationId &context) {
  return std::strncmp(message.commId.data, context.data, sizeof(context.data) - 1) == 0;
}

extern "C" const char *_armsx3_rpcnGetInvites() {
  static thread_local std::string result;

  const auto rpcn = rpcn::rpcn_client::peek_instance();
  const auto context = running_game_np_context();

  if (!rpcn || !rpcn->is_authentified() || !context) {
    result = "[]";
    return result.c_str();
  }

  std::string entries;

  for (const auto &[id, message] :
       rpcn->get_messages(SCE_NP_BASIC_MESSAGE_MAIN_TYPE_INVITE, true)) {
    if (!invite_is_for(message->second, *context)) continue;

    if (!entries.empty()) entries += ",";

    fmt::append(entries, R"({"id":%d,"from":"%s","subject":"%s","body":"%s"})", id,
                json_escape(message->first), json_escape(message->second.subject),
                json_escape(message->second.body));
  }

  result = fmt::format("[%s]", entries);
  return result.c_str();
}

// Hands an invite to the running game, as selecting it in the XMB would: the game is told one was
// selected and loads it (CELL_SYSUTIL_NP_INVITATION_SELECTED). np_handler marks it used once sent.
extern "C" const char *_armsx3_rpcnAcceptInvite(u64 id) {
  const auto context = running_game_np_context();
  const auto rpcn = rpcn::rpcn_client::peek_instance();
  const auto message = rpcn ? rpcn->get_message(id) : std::nullopt;

  // The list only offers invites for the running game; checked again here because the game can
  // have changed between drawing the list and the press.
  if (!context || !message || !invite_is_for(message.value()->second, *context)) {
    return rpcn_fail("That invite is for another game. Start that game to join.");
  }

  auto *nph = g_fxo->try_get<named_thread<np::np_handler>>();

  if (!nph || !nph->select_invitation(id)) {
    return rpcn_fail("The game did not take the invite. It may be for another game, or "
                     "this game may only accept invites from its own menus.");
  }

  return rpcn_ok();
}

extern "C" const char *_armsx3_rpcnDeclineInvite(u64 id) {
  const auto rpcn = rpcn::rpcn_client::peek_instance();

  if (!rpcn) {
    return rpcn_fail("Not signed in to RPCN.");
  }

  rpcn->mark_message_used(id);
  return rpcn_ok();
}

// Keeps a signed-in session open while a friends screen is showing, so the list above has
// something to read outside a game.
//
// The client lives only as long as someone holds it. In a game the NP handler does; in the
// library nothing does, so the session an add or remove signs in is gone again the moment the
// request is sent, and the list showed nothing there. A friends list opens one here while it is
// showing and closes it when it goes away. Opens are counted, so one closing does not end another's.
static std::mutex s_rpcn_friends_session_mutex;
static std::shared_ptr<rpcn::rpcn_client> s_rpcn_friends_session;
static u32 s_rpcn_friends_session_users = 0;

extern "C" const char *_armsx3_rpcnFriendsSession(bool open) {
  if (!open) {
    std::shared_ptr<rpcn::rpcn_client> last;

    {
      std::lock_guard lock(s_rpcn_friends_session_mutex);

      if (s_rpcn_friends_session_users && --s_rpcn_friends_session_users == 0) {
        last = std::move(s_rpcn_friends_session);
      }
    }

    // Dropped outside the lock: the last reference tears the client down and joins its threads.
    last.reset();
    return rpcn_ok();
  }

  {
    std::lock_guard lock(s_rpcn_friends_session_mutex);

    if (!s_rpcn_friends_session) {
      s_rpcn_friends_session = rpcn::rpcn_client::get_instance(0);
    }

    s_rpcn_friends_session_users++;
  }

  // Signs the held client in with the saved account, if it is not already.
  return rpcn_with_auth([](rpcn::rpcn_client &) { return true; });
}


extern "C" const char *_armsx3_rpcnCreateAccount(std::string_view npid,
                                                std::string_view password,
                                                std::string_view onlineName,
                                                std::string_view email) {
  // Same default avatar the desktop dialog sends; the server requires the field.
  static constexpr std::string_view avatar =
      "https://rpcs3.net/cdn/netplay/DefaultAvatar.png";

  // Made with the derived password, as RPCS3 makes accounts, so it signs in from RPCS3 too
  const std::string s_npid{npid}, s_pass{rpcn_password_forms(password).front()}, s_name{onlineName}, s_email{email};

  return rpcn_with_connection([&](rpcn::rpcn_client &client) {
    const auto err = client.create_user(s_npid, s_pass, s_name, avatar, s_email);

    if (err == rpcn::ErrorType::NoError) {
      // Save on success, as the desktop dialog does: the token that arrives by email is
      // redeemed against these, and retyping them is a needless way to get it wrong.
      g_cfg_rpcn.load();
      g_cfg_rpcn.set_npid(s_npid);
      g_cfg_rpcn.set_password(s_pass);
      g_cfg_rpcn.save();
    }

    return err;
  });
}

// Delete every trophy this account has synced to RPCN.
//
// No per-title variant: delete_trophies takes a communication id and an empty one means all,
// which is the request people actually make. The desktop offers per-title from its trophy
// manager; there is no equivalent screen here to hang that off.
extern "C" const char *_armsx3_rpcnDeleteTrophies() {
  return rpcn_with_connection([&](rpcn::rpcn_client &client) {
    return client.delete_trophies();
  });
}

// ---- Avatar, for the RPCN tab's picker ----------------------------------------------------------
//
// Upstream's np_avatar does the work: it lists the PSN avatars installed for the user (avatar PKGs
// land in home/<user>/psn_avatar), decrypts them with their RAP, and keeps the choice in
// home/<user>/rpcs3_avatar, which sceNp reads whenever a game asks for the player's picture. These
// hand the picker what RPCS3's avatar_selection_dialog takes from it.

// Whether the core has its folders yet. Every avatar lookup goes through the VFS config, which
// refuses an empty config dir and ends the app, and the XMB's welcome notice and RPCN column ask
// at launch, which can be before _armsx3_initialize (11-08, the first launch after an install
// closed the app). Until then the calls below answer "nothing yet"; the UI waits for the core
// before asking, so this only guards a caller that does not.
static bool avatar_folders_ready() {
  return !fs::get_config_dir().empty();
}

// {"userDir", "selected", "default", "builtin": [path], "avatars": [{"path", "usable"}]}.
//
// Builtin is the firmware's own user icons, the ones a PS3 offers when a user picks a picture; the
// default avatar is one of them, and every player with the firmware installed has them. Avatars are
// the PSN avatar packages, and usable is RPCS3's dialog's own test: one whose RAP is missing cannot
// be decrypted, so the picker leaves it out and counts it.
extern "C" const char *_armsx3_avatarList() {
  static thread_local std::string result;

  if (!avatar_folders_ready()) {
    return "";
  }

  const std::string user = Emu.GetUsr();
  const std::string icon_dir = g_cfg_vfs.get_dev_flash() + "vsh/resource/explore/user/";

  std::vector<std::string> icons;

  for (const auto &entry : fs::dir(icon_dir)) {
    if (!entry.is_directory && fmt::to_lower(entry.name).ends_with(".png")) {
      icons.push_back(icon_dir + entry.name);
    }
  }

  std::sort(icons.begin(), icons.end());

  std::string builtin;

  for (const std::string &path : icons) {
    if (!builtin.empty()) builtin += ",";
    fmt::append(builtin, R"("%s")", json_escape(path));
  }

  std::string avatars;

  for (const std::string &path : np::avatar::get_installed_avatars(user)) {
    if (!avatars.empty()) avatars += ",";
    fmt::append(avatars, R"({"path":"%s","usable":%s})", json_escape(path),
                np::avatar::is_file_usable(path) ? "true" : "false");
  }

  result = fmt::format(R"({"userDir":"%s","selected":"%s","default":"%s","builtin":[%s],"avatars":[%s]})",
                       json_escape(rpcs3::utils::get_hdd0_dir() + "home/" + user + "/"),
                       json_escape(np::avatar::get_selected_avatar(user)),
                       json_escape(np::avatar::get_default_avatar_path(user)), builtin, avatars);
  return result.c_str();
}

// The file games are given for the player now: the chosen avatar, or the firmware's default one.
// For the Friends headers, which show it beside the RPCN name and need no list of every avatar.
extern "C" const char *_armsx3_avatarCurrent() {
  static thread_local std::string result;

  if (!avatar_folders_ready()) {
    return "";
  }

  const std::string user = Emu.GetUsr();
  result = np::avatar::get_selected_avatar(user);

  if (result.empty()) {
    result = np::avatar::get_default_avatar_path(user);
  }

  return result.c_str();
}

// The PNG inside an avatar file, decrypted when it is an EDAT. False when there is none.
extern "C" bool _armsx3_avatarImage(std::string_view path, const u8 **data, usz *size) {
  static thread_local std::vector<u8> image;

  if (!avatar_folders_ready()) {
    image.clear();
    *data = image.data();
    *size = 0;
    return false;
  }

  image = np::avatar::load_file(std::string(path));
  *data = image.data();
  *size = image.size();
  return !image.empty();
}

// Choose an avatar by path, or the default with an empty one. Read first, as the dialog does, so a
// file that cannot be loaded never becomes the selection.
extern "C" bool _armsx3_avatarSelect(std::string_view path) {
  if (!avatar_folders_ready()) {
    return false;
  }

  const std::string s_path{path};

  if (!s_path.empty() && np::avatar::load_file(s_path).empty()) {
    return false;
  }

  return np::avatar::set_selected_avatar(Emu.GetUsr(), s_path);
}

// A picture of the player's own, already a square PNG (the picker crops and scales it), stored in
// their home folder and chosen. Named after its contents: sceNp caches converted avatars by path
// for the rest of the session, so a new picture needs a new name to be seen at all. The picture it
// replaces is removed, so a home folder holds one at most.
extern "C" bool _armsx3_avatarUseImage(const u8 *data, usz size) {
  static constexpr u8 png_signature[8] = {0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};

  if (!avatar_folders_ready() || !data || size < sizeof(png_signature) || size > 16 * 1024 * 1024 ||
      std::memcmp(data, png_signature, sizeof(png_signature)) != 0) {
    return false;
  }

  const std::string user = Emu.GetUsr();
  const std::string user_dir = rpcs3::utils::get_hdd0_dir() + "home/" + user + "/";

  u8 digest[20];
  sha1(data, size, digest);
  const u64 tag = read_from_ptr<be_t<u64>>(digest);
  const std::string name = fmt::format("armsx3_avatar_%016x.png", tag);
  const std::string path = user_dir + name;

  if (!fs::is_file(path)) {
    // Through a temporary, so a failed write never leaves a broken file under the final name
    const std::string part = path + ".part";
    fs::file file(part, fs::rewrite);

    if (!file || file.write(data, size) != size) {
      file.close();
      fs::remove_file(part);
      return false;
    }

    file.close();

    if (!fs::rename(part, path, true)) {
      fs::remove_file(part);
      return false;
    }
  }

  if (!np::avatar::set_selected_avatar(user, path)) {
    return false;
  }

  // Names first: fs::dir is a live handle on the folder being changed
  std::vector<std::string> previous;

  for (const auto &entry : fs::dir(user_dir)) {
    if (!entry.is_directory && entry.name != name && entry.name.starts_with("armsx3_avatar_") &&
        entry.name.ends_with(".png")) {
      previous.push_back(entry.name);
    }
  }

  for (const std::string &old_name : previous) {
    fs::remove_file(user_dir + old_name);
  }

  return true;
}

extern "C" const char *_armsx3_rpcnResendToken(std::string_view npid,
                                              std::string_view password) {
  const std::string s_npid{npid};
  const char *result = rpcn_ok();

  // The account checks the password, so it goes in the form the account was made with
  for (const std::string &form : rpcn_password_forms(password)) {
    rpcn::ErrorType error = rpcn::ErrorType::NoError;

    result = rpcn_with_connection([&](rpcn::rpcn_client &client) {
      error = client.resend_token(s_npid, form);
      return error;
    });

    if (error != rpcn::ErrorType::LoginInvalidPassword) {
      break;
    }
  }

  return result;
}

extern "C" const char *_armsx3_rpcnSendResetToken(std::string_view npid,
                                                 std::string_view email) {
  const std::string s_npid{npid}, s_email{email};

  return rpcn_with_connection([&](rpcn::rpcn_client &client) {
    return client.send_reset_token(s_npid, s_email);
  });
}

extern "C" const char *_armsx3_rpcnResetPassword(std::string_view npid,
                                                std::string_view token,
                                                std::string_view password) {
  // The new password is derived, as RPCS3 sets it, so RPCS3 signs in with it too
  const std::string s_npid{npid}, s_token{token}, s_pass{rpcn_password_forms(password).front()};

  return rpcn_with_connection([&](rpcn::rpcn_client &client) {
    const auto err = client.reset_password(s_npid, s_token, s_pass);

    if (err == rpcn::ErrorType::NoError) {
      g_cfg_rpcn.load();
      g_cfg_rpcn.set_password(s_pass);
      g_cfg_rpcn.save();
    }

    return err;
  });
}

// Connect and authenticate with the saved account. Empty when it signed in, else what went wrong;
// [state] is how the client ended, which tells a refused password from everything else. [keep]
// takes the client when it signed in, or it goes with this call.
//
// wait_for_authentified is the public path -- login() itself is private -- but it is only
// half of it, and the half that hangs on its own. See below.
static std::string rpcn_saved_login(rpcn::rpcn_state &state,
                                    std::shared_ptr<rpcn::rpcn_client> *keep = nullptr) {
  state = rpcn::rpcn_state::failure_other;
  g_cfg_rpcn.load();

  if (g_cfg_rpcn.get_npid().empty() || g_cfg_rpcn.get_password().empty()) {
    return "No account set up yet. Sign in, or create an account.";
  }

  // get_instance's check_config flag does NOT return an error -- it calls
  // fmt::throw_exception, which on a non-guest thread is a fatal abort. Passing it from a
  // settings button meant tapping "Test sign-in" with PSN status not yet set to RPCN killed
  // the process. Desktop passes the default (false) for exactly this reason.
  const auto rpcn = rpcn::rpcn_client::get_instance(0);

  if (!rpcn) {
    return "Could not create the RPCN client.";
  }

  // Connect FIRST. rpcn_thread's state machine only acts on want_conn while disconnected:
  // wait_for_authentified sets want_auth alone, so on a fresh client the thread wakes, sees
  // no connection request, breaks back to its semaphore and never releases sem_authentified.
  // The call then blocks forever with nothing in the log after "Loading RPCN config" --
  // which is exactly what it did. np_handler does these two in this order for this reason.
  if (state = rpcn->wait_for_connection(); state != rpcn::rpcn_state::failure_no_failure) {
    return fmt::format("Could not reach the RPCN server: %s", rpcn::rpcn_state_to_string(state));
  }

  if (state = rpcn->wait_for_authentified(); state != rpcn::rpcn_state::failure_no_failure) {
    return fmt::format("Sign-in failed: %s", rpcn::rpcn_state_to_string(state));
  }

  if (keep) {
    *keep = rpcn;
  }

  return {};
}

// Answers "is my account set up" here instead of by booting a game and guessing.
extern "C" const char *_armsx3_rpcnTestLogin() {
  rpcn::rpcn_state state;

  if (std::string message = rpcn_saved_login(state); !message.empty()) {
    return rpcn_fail(std::move(message));
  }

  return rpcn_ok();
}

// Save the account and sign in with it, offering the password in each form it may be wanted in
// (rpcn_password_forms): derived, as RPCS3 sends it, then as typed for an account made with an
// older ARMSX3. The form the server takes is the one saved. When the server turns the details
// down, the account saved before comes back; when it cannot be reached, the derived form stays,
// being what RPCS3 itself would save for that password.
//
// Each form is tried on a fresh client. A client keeps the first failure it met and answers every
// later wait with it, so a friends list holding one open (s_rpcn_friends_session) lets go of it
// here and is given the signed-in one afterwards.
extern "C" const char *_armsx3_rpcnSignIn(std::string_view host, std::string_view npid,
                                         std::string_view password, std::string_view token) {
  if (npid.empty()) {
    return rpcn_fail("Enter your RPCN username.");
  }

  if (password.empty()) {
    return rpcn_fail("Enter your password.");
  }

  const std::vector<std::string> forms = rpcn_password_forms(password);

  // The account saved before, put back if the server turns these details down: a mistyped
  // password while switching accounts should not cost the account that worked
  g_cfg_rpcn.load();
  const std::string prev_host = g_cfg_rpcn.get_host(), prev_npid = g_cfg_rpcn.get_npid(),
                    prev_password = g_cfg_rpcn.get_password(), prev_token = g_cfg_rpcn.get_token();

  std::shared_ptr<rpcn::rpcn_client> held;
  {
    std::lock_guard lock(s_rpcn_friends_session_mutex);
    held = std::move(s_rpcn_friends_session);
  }
  held.reset();

  std::string message;
  rpcn::rpcn_state state = rpcn::rpcn_state::failure_other;

  for (const std::string &form : forms) {
    g_cfg_rpcn.load();
    if (!host.empty()) g_cfg_rpcn.set_host(host);
    g_cfg_rpcn.set_npid(npid);
    g_cfg_rpcn.set_password(form);
    if (!token.empty()) g_cfg_rpcn.set_token(token);
    g_cfg_rpcn.save();

    std::shared_ptr<rpcn::rpcn_client> signed_in;
    message = rpcn_saved_login(state, &signed_in);

    if (message.empty()) {
      std::lock_guard lock(s_rpcn_friends_session_mutex);

      if (s_rpcn_friends_session_users) {
        s_rpcn_friends_session = std::move(signed_in);
      }

      return rpcn_ok();
    }

    if (state != rpcn::rpcn_state::failure_id_password) {
      break;
    }
  }

  g_cfg_rpcn.load();

  switch (state) {
  case rpcn::rpcn_state::failure_id:
  case rpcn::rpcn_state::failure_id_username:
  case rpcn::rpcn_state::failure_id_password:
  case rpcn::rpcn_state::failure_id_token:
    g_cfg_rpcn.set_host(prev_host);
    g_cfg_rpcn.set_npid(prev_npid);
    g_cfg_rpcn.set_password(prev_password);
    g_cfg_rpcn.set_token(prev_token);
    break;
  default:
    // Not turned down, only not reached (or in use elsewhere): kept, as RPCS3 keeps what is
    // typed, so games sign in with it once the server answers
    g_cfg_rpcn.set_password(forms.front());
    break;
  }

  g_cfg_rpcn.save();

  return rpcn_fail(std::move(message));
}

// Hand the core Android's exact SoC identity. Deliberately a separate export
// rather than an extra _armsx3_initialize parameter: the core is dlopen()ed and
// can be updated independently of the JNI glue that calls it, so changing an
// existing export's signature would make older glue call it with a garbage
// argument. Glue that predates this export simply never calls it, and glue that
// has it null-checks the symbol against older cores.
//
// Must be called before _armsx3_initialize, which is where the startup messages
// are assembled.
extern "C" void _armsx3_setSocInfo(std::string_view socInfo) {
  g_android_soc_info = std::string(socInfo);
}

// The app's private cache folder on internal storage (Context.getCacheDir()), for the SPU object
// cache: thousands of small files, which on the data folder go through Android's shared storage
// layer one operation at a time and, on an exFAT card with 128 KB clusters, take a cluster each
// (Odin 3, 11-08: 2442 objects, 4.4 MB of data, 306 MB on the card, and the first boot's SPU stage
// at 64 s against 16 s). A separate export like setSocInfo, for the same reason; must be called
// before _armsx3_initialize. With older glue it is never called and the cache stays beside the
// game's other caches.
extern std::string g_android_private_cache_dir;

extern "C" void _armsx3_setPrivateCacheDir(std::string_view dir) {
  g_android_private_cache_dir = std::string(dir);

  if (!g_android_private_cache_dir.empty() && g_android_private_cache_dir.back() != '/') {
    g_android_private_cache_dir += '/';
  }
}

// The "N of M" half of the compile banner. A game whose long compile during play is a known set of
// modules gets a path fragment here; every module it loads with that fragment counts towards N,
// compiled or straight from the cache, and M is how many such files it has. Castlevania: Harmony of
// Despair loads every DLC shot module (USRDIR/dlc/*/dll/dllshot, 61 of them) once a save is loaded,
// and compiles each the first time, which took 15 minutes on an Odin 3. Any other game keeps the
// plain count of modules compiled.
static std::string_view play_watch_fragment(std::string_view title_id) {
  // Castlevania: Harmony of Despair (US, EU)
  if (title_id == "NPUB30505" || title_id == "NPEB00563") {
    return "/dll/dllshot/";
  }

  return {};
}

static u32 count_play_watch_files(const std::string &dir, std::string_view fragment, int depth) {
  fs::dir folder(dir);

  if (!folder) {
    return 0;
  }

  u32 count = 0;

  for (const auto &entry : folder) {
    if (entry.name == "." || entry.name == "..") {
      continue;
    }

    const std::string path = dir + "/" + entry.name;

    if (entry.is_directory) {
      if (depth < 8) {
        count += count_play_watch_files(path, fragment, depth + 1);
      }
    } else if (path.find(fragment) != std::string::npos && path.ends_with(".sprx")) {
      count++;
    }
  }

  return count;
}

struct play_watch_state {
  std::mutex mutex;
  u64 session = umax;
  std::string fragment;
  u32 loaded = 0;
  u32 total = 0;
};

static play_watch_state s_play_watch;

// With s_play_watch.mutex held. Starts over for each emulation session.
static void play_watch_refresh() {
  const u64 session = static_cast<u64>(Emu.GetEmulationIdentifier());

  if (s_play_watch.session == session) {
    return;
  }

  s_play_watch.session = session;
  s_play_watch.loaded = 0;
  s_play_watch.total = 0;

  const std::string title_id = Emu.GetTitleID();
  s_play_watch.fragment = std::string(play_watch_fragment(title_id));

  if (!s_play_watch.fragment.empty()) {
    s_play_watch.total = count_play_watch_files(
        rpcs3::utils::get_hdd0_dir() + "game/" + title_id + "/USRDIR", s_play_watch.fragment, 0);
  }
}

static void play_watch_on_prx_loaded(std::string_view vpath) {
  std::lock_guard lock(s_play_watch.mutex);
  play_watch_refresh();

  if (!s_play_watch.fragment.empty() && vpath.find(s_play_watch.fragment) != std::string_view::npos) {
    s_play_watch.loaded++;
  }
}

// Slot saves' history copies, defined with the save slots below.
static void armsx3_drop_slot_history_copies(std::string_view only_title);
static void armsx3_drop_old_slot_history_copies_once();

extern "C" bool _armsx3_initialize(std::string_view rootDir,
                                  std::string_view user) {
  // The compile banner's "N of M" counts the modules a game loads (play_watch_on_prx_loaded).
  g_android_on_prx_loaded = play_watch_on_prx_loaded;

  // Ask for precise timers, the way every other RPCS3 frontend does.
  //
  // rpcs3.cpp sets this in main() under __linux__ with the comment "we value precise timers",
  // and lv2.cpp's wait path is written against it: "With timerslack set low, Linux is precise
  // for all values above", so on Linux/Android sleep_timers_accuracy defaults to As Host and
  // takes the plain wait_for() branch rather than the busy-wait one. We never run that main() --
  // the app dlopen()s this core and comes in here instead -- so the prctl never happened and the
  // process kept Android's default 50,000ns slack while the sleep path assumed 1ns.
  //
  // sys_timer_usleep then overshoots, and the cost is not the sleep itself but what is held
  // across it. Portal 2 stalls with main_thread inside sys_timer_usleep owning both mutexes the
  // Bink audio and IO threads are blocked on, unchanged across dump samples 15s apart, while the
  // RSX event queue sits full at 32/32 because _gcm_intr_thread cannot get in either. Frames
  // crawl to 2.6 fps rather than stopping, which is why it reads as an intermittent hang that
  // recovers on its own.
  //
  // Set on the calling thread; threads created afterwards inherit it, which is exactly how the
  // desktop path gets it to the emulation threads.
  prctl(PR_SET_TIMERSLACK, 1, 0, 0, 0);

  auto rootDirStr = fix_dir_path(std::string(rootDir));

  if (g_android_executable_dir != rootDirStr) {
    g_android_executable_dir = rootDirStr;
    g_android_config_dir = rootDirStr + "config/";
    g_android_cache_dir = rootDirStr + "cache/";

#ifdef ARMSX3_PGO_GENERATE
  // Now, not earlier: the path is built from g_android_cache_dir.
  pgo_set_output_path();
  pgo_start_periodic_flush();
#endif

    std::filesystem::create_directories(g_android_config_dir);
    std::error_code ec;
    // std::filesystem::remove_all(g_android_cache_dir, ec);
    std::filesystem::create_directories(g_android_cache_dir);

  }

  if (g_initialized) {
    return true;
  }

  g_initialized = true;

  if (int r = libusb_set_option(nullptr, LIBUSB_OPTION_NO_DEVICE_DISCOVERY,
                                nullptr);
      r != 0) {
    armsx3_android.warning(
        "libusb_set_option(LIBUSB_OPTION_NO_DEVICE_DISCOVERY) -> %d", r);
  }

  // Initialize thread pool finalizer // ???
  static_cast<void>(named_thread("", [](int) {}));

  static std::unique_ptr<logs::listener> log_file;
  {
    // Check free space
    fs::device_stat stats{};
    if (!fs::statfs(fs::get_cache_dir(), stats) ||
        stats.avail_free < 128 * 1024 * 1024) {
      std::fprintf(stderr, "Not enough free space for logs (%f KB)",
                   stats.avail_free / 1000000.);
    }

    // Preserve previous logs.
    //
    // There used to be exactly one: ARMSX3.log became ARMSX3.old.log and the previous old was
    // deleted. That loses the log people are trying to send, reliably, because of how they send
    // it -- play, stop, relaunch the app to reach the file, and the relaunch rotates the session
    // they wanted into .old; relaunch once more (to find it, to share it, because the launcher
    // restored the app) and it is gone. Three separate captures have been lost this way, and in
    // two of them what arrived was a 47-line log that ended before the game had booted.
    //
    // Two defences, because generations alone would not have saved those:
    //
    //  1. A session that produced almost nothing does not get a slot. The logs that did the
    //     damage were boot-only -- a few KB, stopping within a second of launch -- and pushing
    //     one of those down the chain is what evicted the real capture. Anything below the
    //     threshold is simply discarded. A silenced-logging session still writes far more than
    //     this (~190 KB for a 29-minute one), so "Silence All Logs" does not trip it.
    //
    //  2. Three generations rather than one, so an ordinary mistake costs nothing.
    {
      std::error_code ec;
      const std::string dir = fs::get_log_dir();
      const std::string current = dir + "ARMSX3.log";

      // Boot-only logs stop within a second of launch and run to a few KB. A real session --
      // even one with logging silenced immediately -- is orders of magnitude larger.
      constexpr std::uintmax_t k_worth_keeping = 32u * 1024u;

      const bool exists = std::filesystem::exists(current, ec);
      const std::uintmax_t size = exists ? std::filesystem::file_size(current, ec) : 0u;

      if (exists && size >= k_worth_keeping) {
        // Oldest out, everything down one.
        std::filesystem::remove(dir + "ARMSX3.old3.log", ec);
        std::filesystem::rename(dir + "ARMSX3.old2.log", dir + "ARMSX3.old3.log", ec);
        std::filesystem::rename(dir + "ARMSX3.old.log", dir + "ARMSX3.old2.log", ec);
        std::filesystem::rename(current, dir + "ARMSX3.old.log", ec);
      } else if (exists) {
        // Nothing in it worth a slot, and keeping it would cost the oldest real log.
        std::filesystem::remove(current, ec);
      }
    }

    // Limit log size to ~25% of free space
    log_file = logs::make_file_listener(fs::get_log_dir() + "ARMSX3.log",
                                        stats.avail_free / 4);
  }

  // Mesa driver options, from <root>/driver_env.txt, one NAME=VALUE per line.
  //
  // This device needs Turnip -- the stock Adreno driver does not render the game at all -- and
  // Turnip is steered by environment variables such as TU_DEBUG. The usual way to set one,
  // the wrap.<package> property, is ignored on a user build: it can be set and read back while
  // never reaching the process, so a flag that never applied looks exactly like a flag that
  // made no difference.
  //
  // Here rather than earlier, because this is the first point the log file exists; anything
  // written before it is opened is discarded, and the whole value of this is being able to see
  // that the option was applied. Still long before any Vulkan instance, which is what matters:
  // Mesa caches each option the first time it is read.
  //
  // A missing file does nothing, which is the normal case.
  //
  // Two locations are tried, internal first so an existing setup keeps winning. The internal
  // files dir needs root or a debuggable package to write, which a release build is not -- so on
  // a shipping APK there was no way to set one of these without a root file manager. The
  // external app dir (/sdcard/Android/data/<pkg>/files) is writable over plain adb by anyone,
  // which is what makes a driver experiment possible on a device that is not rooted.
  std::string env_path = g_android_executable_dir + "driver_env.txt";
  if (!fs::is_file(env_path)) {
    if (const std::string ext = "/sdcard/Android/data/com.armsx3/files/driver_env.txt";
        fs::is_file(ext)) {
      env_path = ext;
    }
  }

  if (std::ifstream env_file(env_path); env_file.is_open()) {
    armsx3_android.warning("driver_env: reading %s", env_path);
    std::string line;
    while (std::getline(env_file, line)) {
      if (const auto eq = line.find('=');
          eq != std::string::npos && !line.empty() && line[0] != '#') {
        auto name = line.substr(0, eq);
        auto value = line.substr(eq + 1);

        while (!value.empty() && (value.back() == '\r' || value.back() == ' ')) {
          value.pop_back();
        }

        setenv(name.c_str(), value.c_str(), 1);

        // Read it back rather than echoing what we meant to set. /proc/<pid>/environ is the
        // snapshot taken at exec and never reflects a runtime setenv, and Mesa's own logging
        // may go to stderr, which Android drops, so this is the only honest confirmation.
        armsx3_android.warning("driver_env: %s=%s", name, getenv(name.c_str()));
      }
    }
  }

  // Mesa's shader disk cache, for each of its variables that driver_env.txt above did not set.
  //
  // Mesa drivers (Turnip, and PanVK on Mali) can keep compiled shaders in a cache on disk, keyed
  // by driver build and GPU, writing each entry shortly after it is compiled. Mesa leaves that off
  // on Android, where the EGL layer gives GL apps a cache of its own: a Vulkan app has to turn it
  // on and name a folder it can write. Without it, the one driver-level cache is
  // vk_pipeline_cache.bin, which three ordinary things undo. It is written when the renderer is
  // destroyed and before a pause, so when the app stops any other way (a crash, a force stop),
  // what was compiled since is lost. It is deleted once it grows past 128 MiB. And a game that
  // boots on another driver replaces it with that driver's cache. Each time, what it lost
  // compiles again.
  //
  // The folder is the app's private cache folder, as for the SPU object cache: thousands of small
  // files, and Android empties it by itself when the phone runs low on space, as does the app's
  // Clear cache. Mesa makes its mesa_shader_cache folder inside, and past the cap it evicts
  // entries itself.
  //
  // Saves come before the cache, as for the SPU object cache (SPU_OBJ_CACHE_MIN_FREE): a failed
  // write is fatal (an ensure in fs::file::write), and Mesa keeps no free-space margin of its own.
  // So the cap is explicit, and the defaults are given only while 1 GB plus the whole cap is free
  // at app start, so that the cache filling up to its cap still leaves that 1 GB. Otherwise a
  // notice says so, and Mesa keeps its Android default, off.
  //
  // No overwrite: a value from driver_env.txt wins over these, and the Turnip options' driver
  // variables, which the app sets before each game, win over both. MESA_SHADER_CACHE_DISABLE=true
  // in either leaves the cache off. Drivers that are not Mesa, like Qualcomm's own, do not read
  // these variables. With older glue there is no private folder, and nothing is set. What a game
  // gets is logged when its driver is bound, in _armsx3_setCustomDriver. Contributed by k1r4ct (issue #281).
  if (!g_android_private_cache_dir.empty()) {
    std::string mesa_cache_parent = g_android_private_cache_dir;

    if (mesa_cache_parent.size() > 1 && mesa_cache_parent.back() == '/') {
      mesa_cache_parent.pop_back();
    }

    constexpr u64 k_mesa_cache_min_free = 1ull << 30;
    constexpr u64 k_mesa_cache_cap_mb = 512; // MESA_SHADER_CACHE_MAX_SIZE

    std::error_code ec;
    std::filesystem::create_directories(mesa_cache_parent, ec);

    if (std::filesystem::is_directory(mesa_cache_parent, ec)) {
      fs::device_stat free_stat{};

      if (fs::statfs(mesa_cache_parent, free_stat) &&
          free_stat.avail_free >= k_mesa_cache_min_free + (k_mesa_cache_cap_mb << 20)) {
        setenv("MESA_SHADER_CACHE_DISABLE", "false", 0);
        setenv("MESA_SHADER_CACHE_DIR", mesa_cache_parent.c_str(), 0);
        setenv("MESA_SHADER_CACHE_MAX_SIZE", fmt::format("%uM", k_mesa_cache_cap_mb).c_str(), 0);
      } else {
        armsx3_android.notice("Mesa shader disk cache: defaults not set, %u MB free, under the "
                              "%u MB kept for saves plus its %u MB cap",
                              free_stat.avail_free >> 20, k_mesa_cache_min_free >> 20,
                              k_mesa_cache_cap_mb);
      }
    }
  }

  logs::stored_message ver{armsx3_android.always()};
  ver.text = fmt::format("ARMSX3 v%s", rpcs3::get_version().to_string());

  // Write exact SoC identity (from Android, not inferred from MIDRs)
  logs::stored_message soc{armsx3_android.always()};
  soc.text = fmt::format(
      "SoC: %s", g_android_soc_info.empty() ? "unknown" : g_android_soc_info);

  // Write System information
  logs::stored_message sys{armsx3_android.always()};
  sys.text = utils::get_system_info();

  // Write OS version
  logs::stored_message os{armsx3_android.always()};
  os.text = utils::get_OS_version_string();

  // Write current time
  logs::stored_message time{armsx3_android.always()};
  time.text = fmt::format("Current Time: %s", std::chrono::system_clock::now());

  logs::set_init({std::move(ver), std::move(soc), std::move(sys), std::move(os),
                  std::move(time)});

  auto set_rlim = [](int resource, std::uint64_t limit) {
    rlimit64 rlim{};
    if (getrlimit64(resource, &rlim) != 0) {
      armsx3_android.error("failed to get rlimit for %d", resource);
      return;
    }

    rlim.rlim_cur = std::min<std::size_t>(rlim.rlim_max, limit);
    armsx3_android.error("rlimit[%d] = %u (requested %u, max %u)", resource,
                        rlim.rlim_cur, limit, rlim.rlim_max);

    if (setrlimit64(resource, &rlim) != 0) {
      armsx3_android.error("failed to set rlimit for %d", resource);
      return;
    }
  };

  set_rlim(RLIMIT_MEMLOCK, RLIM_INFINITY);
  set_rlim(RLIMIT_NOFILE, RLIM_INFINITY);
  set_rlim(RLIMIT_STACK, 128 * 1024 * 1024);
  set_rlim(RLIMIT_AS, RLIM_INFINITY);

  virtual_pad_handler::set_on_connect_cb(initVirtualPad);
  setupCallbacks();
  Emu.SetHasGui(false);
  Emu.SetUsr(std::string(user));

  // Tell the core which renderers exist.
  //
  // m_supported_renderers defaults to {null} (System.cpp:124) and the desktop
  // frontend is what normally populates it. Nothing did here, so ApplySettings
  // logged "The video renderer 'Vulkan' is not supported on this device and will
  // therefore be set to 'Null'" and forced Null -- after which every boot failed
  // and tripped the ensure() in BootGame's restore-on-no-boot path.
  //
  // Emu.Init() also asserts a non-empty adapter when the default is Vulkan
  // (System.cpp:493), and an empty string means "first device" to vk::instance,
  // so it has to be a real name rather than left blank.
  Emu.SetSupportedRenderers({
      video_renderer::null,
      video_renderer::opengl,
      video_renderer::vulkan,
  });
  Emu.SetDefaultRenderer(video_renderer::vulkan);
  Emu.SetDefaultGraphicsAdapter("Default");

  Emu.Init();

  // Slot saves' history copies (see armsx3_slot_history_note). No game can be loading yet.
  armsx3_drop_slot_history_copies({});
  armsx3_drop_old_slot_history_copies_once();

  g_cfg_input.player1.handler.set(pad_handler::virtual_pad);
  g_cfg_input.player1.device.from_string("Virtual");

  // Ports 2-7 as well, here at startup.
  //
  // The same loop already existed, but only inside _armsx3_usbDeviceEvent -- so it ran only when a
  // USB device was plugged or unplugged. A second controller on a phone is normally BLUETOOTH,
  // which never produces that event, so ports 2-7 stayed Null forever and a second pad simply did
  // not exist in the core. Per-player button mapping looked fine because the UI stores those
  // bindings regardless; there was just no pad for them to drive. Reported against Tekken 6.
  //
  // The app is the input source for every port either way: it reads Android input events itself
  // and pushes whole-pad snapshots through _armsx3_overlayPadData, so no core-side HID handler is
  // wanted here.
  for (usz i = 1; i < g_cfg_input.player.size(); i++) {
    g_cfg_input.player[i]->handler.set(pad_handler::virtual_pad);
    g_cfg_input.player[i]->device.from_string("Virtual");
  }

  g_cfg_input.save("", g_cfg_input_configs.default_config);

  // LLVM JIT target.
  //
  // This was pinned to "cortex-a34" -- an ARMv8.0-A IN-ORDER little core from
  // 2016. Every PPU and SPU block LLVM compiles was therefore scheduled for an
  // in-order pipeline and restricted to the ARMv8.0 baseline, on hardware that is
  // out-of-order ARMv9 (Cortex-X3/A715 on an 8 Gen 2). The hand-written NEON
  // paths were unaffected -- m_use_dotprod / m_use_i8mm come from runtime HWCAP,
  // not from this string -- but everything LLVM generates itself was built for
  // the wrong machine.
  //
  // Empty means "detect the host", which is what desktop RPCS3 does. Feature
  // asymmetry across big.LITTLE is not a hazard here: the kernel requires every
  // core in an SoC to expose the same ISA, so the difference is scheduling, not
  // legality.
  // Thread affinity is gated on this being anything other than `os`, and the
  // affinity path itself was compiled out on Android until now (Thread.cpp), so
  // the setting has never done anything here. With a big.LITTLE mask available
  // it is worth having: six SPU threads scattered across prime and A510 cores
  // run at the speed of the slowest one they land on.
  g_cfg.core.thread_scheduler.set(thread_scheduler_mode::alt);

  g_cfg.core.llvm_cpu.from_string("");

  armsx3_android.warning("LLVM JIT target: '%s'",
                        g_cfg.core.llvm_cpu.to_string().empty()
                            ? "<host-detected>"
                            : g_cfg.core.llvm_cpu.to_string());

  Emulator::SaveSettings(g_cfg.to_string(), Emu.GetTitleID());
  return true;
}

// ---------------------------------------------------------------------------
// JNI_GetCreatedJavaVMs
//
// 3rdparty/rtmidi's Android (AMidi) backend calls this to reach the VM. It is
// part of the JNI Invocation API exported by libnativehelper/ART -- NOT by the
// public NDK, so linking it is impossible and rtmidi is added unconditionally
// with no option to disable. It was the last undefined symbol in the build.
//
// JNI_OnLoad never runs for us: the app dlopen()s this core rather than
// System.loadLibrary()ing it, and dlopen does not invoke JNI_OnLoad. So capture
// the VM from the first JNIEnv that crosses the boundary instead, and report
// zero VMs until then -- rtmidi treats that as "no MIDI available" and degrades
// cleanly rather than crashing.
// ---------------------------------------------------------------------------
static std::atomic<JavaVM *> g_java_vm{nullptr};

static void armsx3_capture_java_vm(JNIEnv *env) {
  if (env == nullptr || g_java_vm.load(std::memory_order_acquire) != nullptr) {
    return;
  }

  JavaVM *vm = nullptr;
  if (env->GetJavaVM(&vm) == JNI_OK && vm != nullptr) {
    JavaVM *expected = nullptr;
    g_java_vm.compare_exchange_strong(expected, vm);
  }
}

extern "C" jint JNI_GetCreatedJavaVMs(JavaVM **vmBuf, jsize bufLen,
                                      jsize *nVMs) {
  JavaVM *vm = g_java_vm.load(std::memory_order_acquire);

  if (nVMs != nullptr) {
    *nVMs = (vm != nullptr) ? 1 : 0;
  }

  if (vm != nullptr && vmBuf != nullptr && bufLen > 0) {
    vmBuf[0] = vm;
  }

  return JNI_OK;
}

extern "C" bool _armsx3_processCompilationQueue(JNIEnv *env) {
  armsx3_capture_java_vm(env);
  g_compilationQueue.process(env);
  return true;
}

extern "C" bool _armsx3_startMainThreadProcessor(JNIEnv *env) {
  armsx3_capture_java_vm(env);
  g_mainThreadProcessor.process(env);
  return true;
}

extern "C" bool _armsx3_collectGameInfo(JNIEnv *env, std::string_view rootDir,
                                       long progressId) {

  if (std::filesystem::is_regular_file(g_cfg_vfs.get_dev_flash() +
                                       "/vsh/module/vsh.self")) {
    sendVshBootable(env, progressId);
  }

  collectGameInfo(env, progressId, {std::string(rootDir)});
  return true;
}

// Serialises disc probing against everything that owns g_fxo: booting AND shutdown.
//
// probeDiscInfo mounts the image into the GLOBAL vfs to read its PARAM.SFO, and the library
// scan runs it on a background thread. vfs::mount starts with g_fxo->need<vfs_manager>(),
// so it is not just the mount table that has to be quiet, it is g_fxo itself.
//
// Closing a game calls Emu.Kill(), which resets g_fxo, and closing also returns to the
// library, which starts a rescan. Those two overlap, and the probe aborted the process
// inside vfs::mount. Booting another game immediately made it far more likely, which is
// what "crashes if I open a new game within ~2s, fine after ~10s" actually was: waiting
// let the teardown and the scan finish, not the boot.
//
// An Emu.IsStopped() check alone is not enough. It is a plain read, the state reaches
// stopped before g_fxo teardown has finished, and a boot or kill can start right after it.
static std::mutex g_emu_lifecycle_mutex;

// The discs of the playlist the running game was booted from, and the one in the drive, as paths
// the core can open. Swap Disc offers the playlist (see _armsx3_getDiscPlaylist).
static std::mutex g_disc_playlist_mutex;
static std::vector<std::string> g_disc_playlist;
static std::string g_disc_current;

// An .m3u lists a multi-disc set, one disc per line: a path relative to the playlist's own
// folder unless it starts with '/', or the title id of an installed PSN game. Blank lines and '#'
// lines (the extended-M3U tags) are skipped. The format PCSX2, DuckStation and the frontends that
// launch them already use, plus the title id, which only a PS3 needs.
static std::vector<std::string> read_disc_playlist(const std::string &m3u_path) {
  std::vector<std::string> discs;

  fs::file file(m3u_path);
  if (!file) {
    return discs;
  }

  std::string text = file.to_string();
  if (text.starts_with("\xEF\xBB\xBF")) {
    text.erase(0, 3);
  }

  const std::string dir = fs::get_parent_dir(m3u_path);

  for (std::string line : fmt::split(text, {"\n"})) {
    while (!line.empty() && (line.back() == '\r' || line.back() == ' ' || line.back() == '\t')) {
      line.pop_back();
    }
    const usz start = line.find_first_not_of(" \t");
    if (start == umax || line[start] == '#') {
      continue;
    }
    line.erase(0, start);
    // "./Disc 2.iso" is common, and the SAF device resolves names segment by segment.
    if (line.starts_with("./")) {
      line.erase(0, 2);
    }

    // A bare title id names an installed PSN game, which lives in dev_hdd0/game rather than next
    // to any playlist. That is how a multi-part PSN release is listed: Watchmen's two parts are
    // two installed titles, not two files.
    if (line.size() == 9 && std::all_of(line.begin(), line.begin() + 4, [](char c) { return c >= 'A' && c <= 'Z'; }) &&
        std::all_of(line.begin() + 4, line.end(), [](char c) { return c >= '0' && c <= '9'; })) {
      if (const std::string installed = rpcs3::utils::get_hdd0_dir() + "game/" + line; fs::is_dir(installed)) {
        discs.push_back(installed);
        continue;
      }
    }

    discs.push_back(line.starts_with('/') ? line : dir + "/" + line);
  }

  return discs;
}

static bool is_disc_playlist(std::string_view path) {
  return path.size() > 4 && fmt::to_lower(path.substr(path.size() - 4)) == ".m3u";
}

// A stop the user asked for ends the session. Upstream says so in GracefulShutdown, which turns
// continuous mode off ("Make sure we close the game window"); Kill() alone does not, and every stop
// here is a Kill(). A game that restarts itself into another executable (exitspawn: Gran Turismo 6
// does it at every boot, into EMAIN.SELF) turns continuous mode on to keep its disc mounted across
// the restart, and nothing turned it off again. Every later Kill then skipped unload_iso(), the
// image stayed registered, and the next ISO boot could not register its own, because
// fs::set_virtual_device will not replace a device of the same name: booting Sonic '06 after
// Gran Turismo 6 read Gran Turismo 6's PARAM.SFO and booted Gran Turismo 6 again.
static void stop_session() {
  Emu.SetContinuousMode(false);
  Emu.Kill();
}

// Held so a probe cannot be inside vfs::mount while this resets g_fxo underneath it.
extern "C" void _armsx3_shutdown() {
  std::lock_guard vfs_lock(g_emu_lifecycle_mutex);
  stop_session();
}

extern "C" int _armsx3_boot(std::string_view path_) {
  // Taken FIRST, before the Kill below, and held across the whole boot.
  //
  // Emu.Kill() spawns an "Emulation Join Thread" that joins every emulator thread. It is
  // not safe to have two of those in flight: they end up joining each other and neither
  // finishes, which pins the emulator in a non-stopped state forever. Observed on device
  // as FOUR live join threads plus six leaked AudioTrack threads after a few close-then-
  // boot cycles, with the join thread logging "Thread [Emulation Join Thread] is too
  // sleepy" against itself.
  //
  // This used to Kill() before taking the lock, so a Close (which calls _armsx3_kill) and
  // the boot that followed it each started their own teardown and deadlocked. The pile-up
  // is what left the emulator never reaching stopped, and every later boot then failed and
  // bounced the user back to the library.
  std::lock_guard emu_lock(g_emu_lifecycle_mutex);

  // BootGame's restore_on_no_boot path does ensure(IsStopped()) whenever the boot fails,
  // so entering it while the emulator is still winding down aborts the process outright
  // (System.cpp, "Verification failed (object: 0x0)").
  //
  // Kill() is idempotent and returns quickly when already stopped. The bound is generous
  // because a real teardown joins the RSX and SPU threads and flushes caches; past it we
  // boot anyway and let BootGame report a normal error rather than hanging the UI.
  // IsStopped(true), not IsStopped().
  //
  // The default overload is `m_state <= system_state::stopping`, so it answers TRUE while the
  // previous VM is still stopping -- and loading. This whole block was therefore skipped exactly
  // when it was needed: Kill() signals the threads and hands the actual joining to a detached
  // "Emulation Join Thread", the state reaches stopping immediately, and the guard read that as
  // stopped. Observed on device as a boot starting three seconds into a teardown that never
  // finished, with the join thread still waiting on an SPU interrupt thread seventeen seconds
  // later, seven SPUs parked in EXIT|w|G-PAUSE, and the app frozen on the last frame of the
  // previous game. There was no "previous VM still running" line in the log, because the check
  // passed.
  //
  // The `true` overload requires system_state::stopped, which is only reached once that join
  // thread has run to completion.
  if (!Emu.IsStopped(true)) {
    armsx3_android.notice("boot: previous VM still running, stopping it first");
    stop_session();

    for (int waited = 0; !Emu.IsStopped(true) && waited < 10000; waited += 20) {
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }

    // Booting over a half-stopped VM cannot work ("Game failed to start" with the app stuck until
    // it was closed by hand). still_running tells the app to restart its process and boot this
    // game there (RestartActivity). Seen with SSX, whose graphics thread ran out of video memory
    // while stopping and died, leaving the stop hung clearing the renderer.
    if (!Emu.IsStopped(true)) {
      armsx3_android.error("boot: previous VM did not stop in 10 s, asking the app to restart");
      return static_cast<int>(game_boot_result::still_running);
    }
  }

  // Drop whatever image the last session left mounted before this boot mounts its own. A stale
  // one shadows the new disc (see stop_session), and until now the library's disc probe was the
  // only thing that ever removed it, which is why the wrong game booted only some of the time.
  if (Emu.IsStopped(true)) {
    unload_iso();
  }

  Emu.SetForceBoot(true);
  std::string path = std::string(path_);

  // A second game on a multi-game disc IMAGE arrives as "<image>//PS3_GM01", the key upstream's
  // game list files it under: the image is one file, so its path alone cannot say which game.
  // A folder disc needs none of this, since its PS3_GMxx folder is a path of its own and
  // GetBdvdDir walks up from it to the disc root.
  //
  // Set on EVERY boot, not only these. The core keeps the last value, and an ISO boot builds its
  // EBOOT path from it before anything resets it, so a PS3_GM01 boot would otherwise leak into
  // the next ordinary disc.
  std::string game_dir = "PS3_GAME";
  if (const usz at = path.rfind("//"); at != umax &&
                                       rpcs3::utils::is_ps3_gm_dir_name(std::string_view(path).substr(at + 2))) {
    game_dir = path.substr(at + 2);
    path.resize(at);
    armsx3_android.notice("boot: game '%s' on disc '%s'", game_dir, path);
  }
  Emu.SetGameDir(game_dir);

  // A multi-disc playlist boots its first disc, and Swap Disc offers the rest. Handled here rather
  // than in the library so a frontend that hands us the .m3u itself, as ES-DE does, works too.
  {
    std::vector<std::string> discs;

    if (is_disc_playlist(path)) {
      discs = read_disc_playlist(path);

      if (discs.empty()) {
        armsx3_android.error("boot: playlist '%s' lists no discs", path);
        return static_cast<int>(game_boot_result::invalid_file_or_folder);
      }

      armsx3_android.notice("boot: playlist '%s', %u disc(s), starting with '%s'", path, discs.size(), discs[0]);
      path = discs[0];
    }

    std::lock_guard lock(g_disc_playlist_mutex);
    g_disc_playlist = std::move(discs);
    g_disc_current = path;
  }

  while (path.ends_with('/')) {
    path.pop_back();
  }

  // Folder-format games boot through their EBOOT, not the directory.
  //
  // A PKG install and a JB folder dump both land as a directory, and the earlier fork's own UI
  // boots them by the bootable path the installer reported -- which is the EBOOT.BIN,
  // never the folder. Handing BootGame the directory instead came up as a permanent
  // black screen on an installed title. locateEbootPath handles both layouts
  // (PS3_GAME/USRDIR for a disc, USRDIR for an installed game); if it finds nothing we
  // fall through to the original behaviour rather than failing the boot outright.
  if (fs::is_dir(path)) {
    if (auto eboot = locateEbootPath(path); !eboot.empty() && fs::is_file(eboot)) {
      armsx3_android.notice("boot: resolved directory '%s' to '%s'", path, eboot);
      path = eboot;
    }
  }

  // Say so, loudly, when the core is configured in a way known to hang.
  //
  // These are reachable only through raw core overrides -- there is no UI for them -- so they
  // are set deliberately, usually chasing performance, and then forgotten. Nothing reported
  // them, which meant a log from an affected user looked identical to a log from a healthy one
  // and the setting had to be spotted by eye in the config dump.
  //
  // PPU Threads is the one that actually bites: the PS3 has two PPU hardware threads and
  // upstream's own config comment says "must be 2". With 1, SPURS does not get the concurrent
  // PPU progress it expects, and its task modules fail validation -- the SPU executes its own
  // HALT and the graphics pipeline stops. It presents as an intermittent freeze after 10-30
  // minutes, on hardware where the same build with the default is fine.
  if (const u32 ppu_threads = g_cfg.core.ppu_threads; ppu_threads != 2) {
    armsx3_android.error(
        "boot: PPU Threads is %u, not 2. The PS3 has two PPU hardware threads and this must be "
        "2; other values are known to hang SPURS titles intermittently. Clear this raw core "
        "override before reporting a freeze.",
        ppu_threads);
  }

  // Prove the content is actually READABLE before handing it to the core.
  //
  // A game the app can see but cannot read is the failure mode that costs the most time,
  // because nothing about it looks like a permissions problem. Without All files access the
  // library scanner falls back to SAF document trees, and a title found that way has no
  // filesystem path the core can open -- but it still appears in the library, still launches,
  // and then stalls on its first loading screen when the reads it needs never arrive. The same
  // shape appears when the grant is revoked after a folder was added, or when a disc sits on
  // storage the app was never given.
  //
  // Two offsets, because size alone proves nothing: a directory entry can be listed with its
  // real size and still refuse to deliver bytes. The second read is at the ISO descriptor, the
  // first place any disc is read for real.
  if (fs::is_file(path)) {
    fs::file probe(path);
    char byte = 0;

    if (!probe) {
      armsx3_android.error(
          "boot: '%s' cannot be opened for reading. If it lives outside the emulator folder, "
          "grant All files access, or move it into the games directory.",
          path);
      return static_cast<int>(game_boot_result::invalid_file_or_folder);
    }

    const bool head_ok = probe.read_at(0, &byte, 1) == 1;
    const u64 sz = probe.size();
    const bool body_ok = sz <= 32769 || probe.read_at(32769, &byte, 1) == 1;

    if (!head_ok || !body_ok) {
      armsx3_android.error(
          "boot: '%s' opened but reads returned nothing (size=%d, head=%d, body=%d). The file is "
          "visible but its contents are not reachable -- typically storage the app was not "
          "granted. Grant All files access, or move the game into the games directory.",
          path, static_cast<int>(sz), head_ok ? 1 : 0, body_ok ? 1 : 0);
      return static_cast<int>(game_boot_result::invalid_file_or_folder);
    }
  }

  // An RSX capture (.rrc, as written by the in-game Capture button to config/captures) replays
  // its one frame in a loop instead of booting a game: the way to look at a graphics bug again
  // without the game, or on another machine. Started like any file, e.g. a VIEW intent with its
  // file:// path:
  //   adb shell am start -a android.intent.action.VIEW -d file://<path>.rrc.gz
  //       -n com.armsx3/com.armsx2.BootSplashActivity
  if (const std::string lower = fmt::to_lower(path);
      lower.ends_with(".rrc") || lower.ends_with(".rrc.gz") || lower.ends_with(".rrc.zst")) {
    armsx3_android.notice("boot: '%s' is an RSX capture, replaying it", path);
    return static_cast<int>(Emu.BootRsxCapture(path) ? game_boot_result::no_errors
                                                     : game_boot_result::generic_error);
  }

  return static_cast<int>(Emu.BootGame(path, "", false, cfg_mode::custom));
}

extern "C" int _armsx3_getState() {
  return static_cast<int>(Emu.GetStatus(false));
}
extern "C" void _armsx3_kill() {
  std::lock_guard vfs_lock(g_emu_lifecycle_mutex);
  stop_session();
}
extern "C" void _armsx3_resume() { Emu.Resume(); }

// A paused game draws its frame again only when asked (g_android_paused_redraw_until in
// Emu/android_app_state.h). For a while rather than once, since a change can take a few draws:
// ZeroFG handing the window over, a new window's swapchain being built. Harmless while the game
// runs: the next pause sets its own.
static void request_paused_redraw() {
  g_android_paused_redraw_until = get_system_time() + 1'200'000;
}

// From the activity's onStart/onStop. See Emu/android_app_state.h for who reads it.
extern "C" void _armsx3_setAppBackgrounded(bool backgrounded) {
  g_android_app_backgrounded = backgrounded;

  // Back in sight over a paused game: its frame is drawn again for the window it is shown in.
  if (!backgrounded) {
    request_paused_redraw();
  }
}

// For the app's "Compiling PPU modules" banner, polled twice a second while a game runs. 0 until
// compiling has gone on for ten seconds without a two-second break; then the low 16 bits are
// 1 + the modules done, and bits 16 to 30 how many there are when that is known (see
// play_watch_fragment). See Emu/android_app_state.h.
extern "C" int _armsx3_getPlayCompileState() {
  // Only the app's UI thread calls this, so plain statics are enough.
  static u64 stretch_start = 0;
  static u64 idle_since = 0;
  static u64 last_poll = 0;

  const u64 now = std::chrono::duration_cast<std::chrono::microseconds>(
                      std::chrono::steady_clock::now().time_since_epoch())
                      .count();

  // A gap in the polling means the game stopped or paused in between: start over.
  if (now - last_poll > 2'000'000) {
    stretch_start = 0;
    idle_since = 0;
  }

  last_poll = now;

  if (g_android_play_compiling > 0) {
    if (!stretch_start) {
      stretch_start = now;
      g_android_play_compile_done = 0;
    }

    idle_since = 0;
  } else if (stretch_start) {
    if (!idle_since) {
      idle_since = now;
    } else if (now - idle_since >= 2'000'000) {
      stretch_start = 0;
      idle_since = 0;
    }
  }

  if (!stretch_start || now - stretch_start < 10'000'000) {
    return 0;
  }

  u32 done = g_android_play_compile_done.load();
  u32 total = 0;

  {
    std::lock_guard lock(s_play_watch.mutex);
    play_watch_refresh();

    if (s_play_watch.total) {
      done = std::min(s_play_watch.loaded, s_play_watch.total);
      total = s_play_watch.total;
    }
  }

  return static_cast<int>(std::min<u32>(done + 1, 0xffff) | (std::min<u32>(total, 0x7fff) << 16));
}

// The counterpart to _armsx3_resume, which had none. Rpcs3Bridge.pause() set a bool and returned,
// on the belief that "RPCS3 has no explicit pause entry point" -- but Emu.Pause() is right here,
// and _armsx3_surfaceEvent has always called it on surface loss. That is why BACKGROUNDING the app
// was the only thing that actually paused, while the in-game pause menu left the emulator running
// underneath it, and why pause/resume were asymmetric: resume() reached the core, pause() did not.
// Ask for a slot preview on the way into the pause.
//
// A paused emulator does not flip, so the screenshot path in VKPresent never runs and nothing
// ever reaches take_screenshot. Saving a state from the pause menu therefore had NO frame to
// preview and the tile stayed blank, while a save made from a running game got one. That is
// the whole difference between the slot that had a thumbnail and the slot that did not.
//
// Requested here, before the pause, and deliberately not waited on: Pause() signals the guest
// threads rather than stopping them instantly, so the RSX almost always flips once more on the
// way down, and the user then spends seconds in the menu before choosing a slot. Blocking the
// caller to guarantee it would put a stall on every pause to improve a picture.
//
// The frame this captures is the game as it looked when paused, which is the right image for
// a save made from that menu anyway.
extern "C" void _armsx3_pause() {
  // Capture BEFORE pausing, and finish the capture before the pause begins.
  //
  // The frame is wanted because a paused emulator never flips, so a save made from the pause
  // menu has nothing to preview. The first version of this set the flag and paused straight
  // away, which left the RSX thread allocating a host-visible buffer and reading the swapchain
  // back WHILE Emu.Pause() tore the frame down underneath it. That is a segfault inside the
  // Vulkan driver on rsx::thread, and it is racy, so it survived testing and crashed later.
  //
  // Waiting is the whole fix: the screenshot then happens on an ordinary flip of a running
  // emulator, which is the same path a save from a running game has always used safely, and
  // the pause does not start until it has landed.
  g_app_pause_in_flight = true;

  if (Emu.IsRunning()) {
    const u64 before = g_thumb_generation;
    g_user_asked_for_screenshot = true;

    for (int waited = 0; waited < kPauseThumbWaitMs && g_thumb_generation == before;
         waited += 5) {
      std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }

    // Do not leave it armed. A request that outlives this call would be serviced by the next
    // flip, which is the one after the pause ends, and that is the race again.
    g_user_asked_for_screenshot = false;
  }

  flush_pipeline_cache_before_pause(500);
  Emu.Pause();
  g_app_pause_in_flight = false;
}

// A screenshot: the frame at its own size, written for the app to turn into a PNG. A running
// game is asked for its next frame. A paused one has none to give, so the frame kept on the way
// into the pause (the game as it was when paused) is the one written.
extern "C" bool _armsx3_saveScreenshot(const char *path) {
  if (path == nullptr || *path == '\0') {
    return false;
  }

  if (Emu.IsRunning()) {
    const u64 before = g_frame_generation;
    g_user_asked_for_screenshot = true;

    for (int waited = 0; waited < kShotWaitMs && g_frame_generation == before; waited += 10) {
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }

    if (g_frame_generation == before) {
      armsx3_android.warning("saveScreenshot: no frame arrived in %dms", kShotWaitMs);
    }
  }

  return armsx3_write_frame(path);
}

extern "C" void _armsx3_openHomeMenu() { open_home_menu_async(); }

// Arm an RSX frame capture.
//
// The desktop build triggers this from a menu and a keybind; there was no way to reach it
// here at all, so every visual bug reported from Android arrived without the one artifact
// that can actually settle it -- upstream asks for an .rrc on every graphics issue, and we
// could not produce one. Setting the flag is the whole trigger: the RSX thread picks it up
// at the next frame boundary, records that frame's command stream, writes it under
// config/captures/ and pauses the emulator.
extern "C" void _armsx3_captureFrame() { g_user_asked_for_frame_capture = true; }

// Arm a frame dump of the next frame (rsx_frame_dump.h): 1 = final image, 2 = every render pass.
// False when the renderer cannot do it, which the menu says rather than arming nothing.
extern "C" bool _armsx3_dumpFrame(int mode) {
  if (mode != 1 && mode != 2) {
    return false;
  }

  return rsx::frame_dump::request(static_cast<rsx::frame_dump::dump_mode>(mode));
}

extern "C" std::string _armsx3_getTitleId() { return Emu.GetTitleID(); }

// The running game's title, from its PARAM.SFO. The app names a game it launched from outside
// its library with this, since it has no scanned entry for it.
extern "C" std::string _armsx3_getTitle() { return Emu.GetTitle(); }

// ADPF: what the last frame actually cost, and which OS thread presents it. The app feeds
// these to PerformanceHintManager. Zero means 'not measured yet' -- the caller must skip.
extern "C" u64 _armsx3_getFramePeriodNs() { return rpcs3::utils::get_frame_period_ns(); }

// The frames presented so far (see g_presented_frames), for an FPS that reads as the overlay's.
extern "C" u64 _armsx3_getPresentedFrames() { return g_presented_frames.load(std::memory_order_relaxed); }
extern "C" u64 _armsx3_getFrameWorkNs() { return rpcs3::utils::get_frame_work_ns(); }
extern "C" s32 _armsx3_getRsxThreadTid() { return rpcs3::utils::get_rsx_thread_tid(); }

// The RUNNING game's trophy set, e.g. "NPWR05636_00" -- or "" when no game is
// running, or the game has not created a trophy context yet (many only do so once
// you reach a menu), or it has no trophies at all.
//
// This is the SAME value RPCS3's own home menu reads to decide whether to offer its
// Trophies item and which set to hand the overlay
// (overlay_home_menu_main_menu.cpp); sceNpTrophyCreateContext writes it. The
// frontend needs it because trophy folders under dev_hdd0/home/<user>/trophy are
// named by NPWR comm id, NOT by title id, and there is no general way to derive one
// from the other on disk: a disc game's TROPDIR lives inside the ISO, so a
// title-id -> NPWR mapping only exists for installed titles.
extern "C" std::string _armsx3_getCurrentTrophyName() {
  // try_get, not get: get<> CONSTRUCTS the object when it is absent, which would
  // both allocate outside emulation and hand back an empty name that looks the same
  // as "no trophies". try_get returns null until the fixed-object is initialised.
  if (auto *current = g_fxo->try_get<current_trophy_name>()) {
    std::lock_guard lock(current->mtx);
    return current->name;
  }

  return {};
}

// ---------------------------------------------------------------------------
// Save states
//
// RPCS3's model is NOT PCSX2's numbered slots. Saving tears the VM down and
// writes a .SAVESTAT.zst; states are then addressed as a rolling history where
// index 1 is the MOST RECENT, 2 the one before it, and so on (how many are kept
// is Savestate@@"Maximum SaveState Files"). So "slot 3" here means "the third
// most recent state", not "the state I put in slot 3" -- the UI has to say so,
// because silently renumbering a user's saves is worse than the constraint.
//
// The save recipe below is lifted from RPCS3's own home menu
// (overlay_home_menu_savestate.cpp): outside suspend mode it arms a restart in
// after_kill_callback and holds the window open, so the game resumes from the
// state it just wrote instead of exiting to the library.
// ---------------------------------------------------------------------------

extern "C" bool _armsx3_saveState() {
  if (!Emu.IsRunning() && !Emu.IsPaused()) {
    armsx3_android.error("saveState: no game is running");
    return false;
  }

  Emu.CallFromMainThread([]() {
    if (!g_cfg.savestate.suspend_emu.get()) {
      // Come straight back up from the state we are about to write. Without
      // this, saving drops the user to the library, which reads as a crash.
      Emu.after_kill_callback = []() { Emu.Restart(true, false); };
      Emu.SetContinuousMode(true);
    }

    Emu.Kill(false, true);
  });

  return true;
}

// index is 1-based and 1 == most recent, matching boot_current_game_savestate.
extern "C" bool _armsx3_loadState(unsigned int index) {
  if (index == 0) {
    index = 1;
  }

  // testing=true only probes for existence, so a missing state is reported here
  // rather than tearing down a running game and failing to boot afterwards.
  if (!boot_current_game_savestate(true, index)) {
    armsx3_android.error("loadState: no savestate at index %u", index);
    return false;
  }

  // Readable by this build, too, for the same reason: see loadStateFromSlot.
  if (!is_savestate_compatible(
          get_savestate_file(Emu.GetTitleID(), Emu.GetBoot(), index))) {
    armsx3_android.error("loadState: savestate %u is in a format this build "
                        "cannot read",
                        index);
    return false;
  }

  Emu.CallFromMainThread(
      [index]() { boot_current_game_savestate(false, index); });
  return true;
}

// ---------------------------------------------------------------------------
// Numbered save slots.
//
// RPCS3 keeps savestates as a rolling history: every save writes a new file with
// an auto-incrementing id and you address them by age, 1 == most recent. The app
// UI offers ten numbered slots instead, so before this the slot number was simply
// dropped on save and read as an age on load -- "save to slot 3" pushed a new
// newest state and "load slot 3" fetched the fourth-newest. Slots that quietly
// mean something else are worse than no slots.
//
// So the history stays exactly as RPCS3 manages it, and a slot is a COPY of a
// state parked under savestates/<title>/armsx3_slots/. A separate directory on
// purpose: get_savestate_file() derives the next auto id by listing the title's
// directory, and dropping our own filenames in there would feed that scheme names
// it never generated.
// ---------------------------------------------------------------------------

static std::string armsx3_slot_dir(std::string_view title) {
  return fs::get_config_dir() + "/savestates/" + std::string(title) +
         "/armsx3_slots/";
}

// The stored file for this slot, or empty. The extension is whatever the core
// wrote (.zst today, .gz and bare historically), so it is discovered rather than
// assumed -- a slot written by one build must still load in another.
static std::string armsx3_slot_find(std::string_view title, unsigned int slot) {
  if (title.empty()) {
    return {};
  }

  const std::string base =
      armsx3_slot_dir(title) + "slot" + std::to_string(slot) + ".SAVESTAT";

  for (std::string_view ext : {".zst", ".gz", ""}) {
    if (std::string path = base + std::string(ext); fs::is_file(path)) {
      return path;
    }
  }

  return {};
}

// The history copy a slot save leaves behind.
//
// A slot is a COPY of the state the core writes into its rolling history (below), and the core
// then restarts from that history file, so it cannot go at once. Before this nothing removed it
// afterwards: every slot save was stored twice, up to RPCS3's own history limit of four files /
// 4 GB per title (a tester had 3.5 GB of such copies). Now the capture leaves a note next to the
// slot naming the history file it copied, and that file is deleted the next time a slot is saved
// for the title, or at the next start: by then nothing is still loading from it. No file is
// compared and none but the named one is touched. Raised by k1r4ct (PR #223).
static std::string armsx3_slot_history_note(std::string_view title,
                                            unsigned int slot) {
  return armsx3_slot_dir(title) + "slot" + std::to_string(slot) + ".history";
}

static void armsx3_drop_slot_history_copies(std::string_view only_title) {
  const std::string root = fs::get_config_dir() + "/savestates/";

  for (const auto& t : fs::dir(root)) {
    if (!t.is_directory || t.name == "." || t.name == ".." ||
        (!only_title.empty() && t.name != only_title)) {
      continue;
    }

    const std::string sdir = root + t.name + "/armsx3_slots/";

    for (const auto& e : fs::dir(sdir)) {
      if (e.is_directory || !e.name.ends_with(".history")) {
        continue;
      }

      std::string name;
      if (fs::file note{sdir + e.name}) {
        name = note.to_string();
      }

      // Only a bare file name of this title's own history: never anything else.
      if (!name.empty() && name.find_first_of("/\\") == umax &&
          name.starts_with(t.name + "_") && name.find(".SAVESTAT") != umax) {
        const std::string path = root + t.name + "/" + name;

        if (fs::is_file(path) && !fs::remove_file(path)) {
          armsx3_android.warning("savestate history: cannot remove '%s' (%s)", path,
                                fs::g_tls_error);
          continue; // keep the note and try again next time
        }

        armsx3_android.notice("savestate history: removed '%s%s', a copy of a slot",
                             t.name + "/", name);
      }

      fs::remove_file(sdir + e.name);
    }
  }
}

// Copies made before the notes above existed: removed once, in the background, if they are
// byte for byte one of the title's slots. Only files older than this start are looked at, so a
// save made meanwhile is never touched, and the pass stops (to finish next start) the moment a
// game is booting or running.
static bool armsx3_same_file(const std::string& a, const std::string& b, u64 size) {
  fs::file fa(a), fb(b);

  if (!fa || !fb || fa.size() != size || fb.size() != size) {
    return false;
  }

  std::vector<u8> ba(1 << 20), bb(1 << 20);

  for (u64 done = 0; done < size;) {
    const u64 n = std::min<u64>(ba.size(), size - done);

    if (fa.read(ba.data(), n) != n || fb.read(bb.data(), n) != n ||
        std::memcmp(ba.data(), bb.data(), n) != 0) {
      return false;
    }

    done += n;
  }

  return true;
}

static void armsx3_drop_old_slot_history_copies_once() {
  const std::string root = fs::get_config_dir() + "/savestates/";
  const std::string done_note = root + ".armsx3_slot_history_cleaned";

  if (!fs::is_dir(root) || fs::is_file(done_note)) {
    return;
  }

  const s64 started = std::time(nullptr);

  std::thread([root, done_note, started] {
    u64 freed = 0;
    usz removed = 0;
    bool finished = true;

    for (const auto& t : fs::dir(root)) {
      if (!t.is_directory || t.name == "." || t.name == "..") {
        continue;
      }

      const std::string tdir = root + t.name + "/";
      const std::string sdir = tdir + "armsx3_slots/";

      if (!fs::is_dir(sdir)) {
        continue; // never saved to a slot: RPCS3's history is all its own
      }

      std::vector<fs::dir_entry> slots;

      for (const auto& e : fs::dir(sdir)) {
        if (!e.is_directory && e.name.find(".SAVESTAT") != umax) {
          slots.push_back(e);
        }
      }

      for (const auto& h : fs::dir(tdir)) {
        if (h.is_directory || !h.name.starts_with(t.name + "_") ||
            h.name.find(".SAVESTAT") == umax || h.mtime >= started) {
          continue;
        }

        const bool copy = std::any_of(slots.begin(), slots.end(), [&](const fs::dir_entry& s) {
          return s.size == h.size && armsx3_same_file(tdir + h.name, sdir + s.name, h.size);
        });

        if (!copy) {
          continue;
        }

        if (!Emu.IsStopped()) {
          finished = false; // a game is starting: leave the rest for the next start
          break;
        }

        if (fs::remove_file(tdir + h.name)) {
          freed += h.size;
          removed++;
          armsx3_android.notice("savestate history: removed '%s%s', a copy of a slot", t.name + "/", h.name);
        }
      }

      if (!finished) {
        break;
      }
    }

    if (removed) {
      armsx3_android.success("savestate history: removed %u older copies of slots, %u MB", removed, freed >> 20);
    }

    if (finished) {
      fs::file(done_note, fs::rewrite);
    }
  }).detach();
}

// Copy the state the core has just written into [slot]. Runs from
// after_kill_callback, which is the first point the file is complete on disk.
static void armsx3_slot_capture(unsigned int slot, const std::string& title,
                                const std::string& boot) {
  const std::string newest = get_savestate_file(title, boot, 1);

  if (!fs::is_file(newest)) {
    armsx3_android.error("saveState: slot %u, nothing written at '%s'", slot,
                        newest);
    return;
  }

  const std::string dir = armsx3_slot_dir(title);

  if (!fs::create_path(dir)) {
    armsx3_android.error("saveState: cannot create '%s' (%s)", dir,
                        fs::g_tls_error);
    return;
  }

  // Carry the source's extension across so the copy stays readable by whatever
  // wrote it, compressed or not.
  constexpr std::string_view stem = ".SAVESTAT";
  const usz pos = newest.rfind(stem);
  const std::string suffix =
      pos == umax ? std::string{} : newest.substr(pos + stem.size());
  const std::string dest =
      dir + "slot" + std::to_string(slot) + std::string(stem) + suffix;

  // Clear the slot's other spellings first, or a re-save in a different
  // compression mode leaves two files and armsx3_slot_find returns the stale one.
  for (std::string_view ext : {".zst", ".gz", ""}) {
    if (std::string old = dir + "slot" + std::to_string(slot) +
                          std::string(stem) + std::string(ext);
        old != dest && fs::is_file(old)) {
      fs::remove_file(old);
    }
  }

  // COPY, never move: the restart below boots from the very file the core just
  // wrote, so taking it away would resume nothing.
  if (!fs::copy_file(newest, dest, true)) {
    armsx3_android.error("saveState: slot %u copy failed '%s' -> '%s' (%s)", slot,
                        newest, dest, fs::g_tls_error);
    return;
  }

  // Name the history file this slot copied, so it can go once nothing loads from it any more.
  // See armsx3_slot_history_note.
  if (fs::file note{armsx3_slot_history_note(title, slot), fs::rewrite}) {
    note.write(newest.substr(newest.find_last_of('/') + 1));
  }

  // Best effort. A slot with no picture still loads, so a missing frame must not turn a
  // successful save into a failed one.
  if (!armsx3_write_thumbnail(dir + "slot" + std::to_string(slot) + ".thumb")) {
    armsx3_android.warning("saveState: slot %u has no frame to preview", slot);
  }

  armsx3_android.success("saveState: slot %u <- '%s'", slot, newest);
}

// Whether the core intends to come back up by itself.
//
// Saving a state is a full stop followed by a restart from the state just written, armed in
// after_kill_callback. The app's run loop waits on "state != Stopped" and would otherwise
// return the moment the kill lands, drop to the library and leave the core to resume behind
// it: audio still playing, and the next launch booting a second VM on top of a live one.
//
// Read WITHOUT resetting. The flag is the core's own signal to itself and consuming it here
// would disarm the restart it describes.
extern "C" bool _armsx3_isRestartPending() {
  return Emu.ContinuousModeEnabled(false);
}

extern "C" bool _armsx3_saveStateToSlot(unsigned int slot) {
  if (!Emu.IsRunning() && !Emu.IsPaused()) {
    armsx3_android.error("saveState: no game is running");
    return false;
  }

  // Read now, not in the callback: by the time after_kill_callback runs the VM is
  // torn down and Emu no longer reliably answers for the title that was playing.
  const std::string title = Emu.GetTitleID();
  const std::string boot = Emu.GetBoot();

  if (title.empty()) {
    armsx3_android.error("saveState: no title id, cannot address a slot");
    return false;
  }

  // The history copies earlier slot saves left: the game running now was loaded from one of
  // them long ago, so they can go before this save writes the next.
  armsx3_drop_slot_history_copies(title);

  // Ask for a frame now, while there is still a renderer to draw one. It arrives at
  // take_screenshot and is written out by armsx3_slot_capture once the state is on disk.
  //
  // Then WAIT for it. The request only marks the next rendered frame, and the kill queued
  // below was racing it: whichever won decided whether the slot got a picture, so saving
  // twice in a row gave one tile a thumbnail and the next none. Reported on slots 1 and 2.
  //
  // Bounded and best effort. A game that is not drawing (mid-compile, or paused with nothing
  // to present) will never satisfy this, and a save is worth more than a preview of it.
  // Only worth waiting on while the game is actually drawing. Paused, no flip will come and
  // this would stall every save by the full timeout to learn nothing; the frame captured on
  // the way into the pause is what gets used instead.
  if (Emu.IsRunning()) {
    const u64 before = g_thumb_generation;

    for (int waited = 0; waited < kThumbWaitMs && g_thumb_generation == before; waited += 10) {
      std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }

    if (g_thumb_generation == before) {
      // warning, not notice: notice is below the logcat cutoff, so the one line that explains
      // a slot with no preview would never be seen by anyone able to act on it.
      armsx3_android.warning("saveState: slot %u, no frame arrived in %dms", slot, kThumbWaitMs);
    }
  }

  Emu.CallFromMainThread([slot, title, boot]() {
    // Outside suspend mode the game comes straight back up from the state it just
    // wrote; in suspend mode it is meant to exit. Capture in both, resume in one.
    const bool resume = !g_cfg.savestate.suspend_emu.get();

    Emu.after_kill_callback = [slot, title, boot, resume]() {
      armsx3_slot_capture(slot, title, boot);

      if (resume) {
        Emu.Restart(true, false);
      }
    };

    if (resume) {
      Emu.SetContinuousMode(true);
    }

    Emu.Kill(false, true);
  });

  return true;
}

extern "C" bool _armsx3_loadStateFromSlot(unsigned int slot) {
  const std::string path = armsx3_slot_find(Emu.GetTitleID(), slot);

  // Checked before anything is torn down, matching loadState: a missing slot must
  // report back, not kill a running game and then fail to boot.
  if (path.empty()) {
    armsx3_android.error("loadState: slot %u is empty", slot);
    return false;
  }

  // And readable by this build. BootGame refuses a state in another savestate format,
  // such as one saved before the RSX rework, but only once the running game is gone:
  // the game screen then sat frozen with nothing said until the UI gave up on the
  // boot two minutes later. Refusing here keeps the game running and lets the picker
  // say the slot could not be loaded.
  if (!is_savestate_compatible(path)) {
    armsx3_android.error("loadState: slot %u is in a format this build cannot read",
                        slot);
    return false;
  }

  Emu.CallFromMainThread([path]() {
    // Boot from after_kill_callback rather than straight after GracefulShutdown.
    //
    // The obvious version -- SetContinuousMode, GracefulShutdown, BootGame, which is what
    // boot_current_game_savestate does -- failed instantly, in the same millisecond it was
    // called, without ever reading the file, and the "Emulation Join Thread is too sleepy"
    // warnings then ran for seconds afterwards: the previous VM was still coming down while
    // BootGame was already being asked to bring the next one up, so it bailed and the user
    // was dropped to the library. That call site gets away with it because it runs from a
    // shortcut handler, not from inside the emulation callback queue like this does.
    //
    // Kill first and boot from the callback, which is the same shape the save path uses and
    // the reason that one works: the callback is the point teardown is actually finished.
    Emu.SetContinuousMode(true);

    Emu.after_kill_callback = [path]() {
      if (const game_boot_result result = Emu.BootGame(path, "", true);
          result != game_boot_result::no_errors) {
        // The reason, not just the failure. A bare "failed to boot" cannot tell a corrupt
        // state from a version mismatch from a path the loader never accepted.
        armsx3_android.error("loadState: failed to boot '%s': %s", path,
                            fmt::format("%s", result));
      }
    };

    Emu.Kill(false, false);
  });

  return true;
}

extern "C" bool _armsx3_hasStateInSlot(unsigned int slot) {
  return !armsx3_slot_find(Emu.GetTitleID(), slot).empty();
}

// Whether the slot's state is in a format this build can read. An occupied slot can
// hold one it cannot, such as a state saved before the RSX rework; the loaders refuse
// those, and the UI asks this to say why instead of showing a bare "couldn't load".
extern "C" bool _armsx3_isStateSlotReadable(unsigned int slot) {
  const std::string path = armsx3_slot_find(Emu.GetTitleID(), slot);
  return !path.empty() && is_savestate_compatible(path);
}

// Delete a slot, both the state and its thumbnail.
//
// There was no delete entry point at all, so the picker deleted the string it got back from
// getGamePathSlot -- which answers OCCUPANCY, and whose own declaration says "Not
// getGamePathSlot, which answers a title id". java.io.File("SHVH06660").delete() removes
// nothing and returns false, which is issue #80: a state that could not be deleted, every time,
// with the UI correctly reporting that it had failed.
//
// Resolved through armsx3_slot_find rather than a built path, for the reason that function
// exists: the extension depends on which build wrote the state (.zst today, .gz and bare
// historically) and guessing it is how this went wrong in the first place.
extern "C" bool _armsx3_deleteStateFromSlot(unsigned int slot) {
  const std::string title = Emu.GetTitleID();
  const std::string path = armsx3_slot_find(title, slot);

  if (path.empty()) {
    armsx3_android.error("deleteState: slot %u holds nothing", slot);
    return false;
  }

  if (!fs::remove_file(path)) {
    armsx3_android.error("deleteState: slot %u, could not remove '%s' (%s)", slot,
                        path, fs::g_tls_error);
    return false;
  }

  // Best effort: a slot with no thumbnail is normal, and a state that is gone while its
  // thumbnail lingers would still show the slot as occupied in some views.
  const std::string thumb =
      armsx3_slot_dir(title) + "slot" + std::to_string(slot) + ".thumb";

  if (fs::is_file(thumb)) {
    fs::remove_file(thumb);
  }

  armsx3_android.notice("deleteState: slot %u removed '%s'", slot, path);
  return true;
}

// ---------------------------------------------------------------------------
// Patches / graphics mods
//
// The patches, one file per source, all of them applied (append_global_patches):
//   patches/patch.yml          - the rpcs3.net database, REPLACED by each download
//   patches/artemis_patch.yml  - the Artemis collection, REPLACED by each download
//   patches/armsx3_patch.yml   - the fixes bundled with the app, rewritten by it
//   patches/imported_patch.yml - files the user picked, MERGED (RPCS3's own file for them)
// and which are switched on:
//   patch_config.yml           - keyed hash -> description -> title -> serial -> app_version
//
// One merged patch.yml held all four until 1.0. Merging only ever adds, so a patch renamed or
// withdrawn at its source stayed in the list beside its replacement, which is what made the
// Artemis maintainer ask for a way to flush. A file per source makes every download a clean
// copy of that source, and the user's own imports are the only thing that accumulates.
//
// All YAML with a fiddly nested shape that patch_engine already parses and writes, so the app
// downloads the bytes and everything else happens here, through RPCS3's own code --
// reimplementing the format in Kotlin would be a second parser to keep in sync with upstream.
// ---------------------------------------------------------------------------

static std::string json_quote(std::string_view v) {
  std::string out = "\"";
  for (char c : v) {
    switch (c) {
    case '"': out += "\\\""; break;
    case '\\': out += "\\\\"; break;
    case '\n': out += "\\n"; break;
    case '\r': out += "\\r"; break;
    case '\t': out += "\\t"; break;
    default:
      if (static_cast<unsigned char>(c) < 0x20) {
        char buf[8];
        std::snprintf(buf, sizeof(buf), "\\u%04x", c);
        out += buf;
      } else {
        out += c;
      }
    }
  }
  return out + "\"";
}

/**
 * The patch schema version this core can parse.
 *
 * rpcs3.net serves a different schema per version and patch_engine::load
 * rejects a file whose Version header does not match, so the app has to ask
 * for the version built into the core rather than name one itself. It had 1.2
 * hardcoded in the download URL, which is right until upstream bumps the
 * constant and every download starts failing to parse.
 */
extern "C" std::string _armsx3_patchEngineVersion() {
  return patch_engine_version;
}

/** Merge a file the user picked into imported_patch.yml. Returns the number of patches merged,
 *  or -1. Downloads do not come through here any more: see _armsx3_patchesWrite. */
extern "C" int _armsx3_patchesImport(std::string_view content) {
  patch_engine::patch_map patches;
  std::stringstream log;

  if (!patch_engine::load(patches, "<imported>", std::string(content), true,
                          &log)) {
    armsx3_android.error("patchesImport: parse failed: %s", log.str());
    return -1;
  }

  usz count = 0;
  usz total = 0;
  if (!patch_engine::import_patches(patches,
                                    patch_engine::get_imported_patch_path(),
                                    count, total, &log)) {
    armsx3_android.error("patchesImport: write failed: %s", log.str());
    return -1;
  }

  armsx3_android.success("patchesImport: %u of %u patches", count, total);
  return static_cast<int>(count);
}

/**
 * Replace one of the app's own patch files with `content`, whole. Returns the number of patches
 * in it, or -1.
 *
 * Only the three files a source owns outright: the user's imported_patch.yml is merged, never
 * replaced, and nothing else under patches/ is ours to overwrite. The content is parsed first, so
 * a truncated or malformed download is refused rather than replacing a good file, and the write
 * goes through a pending file, so a failure midway leaves the old file as it was.
 */
extern "C" int _armsx3_patchesWrite(std::string_view file, std::string_view content) {
  if (file != "patch.yml" && file != "artemis_patch.yml" &&
      file != "armsx3_patch.yml") {
    armsx3_android.error("patchesWrite: refusing to write '%s'", file);
    return -1;
  }

  patch_engine::patch_map patches;
  std::stringstream log;
  if (!patch_engine::load(patches, std::string(file), std::string(content), true,
                          &log)) {
    armsx3_android.error("patchesWrite: %s: parse failed: %s", file, log.str());
    return -1;
  }

  usz count = 0;
  for (const auto &[hash, container] : patches) {
    count += container.patch_info_map.size();
  }

  const std::string dir = patch_engine::get_patches_path();
  if (!fs::create_path(dir)) {
    armsx3_android.error("patchesWrite: cannot create %s (%s)", dir, fs::g_tls_error);
    return -1;
  }

  fs::pending_file out(dir + std::string(file));
  if (!out.file || out.file.write(content.data(), content.size()) != content.size() ||
      !out.commit()) {
    armsx3_android.error("patchesWrite: %s: write failed (%s)", file, fs::g_tls_error);
    return -1;
  }

  armsx3_android.success("patchesWrite: %s: %u patches", file, count);
  return static_cast<int>(count);
}

/**
 * Patches applicable to `serial`, as JSON.
 *
 * Emitted by hand rather than with a JSON library because the core does not link
 * one, and the shape is small and fixed.
 */
/**
 * Read a PS3 disc image's identity without booting it.
 *
 * The library scanner had no way to identify a PS3 game: the ARMSX2 probe it
 * inherited looks for a PS2 SYSTEM.CNF, so every ISO came back with no serial,
 * and no serial means no title, no compatibility entry and no cover art.
 *
 * Mounts the ISO through the core's own reader (which also handles 3k3y and
 * Redump-encrypted images) and reads PS3_GAME/PARAM.SFO for TITLE_ID / TITLE.
 * ICON0.PNG is copied out to `iconOut` when present -- that is the artwork the
 * disc itself carries and what desktop RPCS3 shows in its game grid, so covers
 * need no network and always match the disc in the drive.
 *
 * Returns a JSON object, or "{}" when the image is not a readable PS3 disc.
 * Must not run while a game is loaded: load_iso installs a process-wide virtual
 * device, so probing mid-session would swap the running title's disc.
 */
// Read TITLE_ID/TITLE out of <root>/PARAM.SFO and, when iconOut is set, copy
// <root>/ICON0.PNG next to it. Returns "{}" when the folder has no usable SFO.
// Shared by the ISO path (root inside the mounted virtual device) and the
// folder path (root on real storage), which read identically once mounted.
static std::string read_sfo_game_info(const std::string &root,
                                      std::string_view iconOut) {
  if (!fs::is_file(root + "/PARAM.SFO")) {
    return "{}";
  }

  fs::file sfo{root + "/PARAM.SFO"};
  if (!sfo) {
    return "{}";
  }

  const auto psf = psf::load_object(sfo, root + "/PARAM.SFO");
  const auto titleId = std::string(psf::get_string(psf, "TITLE_ID"));
  const auto title = std::string(psf::get_string(psf, "TITLE"));

  if (titleId.empty()) {
    return "{}";
  }

  bool haveIcon = false;

  if (!iconOut.empty() && fs::is_file(root + "/ICON0.PNG")) {
    if (fs::file icon{root + "/ICON0.PNG"}) {
      const auto bytes = icon.to_vector<u8>();
      if (!bytes.empty()) {
        if (fs::file out{std::string(iconOut), fs::rewrite}) {
          out.write(bytes.data(), bytes.size());
          haveIcon = true;
        }
      }
    }
  }

  // json_quote() supplies the surrounding quotes itself.
  return "{\"titleId\":" + json_quote(titleId) + ",\"title\":" +
         json_quote(title) + ",\"icon\":" + (haveIcon ? "true" : "false") + "}";
}

// The other games on a multi-game disc: PS3_GM01, PS3_GM02 ... beside PS3_GAME, each with its
// own PARAM.SFO and ICON0.PNG. Returns ',"discGames":[...]' to splice into the main game's object,
// or "" for a single-game disc. Each icon goes to <iconOut>.<dir>, since iconOut is one staging name.
static std::string disc_games_json(const std::string &disc_root, std::string_view iconOut) {
  std::vector<std::string> dirs;

  for (auto &&entry : fs::dir(disc_root + "/")) {
    if (entry.is_directory && rpcs3::utils::is_ps3_gm_dir_name(entry.name)) {
      dirs.push_back(entry.name);
    }
  }

  std::sort(dirs.begin(), dirs.end());

  std::string games;

  for (const auto &dir : dirs) {
    const std::string icon = iconOut.empty() ? std::string{} : std::string(iconOut) + "." + dir;
    const std::string info = read_sfo_game_info(disc_root + "/" + dir, icon);

    if (info == "{}") {
      continue;
    }

    if (!games.empty()) {
      games += ',';
    }

    games += "{\"dir\":" + json_quote(dir) + "," + info.substr(1);
  }

  return games.empty() ? std::string{} : ",\"discGames\":[" + games + "]";
}

extern "C" std::string _armsx3_probeDiscInfo(std::string_view isoPath,
                                            std::string_view iconOut) {
  // Busy, not empty, while the core is not stopped: the library scans again once the core is
  // idle. Answering "{}" here listed every disc with no title ID, title or cover until a manual
  // refresh, which is what a new user got, because their first scan lands in the firmware compile
  // that follows setup.
  static constexpr std::string_view k_busy = R"({"busy":true})";

  if (isoPath.empty()) {
    return "{}";
  }

  if (!Emu.IsStopped()) {
    return std::string(k_busy);
  }

  const std::string path(isoPath);

  // Folder-format games need no mount at all: a JB folder dump keeps its
  // metadata in <dir>/PS3_GAME, and an installed/HDD game folder (what
  // RPCS3's own games directory holds, and the shape some prototype dumps
  // ship in) keeps it at the top level next to USRDIR.
  if (fs::is_dir(path)) {
    std::string result = "{}";
    try {
      result = read_sfo_game_info(path + "/PS3_GAME", iconOut);
      if (result == "{}") {
        // An installed PSN trial whose unlock key is in place takes its title and icon from C00,
        // the folder RPCS3 boots it from (get_sfo_dir_from_game_path). Castlevania: Harmony of
        // Despair's own PARAM.SFO says "... Demo", which the library and Discord kept showing
        // after the full game was unlocked.
        result = read_sfo_game_info(rpcs3::utils::get_sfo_dir_from_game_path(path), iconOut);
      }
    } catch (const std::exception &e) {
      armsx3_android.error("probeDiscInfo('%s') [folder] failed: %s", path,
                          e.what());
    }
    return result;
  }

  if (!is_iso_file(path)) {
    return "{}";
  }

  std::string result = "{}";

  // Held across the whole mount/read/unmount so a boot cannot mount underneath us.
  std::lock_guard vfs_lock(g_emu_lifecycle_mutex);

  // Re-checked under the lock: a boot may have started while we were waiting for it,
  // and mounting into a live VM's vfs would shadow the disc it is running from.
  if (!Emu.IsStopped()) {
    return std::string(k_busy);
  }

  // g_fxo has to be set up before anything mounts, and being STOPPED is exactly when it is not.
  //
  // vfs::mount() lazily constructs vfs_manager through manual_typemap::init<T>(), and init<T>()
  // writes `*m_order++ = data`. clear() frees those arrays and sets m_order/m_info to nullptr, and
  // g_fxo is cleared when a game stops -- so a scan that probes an ISO after any game has run this
  // session wrote through a null pointer. RPCS3's signal handler caught it and turned it into a
  // fatal exit: reported as "I scanned the library and the app crashed", and it is why the same
  // scan is harmless on a fresh launch and lethal after playing something.
  //
  // The Emu.IsStopped() check above cannot catch this, because stopped IS the cleared state. The
  // predicate that matters is is_init(), which is m_info != nullptr.
  //
  // Set up and hand it back exactly as found: reset() allocates the bookkeeping without
  // constructing anything, the mount then constructs vfs_manager on demand, and clear() destroys
  // it and frees the arrays again. Safe under g_emu_lifecycle_mutex, which no boot can cross.
  const bool fxo_needs_setup = !g_fxo->is_init();

  if (fxo_needs_setup) {
    g_fxo->reset();
  }

  // unload_iso() on every exit: leaving the device mounted would shadow the
  // next boot's disc with whichever image was scanned last.
  try {
    load_iso(path);
    result = read_sfo_game_info(iso_device::virtual_device_name + "/PS3_GAME",
                                iconOut);

    // Folders list their other games from the library side, which reads them with no mount. An
    // image has to be mounted for that, and it already is.
    if (result != "{}") {
      result.insert(result.size() - 1, disc_games_json(iso_device::virtual_device_name, iconOut));
    }
  } catch (const std::exception &e) {
    armsx3_android.error("probeDiscInfo('%s') failed: %s", path, e.what());
  }

  unload_iso();

  if (fxo_needs_setup) {
    g_fxo->clear();
  }

  return result;
}

// XMB mode's media for a disc image: PS3_GAME's PIC1 (the background), PIC0, SND0 (the music) and
// ICON1 (the animated icon) copied into [outDir], which a folder game has on disk already. Mounted
// and unmounted exactly as _armsx3_probeDiscInfo does, and only while the core is stopped. True when
// anything was copied.
extern "C" bool _armsx3_xmbDiscMedia(std::string_view isoPath, std::string_view outDir) {
  if (isoPath.empty() || outDir.empty() || !Emu.IsStopped()) {
    return false;
  }

  const std::string path(isoPath);

  if (!is_iso_file(path)) {
    return false;
  }

  std::lock_guard vfs_lock(g_emu_lifecycle_mutex);

  if (!Emu.IsStopped()) {
    return false;
  }

  const bool fxo_needs_setup = !g_fxo->is_init();

  if (fxo_needs_setup) {
    g_fxo->reset();
  }

  bool copied = false;

  try {
    load_iso(path);
    const std::string root = iso_device::virtual_device_name + "/PS3_GAME/";

    // PARAM.SFO too: the app checks its TITLE_ID against the game it asked for, so media read
    // from the wrong image can never be filed under another game.
    for (const char *name : {"PARAM.SFO", "PIC1.PNG", "PIC0.PNG", "SND0.AT3", "ICON1.PAM"}) {
      if (!fs::is_file(root + name)) {
        continue;
      }

      if (fs::file in{root + name}) {
        const auto bytes = in.to_vector<u8>();

        if (!bytes.empty()) {
          if (fs::file out{std::string(outDir) + "/" + name, fs::rewrite}) {
            out.write(bytes.data(), bytes.size());
            copied = true;
          }
        }
      }
    }
  } catch (const std::exception &e) {
    armsx3_android.error("xmbDiscMedia('%s') failed: %s", path, e.what());
  }

  unload_iso();

  if (fxo_needs_setup) {
    g_fxo->clear();
  }

  return copied;
}

// What Swap Disc may do right now: 0 the game takes no disc swaps, 1 a disc is in and can be
// swapped, 2 the tray is empty and the game is waiting for one.
extern "C" int _armsx3_discSwapState() {
  if (!Emu.IsRunning() && !Emu.IsPaused()) {
    return 0;
  }

  return g_disc_eject_enabled ? 1 : g_disc_insert_enabled ? 2 : 0;
}

// {"discs":[...],"current":"..."} for the playlist the running game was booted from. "discs" is
// empty for a game that was not booted from one.
extern "C" std::string _armsx3_getDiscPlaylist() {
  std::lock_guard lock(g_disc_playlist_mutex);

  std::string discs;

  for (const auto &disc : g_disc_playlist) {
    if (!discs.empty()) {
      discs += ',';
    }
    discs += json_quote(disc);
  }

  return "{\"discs\":[" + discs + "],\"current\":" + json_quote(g_disc_current) + "}";
}

// Swap the running game's disc the way the console does: eject, let the game see the tray empty,
// then insert. Only for a game that registered for it (see g_disc_eject_enabled).
//
// The new disc is checked BEFORE the old one leaves, so a bad pick is refused with the game
// untouched. The eject completes on the game's own sysutil callback, so the game has to be
// running rather than paused behind the menu, and the insert waits for it: inserting first would
// let the late unmount take the new disc straight back out.
//
// An image goes through the same ISO device a boot uses. Swapping it cannot break a file the game
// still has open on the old image, because an open iso_file carries its own handle and extents.
//
// Returns 0 on success, 1 when the game takes no disc swaps, 2 when the path is not a disc,
// 3 when the game never finished ejecting, 4 when the core refused the new disc.
extern "C" int _armsx3_changeDisc(std::string_view path_) {
  // Held throughout, like a boot or a probe: a Close in the middle would reset g_fxo under the
  // disc_change_manager this is driving.
  std::lock_guard emu_lock(g_emu_lifecycle_mutex);

  std::string path(path_);
  while (path.ends_with('/')) {
    path.pop_back();
  }

  if (!g_disc_eject_enabled && !g_disc_insert_enabled) {
    armsx3_android.warning("changeDisc: the running game does not take disc swaps");
    return 1;
  }

  // A folder dump is named by its folder or by any file inside it, which is what a document
  // picker hands back.
  const bool image = fs::is_file(path) && is_iso_file(path);
  std::string folder;

  if (image) {
    if (!iso_archive(path).is_valid()) {
      armsx3_android.error("changeDisc: '%s' is not a readable disc image", path);
      return 2;
    }
  } else {
    folder = fs::is_dir(path) ? path : fs::get_parent_dir(path);
    std::string disc_root, game_dir;

    if (disc::get_disc_type(folder, disc_root, game_dir) == disc::disc_type::invalid) {
      armsx3_android.error("changeDisc: '%s' is not a disc", path);
      return 2;
    }
  }

  // The menu resumes the game just before this runs, and the resume is queued.
  for (int waited = 0; !Emu.IsRunning() && waited < 3000; waited += 20) {
    std::this_thread::sleep_for(std::chrono::milliseconds(20));
  }

  if (!Emu.IsRunning()) {
    armsx3_android.error("changeDisc: the game is not running");
    return 3;
  }

  if (g_disc_eject_enabled) {
    Emu.EjectDisc();

    for (int waited = 0; !g_disc_insert_enabled && Emu.IsRunning() && waited < 10000; waited += 20) {
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }

    if (!g_disc_insert_enabled) {
      armsx3_android.error("changeDisc: the game did not finish ejecting its disc");
      return 3;
    }
  }

  if (image) {
    load_iso(path);
    folder = iso_device::virtual_device_name + "/";
  }

  if (const game_boot_result result = Emu.InsertDisc(folder); result != game_boot_result::no_errors) {
    armsx3_android.error("changeDisc: inserting '%s' failed (game_boot_result %d)", path, static_cast<int>(result));
    return 4;
  }

  armsx3_android.notice("changeDisc: '%s' is in the drive", path);

  std::lock_guard lock(g_disc_playlist_mutex);
  g_disc_current = path;
  return 0;
}

// The parsed patch database, reloaded only when one of its files actually changes.
//
// Both calls below used to parse the whole file on every invocation, so a single toggle in the
// UI parsed it twice: once to validate the patch exists, once to rebuild the list afterwards.
// That is over a megabyte of YAML for the rpcs3.net database alone, and half as much again with
// a community collection merged in, which is the point the delay became visible when flipping a
// switch.
//
// Keyed on each file's size and mtime rather than an invalidate-me flag, so an import through any
// path invalidates it, including one that writes a file without telling us.
//
// Every file the core applies patches from (append_global_patches), in the same order, so the
// list shows exactly what a boot would apply: patches live in four files since 1.0, and reading
// patch.yml alone would drop the Artemis collection, the bundled fixes and the user's imports
// from the screen while the core still applied them.
static const patch_engine::patch_map &cached_patch_db()
{
  static std::mutex mutex;
  static patch_engine::patch_map db;
  static std::array<std::pair<u64, s64>, 4> cached{};
  static bool loaded = false;

  std::lock_guard lock(mutex);

  const std::string dir = patch_engine::get_patches_path();
  const std::array<std::string, 4> paths{
      dir + "patch.yml", patch_engine::get_imported_patch_path(),
      dir + "artemis_patch.yml", dir + "armsx3_patch.yml"};

  std::array<std::pair<u64, s64>, 4> now{};
  for (usz i = 0; i < paths.size(); i++) {
    fs::stat_t info{};
    if (fs::get_stat(paths[i], info)) {
      now[i] = {info.size, info.mtime};
    }
  }

  if (loaded && now == cached)
  {
    return db;
  }

  db.clear();
  std::stringstream log;
  for (const auto &path : paths) {
    patch_engine::load(db, path, {}, false, &log);
  }

  cached = now;
  loaded = true;
  return db;
}

extern "C" std::string _armsx3_patchesList(std::string_view serial) {
  const patch_engine::patch_map &db = cached_patch_db();

  const patch_engine::patch_map enabled = patch_engine::load_config();

  std::string out = "[";
  bool first = true;

  for (const auto &[hash, container] : db) {
    for (const auto &[description, info] : container.patch_info_map) {
      // A patch lists the titles it applies to; a per-game list keeps only the
      // ones naming this serial.
      //
      // Deliberately NOT patch_key::all here. Wildcard patches are keyed by SPU
      // or PPU hash and leave the serial as "All" because the hash is the
      // filter, so they belong to no particular game: the database has 17 of
      // them and listing them under every game buries each game's own handful,
      // while toggling one from a game's list writes the shared "All" entry and
      // changes every other game too. Desktop RPCS3 shows them once, under
      // their own "All titles" node (patch_manager_dialog.cpp), and the global
      // list below (empty serial) is this app's equivalent.
      bool applies = serial.empty();
      std::string app_version = "all";
      std::string game_title;

      for (const auto &[title, serials] : info.titles) {
        for (const auto &[ser, versions] : serials) {
          const bool hit = !serial.empty() && ser == serial;
          if (hit || serial.empty()) {
            if (game_title.empty()) game_title = title;
          }
          if (hit) {
            applies = true;
            game_title = title;
            if (!versions.empty()) app_version = versions.begin()->first;
          }
        }
      }

      if (!applies) continue;

      // Enabled state has to be read for THIS serial only. patchSetEnabled
      // writes per serial, so a patch switched on from another game's list has
      // an enabled entry under that game's serial and none under this one --
      // counting any enabled entry reported it as on for every game the patch
      // covers, and the row then showed a toggle the game was not getting.
      // A wildcard entry still counts: a patch listed here for its own serial
      // can also carry an "All" entry, and an enabled one of those does reach
      // this game even though wildcard-only patches are not listed above.
      bool is_on = false;
      if (auto it = enabled.find(hash); it != enabled.end()) {
        if (auto p = it->second.patch_info_map.find(description);
            p != it->second.patch_info_map.end()) {
          for (const auto &[title, serials] : p->second.titles)
            for (const auto &[ser, versions] : serials) {
              if (!serial.empty() && ser != serial && ser != patch_key::all)
                continue;
              for (const auto &[ver, values] : versions)
                if (values.enabled) is_on = true;
            }
        }
      }

      if (!first) out += ",";
      first = false;
      out += "{\"hash\":" + json_quote(hash) +
             ",\"name\":" + json_quote(description) +
             ",\"author\":" + json_quote(info.author) +
             ",\"notes\":" + json_quote(info.notes) +
             ",\"version\":" + json_quote(info.patch_version) +
             ",\"appVersion\":" + json_quote(app_version) +
             ",\"game\":" + json_quote(game_title) +
             ",\"enabled\":" + (is_on ? "true" : "false") + "}";
    }
  }

  return out + "]";
}

/** Enable or disable one patch and persist patch_config.yml. */
extern "C" bool _armsx3_patchSetEnabled(std::string_view hash,
                                       std::string_view description,
                                       std::string_view serial,
                                       std::string_view appVersion,
                                       bool enabled) {
  const patch_engine::patch_map &db = cached_patch_db();

  patch_engine::patch_map config = patch_engine::load_config();

  auto h = db.find(std::string(hash));
  if (h == db.end()) {
    armsx3_android.error("patchSetEnabled: unknown hash %s", hash);
    return false;
  }

  auto p = h->second.patch_info_map.find(std::string(description));
  if (p == h->second.patch_info_map.end()) {
    armsx3_android.error("patchSetEnabled: unknown patch %s", description);
    return false;
  }

  // save_config only writes entries whose `enabled` is set, so disabling is
  // simply not carrying the entry over.
  auto &entry = config[std::string(hash)];
  entry.hash = std::string(hash);
  entry.version = h->second.version;

  auto &info = entry.patch_info_map[std::string(description)];

  // The patch's details come from the database, but every serial's switch comes from the config
  // read just above.
  //
  // The cached database carries the enabled state the config had when the cache was built, and
  // it is rebuilt only when a patch FILE changes, never when the config does. Copying it over the
  // entry wholesale put every other serial back the way it was at that moment, so switching one
  // patch on for several serials in a row kept only the last. Ps3PatchRepo.BUNDLED does exactly
  // that: on a clean install GTA IV's collision fix came out on for NPUB30702 alone, and the
  // Complete Edition (BLUS30682) would have run Approximate without it.
  const patch_engine::patch_titles current = std::move(info.titles);
  info = p->second;

  for (auto &[title, serials] : info.titles)
    for (auto &[ser, versions] : serials)
      for (auto &[ver, values] : versions) {
        // Absent from the config means off.
        values.enabled = false;

        if (const auto t = current.find(title); t != current.end())
          if (const auto s = t->second.find(ser); s != t->second.end())
            if (const auto v = s->second.find(ver); v != s->second.end()) {
              values.enabled = v->second.enabled;

              if (!v->second.config_values.empty())
                values.config_values = v->second.config_values;
            }
      }

  // patch_key::all is spelled "All"; the lowercase literal this used to compare
  // against never matched, so a wildcard patch toggled from a game's own list
  // wrote nothing and the switch did nothing.
  for (auto &[title, serials] : info.titles)
    for (auto &[ser, versions] : serials)
      for (auto &[ver, values] : versions)
        if (ser == serial || serial.empty() || ser == patch_key::all)
          values.enabled = enabled;

  patch_engine::save_config(config);
  return true;
}

extern "C" bool _armsx3_hasState(unsigned int index) {
  if (index == 0) {
    index = 1;
  }

  return boot_current_game_savestate(true, index);
}

// The surface's real size, straight from SurfaceHolder.Callback::surfaceChanged.
//
// Called before the matching surfaceEvent so the renderer never sees a live window it has
// no size for. Zero is ignored rather than stored: a torn-down surface reports 0x0 and
// clearing the size would only make the renderer fall back to guessing again.
extern "C" void _armsx3_surfaceSizeChanged(int width, int height) {
  if (width <= 0 || height <= 0) {
    return;
  }

  const u64 packed = (static_cast<u64>(static_cast<u32>(width)) << 32) |
                     static_cast<u32>(height);

  if (g_native_window_size.exchange(packed) != packed) {
    armsx3_android.notice("surface size now %dx%d", width, height);
    request_paused_redraw();
  }
}

extern "C" bool _armsx3_surfaceEvent(JNIEnv *env, jobject surface, jint event) {
  armsx3_android.warning("surface event %p, %d", surface, event);

  if (event == 2) {
    auto prevWindow = g_native_window.exchange(nullptr);
    if (prevWindow != nullptr) {
      ANativeWindow_release(prevWindow);
      g_native_window_epoch.fetch_add(1);
    }

    // get_pad_thread() defaults to relaxed=false, which is
    // ensure(g_pad_thread.load()) -- it ABORTS on null rather than returning it,
    // so this `if` never got the chance to guard anything. With no game running
    // there is no pad thread, and simply navigating away from the surface (e.g.
    // opening Setup from the library) killed the process.
    //
    // _armsx3_openHomeMenu already uses the relaxed form; this call site was
    // missed.
    // surfaceDestroyed runs on the Android UI thread, and both open_home_menu() and
    // Emu.Pause() can block for many seconds during a first-boot bulk PPU precompile (the
    // guest main thread is parked waiting on modules). That froze the UI into an ANR and a
    // force-close whenever someone backgrounded a still-compiling first boot. The native
    // window is already released above -- the only thing the SurfaceHolder contract
    // actually requires -- so hand the rest to a detached worker and return now.
    // Ported from an earlier Android fork (31d1425bc).
    std::thread([] {
      // The home menu used to be opened here, and that is exactly what "the game freezes but
      // the audio keeps playing" was. open_home_menu() does not return until the menu is
      // dismissed, and the menu is drawn by the renderer -- so with the surface just gone it
      // could not be drawn, could not be dismissed, and never returned. Every line below it,
      // the pause included, was unreachable for as long as the app stayed backgrounded, and
      // the emulator ran on at full speed behind an invisible menu that had already taken pad
      // input away from the game. Pausing is what this path is for. The menu belongs to the PS
      // button, which can only reach open_home_menu_async() while there is something to draw on.

      // Only pause if the surface is still gone. A quick destroy->recreate (a rotation, a
      // transient focus loss) fires the gained event and resumes; that resume has to win
      // the race against this deferred pause, not lose to it. That grace period used to be
      // paid for accidentally, by however long the open_home_menu() call above took to run,
      // so it has to be explicit now that the call is gone.
      std::this_thread::sleep_for(std::chrono::milliseconds(250));

      if (g_native_window.load() != nullptr) {
        return;
      }

      flush_pipeline_cache_before_pause(500);

      // Checked again after that wait. The surface may have come back meanwhile, and its resume
      // found no pause of ours to undo. Or the app is pausing on its own (it does when sent to
      // the background): that pause is not ours, and it is coming anyway.
      if (g_native_window.load() != nullptr || g_app_pause_in_flight) {
        return;
      }

      // Remember whether this pause is ours. The app pauses for its own reasons too (the
      // in-game overlay), and resuming on the next surface would then undo a pause the user
      // asked for, behind an overlay still showing the game as paused.
      g_paused_by_surface_loss = !Emu.IsPaused();
      Emu.Pause();
    }).detach();

#ifdef ARMSX3_PGO_GENERATE
    // Backgrounding is the reliable flush point; see pgo_flush. Never waits:
    // this is the UI thread.
    pgo_flush(false, false);
#endif
  } else {
    // fromSurface hands back a reference that is already acquired, and that is the one
    // stored below. Acquiring on top of it leaked a window per surfaceChanged -- every
    // rotation -- and worse when the surface was unchanged, which is the usual case here
    // since the activity handles orientation itself: fromSurface then returns the SAME
    // window, the pointers match, and the extra reference was not released either.
    auto newWindow = ANativeWindow_fromSurface(env, surface);

    if (newWindow == nullptr) {
      armsx3_android.fatal("returned native window is null, surface %p",
                          surface);
      return false;
    }

    auto prevWindow = g_native_window.exchange(newWindow);

    if (prevWindow != nullptr) {
      ANativeWindow_release(prevWindow);
    }

    // Only when it really is a different window. Rotation keeps the same one (the activity
    // handles orientation itself), and bumping on every surfaceChanged would rebuild the
    // swapchain for nothing on every rotation.
    if (prevWindow != newWindow) {
      g_native_window_epoch.fetch_add(1);
      armsx3_android.notice("native window replaced (%p -> %p), swapchain will be rebuilt",
                           prevWindow, newWindow);
    }

    // A paused game's frame, drawn on the window it now has.
    request_paused_redraw();

    if (event == 0 && g_paused_by_surface_loss && Emu.IsPaused()) {
      g_paused_by_surface_loss = false;
      Emu.Resume();
    }
  }

  return true;
}

// SIXAXIS motion, straight from the phone's sensors.
//
// The pad has always carried m_sensors, but they were left at the DEFAULT_MOTION_*
// neutrals and the SENSOR_MODE capability bit was commented out, so a game that asked
// whether this pad could report motion was told no. Games that read the sticks were
// unaffected, which is why the gyro appeared to work in some titles and not at all in
// the ones that actually use SIXAXIS -- Ratchet & Clank ToD's flight sections among them.
//
// Values are the PS3's own 10-bit range, 0..1023 with 512 at rest; the caller does the
// scaling because it is the side that knows the device orientation.
extern "C" void _armsx3_setPadSensor(int port, int x, int y, int z, int g) {
  std::lock_guard lock(g_virtual_pad_mutex);

  if (port < 0 || static_cast<usz>(port) >= g_virtual_pads.size()) {
    return;
  }

  const auto &pad = g_virtual_pads[port];

  if (!pad) {
    return;
  }

  const auto clamp10 = [](int v) {
    return static_cast<u16>(std::clamp(v, 0, 1023));
  };

  pad->m_sensors[0].m_value = clamp10(x);
  pad->m_sensors[1].m_value = clamp10(y);
  pad->m_sensors[2].m_value = clamp10(z);
  pad->m_sensors[3].m_value = clamp10(g);
}

// Device temperatures, pushed from the app layer -- see the note in overlay_perf_metrics.h for
// why discovery lives there and not here. Values are degrees Celsius, or the 'none' sentinel.
extern "C" void _armsx3_setThermals(float cpu, float gpu, float battery, bool show) {
  // The readings come all the time; only showing or hiding them redraws a paused game.
  const bool shown_before = rsx::overlays::thermals::g_show;
  rsx::overlays::thermals::g_cpu = cpu;
  rsx::overlays::thermals::g_gpu = gpu;
  rsx::overlays::thermals::g_battery = battery;
  rsx::overlays::thermals::g_show = show;

  if (shown_before != show) {
    request_paused_redraw();
  }
}

namespace rsx {
extern atomic_t<u32> g_render_top_landscape;
}

// Where the letterboxed image sits: at the top of a portrait window (plus the cutout inset to
// clear once it is there), and at the top of a landscape window taller than the game's aspect
// (GitHub #403: foldables and tablets). See rsx::apply_render_position.
extern "C" void _armsx3_setRenderPosition(bool portraitTop, int topInset, bool landscapeTop) {
  const u32 top = portraitTop ? 1 : 0;
  const u32 inset = topInset > 0 ? static_cast<u32>(topInset) : 0;
  const u32 landscape = landscapeTop ? 1 : 0;

  if (rsx::g_render_top_portrait != top || rsx::g_render_top_inset != inset ||
      rsx::g_render_top_landscape != landscape) {
    rsx::g_render_top_portrait = top;
    rsx::g_render_top_inset = inset;
    rsx::g_render_top_landscape = landscape;
    request_paused_redraw();
  }
}

// Cardboard VR: the picture twice, side by side, for a phone in a VR headset (VKPresent.cpp,
// present_frame). One packed value so the presenter reads it once a frame: bit 31 on, bits 0-7
// the picture's size in percent of an eye's half of the screen (20-100), bits 8-15 the spacing
// between the two pictures + 128 (-100..100, positive = further apart), bits 16-23 the vertical
// position + 128 (-100..100, positive = higher). The app owns it and re-sends it on every change,
// like the render position above. Defined here rather than in a shared header so adding it
// recompiles nothing else in the core.
atomic_t<u32> g_cardboard_vr{0};

extern "C" void _armsx3_setCardboardVr(bool on, int size, int spacing, int vertical) {
  const u32 s = static_cast<u32>(std::clamp(size, 20, 100));
  const u32 sp = static_cast<u32>(std::clamp(spacing, -100, 100) + 128);
  const u32 v = static_cast<u32>(std::clamp(vertical, -100, 100) + 128);
  const u32 packed = (on ? 0x8000'0000u : 0u) | (v << 16) | (sp << 8) | s;

  if (g_cardboard_vr.exchange(packed) != packed) {
    request_paused_redraw();
  }
}

// Vertical Stretch (ARMSX2's setting): the picture's height in percent of the fitted picture's,
// 10-300, 100 = as fitted. Both presenters read it once a frame (Emu/RSX/vertical_stretch.h). The
// app owns it and re-sends it on every change, like Cardboard VR above.
atomic_t<u32> g_vertical_stretch{100};

extern "C" void _armsx3_setVerticalStretch(int percent) {
  const u32 value = static_cast<u32>(std::clamp(percent, 10, 300));

  if (g_vertical_stretch.exchange(value) != value) {
    request_paused_redraw();
  }
}

// Set every port's controller class at once, and make it take effect now.
//
// All seven together rather than one at a time because each change has to be followed by a
// pad reset, and resetting seven times in a row at startup would tear the pad thread down and
// rebuild it for every port in turn.
//
// The app owns this value, not the config file. initApp saves g_cfg_input at startup BEFORE
// pad_thread::Init has loaded it, so anything previously written to Default.yml is overwritten
// with defaults on every launch. The app therefore re-asserts the full set once the core is up,
// and again whenever the user changes one.
//
// pad::reset is what makes it live: the class is read when a pad is CREATED, so without it the
// change would wait for the next boot and an in-game control would look broken.
extern "C" void _armsx3_setPadDeviceClasses(const int *classes, int count) {
  if (classes == nullptr || count <= 0) {
    return;
  }

  bool changed = false;

  for (int port = 0; port < count && static_cast<usz>(port) < g_cfg_input.player.size();
       port++) {
    cfg_player *player_config = g_cfg_input.player[port];

    if (!player_config) {
      continue;
    }

    const u32 wanted = static_cast<u32>(classes[port]);

    if (player_config->config.device_class_type.get() == wanted) {
      continue;
    }

    player_config->config.device_class_type.set(wanted);
    changed = true;
  }

  // Report the request either way. "Nothing changed" and "it worked" look identical from
  // the outside, and this path has no other output at all.
  std::string requested;
  for (int port = 0; port < count; port++) {
    if (!requested.empty()) {
      requested += ',';
    }
    fmt::append(requested, "%d", classes[port]);
  }

  armsx3_android.warning("pad: device classes requested [%s], changed=%s", requested,
                        changed ? "yes" : "no");

  if (!changed) {
    return;
  }

  g_cfg_input.save("", g_cfg_input_configs.default_config);
  pad::reset(Emu.GetTitleID());
}

// The motor speeds for what the game is currently asking the rumble motors to do,
// packed as (large << 8) | small, both 0..255.
//
// The request goes through the player's pad config, the same conversion a physical pad
// gets before its motors are driven. That includes the vibration threshold: a DS3
// ignores low large-motor values, so a game can leave the motor at one to keep it still.
//
// Polled rather than pushed: the guest writes the motors through cellPadSetActDirect
// whenever it likes, and there is no notification to hook. Returns 0 when nothing is
// running, so a caller that keeps polling after the game stops simply sees silence.
//
// Fix contributed by mariobob (PR #200)
u32 cams_held_rumble(u32 port_no); // cellPad.cpp

extern "C" int _armsx3_getPadRumble(int port) {
  std::lock_guard lock(g_virtual_pad_mutex);

  if (port < 0 || static_cast<usz>(port) >= g_virtual_pads.size()) {
    return 0;
  }

  const auto &pad = g_virtual_pads[port];

  if (!pad || pad->m_vibrate_motors.size() < 2) {
    return 0;
  }

  if (static_cast<usz>(port) >= g_cfg_input.player.size() || !g_cfg_input.player[port]) {
    return 0;
  }

  const cfg_pad &config = g_cfg_input.player[port]->config;
  int large = config.get_large_motor_speed(pad->m_vibrate_motors);
  int small = config.get_small_motor_speed(pad->m_vibrate_motors);

  // Namco light-gun arcade games send their recoil to pad slots 3/4, while the one real controller
  // is slot 1: slot 1 gets the strongest request of any slot, and each recoil kick stays on for at
  // least 150 ms (cellPad.cpp), so one shorter than the app's poll interval is still felt.
  // (Arcade support ported from cAmSX3 by Psy3d.)
  // With a second controller in slot 2, player 2's gun reads it (usio.cpp), so player 2's recoil
  // (slot 4) goes to slot 2 and slot 1 keeps player 1's. Razing Storm has one gun.
  if (g_cfg.io.usio_mode == usio_handler_mode::shooter_games && (port == 0 || port == 1)) {
    const bool second_gun = Emu.GetTitleID() != "RZST00000" && g_virtual_pads.size() > 3 &&
                            g_virtual_pads[1] && (g_virtual_pads[1]->m_port_status & CELL_PAD_STATUS_CONNECTED);
    if (port == 1 && !second_gun) {
      return (large << 8) | small;
    }
    // The slots whose recoil this controller feels besides its own.
    const auto mine = [&](u32 i) { return port == 0 ? !(second_gun && (i == 1 || i == 3)) : i == 3; };

    for (u32 i = 0; i < g_virtual_pads.size(); i++) {
      const auto &other = g_virtual_pads[i];
      if (!other || other == pad || !mine(i) || other->m_vibrate_motors.size() < 2) {
        continue;
      }
      large = std::max(large, static_cast<int>(config.get_large_motor_speed(other->m_vibrate_motors)));
      small = std::max(small, static_cast<int>(config.get_small_motor_speed(other->m_vibrate_motors)));
    }

    for (u32 i = 0; i < g_virtual_pads.size(); i++) {
      const u32 held = (i == static_cast<u32>(port) || mine(i)) ? cams_held_rumble(i) : 0;
      if (!held) {
        continue;
      }
      std::array<VibrateMotor, 2> motors{VibrateMotor(true), VibrateMotor(false)};
      motors[0].value = static_cast<u8>(held >> 8);
      motors[1].value = static_cast<u8>(held & 0xff);
      large = std::max(large, static_cast<int>(config.get_large_motor_speed(motors)));
      small = std::max(small, static_cast<int>(config.get_small_motor_speed(motors)));
    }
  }

  return (large << 8) | small;
}

extern "C" bool _armsx3_usbDeviceEvent(int fd, int vendorId, int productId,
                                      int event) {
  armsx3_android.warning(
      "usb device event %d fd: %d, vendorId: %d, productId: %d", event, fd,
      vendorId, productId);

  {
    std::lock_guard lock(g_android_usb_devices_mutex);

    if (event == 0) {
      g_android_usb_devices.push_back({
          .fd = int(fd),
          .vendorId = u16(vendorId),
          .productId = u16(productId),
      });
    } else {
      auto filter = [fd](auto device) { return device.fd == fd; };
      if (auto it = std::ranges::find_if(g_android_usb_devices, filter);
          it != g_android_usb_devices.end()) {
        g_android_usb_devices.erase(it);
      }
    }
  }

  {
    auto selectedHandler = g_cfg_input.player1.handler.get();
    std::string selectedDevice;

    std::map<pad_handler, std::pair<std::unique_ptr<PadHandlerBase>,
                                    std::vector<std::string>>>
        handlerToDevices;

    auto collectDevices = [&]<typename T>(T handler) {
      handler->Init();

      std::vector<std::string> devices;
      for (const auto &device : handler->list_devices()) {
        devices.push_back(device.name);
      }

      auto type = handler->m_type;

      handlerToDevices[type] = std::pair{
          std::move(handler),
          std::move(devices),
      };
    };

    collectDevices(std::make_unique<dualsense_pad_handler>());
    collectDevices(std::make_unique<ds4_pad_handler>());
    collectDevices(std::make_unique<ds3_pad_handler>());

    if (handlerToDevices[selectedHandler].second.empty()) {
      selectedHandler = pad_handler::null;
    }

    if (!handlerToDevices[pad_handler::dualsense].second.empty()) {
      selectedHandler = pad_handler::dualsense;
    } else if (!handlerToDevices[pad_handler::ds4].second.empty()) {
      selectedHandler = pad_handler::ds4;
    } else if (!handlerToDevices[pad_handler::ds3].second.empty()) {
      selectedHandler = pad_handler::ds3;
    }

    if (selectedHandler == pad_handler::null) {
      selectedHandler = pad_handler::virtual_pad;
    }

    // Ports 2-7 are always virtual. The probe above only ever assigns player 1,
    // so without this every extra controller the app routed had no pad on the
    // other side and simply did nothing.
    //
    // Deliberately OUTSIDE the "did player 1's handler change?" branch below:
    // once player 1 is saved as virtual_pad, that branch stops running on every
    // later boot, and ports 2-7 were left Null forever -- which is exactly what
    // the pad log showed (Pad 0 Virtual, Pads 1-6 Null).
    //
    // The app is the input source for them either way: it reads Android input
    // events itself and pushes whole-pad snapshots through _armsx3_overlayPadData,
    // so a core-side HID handler is not wanted here.
    bool extra_ports_changed = false;
    for (usz i = 1; i < g_cfg_input.player.size(); i++) {
      if (g_cfg_input.player[i]->handler.get() != pad_handler::virtual_pad) {
        g_cfg_input.player[i]->handler.set(pad_handler::virtual_pad);
        g_cfg_input.player[i]->device.from_string("Virtual");
        extra_ports_changed = true;
      }
    }

    if (extra_ports_changed) {
      g_cfg_input.save("", g_cfg_input_configs.default_config);

      if (!Emu.IsStopped()) {
        pad::reset(Emu.GetTitleID());
      }
    }

    if (selectedHandler != g_cfg_input.player1.handler.get()) {
      armsx3_android.warning("install %s pad handler", selectedHandler);

      g_cfg_input.player1.handler.set(selectedHandler);

      if (selectedHandler == pad_handler::null) {
        g_cfg_input.player1.device.from_default();
      } else if (selectedHandler == pad_handler::virtual_pad) {
        g_cfg_input.player1.handler.set(pad_handler::virtual_pad);
        g_cfg_input.player1.device.from_string("Virtual");
      } else {
        g_cfg_input.player1.device.from_string(
            handlerToDevices[selectedHandler].second.front());
        handlerToDevices[selectedHandler].first->init_config(
            &g_cfg_input.player1.config);
        if (selectedHandler != pad_handler::virtual_pad) {
          std::lock_guard lock(g_virtual_pad_mutex);
          g_virtual_pads[0] = nullptr;
        }
      }

      g_cfg_input.save("", g_cfg_input_configs.default_config);

      if (!Emu.IsStopped()) {
        pad::reset(Emu.GetTitleID());
      }
    }
  }

  return true;
}

static bool installPup(JNIEnv *env, fs::file &&pup_f, jlong progressId) {
  Progress progress(env, progressId);

  pup_object pup(std::move(pup_f));
  AtExit atExit{[&] { pup.file().release_handle(); }};

  if (static_cast<pup_error>(pup) == pup_error::hash_mismatch) {
    armsx3_android.fatal("installFw: invalid PUP");
    progress.failure("Selected file is not firmware update file");
    return false;
  }

  if (static_cast<pup_error>(pup) != pup_error::ok) {
    armsx3_android.fatal("installFw: invalid PUP");
    progress.failure("Firmware update file is broken");
    return false;
  }

  fs::file update_files_f = pup.get_file(0x300);

  const usz update_files_size = update_files_f ? update_files_f.size() : 0;

  if (!update_files_size) {
    armsx3_android.fatal("installFw: invalid PUP");
    progress.failure("Firmware update file is broken");
    return false;
  }

  tar_object update_files(update_files_f);

  auto update_filenames = update_files.get_filenames();
  update_filenames.erase(std::remove_if(update_filenames.begin(),
                                        update_filenames.end(),
                                        [](const std::string &s) {
                                          return !s.starts_with("dev_flash_");
                                        }),
                         update_filenames.end());

  if (update_filenames.empty()) {
    armsx3_android.fatal("installFw: invalid PUP");
    progress.failure("Firmware update file is broken");
    return false;
  }

  std::string version_string;

  if (fs::file version = pup.get_file(0x100)) {
    version_string = version.to_string();
  }

  if (const usz version_pos = version_string.find('\n');
      version_pos != std::string::npos) {
    version_string.erase(version_pos);
  }

  if (version_string.empty()) {
    armsx3_android.fatal("installFw: invalid PUP");
    progress.failure("Firmware update file is broken");
    return false;
  }

  sendVshBootable(env, progressId);

  jlong processed = 0;
  for (const auto &update_filename : update_filenames) {
    auto update_file_stream = update_files.get_file(update_filename);

    if (update_file_stream->m_file_handler) {
      // Forcefully read all the data
      update_file_stream->m_file_handler->handle_file_op(
          *update_file_stream, 0, update_file_stream->get_size(umax), nullptr);
    }

    fs::file update_file = fs::make_stream(std::move(update_file_stream->data));

    SCEDecrypter self_dec(update_file);
    self_dec.LoadHeaders();
    self_dec.LoadMetadata(SCEPKG_ERK, SCEPKG_RIV);
    self_dec.DecryptData();

    auto dev_flash_tar_f = self_dec.MakeFile();

    if (dev_flash_tar_f.size() < 3) {
      armsx3_android.error(
          "Firmware installation failed: Firmware could not be decompressed");

      progress.failure("Firmware update file could not be decompressed");
      return false;
    }

    tar_object dev_flash_tar(dev_flash_tar_f[2]);

    if (!dev_flash_tar.extract()) {
      // By here the file is not the problem: it passed the PUP hash check and decrypted. What
      // tar_object::extract fails on is the destination -- dev_flash not mounted, or a directory
      // or file native code cannot create in the data folder (TAR.cpp logs the entry and the OS
      // error). This used to say "TAR contents are invalid", which the firmware screens turned
      // into "not a repack", so a user whose folder refused the write went looking for another
      // firmware file instead (issue #146). Name the folder and the OS error.
      const std::string dev_flash = g_cfg_vfs.get_dev_flash();
      const std::string os_error = fmt::format("%s", fs::g_tls_error);

      armsx3_android.error("Error while installing firmware: could not write %s into '%s' (%s)",
                          update_filename, dev_flash, os_error);

      progress.failure(fmt::format("Couldn't write the firmware into %s (%s). Check that ARMSX3 "
                                   "can write to its data folder.",
                                   dev_flash, os_error));
      return false;
    }

    if (!progress.report(processed++, update_filenames.size())) {
      // Installation was cancelled
      return false;
    }
  }

  sendFirmwareInstalled(env, utils::get_firmware_version());

  g_compilationQueue.push(progress,
                          g_cfg_vfs.get_dev_flash() + "/vsh/module/vsh.self");
  return true;
}

// Install one or more PKG files as a single package.
//
// A split release ships as .pkg_0/.pkg_1/... and only installs correctly when every
// part is handed to package_reader::extract_data TOGETHER -- which already takes a
// deque and has always supported this. Only the entry point was single-file, so a
// split game could not be installed at all. Parts must arrive in order; the caller
// sorts them by filename.
static bool installPkg(JNIEnv *env, std::vector<fs::file> &&files,
                       jlong progressId) {
  Progress progress(env, progressId);

  if (files.empty()) {
    progress.failure("No package files selected");
    return false;
  }

  std::deque<package_reader> readers;
  std::deque<std::string> bootable_paths;
  for (std::size_t i = 0; i < files.size(); ++i) {
    readers.emplace_back(fmt::format("part%u.pkg", i), std::move(files[i]));
  }

  AtExit atExit{[&] {
    for (auto &reader : readers) {
      reader.file().release_handle();
    }
  }};

  package_install_result result = {};

  // Publishes `result`, which is NOT safe to read without it.
  //
  // package_install_result is an enum followed by three std::strings, and the worker assigns
  // the whole struct at once. Struct assignment writes members in order, so `error` lands
  // BEFORE the strings -- which meant the poll below could see a failure and then read
  // version.expected while it was still being constructed, i.e. a std::string mid-assignment.
  // That is a torn pointer, and reading it is a segfault, not a wrong message. The window is
  // structural rather than theoretical: the failure branch reads exactly the members written
  // last. Acquire/release makes the strings visible before `finished` ever reads true.
  std::atomic<bool> finished{false};

  named_thread worker("PKG Installer", [&readers, &result, &bootable_paths, &finished] {
    // Android has no optical drive: packages always come from storage or SAF, so the
    // single-threaded optical path upstream added in 44a2e4d66 never applies here.
    result = package_reader::extract_data(readers, bootable_paths, false);
    finished.store(true, std::memory_order_release);
    return result.error == package_install_result::error_type::no_error;
  });

  for (auto &reader : readers) {
    if (auto gameInfo = fetchGameInfo(reader.get_psf())) {
      sendGameInfo(env, progressId, {{*gameInfo}});
    }
  }

  const jlong maxProgress = 10000;

  while (true) {
    // Read once per pass: everything below depends on extraction having finished, and on
    // `result` being fully published when it has.
    const bool done = finished.load(std::memory_order_acquire);

    std::uint64_t totalProgress = 0;
    for (auto &reader : readers) {
      if (done && result.error != package_install_result::error_type::no_error) {
        // Say WHICH failure. app_version is not a crash and not a bad file: it is the
        // installer correctly refusing a game update when the base game is not installed
        // yet, or when the update does not match the version that is. Desktop RPCS3 puts
        // that in a dialog; here every cause collapsed into "Installation failed", so a
        // legitimate refusal was indistinguishable from a broken package -- which is how
        // a Tekken Tag 2 update ended up being reported as an emulator bug.
        if (result.error == package_install_result::error_type::app_version) {
          std::string msg = "Update cannot be installed: ";

          if (result.version.expected.empty()) {
            msg += "the base game is not installed yet. Install the game first, then the "
                   "update.";
          } else {
            msg += "this update needs game version " + result.version.expected +
                   ", but version " +
                   (result.version.installed.empty() ? std::string("none")
                                                     : result.version.installed) +
                   " is installed.";
          }

          progress.failure(msg);
        } else {
          progress.failure("Installation failed");
        }

        for (package_reader &reader : readers) {
          reader.abort_extract();
        }
        return false;
      }

      totalProgress += reader.get_progress(maxProgress);
    }

    // Finishing is what the worker says, not what the progress counters add up to. A reader
    // that stops short would otherwise spin here forever.
    if (done || totalProgress == maxProgress * readers.size()) {
      break;
    }

    totalProgress /= readers.size();

    if (!progress.report(totalProgress, maxProgress)) {
      for (package_reader &reader : readers) {
        reader.abort_extract();
      }

      return false;
    }

    std::this_thread::sleep_for(std::chrono::seconds(2));
  }

  if (worker()) {
    auto paths = std::vector(bootable_paths.begin(), bootable_paths.end());
    collectGameInfo(env, -1, paths);

    // Deliberately NOT queued for precompilation.
    //
    // CompilationQueue::impl does Emu.SetState(running), g_fxo->init<>() of the
    // progress-dialog server and main_ppu_module, and vm::init(). That is only safe in
    // a process that has not already brought those up -- which is true during onboarding
    // (firmware install) and false for a PKG installed from the library after a game has
    // been booted. init<> returns null the second time and vm::init() re-maps an address
    // space that already exists, which crashed the app the moment extraction finished.
    // The extraction itself had already completed, which is why the game still appeared
    // in the library on the next launch.
    //
    // Nothing is lost by skipping it: the game precompiles on its first boot, with the
    // normal compile screen, exactly as a disc game does. RPCS3 desktop does not
    // precompile on install either.
  }

  return true;
}

static bool installEdat(JNIEnv *env, fs::file &&file, jlong progressId,
                        std::string_view rootPath = {}) {
  Progress progress(env, progressId);

  NPD_HEADER npdHeader;
  if (!file.read(npdHeader)) {
    progress.failure("Invalid EDAT file");
    return false;
  }

  if (!rootPath.empty()) {
    auto ebootPath = locateEbootPath(rootPath);
    auto sfoPath = locateParamSfoPath(rootPath);

    if (sfoPath.empty()) {
      progress.failure("Game is broken: PARAM.SFO not found");
      return false;
    }

    auto psf = psf::load_object(sfoPath);
    auto contentId = psf::get_string(psf, "CONTENT_ID");
    const std::string edatId = npdHeader.get_content_id();

    // Same TITLE, not the same content id. A trial's full-game unlock key is an EDAT under its
    // OWN content id -- the one the game later hands sceNpDrmVerifyUpgradeLicense, which looks
    // for exdata/<that id>.edat (rpcs3::utils::verify_c00_unlock_edat) -- so it never equals the
    // game's. Requiring equality refused every unlock key picked from a game's lock button, while
    // the same file installed from Install, which skips this check, worked: "RAP works, but
    // trial game keys, no" (Bomberman Ultra, 2026-09-27). A content id is
    // XXYYYY-TITLEID00_00-LABEL, so the nine characters after the first dash are the title id;
    // matching those still stops a key meant for another game.
    if (contentId != edatId &&
        (contentIdTitle(contentId).empty() ||
         contentIdTitle(contentId) != contentIdTitle(edatId))) {
      progress.failure(fmt::format(
          "This key is for a different game (%s), not this one (%s).", edatId,
          contentId));
      return false;
    }
  }

  const auto licenseFile =
      fmt::format("%shome/%s/exdata/%s.edat", rpcs3::utils::get_hdd0_dir(),
                  Emu.GetUsr(), npdHeader.content_id);

  file.seek(0);

  std::vector<std::uint8_t> bytes(file.size());
  if (!file.read(bytes)) {
    progress.failure("Failed to read key");
    return false;
  }

  if (!fs::write_file(licenseFile, fs::open_mode::create + fs::open_mode::trunc,
                      bytes)) {
    progress.failure(fmt::format("Failed to write EDAT to %s", licenseFile));
    return false;
  }

  auto root = std::string(rootPath);

  if (root.empty()) {
    root = rpcs3::utils::get_hdd0_dir() + "game";
  }

  collectGameInfo(env, progressId, {std::move(root)});
  return true;
}

// The content id an installed game's own EBOOT is licensed under, or "" for one that is not NPDRM
// (a disc game, homebrew). Read from the SELF's NPD header, which decrypt_self reports even with no
// licence present: installRap below relies on the same thing to name the .rap it writes. The DLC
// list needs it to leave the game's own licence out, since it carries the same title id.
extern "C" std::string _armsx3_gameContentId(std::string_view gamePath) {
  const auto ebootPath = locateEbootPath(gamePath);

  if (ebootPath.empty()) {
    return {};
  }

  SelfAdditionalInfo info;
  decrypt_self(fs::file(ebootPath), nullptr, &info);

  for (auto &supplemental : info.supplemental_hdr) {
    if (supplemental.type == 3) {
      const auto &id = supplemental.PS3_npdrm_header.npd.content_id;
      return std::string(id, strnlen(id, sizeof(id)));
    }
  }

  return {};
}

static bool installRap(JNIEnv *env, fs::file &&file, jlong progressId,
                       std::string_view rootPath) {
  Progress progress(env, progressId);

  auto ebootPath = locateEbootPath(rootPath);

  std::vector<std::uint8_t> bytes;
  if (!file.read(bytes, 16)) {
    progress.failure("Failed to read key");
    return false;
  }

  SelfAdditionalInfo info;
  decrypt_self(fs::file(ebootPath), nullptr, &info);

  auto npd = [&]() -> NPD_HEADER * {
    for (auto &supplemental : info.supplemental_hdr) {
      if (supplemental.type == 3) {
        return &supplemental.PS3_npdrm_header.npd;
      }
    }

    return nullptr;
  }();

  if (npd == nullptr) {
    progress.failure("Failed to fetch NPDRM of SELF");
    return false;
  }

  // A trial's EBOOT carries the trial's own content id, and the licence that unlocks the full
  // game is PARAM.SFO's instead (see isLicenceIdTrial). Naming the .rap after the EBOOT filed
  // the full-game licence under the trial's id, where nothing looks, and reported success.
  const std::string ebootId = npd->get_content_id();
  const auto sfo = psf::load_object(locateParamSfoPath(rootPath));
  const std::string sfoId{psf::get_string(sfo, "CONTENT_ID")};
  const bool isTrial = isLicenceIdTrial(ebootId, npd->license == 3, sfoId);

  const auto licenseFile =
      fmt::format("%shome/%s/exdata/%s.rap", rpcs3::utils::get_hdd0_dir(),
                  Emu.GetUsr(), isTrial ? sfoId : ebootId);

  // Keep the licence the game already has. The check below can only run with the new key in
  // place, since decrypt_self finds the .rap by content id, and a failure used to delete the
  // file outright: a wrong key picked from a game's lock button (a trial's unlock-key RAP is the
  // easy one to pick) overwrote the game's working .rap and then threw both away.
  std::vector<std::uint8_t> previous;

  if (fs::file old{licenseFile}) {
    previous = old.to_vector<std::uint8_t>();
  }

  if (!fs::write_file(licenseFile, fs::open_mode::create + fs::open_mode::trunc,
                      bytes)) {
    progress.failure(fmt::format("Failed to write key to %s", licenseFile));
    return false;
  }

  // A trial's EBOOT is free, so it decrypts with or without this key and says nothing about it.
  // Nothing else here can check a full-game licence either; RPCS3 desktop copies it in unchecked.
  if (!isTrial && !decrypt_self(fs::file(ebootPath))) {
    if (!previous.empty() &&
        fs::write_file(licenseFile, fs::open_mode::create + fs::open_mode::trunc,
                       previous)) {
      progress.failure("This key does not unlock this game. The game's existing "
                       "key was kept.");
    } else {
      fs::remove_file(licenseFile);
      progress.failure("Provided key is invalid for selected game");
    }

    return false;
  }

  collectGameInfo(env, -1, {std::string(rootPath)});
  g_compilationQueue.push(progress, std::move(ebootPath));
  return true;
}

static bool installIso(JNIEnv *env, fs::file &&file, jlong progressId) {
  auto optIso = iso_dev::open(std::make_unique<file_view_block_dev>(file));
  Progress progress(env, progressId);

  if (!optIso) {
    progress.failure("Failed to read ISO");
    return false;
  }

  auto iso = std::move(*optIso);
  auto sfo_raw_file = iso.open("PS3_GAME/PARAM.SFO", fs::read);

  if (!sfo_raw_file) {
    progress.failure("Failed to locate PARAM.SFO in ISO");
    return false;
  }

  fs::file sfo_file;
  sfo_file.reset(std::move(sfo_raw_file));

  auto sfo = psf::load_object(sfo_file, "iso://PS3_GAME/PARAM.SFO");
  auto title_id = psf::get_string(sfo, "TITLE_ID");

  if (title_id.empty()) {
    progress.failure("Failed to fetch TITLE_ID from PARAM.SFO in ISO");
    return false;
  }

  if (auto gameInfo = fetchGameInfo(sfo)) {
    sendGameInfo(env, progressId, {{*gameInfo}});
  }

  std::filesystem::path destinationPath =
      fs::get_config_dir() + "games/" + std::string(title_id);
  std::size_t filesCount = 0;

  auto roots = [&] {
    std::vector<std::filesystem::path> result;
    std::vector<std::filesystem::path> workList;
    workList.push_back({});
    result.push_back({});

    while (!workList.empty()) {
      auto path = std::move(workList.back());
      workList.pop_back();

      fs::dir dir;
      dir.reset(iso.open_dir(path));

      for (auto &entry : dir) {
        if (entry.name == "." || entry.name == "..") {
          continue;
        }
        if (entry.name == "PS3_UPDATE" && path.empty()) {
          continue;
        }

        if (entry.is_directory) {
          result.push_back(path / entry.name);
          workList.push_back(path / entry.name);
        } else {
          filesCount++;
        }
      }
    }

    return result;
  }();

  progress.report(0, filesCount);

  std::size_t processedFiles = 0;
  std::error_code ec;

  for (auto &root : roots) {
    auto rootDestPath = root.empty() ? destinationPath : destinationPath / root;

    std::filesystem::create_directories(rootDestPath, ec);
    if (ec) {
      progress.failure(fmt::format("Failed to create dir %s: %s",
                                   rootDestPath.string(), ec.message()));
      return false;
    }

    fs::dir dir;
    dir.reset(iso.open_dir(root));

    for (auto &entry : dir) {
      if (entry.name == "." || entry.name == "..") {
        continue;
      }

      auto entryDestPath = rootDestPath / entry.name;

      if (entry.is_directory) {
        std::filesystem::create_directories(entryDestPath, ec);
        if (ec) {
          progress.failure(fmt::format("Failed to create dir %s: %s",
                                       entryDestPath.string(), ec.message()));
          return false;
        }

        continue;
      }
      auto raw_file = iso.open(root / entry.name, fs::read);

      if (!raw_file) {
        progress.failure(fmt::format("Failed to open file in ISO: %s",
                                     (root / entry.name).string()));
        return false;
      }

      fs::file file;
      file.reset(std::move(raw_file));

      if (!fs::write_file(entryDestPath,
                          fs::open_mode::create + fs::open_mode::trunc,
                          file.to_vector<std::uint8_t>())) {
        progress.failure(fmt::format("Failed to write file: %s, dest %s",
                                     entryDestPath.string(),
                                     destinationPath.string()));
        return false;
      }

      progress.report(processedFiles++, filesCount);
    }
  }

  collectGameInfo(env, -1, {destinationPath});
  auto ebootPath = locateEbootPath(destinationPath.string());
  g_compilationQueue.push(progress, std::move(ebootPath));
  return true;
}

extern "C" bool _armsx3_installFw(JNIEnv *env, int fd, long progressId) {
  return installPup(env, fs::file::from_native_handle(fd), progressId);
}

extern "C" bool _armsx3_isInstallableFile(jint fd) {
  auto file = fs::file::from_native_handle(fd);
  AtExit atExit{[&] { file.release_handle(); }};

  auto type = getFileType(file);
  file.seek(0);
  return type != FileType::Unknown &&
         type != FileType::Rap; // FIXME: implement rap preinstallation
}

// ---------------------------------------------------------------------------
// What a .pkg is, without installing it
//
// A package carries its own PARAM.SFO, and package_reader parses it while opening
// the archive. So the title, the id and the category are readable up front, which
// is what lets the library show an uninstalled package as the game it will become
// rather than as a filename.
//
// CATEGORY is the part that matters. "GD" is an update, "AC" is downloadable
// content, and neither is a game: an update refuses to install without the base
// game it patches (unpkg.cpp draws the same line at the same string). Reported
// here rather than filtered, so the caller decides.
// ---------------------------------------------------------------------------
extern "C" jstring _armsx3_probePkgInfo(JNIEnv *env, jint fd) {
  auto file = fs::file::from_native_handle(fd);
  AtExit atExit{[&] { file.release_handle(); }};

  package_reader reader("probe.pkg", std::move(file));

  // Registered BEFORE the validity check, not after. The reader owns the handle from
  // construction on, so an early return that skipped this would leave it to close a
  // descriptor the Java side is also going to close, and a double close is a fault in
  // whatever unrelated thing happens to be handed that number next.
  AtExit releaseReader{[&] { reader.file().release_handle(); }};

  if (!reader.is_valid()) {
    return nullptr;
  }

  const psf::registry &psf = reader.get_psf();

  const auto titleId = std::string(psf::get_string(psf, "TITLE_ID", ""));
  const auto title = std::string(psf::get_string(psf, "TITLE", ""));
  const auto category = std::string(psf::get_string(psf, "CATEGORY", ""));
  const auto appVersion = std::string(psf::get_string(psf, "APP_VER", ""));

  if (titleId.empty()) {
    return nullptr;
  }

  // The content id names the licence that unlocks this package: a .rap in exdata is filed under
  // exactly this string. It lives in the package header, NUL-padded in a fixed 48-byte field.
  const auto &header = reader.get_header();
  const std::string contentId(header.title_id, strnlen(header.title_id, sizeof(header.title_id)));

  // Metadata packet 0x1: 3 is DRM-free, the only value that says outright that no licence is
  // needed. "Local" is used by free content as well as paid, so it cannot say the opposite.
  const u32 drmType = reader.get_metadata().drm_type;

  // Escaped: a title is arbitrary text off the disc and has no obligation to be valid
  // inside a JSON string.
  return wrap(env, fmt::format(
      R"({"titleId":"%s","title":"%s","category":"%s","appVersion":"%s","contentId":"%s","drmType":%u})",
      json_escape(titleId), json_escape(title), json_escape(category),
      json_escape(appVersion), json_escape(contentId), drmType));
}

extern "C" jstring _armsx3_getDirInstallPath(JNIEnv *env, jint fd) {
  auto file = fs::file::from_native_handle(fd);
  AtExit atExit{[&] { file.release_handle(); }};

  auto psf = psf::load_object(file, "");
  if (auto gameInfo = fetchGameInfo(psf)) {
    return wrap(env, gameInfo->path);
  }

  return nullptr;
}

// Install a set of PKG parts as one package. All parts must be PKGs, in order.
// Single-file installs keep going through _armsx3_install, which also handles
// PUP/EDAT/ISO by sniffing the file type.
extern "C" bool _armsx3_installSplitPkg(JNIEnv *env, const int *fds, int count,
                                       long progressId) {
  if (fds == nullptr || count <= 0) {
    Progress(env, progressId).failure("No package files selected");
    return false;
  }

  std::vector<fs::file> files;
  files.reserve(count);
  for (int i = 0; i < count; ++i) {
    files.push_back(fs::file::from_native_handle(fds[i]));
  }

  // The Java side owns every fd; release each handle so closing the
  // ParcelFileDescriptors there is not a double close.
  AtExit atExit{[&] {
    for (auto &f : files) {
      f.release_handle();
    }
  }};

  for (auto &f : files) {
    if (getFileType(f) != FileType::Pkg) {
      Progress(env, progressId)
          .failure("Every selected file must be a .pkg part");
      return false;
    }
    f.seek(0);
  }

  return installPkg(env, std::move(files), progressId);
}

// Delete an installed title's directory (dev_hdd0/game/<TITLEID> and its
// matching save-data-free content). Path comes from the app, which only offers
// this for games it found under the emulator's own game directories.
extern "C" bool _armsx3_uninstallGame(std::string_view path) {
  if (path.empty()) {
    return false;
  }

  const std::string dir(path);

  // Refuse anything that is not inside the emulator's own game storage, so a
  // mis-sent path cannot delete a user's ROM folder.
  const std::string hdd0 = rpcs3::utils::get_hdd0_dir();
  const std::string games = hdd0 + "game/";
  if (!dir.starts_with(games)) {
    armsx3_android.error("uninstallGame: refusing path outside %s: %s", games,
                        dir);
    return false;
  }

  if (!fs::is_dir(dir)) {
    return false;
  }

  armsx3_android.notice("uninstallGame: removing %s", dir);
  return fs::remove_all(dir);
}

// Extract a .pkg into a directory instead of installing it.
//
// Same machinery as an install, pointed somewhere else: a mod shipped as a package holds the
// same game-relative files a loose mod does, so dropping them into the mod store turns it into
// something that can be switched off rather than a permanent overwrite of the title.
//
// The override is cleared unconditionally on the way out, including on failure. Leaving it set
// would silently redirect the NEXT ordinary install into a mod folder, which is about the worst
// failure this could have.
// ---------------------------------------------------------------------------
// Storage bridge
//
// Registers the SAF virtual device, so paths under its prefix resolve through a
// picked folder's tree URI instead of through the filesystem. Called from Kotlin
// rather than from core startup because the class lookup it does only works on a
// thread Java started: a natively attached thread gets the system class loader,
// which cannot see app classes.
// ---------------------------------------------------------------------------
// ---------------------------------------------------------------------------
// Overlay sounds
//
// The core asks for these all the time: a trophy popping, a dialog opening, the on-screen
// keyboard. Every request went to an empty lambda, so none of them has ever made a noise
// here. overlays.cpp resolves each one to <config>/sounds/<name>.wav, the same paths desktop
// uses, and desktop ships no sounds either: it plays whatever the user has put there.
//
// Cached the same way the storage bridge is, and for the same reason: FindClass from a
// natively attached thread gets the system class loader, which cannot see app classes.
// ---------------------------------------------------------------------------
static jclass g_sfx_class = nullptr;
static jmethodID g_sfx_play = nullptr;

static void armsx3_play_sound(const std::string &path, std::optional<f32> volume) {
  JavaVM *vm = g_java_vm.load(std::memory_order_acquire);

  if (!vm || !g_sfx_class || !g_sfx_play || path.empty()) {
    armsx3_android.warning("play_sound: DROPPED %s (vm=%d class=%d method=%d)", path,
                          vm != nullptr, g_sfx_class != nullptr, g_sfx_play != nullptr);
    return;
  }

  JNIEnv *env = nullptr;

  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
    // Overlay sounds come off the RSX thread, which Java did not start.
    if (vm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK || !env) {
      return;
    }
  }

  // warning, not notice: the logcat sink drops anything below it, and this line exists to
  // settle "did the core even ask" without another round of guessing.
  armsx3_android.warning("play_sound: core asked for %s (vol=%.2f)", path,
                        volume.value_or(-1.f));

  jstring arg = env->NewStringUTF(path.c_str());

  if (!arg) {
    env->ExceptionClear();
    return;
  }

  // Negative means "no override", so the user's own UI sound level applies.
  env->CallStaticVoidMethod(g_sfx_class, g_sfx_play, arg,
                            static_cast<jfloat>(volume.value_or(-1.f)));

  if (env->ExceptionCheck()) {
    env->ExceptionClear();
  }

  env->DeleteLocalRef(arg);
}

// ---------------------------------------------------------------------------
// Game music (cellMusic)
//
// Games with custom soundtracks play the player's songs from dev_hdd0/music through the
// music handler. Desktop gives it Qt's media player; here it was always the null handler, so
// the game listed the songs and played silence. com.armsx2.GameMusic plays them with the
// app's MediaPlayer, and tells us when a song ends so the game can move to the next.
// ---------------------------------------------------------------------------
static jclass g_music_class = nullptr;
static jmethodID g_music_play = nullptr;
static jmethodID g_music_pause = nullptr;
static jmethodID g_music_stop = nullptr;
static jmethodID g_music_volume = nullptr;
static jmethodID g_music_release = nullptr;

static JNIEnv *armsx3_music_env() {
  JavaVM *vm = g_java_vm.load(std::memory_order_acquire);
  if (!vm || !g_music_class) {
    return nullptr;
  }
  JNIEnv *env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
    if (vm->AttachCurrentThreadAsDaemon(&env, nullptr) != JNI_OK) {
      return nullptr;
    }
  }
  return env;
}

class android_music_handler final : public music_handler_base {
public:
  ~android_music_handler() override {
    {
      std::lock_guard lock(s_mutex);
      if (s_current == this) {
        s_current = nullptr;
      }
    }
    call(g_music_release);
  }

  void stop() override {
    call(g_music_stop);
    set_state(CELL_MUSIC_PB_STATUS_STOP);
  }

  void pause() override {
    call(g_music_pause);
    set_state(CELL_MUSIC_PB_STATUS_PAUSE);
  }

  void play(const std::string &path, bool automatic) override {
    start(path, 1.0f);
    set_state(CELL_MUSIC_PB_STATUS_PLAY, automatic);
  }

  void fast_forward(const std::string &path) override {
    start(path, 2.0f);
    set_state(CELL_MUSIC_PB_STATUS_FASTFORWARD);
  }

  void fast_reverse(const std::string &path) override {
    // Played forward at normal speed, as on desktop, where Qt cannot play backwards either.
    start(path, 1.0f);
    set_state(CELL_MUSIC_PB_STATUS_FASTREVERSE);
  }

  void set_volume(f32 volume) override {
    m_volume = std::clamp(volume, 0.0f, 1.0f);
    if (JNIEnv *env = armsx3_music_env()) {
      env->CallStaticVoidMethod(g_music_class, g_music_volume, static_cast<jfloat>(m_volume));
      if (env->ExceptionCheck()) env->ExceptionClear();
    }
  }

  f32 get_volume() const override { return m_volume; }

  void make_current() {
    std::lock_guard lock(s_mutex);
    s_current = this;
  }

  // A song ended (GameMusic's completion listener, on the app's main thread).
  static void song_ended() {
    std::lock_guard lock(s_mutex);
    if (s_current && s_current->m_playback_status_callback) {
      s_current->m_playback_status_callback(player_status::end_of_media);
    }
  }

private:
  void start(const std::string &path, f32 rate) {
    if (!fs::is_file(path)) {
      armsx3_android.error("music: no such file: '%s'", path);
    }
    JNIEnv *env = armsx3_music_env();
    if (!env) {
      armsx3_android.error("music: no bridge, cannot play '%s'", path);
      return;
    }
    jstring arg = env->NewStringUTF(path.c_str());
    if (!arg) {
      env->ExceptionClear();
      return;
    }
    armsx3_android.notice("music: playing '%s' (rate %.1f)", path, rate);
    env->CallStaticVoidMethod(g_music_class, g_music_play, arg, static_cast<jfloat>(rate));
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(arg);
  }

  static void call(jmethodID method) {
    JNIEnv *env = armsx3_music_env();
    if (!env || !method) {
      return;
    }
    env->CallStaticVoidMethod(g_music_class, method);
    if (env->ExceptionCheck()) env->ExceptionClear();
  }

  f32 m_volume = 1.0f;
  static inline std::mutex s_mutex;
  static inline android_music_handler *s_current = nullptr;
};

static std::shared_ptr<music_handler_base> armsx3_make_music_handler() {
  if (!g_music_class) {
    armsx3_android.error("music: no bridge, the game's music player stays silent");
    return std::make_shared<null_music_handler>();
  }
  auto handler = std::make_shared<android_music_handler>();
  handler->make_current();
  return handler;
}

extern "C" void _armsx3_gameMusicEnded() { android_music_handler::song_ended(); }

static void armsx3_install_music_bridge(JNIEnv *env) {
  jclass found = env->FindClass("com/armsx2/GameMusic");
  if (!found || env->ExceptionCheck()) {
    env->ExceptionClear();
    return;
  }
  jclass global = static_cast<jclass>(env->NewGlobalRef(found));
  env->DeleteLocalRef(found);
  if (!global) {
    return;
  }
  g_music_play = env->GetStaticMethodID(global, "play", "(Ljava/lang/String;F)V");
  g_music_pause = env->GetStaticMethodID(global, "pause", "()V");
  g_music_stop = env->GetStaticMethodID(global, "stop", "()V");
  g_music_volume = env->GetStaticMethodID(global, "setVolume", "(F)V");
  g_music_release = env->GetStaticMethodID(global, "release", "()V");
  if (env->ExceptionCheck() || !g_music_play || !g_music_pause || !g_music_stop ||
      !g_music_volume || !g_music_release) {
    env->ExceptionClear();
    env->DeleteGlobalRef(global);
    armsx3_android.error("music: GameMusic bridge did not install");
    return;
  }
  g_music_class = global;
}

extern "C" void _armsx3_installSoundBridge(JNIEnv *env) {
  if (env && !g_music_class) {
    armsx3_install_music_bridge(env);
  }
  if (!env || g_sfx_class) {
    return;
  }

  jclass found = env->FindClass("com/armsx2/MenuSfx");

  if (!found || env->ExceptionCheck()) {
    env->ExceptionClear();
    return;
  }

  jclass global = static_cast<jclass>(env->NewGlobalRef(found));
  env->DeleteLocalRef(found);

  if (!global) {
    return;
  }

  g_sfx_play = env->GetStaticMethodID(global, "playFile", "(Ljava/lang/String;F)V");

  if (env->ExceptionCheck() || !g_sfx_play) {
    env->ExceptionClear();
    env->DeleteGlobalRef(global);
    return;
  }

  g_sfx_class = global;
}

extern "C" void _armsx3_installStorageBridge(JNIEnv *env) {
  armsx3::saf::install(env);
}

extern "C" bool _armsx3_extractPkgTo(JNIEnv *env, int fd, long progressId,
                                    const char *dest) {
  if (dest == nullptr || *dest == '\0') {
    return false;
  }

  package_reader::set_install_root_override(dest);
  AtExit clearOverride{[] { package_reader::set_install_root_override({}); }};

  std::vector<fs::file> files;
  files.push_back(fs::file::from_native_handle(fd));
  return installPkg(env, std::move(files), progressId);
}

extern "C" bool _armsx3_install(JNIEnv *env, int fd, long progressId) {
  auto file = fs::file::from_native_handle(fd);
  AtExit atExit{[&] { file.release_handle(); }};

  auto type = getFileType(file);
  file.seek(0);

  switch (type) {
  case FileType::Unknown:
    Progress(env, progressId).failure("Unsupported file type");
    return false;

  case FileType::Pup:
    return installPup(env, std::move(file), progressId);

  case FileType::Pkg: {
    std::vector<fs::file> files;
    files.push_back(std::move(file));
    return installPkg(env, std::move(files), progressId);
  }

  case FileType::Edat:
    return installEdat(env, std::move(file), progressId);

  case FileType::Iso:
    return installIso(env, std::move(file), progressId);

  case FileType::Rap:
    Progress(env, progressId)
        .failure("RAP file cannot be preinstalled. Use lock button on "
                 "installed game instead");
    return false;
  }

  return true;
}

extern "C" bool _armsx3_installKey(JNIEnv *env, int fd, long progressId,
                                  std::string_view gamePath) {
  auto file = fs::file::from_native_handle(fd);
  AtExit atExit{[&] { file.release_handle(); }};

  auto type = getFileType(file);
  file.seek(0);

  if (type == FileType::Rap) {
    return installRap(env, std::move(file), progressId, gamePath);
  }

  if (type == FileType::Edat) {
    return installEdat(env, std::move(file), progressId, gamePath);
  }

  Progress(env, progressId).failure("Unsupported key type");
  return false;
}

extern "C" std::string _armsx3_systemInfo() {
  std::string result;

  // LLVM CPU reports the same resolution path the JIT actually uses (configured
  // CPU -> LLVM host detection -> project fallback), not just the fallback guess.
  fmt::append(result, "SoC: %s\n\n%s\n\nLLVM CPU: %s\n\n",
              g_android_soc_info.empty() ? "unknown" : g_android_soc_info,
              utils::get_system_info(),
              jit_compiler::cpu(g_cfg.core.llvm_cpu.to_string()));

  {
    vk::instance device_enum_context;
    if (device_enum_context.create("RPCS3")) {
      device_enum_context.bind();
      const std::vector<vk::physical_device> &gpus =
          device_enum_context.enumerate_devices();

      for (const auto &gpu : gpus) {
        // Upstream has no get_driver_name()/get_driver_vk_version(); the
        // vendor enum plus the driver version string is what it exposes.
        fmt::append(result, "GPU: %s\n\nDriver: v%s",
                    gpu.get_name(), gpu.get_driver_version());
      }
    }
  }

  return result;
}

static cfg::_base *find_cfg_node(cfg::_base *root, std::string_view path) {
  auto pathList = fmt::split(path, {"@@"});
  std::ranges::reverse(pathList);

  while (!pathList.empty()) {
    auto elem = pathList.back();
    pathList.pop_back();
    if (elem.empty()) {
      continue;
    }

    auto root_node = dynamic_cast<cfg::node *>(root);
    if (root_node == nullptr) {
      return nullptr;
    }

    cfg::_base *child_node = nullptr;

    for (auto node : root_node->get_nodes()) {
      if (node->get_name() == elem) {
        child_node = node;
        break;
      }
    }

    if (child_node == nullptr) {
      return nullptr;
    }

    root = child_node;
  }

  return root;
}

// Let the app write into the emulator's log.
//
// The app had no way to do this, so every diagnostic it produced went to android.util.Log and
// therefore to logcat, which testers do not capture. They send ARMSX3.log. The touch scale line
// is the case that proved it: a well built diagnostic that names the window size, the digitizer
// extent and the scale actually applied, present since the QHD work, and appearing in exactly
// zero of the logs anyone has ever sent us. Issue #132 has been reopened twice by reporters on
// devices we do not have, and the numbers that would settle it were being written somewhere
// nobody looks.
//
// warning, because Android's logcat sink drops anything lower, so this reaches both the file
// and logcat from one call.
extern "C" void _armsx3_logAndroid(const char *message) {
  if (message == nullptr) {
    return;
  }

  armsx3_android.warning("%s", message);
}

extern "C" void _armsx3_loginUser(std::string_view userId) {
  Emu.SetUsr(std::string(userId));
}

extern "C" std::string _armsx3_getUser() { return Emu.GetUsr(); }

// ---------------------------------------------------------------------------
// Settings bridge.
//
// The Compose settings screen is GENERATED from this JSON -- it is not a
// hand-written list of screens. That is how all ~281 entries of RPCS3's config
// tree (Core, VFS, Video/Vulkan/Perf-Overlay, Audio, Input/Output, System, Net,
// Savestate, Miscellaneous) show up without anyone maintaining a UI per knob.
// Break the shape below and the entire settings UI silently empties out.
//
// Contract expected by ui/settings/SettingsScreen.kt:
//   node  -> { "<child name>": <recurse>, ... }          (no "type" key)
//   leaf  -> { "type": "bool"|"enum"|"int"|"uint"|"float",
//              "value": <bool | string>,
//              "default": <bool | string>,
//              "variants": [ ... ]     // enum only
//              "min": "..", "max": ".." // numerics only
//            }
//
// The earlier fork did this by adding to_json/from_json virtuals to Utilities/Config.h and
// pulling in nlohmann. We keep the core clean instead: the only upstream
// addition is min_to_string()/max_to_string() on cfg::_base, because _int/uint/
// _float carry Min/Max as static constexpr TEMPLATE parameters that a _base*
// cannot otherwise reach -- without them every numeric renders as a text box
// instead of a slider.
// ---------------------------------------------------------------------------

static void json_append_escaped(std::string &out, std::string_view value) {
  out += '"';
  for (char c : value) {
    switch (c) {
    case '"': out += "\\\""; break;
    case '\\': out += "\\\\"; break;
    case '\n': out += "\\n"; break;
    case '\r': out += "\\r"; break;
    case '\t': out += "\\t"; break;
    default:
      if (static_cast<unsigned char>(c) < 0x20) {
        fmt::append(out, "\\u%04x", static_cast<unsigned>(c) & 0xff);
      } else {
        out += c;
      }
    }
  }
  out += '"';
}

// cfg::_float reports itself as cfg::type::_int (see its ctor), so the enum
// alone cannot separate float from integer. The range strings can: std::to_string
// on a floating point type always yields a decimal point.
static bool cfg_is_float(const cfg::_base *node) {
  const std::string min = node->min_to_string();
  return min.find('.') != std::string::npos;
}

// Can this node actually be written back through settingsSet?
//
// cfg::set_entry, map_entry, node_map_entry, log_entry and device_entry are collections
// that never implemented from_string, so they inherit the pure-virtual base stub: writing
// one logs "cfg::_base::from_string() purecall" at FATAL and changes nothing. They all fall
// into cfg_type_name's default: "string" branch, so the generic settings screen rendered
// each as an editable text field -- issue #97 reported three fatals from a user typing into
// the "Log" field, one per keystroke, with the setting silently never applying.
//
// Only emit what the UI can honestly edit. cfg::_float reports type::_int, so it is covered.
//
// cfg::set_entry is the one collection that is editable: it goes out as a JSON array and
// comes back through the dedicated branch in _armsx3_settingsSet, never through from_string.
// It is how Libraries Control (RPCS3's "Firmware Libraries" list) became reachable again after
// the #97 filter hid it along with the collections that really cannot be written.
static bool cfg_is_editable(const cfg::_base *node) {
  switch (node->get_type()) {
  case cfg::type::node:
  case cfg::type::_bool:
  case cfg::type::_enum:
  case cfg::type::_int:
  case cfg::type::uint:
  case cfg::type::uint128:
  case cfg::type::string:
  case cfg::type::set:
    return true;
  default:
    return false;
  }
}

static const char *cfg_type_name(const cfg::_base *node) {
  switch (node->get_type()) {
  case cfg::type::_bool: return "bool";
  case cfg::type::_enum: return "enum";
  case cfg::type::_int: return cfg_is_float(node) ? "float" : "int";
  case cfg::type::uint: return "uint";
  case cfg::type::set: return "set";
  default: return "string";
  }
}

// <firmware sprx, 1 if it is HLE unless overridden>. Defined in lv2/sys_prx.cpp; RPCS3's own
// settings dialog builds its library lists from the same table.
extern const std::map<std::string_view, int> g_prx_list;

// The app sends a collection as a JSON array of strings, which org.json writes with every
// '/' escaped as "\/" -- the library table has a /dev_flash path in it -- so the usual
// escapes are decoded rather than just stripped.
static bool parse_json_string_array(std::string_view in, std::set<std::string> &out) {
  std::size_t i = 0;
  const auto skip_space = [&] {
    while (i < in.size() && std::isspace(static_cast<unsigned char>(in[i]))) ++i;
  };

  skip_space();
  if (i >= in.size() || in[i] != '[') return false;
  ++i;
  skip_space();
  if (i < in.size() && in[i] == ']') {
    ++i;
    skip_space();
    return i == in.size();
  }

  while (true) {
    skip_space();
    if (i >= in.size() || in[i] != '"') return false;
    ++i;

    std::string item;
    while (i < in.size() && in[i] != '"') {
      if (in[i] == '\\' && i + 1 < in.size()) {
        switch (const char c = in[++i]) {
        case 'n': item += '\n'; break;
        case 'r': item += '\r'; break;
        case 't': item += '\t'; break;
        case 'u':
          // Anything outside ASCII means this is not a library name; refuse it rather than
          // store something mangled.
          if (i + 4 >= in.size()) return false;
          {
            // from_chars, not stoul: this runs inside an extern "C" entry point, where an
            // exception from a malformed escape would take the whole app down.
            unsigned code = 0;
            const char *digits = in.data() + i + 1;
            const auto [end, ec] = std::from_chars(digits, digits + 4, code, 16);
            if (ec != std::errc{} || end != digits + 4 || code >= 0x80) return false;
            item += static_cast<char>(code);
          }
          i += 4;
          break;
        default: item += c; break;
        }
      } else {
        item += in[i];
      }
      ++i;
    }

    if (i >= in.size()) return false;
    ++i;
    out.insert(std::move(item));

    skip_space();
    if (i < in.size() && in[i] == ',') {
      ++i;
      continue;
    }
    if (i < in.size() && in[i] == ']') {
      ++i;
      skip_space();
      return i == in.size();
    }
    return false;
  }
}

static void emit_cfg_json(const cfg::_base *node, std::string &out) {
  if (node->get_type() == cfg::type::node) {
    out += '{';
    bool first = true;
    for (const auto *child : static_cast<const cfg::node *>(node)->get_nodes()) {
      if (!cfg_is_editable(child)) {
        continue;
      }
      if (!first) out += ',';
      first = false;
      json_append_escaped(out, child->get_name());
      out += ':';
      emit_cfg_json(child, out);
    }
    out += '}';
    return;
  }

  const bool is_bool = node->get_type() == cfg::type::_bool;

  out += "{\"type\":";
  json_append_escaped(out, cfg_type_name(node));

  if (node->get_type() == cfg::type::set) {
    out += ",\"value\":[";
    bool first = true;
    for (const std::string &item : node->to_list()) {
      if (!first) out += ',';
      first = false;
      json_append_escaped(out, item);
    }
    // set_entry's default is always the empty set.
    out += "],\"default\":[]";

    // Libraries Control only means something next to the list of libraries it can name, and
    // which way each one runs when it is not named.
    if (node == &g_cfg.core.libraries_control) {
      out += ",\"choices\":[";
      first = true;
      for (const auto &[name, hle] : g_prx_list) {
        if (!first) out += ',';
        first = false;
        out += "{\"name\":";
        json_append_escaped(out, name);
        out += hle ? ",\"hle\":true}" : ",\"hle\":false}";
      }
      out += ']';
    }

    out += '}';
    return;
  }

  // Booleans go out as real JSON booleans -- the Kotlin reads them with
  // getBoolean(), which throws on a quoted string.
  out += ",\"value\":";
  if (is_bool) {
    out += (node->to_string() == "true") ? "true" : "false";
  } else {
    json_append_escaped(out, node->to_string());
  }

  out += ",\"default\":";
  if (is_bool) {
    out += (node->def_to_string() == "true") ? "true" : "false";
  } else {
    json_append_escaped(out, node->def_to_string());
  }

  if (node->get_type() == cfg::type::_enum) {
    out += ",\"variants\":[";
    bool first = true;
    for (const std::string &variant : node->to_list()) {
      if (!first) out += ',';
      first = false;
      json_append_escaped(out, variant);
    }
    out += ']';
  }

  if (const std::string min = node->min_to_string(); !min.empty()) {
    out += ",\"min\":";
    json_append_escaped(out, min);
    out += ",\"max\":";
    json_append_escaped(out, node->max_to_string());
  }

  out += '}';
}

extern "C" std::string _armsx3_settingsGet(std::string_view path) {
  auto root = find_cfg_node(&g_cfg, path);

  if (root == nullptr) {
    return {};
  }

  std::string out;
  out.reserve(64 * 1024);
  emit_cfg_json(root, out);
  return out;
}

// Defined in Emu/RSX/Overlays/overlay_perf_metrics.cpp and overlay_debug_overlay.cpp;
// upstream declares them the same way in main_application.cpp.
namespace rsx::overlays {
extern void reset_performance_overlay();
extern void reset_debug_overlay();
} // namespace rsx::overlays

// Settings batching.
//
// Every settingsSet used to end in a save of the WHOLE PS3 config, serialised to YAML and
// written to disk. The app pushes its full settings block on each change -- ~165 keys -- so
// one toggle in the in-game menu cost 165 whole-config serialisations and 165 file writes,
// synchronously, on the UI thread. That is the reported "lag when switching settings in the
// in game menu".
//
// Between begin/end the save is deferred and coalesced into exactly one write. Single
// settingsSet calls (the dynamic settings screen) are unaffected and still save immediately.
static std::atomic<int> g_settings_batch_depth{0};

// What settingsSet saves to config.yml.
//
// It used to save the live config, which is config.yml plus whatever the running or last game
// put over it: Emulator::Load applies the title's database entry after reading config.yml, and
// nothing takes it off again when the game stops. So the next save, normally the push before
// the next launch, made one title's entry every title's. Sonic '06 booted with Blitz: The
// League II's SPU MMIO Delay (300) and compile pause out of config.yml, at half its frame rate.
//
// Now the file gets what it already holds plus the values pushed to it, and nothing else.
struct global_cfg_edit {
  std::string path;
  std::string value;           // decoded, for a value node
  std::set<std::string> items; // for a set node
  bool is_set = false;
};

static std::mutex g_global_cfg_mutex;
static std::vector<global_cfg_edit> g_global_cfg_edits; // under g_global_cfg_mutex

// Under g_global_cfg_mutex.
static void write_global_cfg_edits() {
  if (g_global_cfg_edits.empty()) {
    return;
  }

  const std::string cfg_path = fs::get_config_dir(true) + "config.yml";
  const auto file_cfg = std::make_unique<cfg_root>();
  std::string on_disk;

  // A missing or unparseable file starts over the way Emulator::Init would run without it.
  const auto from_init_defaults = [&] {
    file_cfg->from_default();
    file_cfg->video.renderer.set(g_cfg.video.renderer.get());
    file_cfg->video.vk.adapter.from_string(g_cfg.video.vk.adapter.to_string());
  };

  if (const fs::file file{cfg_path}) {
    file_cfg->from_default();
    on_disk = file.to_string();

    if (!file_cfg->from_string(on_disk)) {
      armsx3_android.error("settingsSet: %s does not parse, saving it afresh", cfg_path);
      from_init_defaults();
    }
  } else if (fs::is_file(cfg_path)) {
    // There but unreadable. Defaults written over it would lose every other setting it holds;
    // these values are live already and the app pushes them again before the next boot.
    armsx3_android.error("settingsSet: cannot read %s (%s), not saved", cfg_path, fs::g_tls_error);
    g_global_cfg_edits.clear();
    return;
  } else {
    from_init_defaults();
  }

  for (auto &edit : g_global_cfg_edits) {
    cfg::_base *node = find_cfg_node(file_cfg.get(), edit.path);

    // The live tree accepted it, and this is the same tree.
    if (node == nullptr || !cfg_is_editable(node)) {
      continue;
    }

    if (edit.is_set) {
      if (node->get_type() == cfg::type::set) {
        static_cast<cfg::set_entry *>(node)->set_set(std::move(edit.items));
      }
    } else if (!node->from_string(edit.value)) {
      armsx3_android.error("settingsSet: %s = '%s' not saved to %s", edit.path, edit.value, cfg_path);
    }
  }

  g_global_cfg_edits.clear();

  // The app pushes values the file already holds, some of them from the UI thread. A save waits
  // for the storage, behind whatever else is being written there: a large driver cache going to a
  // slow SD card held that thread for more than five seconds, and Android closed the app.
  if (const std::string wanted = file_cfg->to_string(); wanted != on_disk) {
    Emulator::SaveSettingsFile(wanted, "");
  }

  // As SaveSettings did: RPCS3's home menu tells changed settings apart by comparing with it.
  g_backup_cfg.from_string(g_cfg.to_string());
}

static void save_global_cfg_edit(global_cfg_edit edit) {
  std::lock_guard lock(g_global_cfg_mutex);
  g_global_cfg_edits.push_back(std::move(edit));

  if (g_settings_batch_depth.load() <= 0) {
    write_global_cfg_edits();
  }
}

extern "C" void _armsx3_settingsBeginBatch() { g_settings_batch_depth.fetch_add(1); }

extern "C" void _armsx3_settingsEndBatch() {
  // Nested/unbalanced calls must not drop the save; only the outermost end flushes.
  if (g_settings_batch_depth.fetch_sub(1) != 1) {
    return;
  }
  std::lock_guard lock(g_global_cfg_mutex);
  write_global_cfg_edits();
}

// Import the Lossless Scaling shaders from a file the user chose.
//
// The path is a real filesystem path, not a content:// URI -- the Kotlin side copies the picked
// file into app storage first, because the extraction walks the PE with ordinary file IO.
//
// Returns the number of shaders extracted, negative on failure. The message is left where
// frameGenShaderError can retrieve it, so the settings screen can say what actually went wrong
// rather than "import failed".
extern "C" int _armsx3_frameGenImportShaders(std::string_view path) {
  return vk::frame_gen::import_shaders(std::string(path));
}

extern "C" int _armsx3_frameGenShaderCount() {
  return vk::frame_gen::shader_count();
}

extern "C" const char *_armsx3_frameGenShaderError() {
  return vk::frame_gen::last_error();
}

extern "C" bool _armsx3_settingsSet(std::string_view path,
                                   std::string_view valueString) {
  // Frame generation model lives outside g_cfg (see vk::frame_gen::set_model): the app owns it
  // and sends it here at boot and on every change, like the rest of its settings.
  if (path == "Video@@Frame Generation Model") {
    vk::frame_gen::set_model(valueString == "1" ? 1u : 0u);
    return true;
  }

  auto root = find_cfg_node(&g_cfg, path);

  if (root == nullptr) {
    armsx3_android.error("settingsSet: node %s not found", path);
    return false;
  }

  // Refuse collection nodes before from_string can hit the pure-virtual base stub, which
  // logs at FATAL and looks like a crash in a bug report. Defence in depth: the emitter no
  // longer offers these, but a stale override file or an older UI can still name one.
  if (!cfg_is_editable(root)) {
    armsx3_android.error("settingsSet: node %s is a collection, not an editable value", path);
    return false;
  }

  if (root->get_type() == cfg::type::set) {
    std::set<std::string> items;
    if (!parse_json_string_array(valueString, items)) {
      armsx3_android.error("settingsSet: node %s wants a JSON array of strings, got '%s'", path,
                          valueString);
      return false;
    }

    auto *set = static_cast<cfg::set_entry *>(root);

    // The app re-pushes every remembered value on each settings change, so an unchanged list
    // must not count as a write, or the running-game refusal below would fire on every one.
    if (items == set->get_set()) {
      // The file still gets it: the live list can be the last game's, and a boot reads the file.
      save_global_cfg_edit({.path = std::string(path), .items = std::move(items), .is_set = true});
      return true;
    }

    // A bare std::set with no lock, read on the PPU thread whenever a game loads a firmware
    // module (sys_prx consults Libraries Control there). Changing it under a running game is a
    // data race, and RPCS3 marks the entry non-dynamic for that reason. The app has already
    // remembered the edit, and replays it at the next boot, before anything reads the list.
    if (!Emu.IsStopped(true)) {
      armsx3_android.notice("settingsSet: %s changes at the next boot, not under a running game", path);
      return false;
    }

    set->set_set(std::set<std::string>(items));
    save_global_cfg_edit({.path = std::string(path), .items = std::move(items), .is_set = true});
    return true;
  }

  // Values arrive JSON-encoded: bools/numbers bare, enums and strings quoted.
  // cfg::from_string wants the raw value, so unwrap one level of quoting and
  // undo the escapes we emit above.
  std::string decoded;
  if (valueString.size() >= 2 && valueString.front() == '"' &&
      valueString.back() == '"') {
    decoded.reserve(valueString.size() - 2);
    for (std::size_t i = 1; i + 1 < valueString.size(); ++i) {
      if (valueString[i] == '\\' && i + 2 < valueString.size()) {
        switch (valueString[++i]) {
        case 'n': decoded += '\n'; break;
        case 'r': decoded += '\r'; break;
        case 't': decoded += '\t'; break;
        case '"': decoded += '"'; break;
        case '\\': decoded += '\\'; break;
        default: decoded += valueString[i]; break;
        }
      } else {
        decoded += valueString[i];
      }
    }
  } else {
    decoded.assign(valueString);
  }

  // A setting RPCS3 reads only at boot (an entry with its dynamic flag off) waits for the next
  // boot while a game runs. Desktop RPCS3 greys these out in-game, but a leaf's from_string()
  // ignores the flag it is handed, so every in-game menu here used to write them live and the
  // game went on half on the old value: code compiled before the change keeps it, code compiled
  // after gets the new one (issue #228, crashes after changing options mid-game). Clocks scale
  // shows how bad it gets: it is read on every guest clock read, against an offset taken at boot
  // with the boot-time scale (initialize_timebased_time), so changed under a running game the
  // clock jumps: lowered, it drops below that offset and wraps to ~2^64
  // (convert_to_timebased_time then fails its ensure); raised, it leaps ahead by most of the
  // device's uptime.
  //
  // The app has remembered the edit, and its launch push applies it before the next boot (Apply &
  // Restart), the same as the libraries list above. An unchanged value goes through: the app
  // re-pushes every remembered value on each settings change. The live-applied nodes below
  // (overlays, the audio backend) are all dynamic, so they are unaffected.
  if (!root->get_is_dynamic() && !Emu.IsStopped(true) && decoded != root->to_string()) {
    armsx3_android.notice("settingsSet: %s changes at the next boot, not under a running game", path);
    return false;
  }

  // The renderer too. The RSX rework (RPCS3/rpcs3#19918) made the node dynamic, and a write under
  // a running game makes the display engine replace the renderer at its next flip. On Android that
  // replacement left the game on a black screen (10-29, through a driver change), so a pick in the
  // in-game menu stays what it was before the rework: saved, and applied by Apply & Restart.
  if (root == &g_cfg.video.renderer && !Emu.IsStopped(true) && decoded != root->to_string()) {
    armsx3_android.notice("settingsSet: %s changes at the next boot, not under a running game", path);
    return false;
  }

  // The app re-pushes every remembered value on each change, so only a real change redraws.
  const bool changed = decoded != root->to_string();

  if (!root->from_string(decoded, !Emu.IsStopped())) {
    armsx3_android.error("settingsSet: node %s does not accept value '%s'", path,
                        decoded);
    return false;
  }

  save_global_cfg_edit({.path = std::string(path), .value = decoded});

  // Changed over a paused game, in its in-game menu: the frame behind it is drawn with the change
  // (the output scaling, a shader, ZeroFG).
  if (changed) {
    request_paused_redraw();
  }

  // The overlays own live objects built from the config; they are not re-read
  // per frame. reset_*_overlay() is what applies a change to the running one
  // (and creates it if it is newly enabled).
  //
  // Android only ever called these from rsx::thread::on_task(), i.e. once when
  // the RSX thread starts -- so changing an overlay setting mid-session did
  // nothing until the next boot. Desktop re-applies after every settings change
  // in main_application::OnEmuSettingsChange(), which lives in
  // rpcs3qt/CMakeLists.txt and is therefore not part of this build.
  //
  // Scoped to the overlay nodes on purpose: applyTo() pushes ~200 settings at
  // boot and re-applying every overlay property 200 times would be pure waste.
  //
  // Not reset while stopped. Both of these walk the overlay display manager into
  // perf_metrics_overlay::update(), which touches RSX-owned state, and a settings apply
  // landing while a game is starting or closing aborted inside update(). That is the
  // reported "changing any setting in game crashes the app". Nothing worth resetting
  // exists when no game is running, so this guard is the whole fix.
  //
  // Do NOT route these through Emu.CallFromMainThread hoping to make them safer. It
  // defers nothing here: the Android call_from_main_thread callback runs the function
  // INLINE on the caller's thread. All it adds is RPCS3's state-guard wrapper, a
  // std::function allocation and a log call, on a path applyTo hits eleven times per
  // settings change. Doing that livelocked Minecraft on load: one SPU pinned in
  // do_putllc retrying a reservation forever, the PPU stalled behind it and the RSX
  // spinning idle. Bisected to this single line, and reverting it restored the game.
  if (Emu.IsStopped()) {
    return true;
  }

  if (path.starts_with("Video@@Performance Overlay")) {
    rsx::overlays::reset_performance_overlay();
  } else if (path.starts_with("Video@@Debug overlay") ||
             path.starts_with("Miscellaneous@@Debug overlay")) {
    rsx::overlays::reset_debug_overlay();
  } else if (path.starts_with("Audio@@")) {
    // Same shape of gap as the overlays above, in the audio config.
    //
    // audio::configure_audio() is the only thing that turns a changed audio node into a rebuilt
    // backend, and its only caller is main_application.cpp -- Qt, which this build excludes. So
    // writing Audio Renderer here changed the YAML and nothing else: the running backend stayed
    // whatever it was until the next boot. Anyone told to "try a different audio backend" was
    // running a null experiment unless they happened to fully relaunch the game, which is how
    // issue #73 collected three backends' worth of identical results.
    //
    // It re-reads the config and only acts when something it cares about actually differs, so
    // the ~200 settings applyTo pushes at boot do not each rebuild the stream.
    audio::configure_audio();
  }
  return true;
}

extern "C" std::string _armsx3_getVersion() {
  return rpcs3::get_version().to_string();
}

// How the previous process ended, as Android recorded it (ApplicationExitInfo), written at
// startup. A session log that simply stops cannot tell the low-memory killer from a native
// crash whose last lines never reached the file, or from the user closing a game that had
// frozen; this line does, in the very next log a tester sends.
extern "C" void _armsx3_logPreviousExit(std::string_view line) {
  armsx3_android.warning("Previous exit: %s", line);
}

// Lets the UI glue put a driver problem where bug reports will carry it.
//
// The glue can only reach logcat, which nobody attaches to an issue, and the reason a
// custom driver was refused is exactly what a report needs. Routed through the emulator
// log channel so it lands in ARMSX3.log beside the driver identity it explains.
extern "C" void _armsx3_reportDriverProblem(std::string message) {
  armsx3_android.error("%s", message);
}

// Custom Vulkan driver (adrenotools).
//
// SPLIT OF RESPONSIBILITY: the JNI glue (native-lib.cpp) is what calls
// adrenotools_open_libvulkan and hands us the resulting dlopen handle. That
// keeps adrenotools -- which is Adreno/Qualcomm specific -- out of the emulator
// core entirely. All we do is point the Vulkan dispatch table at it.
//
// That table only exists because upstream RPCS3 calls Vulkan through direct
// linked symbols; see rpcs3/Emu/RSX/VK/vk_android_loader.h.
//
// Returns the PREVIOUS handle so the caller can dlclose it. Passing nullptr
// reverts to the system driver.
extern "C" void *_armsx3_setCustomDriver(void *driverHandle) {
  void *previous = vk::android::set_driver_handle(driverHandle);

  if (driverHandle != nullptr && !vk::android::using_custom_driver()) {
    armsx3_android.error("setCustomDriver: driver rejected (%s)",
                        vk::android::last_error());
  } else if (driverHandle != nullptr) {
    // What a Mesa driver will read for its shader disk cache (see _armsx3_initialize) when the
    // renderer creates its instance. The app calls this before each game, after it has set that
    // game's Turnip options (CustomDriver.applyDriverEnv), so these are the values the game gets.
    // Read back for the log only, like the driver_env.txt lines; nothing depends on them here.
    // Not logged on the system driver.
    const char *const mesa_cache_off = getenv("MESA_SHADER_CACHE_DISABLE");
    const char *const mesa_cache_dir = getenv("MESA_SHADER_CACHE_DIR");
    const char *const mesa_cache_max = getenv("MESA_SHADER_CACHE_MAX_SIZE");
    armsx3_android.notice("Mesa shader disk cache: MESA_SHADER_CACHE_DISABLE=%s, "
                          "MESA_SHADER_CACHE_DIR=%s, MESA_SHADER_CACHE_MAX_SIZE=%s",
                          mesa_cache_off ? mesa_cache_off : "(unset)",
                          mesa_cache_dir ? mesa_cache_dir : "(unset)",
                          mesa_cache_max ? mesa_cache_max : "(unset)");
  }

  return previous;
}

#pragma GCC diagnostic pop
