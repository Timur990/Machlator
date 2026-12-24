package com.K1rAQu.Machlator

import android.content.Context
import android.view.Surface

object MachlatorJni {
    init {
        System.loadLibrary("machlator")
    }

    // --- The game's controller rumble (runtime/frameworks/core_haptics.cpp -> Rumble.kt) ---

    /** Called by the runtime's haptics mixer thread: each handle's motor 0..255 for durationMs, both 0 = stop. */
    @JvmStatic
    fun vibrate(left: Int, right: Int, durationMs: Int) = Rumble.play(left, right, durationMs)

    // Whether anything can vibrate (Rumble): the runtime's CoreHaptics sink is set only then.
    @JvmStatic
    external fun nativeSetVibrator(present: Boolean)

    // --- Links the game asks the system to open (-[NSWorkspace openURL:]) ---

    @Volatile private var urlContext: Context? = null

    /**
     * Before nativeRunGame: an http / https link the game opens goes to the phone's browser (the sign-in page of the
     * game's online service, its store or support page). The game moves to the background meanwhile, like any app.
     */
    fun attachUrlOpener(context: Context) {
        urlContext = context.applicationContext
        nativeSetUrlOpener(true)
    }

    /** Called by the runtime on a game thread. True: the system took the link. */
    @JvmStatic
    fun openUrl(url: String): Boolean {
        val ctx = urlContext ?: return false
        val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return false
        if (uri.scheme != "https" && uri.scheme != "http") return false
        // On the main thread (0.2.34 started it on the game's thread and the start failed; the reason was not logged).
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.CountDownLatch(1)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                ctx.startActivity(
                    android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                        .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                ok.set(true)
            } catch (e: RuntimeException) {
                android.util.Log.w("MLR_FW", "openUrl: the browser was not started: $e")  // no browser, or refused
            } finally {
                done.countDown()
            }
        }
        done.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok.get()
    }

    @JvmStatic
    external fun nativeSetUrlOpener(present: Boolean)

    // --- A window of AppKit controls the game shows before its picture (UiForms) ---

    /** Called by the runtime on the game's main thread: the form as JSON, "" when none is on screen. */
    @JvmStatic
    fun uiForm(json: String) = UiForms.uiForm(json)

    @JvmStatic
    external fun nativeSetUiFormSink(present: Boolean)

    /** What the player did in the form: see UiForms for the kinds. */
    @JvmStatic
    external fun nativeUiFormEvent(id: Int, kind: Int, text: String, number: Double)

    // --- NSOpenPanel: the system's own picker (FilePanels) ---

    /** Called by the runtime on the thread that shows the panel. True: an answer will come (nativeFilePanelAnswer). */
    @JvmStatic
    fun openPanel(id: Int, files: Boolean, folders: Boolean, multiple: Boolean, text: ByteArray, start: ByteArray): Boolean =
        FilePanels.open(id, files, folders, multiple, String(text), String(start))

    @JvmStatic
    external fun nativeSetFilePanelSink(present: Boolean)

    /** What the player chose: the paths in UTF-8, each ended by a zero byte; none = cancelled. [note]: for the log. */
    @JvmStatic
    external fun nativeFilePanelAnswer(id: Int, paths: ByteArray, note: String)

    // --- NSAlert with a text field: a dialog of the phone (TextPrompts) ---

    /** Called by the runtime on the thread that shows the alert. [texts]: title, message, text, hint, the buttons, each ended by a zero byte. */
    @JvmStatic
    fun textPrompt(id: Int, secure: Boolean, texts: ByteArray): Boolean =
        TextPrompts.open(id, secure, String(texts).split('\u0000').dropLast(1))

    @JvmStatic
    external fun nativeSetTextPromptSink(present: Boolean)

    /** The button the player chose (its index among the alert's) and the text, in UTF-8. */
    @JvmStatic
    external fun nativeTextPromptAnswer(id: Int, button: Int, text: ByteArray)

    /** HostNet, while it reads an answer: how far the body has come ([handle]: the runtime's counter for the request). */
    @JvmStatic
    external fun nativeHttpProgress(handle: Long, received: Long, expected: Long)

    // --- Another app the game starts as it quits (posix_spawn / `open`: runtime spawn_prepare) ---

    @Volatile private var relaunchContext: Context? = null

    /** Before nativeRunGame: when the game ends after asking for another app, the launcher starts that app ([Relaunch]). */
    fun attachRelauncher(context: Context) {
        relaunchContext = context.applicationContext
        nativeSetRelaunchSink(true)
    }

    /** Called by the runtime on the thread that ends the game process, right before it ends. */
    @JvmStatic
    fun relaunch(requestFile: String) {
        val ctx = relaunchContext ?: return
        Relaunch.handOver(ctx, java.io.File(requestFile))
    }

    @JvmStatic
    external fun nativeSetRelaunchSink(present: Boolean)

    // --- Concurrent standalone ARM64 Mach-O child process (:probe, e.g. bin/java) ---

    @Volatile private var childContext: Context? = null
@Volatile private var childJreFolder: String? = null
    private val childSockets = java.util.concurrent.ConcurrentHashMap<Int, android.net.LocalSocket>()
    private const val CHILD_CONNECT_TIMEOUT_MS = 15_000

    /** Before nativeRunGame: enables spawning standalone non-.app ARM64 Mach-O children in :probe. */
    fun attachChildSpawner(context: Context, jreFolder: String? = null) {
        childContext = context.applicationContext
        childJreFolder = jreFolder
        nativeSetChildSpawnSink(true)
    }

    /** Called by the runtime when a non-.app ARM64 Mach-O child is spawned alongside the live game process. */
    @JvmStatic
    fun spawnChild(
        virtualPid: Int,
        exePath: String,
        argv: Array<String>,
        envp: Array<String>,
        cwd: String,
        gameRoot: String,
        dataDir: String,
        logPath: String,
        driverDir: String,
        driverLib: String,
        noVulkan: Boolean,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
    ): Boolean {
        val ctx = childContext ?: return false
        val socketName = "machlator_child_${android.os.Process.myPid()}_$virtualPid"
        val server = try {
            android.net.LocalServerSocket(socketName)
        } catch (e: Exception) {
            android.util.Log.e("MLR_CHILD", "LocalServerSocket($socketName) failed: $e")
            return false
        }

        // Start watcher thread before launching service so :probe can connect immediately.
        val watcherReady = java.util.concurrent.CountDownLatch(1)
        val childReady = java.util.concurrent.CountDownLatch(1)
        Thread({
            var conn: android.net.LocalSocket? = null
            var reported = false
            try {
                // Use accept with timeout via reflection-free approach: close server on timeout timer.
                val timer = java.util.Timer("mlr-child-timeout-$virtualPid", true)
                val connected = java.util.concurrent.atomic.AtomicBoolean(false)
                timer.schedule(object : java.util.TimerTask() {
                    override fun run() {
                        if (!connected.get()) {
                            runCatching { server.close() }
                        }
                    }
                }, CHILD_CONNECT_TIMEOUT_MS.toLong())

                watcherReady.countDown()
                conn = server.accept()
                connected.set(true)
                timer.cancel()

                // Pass the fork child's stdio pipe ends into :probe using Unix-domain SCM_RIGHTS.
                // The descriptor numbers themselves are process-local and must never be sent as integers alone.
                try {
                    val owned = intArrayOf(stdinFd, stdoutFd, stderrFd).map {
                        android.os.ParcelFileDescriptor.fromFd(it)
                    }
                    try {
                        conn.setFileDescriptorsForSend(owned.map { it.fileDescriptor }.toTypedArray())
                        conn.outputStream.write("STDIO\n".toByteArray(Charsets.UTF_8))
                        conn.outputStream.flush()
                        conn.setFileDescriptorsForSend(null)
                    } finally {
                        owned.forEach { runCatching { it.close() } }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("MLR_CHILD", "stdio FD transfer failed for pid=$virtualPid: $e")
                    conn.outputStream.write("STDIO_NONE\n".toByteArray(Charsets.UTF_8))
                    conn.outputStream.flush()
                }

                childSockets[virtualPid] = conn
                val reader = conn.inputStream.bufferedReader(Charsets.UTF_8)
                while (true) {
                    val line = reader.readLine() ?: break
                    when {
                        line == "READY" -> {
                            android.util.Log.i("MLR_CHILD", "Child service READY pid=$virtualPid")
                            childReady.countDown()
                        }
                        line.startsWith("EXIT ") -> {
                            val code = line.removePrefix("EXIT ").trim().toIntOrNull() ?: -1
                            nativeNotifyChildExit(virtualPid, code, 0)
                            reported = true
                            break
                        }
                        line.startsWith("BUSY") -> {
                            android.util.Log.w("MLR_CHILD", "Child service :probe is busy; pid=$virtualPid rejected")
                            nativeNotifyChildExit(virtualPid, 16 /* EBUSY */, 0)
                            reported = true
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.w("MLR_CHILD", "IPC watcher ended for pid=$virtualPid: $e")
            } finally {
                watcherReady.countDown()
                childReady.countDown()
                childSockets.remove(virtualPid)
                runCatching { conn?.close() }
                runCatching { server.close() }
                if (!reported) {
                    // Child crashed, was killed by Android OOM/SIGKILL, or timed out connecting -> wake waitpid().
                    nativeNotifyChildExit(virtualPid, -1, 9 /* SIGKILL */)
                }
            }
        }, "mlr-child-watch-$virtualPid").start()

        if (!watcherReady.await(1, java.util.concurrent.TimeUnit.SECONDS)) {
            android.util.Log.e("MLR_CHILD", "IPC watcher failed to become ready pid=$virtualPid")
            runCatching { server.close() }
            return false
        }

        return try {
            JavaProbeService.startChild(
                ctx = ctx,
                virtualPid = virtualPid,
                ipcSocketName = socketName,
                gameRoot = gameRoot,
                dataDir = dataDir,
                logPath = logPath,
                exePath = exePath,
                argv = argv,
                env = envp,
                cwd = cwd,
                driverDir = driverDir,
                driverLib = driverLib,
                noVulkan = noVulkan,
                jreFolder = childJreFolder,
            )
            if (!childReady.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                android.util.Log.e("MLR_CHILD", "Timed out waiting for :probe READY pid=$virtualPid")
                childSockets[virtualPid]?.let { sock ->
                    runCatching {
                        sock.outputStream.write("KILL 9\\n".toByteArray(Charsets.UTF_8))
                        sock.outputStream.flush()
                    }
                }
                return false
            }
            true
        } catch (e: Exception) {
            android.util.Log.e("MLR_CHILD", "Failed to start JavaProbeService for pid=$virtualPid: $e")
            runCatching { server.close() }
            false
        }
    }

    /** Sends a signal request to a running child process in :probe. */
    @JvmStatic
    fun killChild(virtualPid: Int, darwinSig: Int): Boolean {
        val sock = childSockets[virtualPid]
        android.util.Log.w("MLR_CHILD_KILL",
            "REQUEST pid=$virtualPid signal=$darwinSig socketPresent=${sock != null} thread=${Thread.currentThread().name}")
        android.util.Log.w("MLR_CHILD_KILL",
            "CALLER " + Throwable().stackTrace.take(15).joinToString(" <- "))

        if (sock != null) {
            val sent = runCatching {
                sock.outputStream.write("KILL $darwinSig\n".toByteArray(Charsets.UTF_8))
                sock.outputStream.flush()
                true
            }.onFailure {
                android.util.Log.e("MLR_CHILD_KILL", "SOCKET_SEND_FAILED pid=$virtualPid", it)
            }.getOrDefault(false)
            android.util.Log.w("MLR_CHILD_KILL", "SOCKET_SEND_RESULT pid=$virtualPid sent=$sent")
            if (sent) return true
        }

        val ctx = childContext ?: run {
            android.util.Log.e("MLR_CHILD_KILL", "NO_CONTEXT pid=$virtualPid")
            return false
        }

        val result = runCatching {
            JavaProbeService.killChild(ctx, virtualPid, darwinSig)
            true
        }.onFailure {
            android.util.Log.e("MLR_CHILD_KILL", "FALLBACK_FAILED pid=$virtualPid", it)
        }.getOrDefault(false)

        android.util.Log.w("MLR_CHILD_KILL", "FALLBACK_RESULT pid=$virtualPid result=$result")
        return result
    }

    @JvmStatic
    external fun nativeSetNextNoVulkan(on: Boolean)

    @JvmStatic
    external fun nativeSetChildSpawnSink(present: Boolean)

    @JvmStatic
    external fun nativeNotifyChildExit(virtualPid: Int, exitCode: Int, termSignal: Int)

    /** The game screen's question about Steam Cloud saves that differ on both sides: 0 cloud, 1 phone, -1 none. */
    @Volatile private var cloudAsker: ((String) -> Int)? = null

    /** Before nativeRunGame: the runtime asks [asker] which saves to keep (steam_cloud.cpp). */
    fun attachCloudChoice(asker: (String) -> Int) {
        cloudAsker = asker
        nativeSetCloudChoiceSink(true)
    }

    /** Called by the runtime before the game's main(); waits for the player. See CloudChoiceInfo in steam_cloud.hpp. */
    @JvmStatic
    fun cloudChoice(line: String): Int = runCatching { cloudAsker?.invoke(line) ?: -1 }.getOrDefault(-1)

    @JvmStatic
    external fun nativeSetCloudChoiceSink(present: Boolean)

    /** The game screen's picture of an upload to Steam Cloud. */
    @Volatile private var cloudUploads: ((String) -> Unit)? = null

    /** Before nativeRunGame: the runtime tells [shows] how far an upload of the saves is (steam_cloud.hpp, CloudUploadSink). */
    fun attachCloudUpload(shows: (String) -> Unit) {
        cloudUploads = shows
        nativeSetCloudUploadSink(true)
    }

    /** Called by the runtime on the thread that uploads: before the game's main(), or as the game ends. */
    @JvmStatic
    fun cloudUpload(line: String) {
        runCatching { cloudUploads?.invoke(line) }
    }

    @JvmStatic
    external fun nativeSetCloudUploadSink(present: Boolean)

    /** The player quit: the saves go to Steam Cloud. [done]: the game said it is over (nativeQuitState). Blocks; off the UI thread. */
    @JvmStatic
    external fun nativeCloudUpload(done: Boolean)

    /** The player does not wait for the upload: what is not up yet goes at the next start. */
    @JvmStatic
    external fun nativeStopCloudUpload()

    // Before nativeRunGame: the game's NSURLConnection requests and SecTrust checks go to HostNet (Android's network
    // and the phone's trusted authorities). false = the game has no network (every request fails "not connected").
    @JvmStatic
    external fun nativeSetHostNet(on: Boolean)

    @JvmStatic
    external fun nativeRunGame(
        surface: Surface?,
        width: Int,
        height: Int,
        gameRoot: String,
        dataDir: String,
        logPath: String,
        alarmSeconds: Int,
        debugLog: Boolean,
        shaderDebug: Boolean,
        // Only build the recorded PSO library into the pipeline cache; the game is not started.
        psoWarmupOnly: Boolean,
        // Custom Vulkan driver: directory + HAL file name; empty lib = system driver.
        vkDriverDir: String,
        vkDriverLib: String,
        // Mesa Turnip TU_DEBUG value (comma-separated flags), empty = unset.
        tuDebug: String,
        // GPU Turbo mode: LiveSettings.TURBO_OFF / TURBO_MAX_CLOCK / TURBO_KEEP_AWAKE.
        gpuTurbo: Int,
        // Normal launch: what is compiled before the game starts, LiveSettings.START_*.
        startupBuild: Int,
        // GPU profiling, driver shader statistics and ir3 dumps in the log.
        perfDiagnostics: Boolean,

        // Turnip TU_AUTOTUNE_ALGO (sysmem vs GMEM per render pass), empty = driver default.
        tuAutotuneAlgo: String,
        // Mesa ir3 IR3_SHADER_DEBUG flags (e.g. "nopreamble"), empty = unset; non-empty uses its own pipeline cache.
        ir3ShaderDebug: String,
        // Frame generation: the player's own Lossless.dll for LSFG (copied into the app's data by the launcher), empty
        // = frame generation unavailable in this run. frameGen: 0 = off, 2 = x2, 3 = x3 (changeable in the game).
        lsfgDll: String,
        frameGen: Int,
        fgFlowPercent: Int,
        fgPerformance: Boolean,
        // Refresh rate of the display the game is shown on (frame generation paces its frames to it).
        displayHz: Float,
        // Debug tab switches (debug mode only; 0 = none): the EXP_* bits and the reported CPU count in
        // EXP_CPU_COUNT_SHIFT.
        abFlags: Int,
        // Forensic GPU breadcrumbs for DEVICE_LOST hunting, every run (Debug tab switch; slower).
        gpuBreadcrumbs: Boolean,
        // Game profile of the runtime (runtime/game/game_profile.hpp): its id or the game's CFBundleIdentifier;
        // empty = no profile, the game runs on the core alone.
        profileId: String,
        // The game's .app folder and its executable (Contents/MacOS/<CFBundleExecutable>), as the library found them.
        appBundleDir: String,
        exePath: String,
        // CFBundleIdentifier of the game (GameEntry.bundleId; the entry's key may carry a tag after it).
        bundleId: String,
    ): Int

    // --- Games run from a PC over the local network (runtime/vfs, tools/machlator_host.py; NetHosts.kt) ---
    // A paired PC is passed as address, port, client id and key (hex). Results that may fail are "ok\t..." or
    // "err\t<reason>" text; the reason starts with a code word ("unreachable:", "auth_failed:" ...; NetHosts.reason).
    // Every call but nativeSetNetGame / nativeGetNetStats / nativeNetSyncProgress / nativeNetPairCancel blocks: off the
    // UI thread.

    /** Before nativeRunGame: the game of this process lives on that PC. cacheLimitMb: 0 = automatic, else 1024..65536 (capped to the free space). */
    @JvmStatic
    external fun nativeSetNetGame(addr: String, port: Int, clientId: String, keyHex: String, rootName: String,
                                  remoteBase: String, gameDir: String, cacheLimitMb: Long): Boolean

    /** Full HUD: [bytes fetched, blocks hit, blocks missed, blocks prefetched, cache used, cache limit, errors]. */
    @JvmStatic
    external fun nativeGetNetStats(out: LongArray): Boolean

    /** "id\tname\taddr\tport\tversion" lines of the PCs that answered; [direct]: an address to ask as well ("" = none). */
    @JvmStatic
    external fun nativeNetDiscover(timeoutMs: Int, direct: String): String

    /** "ok\t<handle>\t<code>\t<host id>\t<host name>" or "err\t<reason>". */
    @JvmStatic
    external fun nativeNetPairBegin(addr: String, port: Int, phoneName: String): String

    /** Waits for the code to be confirmed on the PC: "ok\t<client id>\t<key hex>" or "err\t<reason>". */
    @JvmStatic
    external fun nativeNetPairFinish(handle: Int, timeoutMs: Int): String

    @JvmStatic
    external fun nativeNetPairCancel(handle: Int)

    /** "" when the PC answers, else the reason. */
    @JvmStatic
    external fun nativeNetCheck(addr: String, port: Int, clientId: String, keyHex: String): String

    /** "ok\n" + "root\t<name>" / "app\t<root>\t<path of the .app in it>" lines, or "err\t<reason>". */
    @JvmStatic
    external fun nativeNetBrowse(addr: String, port: Int, clientId: String, keyHex: String): String

    /** A small file of the PC (at most maxBytes), null when it cannot be read. */
    @JvmStatic
    external fun nativeNetReadFile(addr: String, port: Int, clientId: String, keyHex: String, rootName: String,
                                   rel: String, maxBytes: Int): ByteArray?

    /** Mirrors the game folder into <gameDir>/netcache/tree and fetches what the library reads: "" or the reason. */
    @JvmStatic
    external fun nativeNetSyncGame(addr: String, port: Int, clientId: String, keyHex: String, rootName: String,
                                   remoteBase: String, gameDir: String, appRel: String): String

    /** [bytes done, bytes total] of the running nativeNetSyncGame. */
    @JvmStatic
    external fun nativeNetSyncProgress(out: LongArray)

    /** The runtime's profile id for a bundle id (CFBundleIdentifier); "" when no profile is built in. */
    @JvmStatic
    external fun nativeProfileForBundle(bundleId: String): String

    /**
     * Bits of nativeRunGame's abFlags (the Debug tab); must match RunnerConfig::kExp* (runtime/game/game_runner.hpp).
     * The old-code-path A/B switches and the one-off experiments were retired on 2026-12-08 (their bits are free
     * but not reused, except 0x800 for EXP_PARALLEL_INLINE in 0.4.27; 0x20 carried the read-back pyramid "far" in 0.4.43 - 0.4.46, a larger GPU memory budget in 0.4.47 - 0.4.48, GPU occlusion culling off in 0.4.49 - 0.4.52 and "wait for the GPU at every commit" in 0.4.53 - 0.4.58, 0x40 "wait for the GPU when the game checks it" in 0.4.54 - 0.4.58, all gone; since 0.4.70 0x20 is EXP_HEAP_TEXTURES);
     * DEBUG_FLAGS_KNOWN masks a saved value to what the Debug tab still offers.
     */
    const val EXP_PARALLEL_INLINE = 0x800  // parallel render passes drawn without secondary command buffers (0.4.27)
    const val EXP_HEAP_TEXTURES = 0x20  // placement heap textures in the heap's own memory, uncompressed (0.4.70)
    const val EXP_OLD_THREAD_PLACEMENT = 0x1000  // threads on cores and clocks as before 0.3.72
    const val EXP_OLD_WAKES = 0x2000  // a semaphore signal wakes every sleeper itself, as before 0.3.72
    const val EXP_NO_UBO_CBUFFERS = 0x4000  // Qualcomm driver and Mali: constant buffers by address, no push-descriptor UBOs
    const val EXP_FREE_DISPLAY_LINK = 0x8000  // CVDisplayLink ticks from its own timer, not on the screen's refreshes
    const val EXP_UNCACHED_BUFFERS = 0x1000000  // Shared / Managed MTLBuffers in write-combined memory
    const val EXP_RELAXED_MATH = 0x2000000  // 16-bit float maths in every pixel shader where the runtime allows it
    const val EXP_CPU_PROFILE = 0x8000000  // which functions the CPU time goes to ("CPU profile" log lines)
    const val EXP_APPLE_DRAW_ORDER = 0x100000  // Unity: no sorting near to far, as on an Apple GPU (as before 0.3.75)
    const val EXP_RAM_8GB = 0x200000  // behave like an 8 GB phone (GPU memory balloon + 8 GB budgets)
    const val EXP_SYNC_FULL_BLIT = 0x400000  // full barrier after every blit / copy and at render pass begin
    const val EXP_ZERO_NEW_TEXTURES = 0x800000  // every new color texture cleared to zero
    const val EXP_BARRIERS_ALL = 0x4000000  // full barriers at render pass start / end, every dispatch and blit
    const val EXP_GAME_MOLTENVK = 0x10000000  // a game with MoltenVK in it draws through it and Metal, not straight
    const val EXP_ROBUST_BUFFER = 0x20000000  // Vulkan robustBufferAccess on
    const val EXP_DRAW_BOUNDS = 0x40000000  // CPU checks draws' vertex / index / indirect reads ("DRAW BOUNDS")
    const val EXP_RT_GPU_FAMILY = 0x80000000.toInt()  // supportsFamily Apple8 / Apple9 = yes while ray query is on
    const val EXP_CPU_COUNT_SHIFT = 16 // 4 bits: CPU count told to the game, 0 = the system's
    const val EXP_CPU_COUNT_MASK = 0xF shl EXP_CPU_COUNT_SHIFT
    const val DEBUG_FLAGS_KNOWN = EXP_RAM_8GB or EXP_SYNC_FULL_BLIT or EXP_ZERO_NEW_TEXTURES or EXP_BARRIERS_ALL or
        EXP_ROBUST_BUFFER or EXP_DRAW_BOUNDS or EXP_RT_GPU_FAMILY or EXP_CPU_COUNT_MASK or EXP_NO_UBO_CBUFFERS or
        EXP_FREE_DISPLAY_LINK or EXP_OLD_THREAD_PLACEMENT or EXP_OLD_WAKES or EXP_UNCACHED_BUFFERS or
        EXP_RELAXED_MATH or EXP_CPU_PROFILE or EXP_APPLE_DRAW_ORDER or EXP_GAME_MOLTENVK or EXP_PARALLEL_INLINE or
        EXP_HEAP_TEXTURES

    @JvmStatic
    external fun nativeGetPerfStats(outStats: LongArray)

    /**
     * Full-HUD "Pipelines" row. out (13): [0] graphics compiles running, [1] compute compiles running, [2] urgent queue,
     * [3] background queue, [4] done from the driver's cache, [5] compiled from scratch, [6] AIR->SPIR-V translations,
     * [7] waits of game threads, [8] their time in ns, [9] draws left out, [10] last compile time in 0.1 ms, [11] game
     * threads that stand still for a pipeline now, [12] of [3], what the start has left; all other counts since start. Returns the last pipeline compiled from scratch ("gfx name" / "cs name", empty before one).
     */
    @JvmStatic
    external fun nativeGetPipelineStats(out: LongArray): String

    @JvmStatic
    external fun nativeGetRecentLog(maxLines: Int): String

    /** Debug "Frame probe": the next frame is probed into the log (false = a probe is already pending). */
    @JvmStatic
    external fun nativeRequestFrameProbe(label: String, logDir: String): Boolean

    // On-screen controller state -> virtual GCController. buttons: VirtualGamepadButton bits;
    // sticks -1..1 with +y up; triggers 0..1.
    @JvmStatic
    external fun nativeSetGamepadState(buttons: Int, lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float)

    /** The player has a controller (a real one, or the layout on the screen is a gamepad): some games look once, at their start. */
    @JvmStatic
    external fun nativeSetControllerPresent(present: Boolean)

    /** The game reads controllers, as far as it has shown; a game that does not gets a mouse and keys from them (PadRouter). */
    @JvmStatic
    external fun nativeGameReadsControllers(): Boolean

    /**
     * Profile setting "The game's own controller support" (Path of Exile): its Mac program contains it and does not offer
     * it. Before nativeRunGame and while the game runs; false: this copy of the game does not allow it.
     */
    @JvmStatic
    external fun nativeSetGameGamepad(on: Boolean): Boolean

    /** Settings of the game's own page that its profile applies before the program runs ([GameGraphics.startVars]); before nativeRunGame. */
    @JvmStatic
    external fun nativeSetStartVars(vars: String)

    // Touch scheme -> the game's mouse and keyboard (AppKit events, docs/touch_controls.md).
    // Relative move in game view points, +dy = down (turns the camera while the game has locked the cursor).
    @JvmStatic
    external fun nativeMouseMove(dx: Float, dy: Float)

    // Cursor to a point of the game picture: 0..1, origin top-left.
    @JvmStatic
    external fun nativeMouseMoveTo(nx: Float, ny: Float)

    /**
     * The mouse mode's pointer at a point of the game picture (0..1, origin top-left) and how far the mouse itself went
     * ([dnx], [dny]: parts of the picture, + = right / down): at an edge the pointer stays and the mouse goes on.
     */
    @JvmStatic
    external fun nativeMousePointer(nx: Float, ny: Float, dnx: Float, dny: Float)

    /** Where the game itself put the free cursor since the last call (float bits: x high, y low), -1 = it did not. */
    @JvmStatic
    external fun nativeTakeCursorWarp(): Long

    // button: 0 left, 1 right, 2 middle, 3 and 4 the side buttons of a connected mouse.
    @JvmStatic
    external fun nativeMouseButton(button: Int, down: Boolean)

    // Wheel steps, +dy = scroll up.
    @JvmStatic
    external fun nativeMouseScroll(dx: Float, dy: Float)

    // macOS virtual key code (MacKeys); Shift / Control / Option are sent as modifier changes.
    @JvmStatic
    external fun nativeKey(macKeyCode: Int, down: Boolean)
    /**
     * A key of a connected keyboard (KeyboardMouse): [character] is what it types in the phone's layout for that keyboard
     * (a code point, 0 = the US layout's), [repeat] a "down" that comes because the key is held.
     */
    @JvmStatic
    external fun nativeHardwareKey(macKeyCode: Int, down: Boolean, character: Int, repeat: Boolean)
    /** Text from the Android keyboard (any script); the game gets one key press per character carrying it. */
    external fun nativeText(text: String)

    // 0 = unknown yet, 1 = cursor free (menus), 2 = cursor locked by the game (gameplay).
    @JvmStatic
    external fun nativeGetCursorMode(): Int

    /** The game hid the system pointer (it draws its own cursor, or wants none). */
    @JvmStatic
    external fun nativeIsCursorHidden(): Boolean

    /** The game's swapchain is HDR10 at the moment (the game turned HDR on and the platform accepted it). */
    @JvmStatic
    external fun nativeIsHdrOutput(): Boolean

    // Activity resumed / paused -> game window becomes / resigns key (the game mutes audio in background).
    @JvmStatic
    external fun nativeSetAppFocused(focused: Boolean)

    // Activity.onTrimMemory(level): the runtime gives back GPU memory it holds without using (returns at once).
    @JvmStatic
    external fun nativeTrimMemory(level: Int)

    // SurfaceView lifecycle while the game runs (app sent to background and back).
    @JvmStatic
    external fun nativeSurfaceLost()

    @JvmStatic
    external fun nativeSurfaceAvailable(surface: Surface)

    // The surface kept its window but got buffers of another size (widescreen switched in the game).
    @JvmStatic
    external fun nativeSurfaceResized(width: Int, height: Int)

    // --- In-game settings panel: changed while the game runs ---


    // What runs the game's MetalFX temporal upscaler: an id of MtlfxUpscaler. Before or while the game runs; the switch
    // restarts the upscaler's history.
    @JvmStatic
    external fun nativeSetMtlfxUpscaler(impl: Int)

    // The present-time spatial upscaler of a game without a MetalFX upscaler (LiveSettings.SPATIAL_*) and its sharpness
    // in percent. It runs while the game's frame is smaller than the surface (GameActivity gives the surface the
    // screen's own size while one is chosen). Before or while the game runs.
    @JvmStatic
    external fun nativeSetPresentUpscaler(mode: Int, sharpnessPct: Int)

    // What the last present really did. out (7): [0] what enlarged the frame (LiveSettings.SPATIAL_*), [1], [2] the game's
    // frame w, h (0 before the first one), [3], [4] its size in the surface, [5], [6] the size the game draws its 3D scene at
    // (0 when it cannot be told).
    @JvmStatic
    external fun nativeGetPictureState(out: IntArray)

    // FSR 4's network: path of the installed package ("" = none) and the benchmark mode (random weights, the picture
    // stays FSR 3.1's). Before or while the game runs.
    @JvmStatic
    external fun nativeSetFsr4(packagePath: String, benchmark: Boolean)

    // The folder with the files FSR 4 Lite needs for the NPU (NpuPacks) and the Hexagon version they are for, "" = none. Before the game starts.
    @JvmStatic
    external fun nativeSetNpuFiles(dir: String, arch: String)

    // FSR 4 Lite: out (3): [0] MtlfxUpscaler.LITE_*, [1] / [2] its GPU / NPU time in µs (0 = not measured yet). Returns why it
    // cannot run, or what the NPU does.
    @JvmStatic
    external fun nativeGetFsr4Lite(out: IntArray): String

    // Why FSR 4 last fell back to FSR 3.1 ("" while it runs or was not asked for).
    @JvmStatic
    external fun nativeGetFsr4Reason(): String

    // out (6 or 9 ints): [0] 1 = the game used the MetalFX temporal upscaler in the last 2 s, [1] implementation that ran
    // (0 the runtime's simple passes, else an id of MtlfxUpscaler), [2..5] its frame w, h -> output w, h; [6] FSR 4 state (0 not running,
    // 1 the network runs, 2 fell back to FSR 3.1), [7] the network's GPU time in µs (0 = not measured yet), [8] conv
    // path (0 calibrating, 1 dot, 2 plain) + 16 with the benchmark's random weights.
    @JvmStatic
    external fun nativeGetMtlfxState(out: IntArray)

    // Adreno GPU Turbo (KGSL): LiveSettings.TURBO_OFF / TURBO_MAX_CLOCK / TURBO_KEEP_AWAKE; false = the kernel refused
    // (what is in effect then: the log's MLR_TURBO lines).
    @JvmStatic
    external fun nativeSetGpuTurbo(mode: Int): Boolean

    // Memory the game is told the machine has, MiB; 0 = the device's real RAM. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetReportedMemoryMb(mb: Int)

    // Game setting "Disable Discord SDK": true = a bundled Discord Social SDK is replaced by the runtime's offline stub.
    // Before nativeRunGame.
    @JvmStatic
    external fun nativeSetDiscordStub(on: Boolean)

    // Game setting "Steam DRM-free": true = the offline Steam API shim pretends SteamAPI_Init succeeded, so games that
    // refuse to start without Steam can run offline. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetSteamDrmFree(on: Boolean)

    // Game setting "HDR output" (off by default): true = an HDR10 window when the game asks for HDR and the phone can
    // show it; false = the game is told the screen is SDR, its PQ frames are tone-mapped to SDR. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetHdrOutput(on: Boolean)

    // Game setting "Mac's network address" (games from the Mac App Store): the en0 address of the Mac the game was
    // downloaded on ("aa:bb:cc:dd:ee:ff"), which the game's receipt check needs; "" = none. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetMacAddress(address: String)

    // Unreal games: console variables of the game's settings ("name=value" lines, e.g. "r.Nanite=0"; "" = none), which
    // the runtime puts under [SystemSettings] of the game's saved Engine.ini at start. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetUeCvars(lines: String)

    // Debug switch "Split large indexed draws" (runtime/graphics/metal/indexed_draw_split.hpp): SPLIT_DRAWS_AUTO /
    // _OFF / _ON. Before nativeRunGame.
    @JvmStatic
    external fun nativeSetIndexedDrawSplit(mode: Int)
    const val SPLIT_DRAWS_AUTO = 0
    const val SPLIT_DRAWS_OFF = 1
    const val SPLIT_DRAWS_ON = 2

    // The screen the game sees gets another size while it runs (widescreen switched in the panel). The game is
    // notified like a macOS app whose window was resized; whether it follows is up to the game.
    @JvmStatic
    external fun nativeSetDisplaySize(width: Int, height: Int)

    // The screen recorder: every picture as it is shown (generated frames too) and the game's sound into the MP4 at [path].
    // [shortSide]: rows of the video, 0 = as on the screen. False: one is under way, or the game has no GPU device yet.
    @JvmStatic
    external fun nativeStartRecording(path: String, shortSide: Int, quality: Int, hevc: Boolean, microphone: Boolean): Boolean

    // Ends it; waits up to [waitMs] for the file to be complete.
    @JvmStatic
    external fun nativeStopRecording(waitMs: Int)

    // out (10): phase (0 idle, 1 starting, 2 recording, 3 saving), seconds, pictures copied, pictures left out, bytes, width,
    // height, microphone on, recordings ended so far, whether the last one left a file. Returns why the last one ended by
    // itself ("" = it was stopped).
    @JvmStatic
    external fun nativeRecordingState(out: LongArray): String

    // The HUD in the video from the next picture on: a direct buffer of [h] lines, [row] bytes each, premultiplied RGBA, at
    // ([x], [y]) of the upright video. Null = none. False: not taken (no recording runs).
    @JvmStatic
    external fun nativeSetRecordingHud(pixels: java.nio.ByteBuffer?, row: Int, x: Int, y: Int, w: Int, h: Int): Boolean

    // How the game's picture fills the surface when its shape is another one (a game that does not follow the screen's
    // size): ScreenShape.FILL_*. May be called before the game starts.
    @JvmStatic
    external fun nativeSetScreenFill(fill: Int)

    // Frame rate limit of the game: 0 = off, otherwise frames per second (5..240). May be called before the game starts.
    @JvmStatic
    external fun nativeSetFpsLimit(fps: Int)

    /** The refresh rate the game is told its screen has ([LiveSettings.toldScreenHz]); before [nativeRunGame]. */
    @JvmStatic
    external fun nativeSetGameScreenRate(hz: Float)

    /** Thermal guard (game settings, on by default); the marker machlator_no_thermal_guard turns it off as well. */
    external fun nativeSetThermalGuard(on: Boolean)
    /** Does the thermal guard hold the game to 30 fps now? */
    @JvmStatic
    external fun nativeThermalGuardHolds(): Boolean
    /** Shader compiling: 0 fast, 1 balanced, 2 quiet (LiveSettings.compileMode); before nativeRunGame. */
    @JvmStatic
    external fun nativeSetCompileMode(mode: Int)
    /** The hottest CPU sensor in degrees C (every 2 s): background compiles slow down by it. */
    @JvmStatic
    external fun nativeSetCpuTemp(celsius: Float)

    // Low latency without frame generation (the next frame starts only as early as the GPU can begin it). Before or
    // while the game runs.
    @JvmStatic
    external fun nativeSetLowLatency(on: Boolean)

    // Render pipelines are built in the background and the frame does not wait for them
    // (gfx::metal::set_render_pipelines_no_wait). Off: LiveSettings.waitForShaders. Before or while the game runs.
    @JvmStatic
    external fun nativeSetPipelinesNoWait(on: Boolean)

    // Arguments the game's store gives a game it starts (Epic's sign-in code ...), for the next nativeRunGame only.
    external fun nativeSetStoreArgs(args: Array<String>)

    /** The player's own arguments from the game's launch options (game::set_player_args), for the next nativeRunGame. */
    @JvmStatic
    external fun nativeSetPlayerArgs(args: Array<String>)

    /** The bundle's launch script as [LaunchScript] read it: arguments, "KEY=VALUE" variables, working folder ("" = none). */
    @JvmStatic
    external fun nativeSetLaunchScript(args: Array<String>, vars: Array<String>, cwd: String)

    /** The debug tab's environment variables, "NAME=value" each, for the next start (game::set_user_env). */
    @JvmStatic
    external fun nativeSetUserEnv(vars: Array<String>)

    // Presents stop waiting for the display's refresh (swapchain MAILBOX instead of FIFO): lifts the cap the game's
    // FSR 3 frame generation gets from vsync (half the refresh rate in game frames). Before or while the game runs.
    @JvmStatic
    external fun nativeSetPresentUnlocked(on: Boolean)

    // The game's own frame generation (its "MetalFX" Frame Generation setting): engine 0 = auto (motion vectors, else
    // camera), 1 = camera, 2 = motion vectors, 3 = LSFG on the frame without the interface, 4 = AMD FSR 3.1 (built in).
    // Every generator interpolates (the frame between the previous and the real one, shown before it). Before or while
    // the game runs.
    @JvmStatic
    external fun nativeSetGameFg(engine: Int)

    // Which generator made the game's recent generated frames ("" before the game's frame generation ran).
    @JvmStatic
    external fun nativeGetGameFgStatus(): String

    // ADPF performance hint session for the game's frame threads: 0 = off, 1 = on, 2 = on + prefer power efficiency.
    // Before or while the game runs.
    @JvmStatic
    external fun nativeSetAdpf(mode: Int)

    // What the runtime does before the first frame: out[0] = stage (1 warm-up shaders, 2 warm-up pipelines,
    // 3 loading the game, 4 the game starts, 5 particle effects built ahead, 6 the shaders and pipelines the game would
    // stand still for), out[1] = done, out[2] = total. In the order 6, 5, 1, 2, 3, 4.
    external fun nativeGetStartupProgress(out: IntArray)

    // Ends stages 1 and 2: what is being compiled is finished, the game starts, the rest is compiled while it runs. In
    // another stage, or a second time, the call does nothing.
    external fun nativeSkipStartupCompiling()

    // The game's config variables (GameGraphics). type: 1 bool, 2 int, 3 float; mode: 0 = the value itself,
    // 1 = the game's own value multiplied by `value`. Set / Get return false while the variable is not available.
    /** One line into the runtime's log file (results of on-screen measurements). */
    external fun nativeLogLine(text: String)
    external fun nativeGameVarsReady(): Boolean
    external fun nativeGameVarSet(group: String, name: String, type: Int, mode: Int, value: Float): Boolean
    external fun nativeGameVarReset(group: String, name: String): Boolean
    external fun nativeGameVarGet(group: String, name: String, type: Int, out: FloatArray): Boolean

    // Frame generation (LSFG; it needs a Lossless.dll at launch): multiplier 0 = off, 2 = x2, 3 = x3; LSFG's flow field
    // resolution in percent (25..100); the mode (performance or quality chain).
    @JvmStatic
    external fun nativeSetFrameGen(multiplier: Int, flowPercent: Int, performance: Boolean)

    // Which engine makes those frames: 0 = LSFG, 1 = AMD FSR 3.1 (built in, no Lossless.dll; it works while the game
    // runs its MetalFX upscaler, makes one frame per game frame and treats x3 as x2). Before the game starts (the
    // swapchain is then sized for it) or while it runs.
    @JvmStatic
    external fun nativeSetFrameGenEngine(engine: Int)

    // UI stabilization switches for built-in FSR 3.1 frame generation at present (toggled live from the in-game
    // overlay): Auto-HUDLess scene capture before the first UI Load pass, and where there is none, the interface found
    // in the finished frames and kept still.
    @JvmStatic
    external fun nativeSetFsrUiFix(hudless: Boolean, hudMask: Boolean)

    // FSR 3.1's options, before the run or during it: the upscaler's sharpness (0..100 of AMD's scale), its history
    // through the GPU's cubic filter (false: AMD's Lanczos reads), the generator's motion search at half the frame's size,
    // nine samples for each pixel as in AMD's shader instead of five.
    @JvmStatic
    external fun nativeSetFsr3Options(sharpnessPct: Int, deviceFilter: Boolean, halfFlow: Boolean, nineSamples: Boolean)

    // The display switched its refresh rate while the game runs (Hz): frame pacing follows it. Any time.
    @JvmStatic
    external fun nativeSetDisplayRate(hz: Float)

    // The screen's HDR capabilities (Display.getHdrCapabilities), before nativeRunGame: bit (type - 1) per supported
    // HDR type, luminances in nits. Logged for now; the game still sees an SDR screen.
    @JvmStatic
    external fun nativeSetDisplayHdr(types: Int, maxNits: Float, maxAvgNits: Float, minNits: Float)

    // One line for the panel: what frame generation is doing or why it is not running ("!" first = a failure).
    @JvmStatic
    external fun nativeGetFrameGenStatus(): String

    // What the player should be told about FSR 3.1 frame generation: FSR_HINT_* in GameActivity (0 = nothing).
    @JvmStatic
    external fun nativeGetFsrFgHint(): Int

    // CPU cores the game may run on (bit i = core i), applied to every thread of the process; threads created later
    // inherit it. Returns how many threads the kernel refused (0 = applied to all), -1 for an empty mask.
    @JvmStatic
    external fun nativeSetCpuAffinity(mask: Long): Int

    // The SoC's marketing name (SocNames.brand()): the log's device line and the CPU name the game reads. Before
    // nativeRunGame.
    @JvmStatic
    external fun nativeSetSocName(name: String)

    // The player quits: asks the game to end as Cmd+Q does (it may save first); nativeQuitState() is 2 when it has.
    @JvmStatic
    external fun nativeRequestQuit()
    @JvmStatic
    external fun nativeQuitState(): Int

    // Orderly exit: saves the pipeline cache (if it gained entries) and flushes the log. Blocks while the cache is
    // written; call it off the UI thread, then end the process.
    @JvmStatic
    external fun nativeShutdown()
}
