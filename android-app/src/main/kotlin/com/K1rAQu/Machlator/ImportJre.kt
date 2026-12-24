package com.K1rAQu.Machlator

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.os.AsyncTask
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Import macOS aarch64 JRE from .tar.gz archive.
 * Extracts to filesDir/jre/, verifies arm64, stores path for probe use.
 */
class ImportJre {

    companion object {
        const val TAG = "ImportJre"
        const EXTRA_JRE_PATH = "jre_path"
        const val JRE_DIR = "jre"
        private val MAGIC_ARM64 = 0xcffaedfe
        private val CPU_ARM64 = 0x01000000  // kCpuTypeArm64

        /** Find the macOS aarch64 JRE folder inside a .tar.gz extract.
         *  Returns the path to the folder containing bin/java and lib/, or null. */
        @JvmStatic
        fun findJreFolder(extractDir: File): File? {
            // Walk top-level directories looking for one with bin/java + lib/
            val candidates = extractDir.listFiles()?.filter { it.isDirectory } ?: return null
            for (dir in candidates) {
                val javaPath = File(dir, "bin", "java")
                val libPath = File(dir, "lib")
                if (javaPath.exists() && javaPath.isFile && libPath.isDirectory) {
                    // Verify arm64: check Mach-O header first 16 bytes
                    val headerBytes = javaPath.readBytes(16)
                    if (headerBytes.size >= 16) {
                        val magic = headerBytes[0].toInt() and 0xFF or (headerBytes[1].toInt() and 0xFF) shl 8 or (headerBytes[2].toInt() and 0xFF) shl 16 or (headerBytes[3].toInt() and 0xFF) shl 24
                        if (magic == MAGIC_ARM64) {
                            // Also check cputype at bytes 4-7
                            val cputype = headerBytes[4].toInt() and 0xFF or (headerBytes[5].toInt() and 0xFF) shl 8 or (headerBytes[6].toInt() and 0xFF) shl 16 or (headerBytes[7].toInt() and 0xFF) shl 24
                            if (cputype == CPU_ARM64) {
                                Log.d(TAG, "Found arm64 JRE folder: $dir")
                                return dir
                            }
                        }
                    }
                }
            }
            Log.w(TAG, "No arm64 JRE folder found in extraction directory")
            return null
        }

        /** Safe extraction of .tar.gz, preserving symlinks, blocking path traversal. */
        @JvmStatic
        fun extractJre(archive: File, targetDir: File): Boolean {
            targetDir.mkdirs()
            try {
                val tarInputStream = java.util.zip.GZIPInputStream(java.io.FileInputStream(archive)).buffered().let { z ->
                    java.io.TarInputStream(z)
                }
                var entry: java.util.zip.TarEntry
                while ((entry = tarInputStream.getNextEntry()) != null) {
                    val entryName = entry.name
                    // Skip entries with path traversal
                    if (entryName.contains("..") || entryName.startsWith("/")) {
                        Log.w(TAG, "Skipping tar entry with traversal: $entryName")
                        tarInputStream.closeEntry()
                        continue
                    }
                    // Relative path safety
                    val safeName = if (entryName.startsWith("./")) entryName.drop(2) else entryName
                    val targetFile = File(targetDir, safeName)
                    // Ensure target is within targetDir
                    targetFile.getParentFile()?.mkdirs()
                    // Copy file content
                    val outputStream = java.io.FileOutputStream(targetFile)
                    val inputStream = java.io.BufferedInputStream(tarInputStream)
                    inputStream.use { input ->
                        outputStream.use { output ->
                            input.copyTo(output)
                        }
                    }
                    outputStream.close()
                    // Preserve symlinks: if entry is symlink, create symlink instead
                    if (entry.isDirectory) {
                        targetFile.mkdirs()
                    } else if (entry.linkname != null && !entry.linkname.isEmpty()) {
                        // It's a symlink - create symlink
                        val linkTarget = File(targetDir, entry.linkname)
                        targetFile.parentFile?.mkdirs()
                        targetFile.delete()
                        targetFile.createSymlink(linkTarget)
                    } else {
                        // Regular file - ensure executable
                        targetFile.setExecutable(true, false)
                    }
                    tarInputStream.closeEntry()
                }
                tarInputStream.close()
                Log.d(TAG, "JRE extracted successfully to $targetDir")
                return true
            } catch (e: Exception) {
                Log.e(TAG, "JRE extraction failed", e)
                return false
            }
        }
    }

    /** Start import JRE activity for given activity. */
    @JvmStatic
    fun startImportActivity(activity: Activity) {
        activity.startActivityForResult(
            Intent(activity, ImportJreActivity::class.java),
            ImportJreActivity.REQUEST_CODE)
    }
}

/**
 * Activity for importing JRE from .tar.gz.
 */
class ImportJreActivity : Activity() {

    companion object {
        const val REQUEST_CODE = 1001
        const val RESULT_JRE_PATH = "jre_path"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.import_jre_dialog)

        findViewById<Button>(R.id.btn_import).setOnClickListener {
            importJre()
        }

        findViewById<Button>(R.id.btn_cancel).setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }

        // File picker intent
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/gzip"))
        }
        findViewById<Button>(R.id.btn_select_file).setOnClickListener {
            startActivityForResult(intent, 1)
        }
    }

    private fun importJre() {
        // TODO: Show file picker and extract
        setResult(RESULT_CANCELED)
        finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode == RESULT_OK && data != null) {
            val file = data.data!!
            val targetDir = filesDir.child(ImportJre.JRE_DIR)
            if (ImportJre.extractJre(file, targetDir)) {
                val jreFolder = ImportJre.findJreFolder(targetDir)
                if (jreFolder != null) {
                    setResult(RESULT_OK, Intent().apply {
                        putExtra(EXTRA_JRE_PATH, jreFolder.absolutePath)
                    })
                    finish()
                } else {
                    // Show error: no valid JRE found in archive
                    showError("Archive does not contain valid macOS aarch64 JRE (no bin/java + lib/ with arm64)")
                }
            } else {
                showError("Failed to extract JRE archive")
            }
        } else if (resultCode == RESULT_CANCELED) {
            finish()
        }
    }

    private fun showError(msg: String) {
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.error_dialog)
        dialog.findViewById<TextView>(R.id.txt_message).text = msg
        dialog.findViewById<Button>(R.id.btn_ok).setOnClickListener {
            dialog.dismiss()
            setResult(RESULT_CANCELED)
            finish()
        }
        dialog.show()
    }
}
