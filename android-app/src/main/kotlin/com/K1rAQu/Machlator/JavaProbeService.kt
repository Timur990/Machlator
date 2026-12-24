package com.K1rAQu.Machlator

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * Stage-1 probe and limited standalone child runner in its own Android process (":probe").
 *
 * Modes:
 *  - Manual probe (`start`): runs `bin/java -version` (preferring a validated imported ARM64 JRE if passed via
 *    [EXTRA_JRE_FOLDER]) and writes stdout/stderr + exit code to [EXTRA_LOG_PATH].
 *  - Child spawn (`startChild`, [ACTION_SPAWN_CHILD]): launched by `:game` for standalone non-.app ARM64 Mach-O
 *    executables (such as `bin/java`). Connects back over an abstract [LocalSocket] so the parent receives real
 *    exit code / crash EOF / BUSY status and can send KILL requests. Runs with `noVulkan = true` by default so
 *    no second Vulkan context is opened alongside `:game`.
 *
 * Note: `:probe` is a single Android process, so at most one child runs concurrently in this prototype.
 */
class JavaProbeService : Service() {
    companion object {
        private const val TAG = "MLR_PROBE"
        const val ACTION_SPAWN_CHILD = "com.K1rAQu.Machlator.action.SPAWN_CHILD"
        const val ACTION_KILL_CHILD = "com.K1rAQu.Machlator.action.KILL_CHILD"

        const val EXTRA_GAME_ROOT = "probe_game_root"
        const val EXTRA_DATA_DIR = "probe_data_dir"
        const val EXTRA_LOG_PATH = "probe_log_path"
        const val EXTRA_EXE_PATH = "probe_exe_path"
        const val EXTRA_ARGV = "probe_argv"
        const val EXTRA_ENV = "probe_env"
        const val EXTRA_CWD = "probe_cwd"
        const val EXTRA_DRIVER_DIR = "probe_driver_dir"
        const val EXTRA_DRIVER_LIB = "probe_driver_lib"
        /** Extra string: path to imported macOS aarch64 JRE folder (containing bin/java + lib/). */
        const val EXTRA_JRE_FOLDER = "jre_folder"
        const val EXTRA_CHILD_PID = "child_virtual_pid"
        const val EXTRA_IPC_SOCKET = "child_ipc_socket"
        const val EXTRA_NO_VULKAN = "probe_no_vulkan"
        const val EXTRA_KILL_SIG = "child_kill_sig"

        fun start(
            ctx: Context,
            gameRoot: String,
            dataDir: String,
            logPath: String,
            exePath: String,
            argv: Array<String>,
            env: Array<String>,
            cwd: String,
            driverDir: String,
            driverLib: String,
            jreFolder: String? = null,
            noVulkan: Boolean = false,
        ) {
            val intent = Intent(ctx, JavaProbeService::class.java)
                .putExtra(EXTRA_GAME_ROOT, gameRoot)
                .putExtra(EXTRA_DATA_DIR, dataDir)
                .putExtra(EXTRA_LOG_PATH, logPath)
                .putExtra(EXTRA_EXE_PATH, exePath)
                .putExtra(EXTRA_ARGV, argv)
                .putExtra(EXTRA_ENV, env)
                .putExtra(EXTRA_CWD, cwd)
                .putExtra(EXTRA_DRIVER_DIR, driverDir)
                .putExtra(EXTRA_DRIVER_LIB, driverLib)
                .putExtra(EXTRA_NO_VULKAN, noVulkan)
            if (!jreFolder.isNullOrEmpty()) {
                intent.putExtra(EXTRA_JRE_FOLDER, jreFolder)
            }
            ctx.startService(intent)
        }

        fun startChild(
            ctx: Context,
            virtualPid: Int,
            ipcSocketName: String,
            gameRoot: String,
            dataDir: String,
            logPath: String,
            exePath: String,
            argv: Array<String>,
            env: Array<String>,
            cwd: String,
            driverDir: String,
            driverLib: String,
            noVulkan: Boolean = true,
            jreFolder: String? = null,
        ) {
            val intent = Intent(ctx, JavaProbeService::class.java)
                .setAction(ACTION_SPAWN_CHILD)
                .putExtra(EXTRA_CHILD_PID, virtualPid)
                .putExtra(EXTRA_IPC_SOCKET, ipcSocketName)
                .putExtra(EXTRA_GAME_ROOT, gameRoot)
                .putExtra(EXTRA_DATA_DIR, dataDir)
                .putExtra(EXTRA_LOG_PATH, logPath)
                .putExtra(EXTRA_EXE_PATH, exePath)
                .putExtra(EXTRA_ARGV, argv)
                .putExtra(EXTRA_ENV, env)
                .putExtra(EXTRA_CWD, cwd)
                .putExtra(EXTRA_DRIVER_DIR, driverDir)
                .putExtra(EXTRA_DRIVER_LIB, driverLib)
                .putExtra(EXTRA_NO_VULKAN, noVulkan)
            if (!jreFolder.isNullOrEmpty()) intent.putExtra(EXTRA_JRE_FOLDER, jreFolder)
            ctx.startService(intent)
        }

        fun killChild(ctx: Context, virtualPid: Int, darwinSig: Int) {
            val intent = Intent(ctx, JavaProbeService::class.java)
                .setAction(ACTION_KILL_CHILD)
                .putExtra(EXTRA_CHILD_PID, virtualPid)
                .putExtra(EXTRA_KILL_SIG, darwinSig)
            ctx.startService(intent)
        }
    }

    @Volatile private var running = false
    @Volatile private var activeChildPid = 0

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "SERVICE_CREATED pid=${android.os.Process.myPid()}")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action.orEmpty()
        Log.i(TAG, "SERVICE_START action=$action startId=$startId pid=${android.os.Process.myPid()}")
        if (action == ACTION_KILL_CHILD) {
            val targetPid = intent?.getIntExtra(EXTRA_CHILD_PID, 0) ?: 0
            val sig = intent?.getIntExtra(EXTRA_KILL_SIG, 15) ?: 15
            if (running && targetPid == activeChildPid) {
                Log.w(TAG, "ACTION_KILL_CHILD received for virtualPid=$targetPid sig=$sig; terminating :probe process")
                android.os.Process.killProcess(android.os.Process.myPid())
            }
            return START_NOT_STICKY
        }

        val isChildMode = (action == ACTION_SPAWN_CHILD)
        val childPid = intent?.getIntExtra(EXTRA_CHILD_PID, 0) ?: 0
        val ipcSocketName = intent?.getStringExtra(EXTRA_IPC_SOCKET).orEmpty()

        if (running) {
            if (isChildMode && ipcSocketName.isNotEmpty()) {
                Thread({
                    runCatching {
                        LocalSocket().use { sock ->
                            sock.connect(LocalSocketAddress(ipcSocketName, LocalSocketAddress.Namespace.ABSTRACT))
                            sock.outputStream.write("BUSY\n".toByteArray(Charsets.UTF_8))
                            sock.outputStream.flush()
                        }
                    }
                }, "JavaProbeBusy").start()
            }
            return START_NOT_STICKY
        }

        val gameRoot = intent?.getStringExtra(EXTRA_GAME_ROOT).orEmpty()
        val dataDir = intent?.getStringExtra(EXTRA_DATA_DIR).orEmpty()
        val logPath = intent?.getStringExtra(EXTRA_LOG_PATH).orEmpty()
        val exePath = intent?.getStringExtra(EXTRA_EXE_PATH).orEmpty()
        val argv = intent?.getStringArrayExtra(EXTRA_ARGV) ?: arrayOf("-version")
        val env = intent?.getStringArrayExtra(EXTRA_ENV) ?: emptyArray()
        val cwd = intent?.getStringExtra(EXTRA_CWD).orEmpty()
        val driverDir = intent?.getStringExtra(EXTRA_DRIVER_DIR).orEmpty()
        val driverLib = intent?.getStringExtra(EXTRA_DRIVER_LIB).orEmpty()
        val noVulkan = intent?.getBooleanExtra(EXTRA_NO_VULKAN, isChildMode) ?: isChildMode
        if (logPath.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val jreFolderPath = intent?.getStringExtra(EXTRA_JRE_FOLDER)
        val jreFolder: File? = if (!jreFolderPath.isNullOrEmpty()) File(jreFolderPath) else null

        running = true
        activeChildPid = childPid
        Thread({
            var code = -1
            var failure: Throwable? = null
            var ipcSock: LocalSocket? = null
            try {
                if (isChildMode && ipcSocketName.isNotEmpty()) {
                    ipcSock = LocalSocket().also { sock ->
                        sock.connect(LocalSocketAddress(ipcSocketName, LocalSocketAddress.Namespace.ABSTRACT))
                    }
                    // SCM_RIGHTS descriptors belong to the recvmsg that receives the first byte.
                    // Fetch them immediately, before another InputStream read can replace that ancillary data.
                    val ipcInput = ipcSock.inputStream
                    val firstByte = ipcInput.read()
                    if (firstByte < 0) throw java.io.EOFException("Child IPC closed before stdio preamble")
                    val received = ipcSock.ancillaryFileDescriptors
                    val marker = StringBuilder().append(firstByte.toChar())
                    while (marker.length < 32 && marker[marker.length - 1] != '\n') {
                        val b = ipcInput.read()
                        if (b < 0) break
                        marker.append(b.toChar())
                    }
                    val preamble = marker.toString().trimEnd('\n', '\r')
                    if (preamble == "STDIO") {
                        val fds = received
                            ?: throw IllegalStateException("STDIO record had no passed file descriptors")
                        if (fds.size < 3) throw IllegalStateException("STDIO expected 3 descriptors, got ${fds.size}")
                        try {
                            android.system.Os.dup2(fds[0], 0)
                            android.system.Os.dup2(fds[1], 1)
                            android.system.Os.dup2(fds[2], 2)
                            append(logPath, "stdio: inherited stdin/stdout/stderr via LocalSocket SCM_RIGHTS")
                        } finally {
                            fds.forEach { runCatching { android.system.Os.close(it) } }
                        }
                    } else if (preamble == "STDIO_NONE") {
                        received?.forEach { runCatching { android.system.Os.close(it) } }
                        append(logPath, "stdio: descriptor transfer unavailable; using service defaults")
                    } else {
                        received?.forEach { runCatching { android.system.Os.close(it) } }
                        throw IllegalStateException("Unexpected child IPC preamble: $preamble")
                    }

                    // Acknowledge only after the service connected and stdio descriptors were installed.
                    ipcSock.outputStream.write("READY\n".toByteArray(Charsets.UTF_8))
                    ipcSock.outputStream.flush()
                    append(logPath, "ipc: READY sent after stdio setup")
                    Log.i(TAG, "CHILD_READY virtualPid=$childPid")

                    val cmdSock = ipcSock
                    Thread({
                        runCatching {
                            val reader = cmdSock.inputStream.bufferedReader(Charsets.UTF_8)
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.startsWith("KILL ")) {
                                    Log.w(TAG, "IPC KILL received for virtualPid=$childPid: $line")
                                    append(logPath, "received IPC $line -> terminating :probe")
                                    android.os.Process.killProcess(android.os.Process.myPid())
                                }
                            }
                        }
                    }, "JavaProbeIpc").apply { isDaemon = true }.start()
                }

                append(logPath, "start: mode=${if (isChildMode) "child" else "probe"} virtualPid=$childPid " +
                    "pid=${android.os.Process.myPid()} exe=$exePath argv=${argv.joinToString(" ")} " +
                    "cwd=$cwd noVulkan=$noVulkan jreFolder=${jreFolder?.absolutePath ?: "(none)"} " +
                    "driver=${if (driverLib.isEmpty()) "system" else "$driverDir/$driverLib"} " +
                    "env=${env.joinToString(" ")}")

                var targetExe = exePath
                var targetArgs = argv
                var targetCwd = cwd
                var shouldRun = true
                var dyldLibPath: String? = null

                // Redirect Cristalix's standalone "java" child to the validated imported ARM64 JRE.
                // Keep the original executable for every other child process.
                if (jreFolder != null && File(exePath).name == "java") {
                    val validation = ImportJre.validateJreFolder(jreFolder)
                    if (validation.valid) {
                        val javaPath = File(jreFolder, "bin/java")
                        targetExe = javaPath.absolutePath
                        targetArgs = if (argv.isEmpty()) arrayOf("-version") else argv
                        targetCwd = cwd.ifEmpty { File(jreFolder, "bin").absolutePath }
                        dyldLibPath = listOf(
                            File(jreFolder, "lib"),
                            File(jreFolder, "lib/server")
                        ).filter { it.isDirectory }
                            .joinToString(":") { it.absolutePath }
                        val ver = validation.javaVersion ?: "unknown"
                        val msg = "using imported aarch64 JRE: $jreFolder (version=$ver, jvm=${validation.jvmLibPath}, jli=${validation.jliLibPath ?: "missing"})"
                        Log.i(TAG, msg)
                        append(logPath, msg)
                    } else {
                        val msg = "ERROR: imported JRE at $jreFolder failed validation: ${validation.reason}"
                        Log.e(TAG, msg)
                        append(logPath, msg)
                        shouldRun = false
                    }
                } else {
                    val arch = if (exePath.isNotEmpty()) ImportJre.parseMachOFile(File(exePath)) else "missing"
                    val msg = "target executable: $exePath (arch=$arch)"
                    Log.i(TAG, msg)
                    append(logPath, msg)
                    if (isChildMode && arch != "arm64") {
                        val err = "ERROR: refusing to run non-ARM64 child binary ($arch): $exePath"
                        Log.e(TAG, err)
                        append(logPath, err)
                        code = 86  // Darwin EBADARCH
                        shouldRun = false
                    }
                }

                if (shouldRun) {
                    // Cristalix's launcher main is supplied by the runtime's launcher.jar, not the default "." classpath.
                    // Add it only when present and only when the caller did not provide an explicit class path.
                    val launcherMainIndex = targetArgs.indexOf("java.lang.launcher.LauncherMain")
                    if (launcherMainIndex >= 0) {
                        val hasExplicitClassPath = targetArgs.take(launcherMainIndex).any {
                            it == "-cp" || it == "-classpath" || it == "--class-path"
                        }
                        val runtimeHome = File(targetExe).parentFile?.parentFile
                        val launcherJar = runtimeHome?.let { File(it, "lib/launcher.jar") }
                        if (!hasExplicitClassPath && launcherJar?.isFile == true) {
                            val argsWithLauncher = targetArgs.toMutableList()
                            argsWithLauncher.add(launcherMainIndex, "-cp")
                            argsWithLauncher.add(launcherMainIndex + 1, launcherJar.absolutePath)
                            targetArgs = argsWithLauncher.toTypedArray()
                            append(logPath, "launch: added Cristalix launcher classpath: ${launcherJar.absolutePath}")
                        } else if (!hasExplicitClassPath) {
                            append(logPath, "launch: launcher.jar not found at ${launcherJar?.absolutePath ?: "(runtime path unavailable)"}")
                        }
                    }

                    // Add DYLD_LIBRARY_PATH for the JRE's lib/ directory so dyld can find libjvm.dylib and libjli.dylib
                    val envWithDyldLib = if (dyldLibPath != null)
                        env + ("DYLD_LIBRARY_PATH=$dyldLibPath")
                    else
                        env
                    append(logPath, "launch: targetExe=$targetExe targetArgs=${targetArgs.joinToString(" ")} targetCwd=$targetCwd noVulkan=$noVulkan")
                    MachlatorJni.nativeSetNextNoVulkan(noVulkan)
                    MachlatorJni.nativeSetLaunchScript(targetArgs, envWithDyldLib, targetCwd)
                    code = MachlatorJni.nativeRunGame(
                        null, 1920, 1080, gameRoot, dataDir, logPath,
                        0, false, false, false,
                        driverDir, driverLib, "", 0, 0, false,
                        "", "", "", 0, 50, false, 60f,
                        0, false, "", "", targetExe, "",
                    )
                }
            } catch (t: Throwable) {
                failure = t
                Log.e(TAG, "Probe/child failed: ${t.message}", t)
                if (logPath.isNotEmpty()) append(logPath, "EXCEPTION ${t.javaClass.name}: ${t.message}")
            } finally {
                val err = failure
                append(logPath, if (err != null) {
                    "nativeRunGame threw ${err.javaClass.name}: ${err.message}"
                } else {
                    "nativeRunGame returned $code (program exit code; 0 = success)"
                })
                if (ipcSock != null) {
                    runCatching {
                        ipcSock.outputStream.write("EXIT $code\n".toByteArray(Charsets.UTF_8))
                        ipcSock.outputStream.flush()
                    }
                    runCatching { ipcSock.close() }
                }
                activeChildPid = 0
                running = false
                stopSelf(startId)
            }
        }, "JavaProbe").start()
        return START_NOT_STICKY
    }

    private fun append(logPath: String, line: String) {
        runCatching {
            val f = File(logPath)
            f.parentFile?.mkdirs()
            FileOutputStream(f, true).use { it.write(("[probe] $line\n").toByteArray(Charsets.UTF_8)) }
        }
    }
}
