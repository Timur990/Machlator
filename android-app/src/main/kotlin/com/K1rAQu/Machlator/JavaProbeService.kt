package com.K1rAQu.Machlator

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import java.io.File
import java.io.FileOutputStream

/**
 * Stage-1 probe: runs a Mach-O program as the main program of its own Android process, through the same runtime
 * loader as a game (nativeRunGame with no window: Vulkan starts headless). Its stdout/stderr go to the log file,
 * and the program's return code is appended to the same log when nativeRunGame comes back.
 *
 * Kept in a process of its own (":probe") so the launcher's Qt process keeps running while the program starts, which
 * is what a Mac program does with fork/exec beside itself (the step after this probe).
 * <p>
 * If a macOS aarch64 JRE has been imported via the new "Import JRE" feature, this service will use it
 * instead of the bundled runtime java (which is x86_64 and would be rejected).
 */
class JavaProbeService : Service() {
    companion object {
        private const val TAG = "MLR_PROBE"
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

        fun start(ctx: Context, gameRoot: String, dataDir: String, logPath: String, exePath: String,
                  argv: Array<String>, env: Array<String>, cwd: String,
                  driverDir: String, driverLib: String) {
            ctx.startService(Intent(ctx, JavaProbeService::class.java)
                .putExtra(EXTRA_GAME_ROOT, gameRoot)
                .putExtra(EXTRA_DATA_DIR, dataDir)
                .putExtra(EXTRA_LOG_PATH, logPath)
                .putExtra(EXTRA_EXE_PATH, exePath)
                .putExtra(EXTRA_ARGV, argv)
                .putExtra(EXTRA_ENV, env)
                .putExtra(EXTRA_CWD, cwd)
                .putExtra(EXTRA_DRIVER_DIR, driverDir)
                .putExtra(EXTRA_DRIVER_LIB, driverLib))
        }

        /** Start import JRE activity. */
        fun startImportActivity(ctx: Activity) {
            ImportJre.startImportActivity(ctx)
        }
    }

    @Volatile private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        val gameRoot = intent?.getStringExtra(EXTRA_GAME_ROOT).orEmpty()
        val dataDir = intent?.getStringExtra(EXTRA_DATA_DIR).orEmpty()
        val logPath = intent?.getStringExtra(EXTRA_LOG_PATH).orEmpty()
        val exePath = intent?.getStringExtra(EXTRA_EXE_PATH).orEmpty()
        val argv = intent?.getStringArrayExtra(EXTRA_ARGV) ?: arrayOf("-version")
        val env = intent?.getStringArrayExtra(EXTRA_ENV) ?: emptyArray()
        val cwd = intent?.getStringExtra(EXTRA_CWD).orEmpty()
        val driverDir = intent?.getStringExtra(EXTRA_DRIVER_DIR).orEmpty()
        val driverLib = intent?.getStringExtra(EXTRA_DRIVER_LIB).orEmpty()
        if (logPath.isEmpty()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Check for imported JRE first
        val jreFolderPath = intent?.getStringExtra(ImportJre.EXTRA_JRE_FOLDER)
        val jreFolder: File? = if (jreFolderPath != null) File(jreFolderPath) else null

        running = true
        Thread({
            var code = -1
            var failure: Throwable? = null
            append(logPath, "start: pid=${android.os.Process.myPid()} exe=$exePath argv=${argv.joinToString(" ")} " +
                "cwd=$cwd driver=${if (driverLib.isEmpty()) "system" else "$driverDir/$driverLib"} " +
                "env=${env.joinToString(" ")}")

            try {
                // If imported JRE is available, set up the launch script to use it
                if (jreFolder != null && jreFolder.exists()) {
                    // Verify arm64: check Mach-O header
                    val javaPath = File(jreFolder, "bin", "java")
                    if (javaPath.exists() && javaPath.isFile) {
                        val headerBytes = javaPath.readBytes(16)
                        if (headerBytes.size >= 16) {
                            val magic = headerBytes[0].toInt() and 0xFF or (headerBytes[1].toInt() and 0xFF) shl 8 or (headerBytes[2].toInt() and 0xFF) shl 16 or (headerBytes[3].toInt() and 0xFF) shl 24
                            val cputype = headerBytes[4].toInt() and 0xFF or (headerBytes[5].toInt() and 0xFF) shl 8 or (headerBytes[6].toInt() and 0xFF) shl 16 or (headerBytes[7].toInt() and 0xFF) shl 24
                            if (magic == 0xcffaedfe && cputype == 0x01000000) {
                                // Valid arm64 JRE - use it
                                val javaArgs = argv.filter { it != "-version" } + "-version"
                                MLR_LOGI(TAG, "Using imported aarch64 JRE: $jreFolder")
                                MachlatorJni.nativeSetLaunchScript(javaArgs, env, cwd)
                                code = MachlatorJni.nativeRunGame(
                                    null, 1920, 1080, gameRoot, dataDir, logPath,
                                    0, false, false, false,
                                    driverDir, driverLib, "", 0, 0, false,
                                    "", "", "", 0, 50, false, 60f,
                                )
                            } else {
                                MLR_LOGE(TAG, "Imported JRE is not arm64 (magic=$magic cputype=$cputype), falling back")
                                // Fall through to below - will use original java and fail properly
                            }
                        }
                    }
                }

                // If we get here, either no imported JRE or it wasn't valid arm64
                // Use the original runtime java - this will properly fail with ENOEXEC
                // since runtime/bin/java is x86_64, which is the correct behavior
                MLR_LOGI(TAG, "Using bundled runtime java (x86_64) - probe will fail as expected until JRE imported")
                MachlatorJni.nativeSetLaunchScript(argv, env, cwd)
                code = MachlatorJni.nativeRunGame(
                    null, 1920, 1080, gameRoot, dataDir, logPath,
                    0, false, false, false,
                    driverDir, driverLib, "", 0, 0, false,
                    "", "", "", 0, 50, false, 60f,
                )
            } catch (e: Exception) {
                failure = e
                MLR_LOGE(TAG, "Probe failed: ${e.message}")
                code = -1
            }
            // Append result code
            append(logPath, "[probe] nativeRunGame returned $code (program exit code; 0 = success)")
            running = false
            stopSelf(startId)
        })
        START_STICKY
    }
}
