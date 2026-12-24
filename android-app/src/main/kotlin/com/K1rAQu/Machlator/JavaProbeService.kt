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
        running = true
        Thread({
            var code = -1
            var failure: Throwable? = null
            append(logPath, "start: pid=${android.os.Process.myPid()} exe=$exePath argv=${argv.joinToString(" ")} " +
                "cwd=$cwd driver=${if (driverLib.isEmpty()) "system" else "$driverDir/$driverLib"} " +
                "env=${env.joinToString(" ")}")
            try {
                MachlatorJni.nativeSetLaunchScript(argv, env, cwd)
                // No window: the runtime starts Vulkan headless, then loads the program as the game's main image.
                code = MachlatorJni.nativeRunGame(
                    null, 1920, 1080, gameRoot, dataDir, logPath,
                    0, false, false, false,
                    driverDir, driverLib, "", 0, 0, false,
                    "", "", "", 0, 50, false, 60f,
                    0, false, "", "", exePath, "",
                )
            } catch (t: Throwable) {
                failure = t
            } finally {
                val err = failure
                append(logPath, if (err != null) {
                    "nativeRunGame threw ${err.javaClass.name}: ${err.message}"
                } else {
                    "nativeRunGame returned $code (program exit code; 0 = success)"
                })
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
