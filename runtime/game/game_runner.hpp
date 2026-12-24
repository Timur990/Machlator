#pragma once

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <string>
#include <string_view>
#include <vector>

#include "../core/logger.hpp"

struct ANativeWindow;

namespace machlator::game {

struct RunnerConfig {
    // Which game profile to use (GameProfile::id() or its bundle id, game_profile.hpp); empty or unknown = none, the
    // game then runs on the core alone and app_bundle_dir / exe_path must be given.
    std::string profile_id;
    // CFBundleIdentifier of the game's .app, as the launcher read it from Info.plist; what the game is told its bundle
    // id is unless the profile names another one (GameProfile::reported_bundle_id).
    std::string bundle_id;
    // The game folder: the game's working directory and the root its files are looked up in.
    std::string game_root;
    // The .app bundle and its executable; empty = the profile's names inside game_root.
    std::string app_bundle_dir;
    std::string exe_path;
    // The runtime's own folder for this game: HOME, TMPDIR, shader caches, served config copies.
    std::string data_dir;
    std::string log_file_path;
    ANativeWindow* window = nullptr;
    uint32_t width = 1920;
    uint32_t height = 1080;
    uint32_t run_loop_max_ms = 0;
    uint32_t alarm_seconds = 0;
    bool redirect_stdio_to_log = false;
    LogLevel min_log_level = LogLevel::Info;
    // Shader diagnostics. Empty dump dir => "<log dir>/<log name>_shaders" when a log file is set.
    std::string shader_dump_dir;
    // Dump AIR of every fallback shader + fullscreen debug VS for fallback swapchain draws.
    bool shader_debug = false;
    // Build the recorded PSO library into the pipeline cache and return without starting the game
    // (launcher button "compile PSO"). A normal launch runs the same warm-up for whatever is missing.
    bool pso_warmup_only = false;
    // Headless child/CLI mode: skip Vulkan initialization (prevents opening a second Vulkan context when a
    // child ARM64 Mach-O such as bin/java runs alongside an active :game process).
    bool no_vulkan = false;
    // Launcher setting: how many of the missing recorded PSOs are built before a normal launch (gfx::metal::StartupBuild).
    int startup_build = 2;
    // Launcher switch: GPU profiling, driver shader statistics, ir3 dumps (MetalDebugOptions::perf_diagnostics).
    bool perf_diagnostics = false;  // launcher Debug tab (2026-12-08: off unless asked)
    // Launcher switch (Debug tab): forensic GPU breadcrumbs for DEVICE_LOST hunting, every run while it is on
    // (MetalDebugOptions::gpu_breadcrumbs). It replaced the marker file machlator_gpu_breadcrumbs.
    bool gpu_breadcrumbs = false;
    // Launcher switch (Debug tab, 2026-12-08): splitting of large indexed draws (indexed_draw_split.hpp, Mesa issue
    // 17166). 0 = Auto (the runtime decides by the GPU and driver), 1 = Off, 2 = On (chunks with a barrier between
    // them) on any GPU and driver. Same values as MetalDebugOptions::split_indexed_draws; it replaced the retired
    // marker file machlator_split_indexed_draws, so a player on the Qualcomm driver can turn it on.
    uint32_t split_indexed_draws = 0;
    // Game setting "Disable Discord SDK" (on by default): a bundled libdiscord_partner_sdk.dylib is replaced by the
    // runtime's offline stub (frameworks/discord_stub.hpp); off = the game's own library is mapped.
    bool discord_stub = true;
    // Game setting "Steam DRM-free" (off by default): the offline Steam API shim pretends SteamAPI_Init succeeded,
    // so a game that refuses to start without Steam can run offline. When off, SteamAPI_Init returns false as before.
    bool steam_drm_free = false;
    // Game setting "HDR output" (off by default, 2026-12-12): with it on, a phone whose panel and surface take HDR10
    // tells the game an EDR headroom and gives an HDR layer an HDR10 swapchain (configure_hdr_output). Off = the game
    // is told EDR 1.0 and a PQ frame it still makes is decoded and tone-mapped to SDR by the present pass. The HDR10
    // window was never seen to work: no visible change on the owner's phone (Control, 0.1.110), a dark grey picture
    // without colours on a Motorola edge 70 max (Cyberpunk 2077, 0.3.26, both drivers).
    bool hdr_output = false;
    // Game setting "Mac's network address" (games from the Mac App Store, empty by default): the en0 address of the Mac
    // the game was downloaded on, "aa:bb:cc:dd:ee:ff". The game checks its App Store receipt against it
    // (frameworks::set_mac_address); empty = no en0 in IOKit.
    std::string mac_address;
    // Game setting "The game's own controller support" (off by default): a game whose Mac program contains controller
    // support that its Mac build does not offer gets it connected to the runtime's virtual controller, in memory
    // (GameProfile::set_own_gamepad; Path of Exile). Off = the program stays as it is.
    bool game_gamepad = false;
    // Settings of a game's own page that its profile applies before the program runs, "name=value name=value"
    // (GameProfile::patch_image reads them with start_var). Path of Exile 2: "weather=0".
    std::string start_vars;
    // The value of `name` in start_vars, `otherwise` when it is not there.
    int start_var(std::string_view name, int otherwise) const {
        for (size_t at = 0; at < start_vars.size();) {
            const size_t end = std::min(start_vars.find(' ', at), start_vars.size());
            const std::string_view one = std::string_view(start_vars).substr(at, end - at);
            if (one.size() > name.size() && one.substr(0, name.size()) == name && one[name.size()] == '=') {
                return std::atoi(std::string(one.substr(name.size() + 1)).c_str());
            }
            at = end + 1;
        }
        return otherwise;
    }

    // Custom Vulkan driver (launcher "Drivers" section). Empty driver_lib = system driver.
    std::string vk_driver_dir;
    std::string vk_driver_lib;
    // Mesa Turnip TU_DEBUG flags (comma separated), exported before the driver loads. Ignored by
    // non-Mesa drivers.
    std::string tu_debug;
    // Turnip TU_AUTOTUNE_ALGO (sysmem vs GMEM choice per render pass): bandwidth | profiled | profiled_imm |
    // prefer_sysmem | prefer_gmem; empty = driver default (bandwidth). Ignored by non-Mesa drivers.
    std::string tu_autotune_algo;
    // Mesa ir3 compiler IR3_SHADER_DEBUG flags (e.g. "nopreamble"); empty = unset. Turnip only. A non-empty value
    // also selects its own VkPipelineCache file, so binaries compiled without the flag are not reused.
    std::string ir3_shader_debug;
    // Adreno GPU Turbo (KGSL): gfx::vk::kGpuTurboOff / kGpuTurboMaxClock / kGpuTurboKeepAwake (gpu_turbo.hpp).
    int gpu_turbo = 0;
    // Frame generation (graphics/framegen): the player's own Lossless.dll for LSFG (empty = frame generation is
    // unavailable in this run), the launcher's values (the in-game panel changes them later) and the display's refresh
    // rate.
    std::string lsfg_dll;
    uint32_t frame_gen = 0;          // 0 = off, 2 = x2, 3 = x3
    uint32_t fg_flow_percent = 50;   // LSFG: resolution of the motion field, 25..100
    bool fg_performance = true;      // LSFG's performance chain (false = quality)
    float display_hz = 60.0f;
    // A/B switches of the runtime audit, phase 2 (launcher debug mode, "Runtime A/B"; docs/runtime-audit.md). Bits
    // match MachlatorJni.AB_* / EXP_* in the launcher. kAb*: a set bit brings back the old code path of one change.
    static constexpr uint32_t kAbLegacyRecordingLock = 1u;     // MetalDebugOptions::legacy_recording_lock
    static constexpr uint32_t kAbLegacyDarwinSync = 2u;        // darwin::set_legacy_sync (semaphores, os_unfair_lock)
    static constexpr uint32_t kAbLegacyRecordPaths = 4u;       // MetalDebugOptions::legacy_record_paths (R3-R6, R10)
    static constexpr uint32_t kAbLegacyRwlock = 8u;            // MetalDebugOptions::legacy_rwlock (R1 step 5)
    static constexpr uint32_t kAbLegacyObjc = 16u;             // objc::set_legacy_paths (O4, O10)
    // 0x20 was kAbLegacyAdpfMeasure (perf_hint::set_legacy_measure, V2; retired 2026-12-08, no launcher has passed it
    // since). 0.4.49: GPU occlusion culling off (gfx::metal::kTranslatorAbOcclusionFar: compute samples of a texture
    // named OcclusionTexture read "farthest"). In the test builds 0.4.43 - 0.4.46 it filled read-back depth pyramids
    // with "far", in 0.4.47 / 0.4.48 it raised the GPU memory budget, in 0.4.53 - 0.4.58 -commit waited for the GPU
    // (Death Stranding diagnostics; all removed: the blinking was -waitUntilSignaledValue's timeout, fixed in 0.4.58).
    // 0.4.70: a placement heap's textures in the heap's own memory, uncompressed (MetalDebugOptions::
    // placement_heap_textures; launcher Debug "Textures in the game's heap memory").
    static constexpr uint32_t kExpHeapTextures = 0x20u;
    // 0x40 was kAbLegacyRuntimeThreads (darwin::set_runtime_thread_policy(false), D4a; retired 2026-12-08); in 0.4.54 -
    // 0.4.58 it waited for the GPU where the game checks a shared event (removed with the above). jni_bridge drops both.
    static constexpr uint32_t kAbLegacyRuntimeThreads = 64u;   // retired, see above
    static constexpr uint32_t kAbLegacySpatialAudio = 128u;    // audio: 36-channel spatial output (O2)
    static constexpr uint32_t kAbLegacyVkDispatch = 256u;      // gfx::vk::set_device_dispatch(false) (R11)
    // Phase 3 (memory).
    static constexpr uint32_t kAbLegacyPrivateMapped = 512u;   // MetalDebugOptions::legacy_private_mapped (M2)
    static constexpr uint32_t kAbLegacyAllocation = 1024u;     // VkContext::set_suballocation(false): dedicated + P10 (M1/M3)
    // 0x800 was kAbLegacyModuleIds (pipelines always from SPIR-V, retired 2026-12-08 with the other A/B switches: no
    // launcher has passed it since, jni_bridge drops it). 0.4.27: a parallel render encoder's sub-encoders draw straight
    // into the primary command buffer, not into secondary ones (MetalDebugOptions::parallel_inline).
    static constexpr uint32_t kExpParallelInline = 0x800u;
    // kExp*: experiments, off by default; a set bit turns one on.
    // 0x1000 was kExpBigCoreAffinity (D4b, retired 2026-12-08; no launcher has saved it since). 0.3.72: the system
    // places the game's threads and sets their clock again (darwin::placement::set_enabled(false)).
    static constexpr uint32_t kExpOldThreadPlacement = 0x1000u;
    // 0x2000 was kExpStagedYield (D2, retired with it). 0.3.72: a semaphore signal wakes its thread itself each time
    // again (darwin::set_wake_chain(false)).
    static constexpr uint32_t kExpOldWakes = 0x2000u;
    // 0.1.272: [[buffer(0..7)]] constant buffers read as push-descriptor UBOs, Qualcomm proprietary driver only.
    // Qualcomm's driver only: constant buffers read through their device address, not push-descriptor UBOs
    // (VkContext::set_ubo_cbuffers_requested(false)). The bit was kExpQcomUboCbuffers (UBOs on) until 0.1.279; since
    // then UBOs are the default and the bit turns them off (A/B, RE Village G-buffer on the system driver, 0.2.64).
    static constexpr uint32_t kExpNoUboCbuffers = 0x4000u;
    // 0x8000 was kExpBcDecode until 0.1.282 (no launcher has saved it since the 2026-12-08 clean-up). 0.3.69:
    // CVDisplayLink ticks from its own timer again instead of on the panel's refreshes (frameworks::set_free_display_link).
    static constexpr uint32_t kExpFreeDisplayLink = 0x8000u;
    // 0x100000 was kExpNoRobustImage until 0.3.74 (no launcher has saved it since the 2026-12-08 clean-up). 0.3.75:
    // Unity keeps the draw order it uses on an Apple GPU (runtime/engines/unity/unity_player.cpp).
    static constexpr uint32_t kExpAppleDrawOrder = 0x100000u;
    static constexpr uint32_t kExpRam8Gb = 0x200000u;          // 8 GB phone: GPU memory balloon + 8 GB budgets
    static constexpr uint32_t kExpSyncFullBlit = 0x400000u;    // MetalDebugOptions sync_test: full barriers at blits + render pass begin
    static constexpr uint32_t kExpZeroNewTextures = 0x800000u; // every new color texture cleared (clear_new_textures)
    // 0.1.76, texture garbage hunt (Lies of P / Stray): launcher Debug switches.
    // 0x1000000 was kExpTopMipOnly until 2026-12-08 (no launcher has saved it since). 0.3.72: Shared / Managed MTLBuffers
    // in write-combined memory instead of cached, IO-coherent memory (MetalDebugOptions::uncached_buffers).
    static constexpr uint32_t kExpUncachedBuffers = 0x1000000u;
    // 0x2000000 was kExpBlackCubes until 0.3.74. 0.3.75: every pixel shader's float maths may run in 16 bits where the
    // driver likes (gfx::metal::set_relaxed_precision).
    static constexpr uint32_t kExpRelaxedMath = 0x2000000u;
    static constexpr uint32_t kExpBarriersAll = 0x4000000u;    // sync_test: full barriers at all four sites (dispatches too)
    // 0x8000000 was kExpSlotQuarantine until 0.3.74 (its marker file stays). 0.3.75: the CPU profiler (cpu_profiler.hpp).
    static constexpr uint32_t kExpCpuProfile = 0x8000000u;
    // 0x10000000 was kExpObjcLifecycle (guest -dealloc / .cxx_* + UE frame pools) until 0.3.74. 0.3.91: a game that brings
    // MoltenVK draws through it (Vulkan -> Metal -> Vulkan) and not straight with the phone's driver (mvk_direct.hpp).
    static constexpr uint32_t kExpGameMoltenVk = 0x10000000u;
    // Adreno 830 DEVICE_LOST hunt (from CyPort 0.1.296-0.1.297): launcher Debug switches.
    static constexpr uint32_t kExpRobustBuffer = 0x20000000u;  // VkContext::set_robust_buffer_on(true)
    static constexpr uint32_t kExpDrawBounds = 0x40000000u;    // MetalDebugOptions::draw_bounds_check
    static constexpr uint32_t kExpCpuCountShift = 16u;       // bits 16-19: darwin::set_reported_cpu_count, 0 = system
    static constexpr uint32_t kExpCpuCountMask = 0xFu << kExpCpuCountShift;
    static constexpr uint32_t exp_cpu_count(uint32_t flags) { return (flags & kExpCpuCountMask) >> kExpCpuCountShift; }
    // 2026-12-08: MTLDevice supportsFamily: Apple8 / Apple9 = yes while ray query is on (was the marker file
    // machlator_rt_family; Control's ray tracing menu).
    static constexpr uint32_t kExpRtGpuFamily = 0x80000000u;   // gfx::metal::set_rt_gpu_family(true)
    // What the launcher's Debug tab still offers (2026-12-08 clean-up, the user's request): the old-code-path A/B
    // switches (kAbLegacy*), the thread policy experiments, robustImageAccess off, the object life cycle test and the
    // texture garbage hunt switches (black cubes, slot quarantine; top mip is gone) are retired. Bits of retired switches that
    // an older launcher saved are dropped here (jni_bridge), so they cannot stay on unseen.
    static constexpr uint32_t kAbKnown = kExpRam8Gb | kExpCpuCountMask | kExpSyncFullBlit | kExpZeroNewTextures |
                                         kExpBarriersAll | kExpRobustBuffer | kExpDrawBounds | kExpRtGpuFamily |
                                         kExpNoUboCbuffers | kExpFreeDisplayLink | kExpOldThreadPlacement |
                                         kExpOldWakes | kExpUncachedBuffers | kExpAppleDrawOrder | kExpRelaxedMath |
                                         kExpCpuProfile | kExpGameMoltenVk | kExpParallelInline | kExpHeapTextures;
    uint32_t ab_flags = 0;
};

// Launches a macOS ARM64 game (Mach-O) inside the runtime, with the game profile cfg.profile_id names when there is
// one. Installs crash signal handlers that dump registers and a Mach-O backtrace to the log file. Returns the game's
// main() result, or 1 when it could not be started.
int run_game(const RunnerConfig& cfg);

// The runtime's crash report for a fatal signal (registers, guest call chain, memory at the registers, file IO,
// pipelines in flight), written to the log. `follow_up` is the sentence the report ends with - the guest's crash
// handler still runs after it (MACHLATOR_TRACE_SIGNALS=1) or did not return (the watchdog); nullptr = the runtime's
// own handler, whose signal goes on to the system's. Async-signal-safe; `info_raw`/`uctx_raw` are the siginfo_t* /
// ucontext_t* the handler got.
void report_fault(int sig, void* info_raw, void* uctx_raw, const char* follow_up);

// The overlay's "HDR output" switch while the game runs (RunnerConfig::hdr_output is the value at start). On: an HDR10
// swapchain when the phone can show it and the game asks for HDR (the game may only ask after it is told the screen's
// EDR headroom again, e.g. in its own HDR menu); off: NSScreen EDR 1.0, the swapchain goes back to SDR and a PQ frame
// is tone-mapped. Logged.
void set_hdr_output_setting(bool on);

// Arguments the launcher adds after machlator_game_args.txt for the next run_game: what the game's store gives a game
// it starts (Epic: -AUTH_PASSWORD=<one-time code> -AUTH_TYPE=exchangecode -epicapp=...). Taken once; logged with the
// values of -AUTH_PASSWORD hidden.
void set_store_args(std::vector<std::string> args);

// The player's own arguments (the launcher's "Launch options"): right after the executable, before the launch script's
// and the store's; also for a program the game starts in its place (exec). Each one is logged.
void set_player_args(std::vector<std::string> args);

// The launcher's part of "start this app once the game has ended" (spawn_prepare in game_runner.cpp): called with the
// request file (<log folder>/machlator_relaunch) when the game process ends after the game asked for another app.
// nullptr = none.
void set_relaunch_sink(void (*sink)(const char* request_file));

// Request to run a non-.app ARM64 Mach-O helper/program (such as bin/java) in a separate Android process (:probe)
// while the parent game process stays alive.
struct ChildSpawnRequest {
    int virtual_pid = 0;
    std::string exe_path;
    std::vector<std::string> argv;
    std::vector<std::string> envp;
    std::string cwd;
    std::string game_root;
    std::string data_dir;
    std::string log_path;
    // Host descriptor numbers for the child's stdin/stdout/stderr, captured from fork-child dup2 actions.
    int stdin_fd = 0;
    int stdout_fd = 1;
    int stderr_fd = 2;
    std::string vk_driver_dir;
    std::string vk_driver_lib;
    bool no_vulkan = true;
};
using ChildSpawnSinkFn = bool (*)(const ChildSpawnRequest& req);
using ChildKillSinkFn = bool (*)(int virtual_pid, int darwin_sig);
void set_child_spawn_sink(ChildSpawnSinkFn sink);
void set_child_kill_sink(ChildKillSinkFn sink);
// Called from Android IPC watcher when the child process exits, crashes, or times out.
void notify_child_exit(int virtual_pid, int exit_code, int term_signal);
// Called when the game ends the process (exit() and the ways that lead to it), before the runtime's own end: the Linux
// host keeps the game's home in Steam Cloud from here. Not called when run_game returns; the host handles that itself.
void set_game_end_hook(void (*hook)());

// What the bundle's launch script (launcher.sh / Launch.sh) asks for, read by the launcher as data (never run): its
// arguments (before the store's), environment variables and working folder ("" = the game root). Next start only.
void set_launch_script(std::vector<std::string> args, std::vector<std::pair<std::string, std::string>> env,
                       std::string cwd);

// Environment variables the player typed in the game's launch options or debug settings (the runtime's MACHLATOR_* switches, the
// driver's): set at the start of the next run_game after the launch script's (so they win), before the graphics driver
// loads, each one logged. TU_DEBUG / TU_AUTOTUNE_ALGO / IR3_SHADER_DEBUG chosen in their own fields still replace these.
void set_user_env(std::vector<std::pair<std::string, std::string>> env);

}  // namespace machlator::game
