package com.K1rAQu.Machlator

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Import macOS aarch64 JRE from a .tar.gz archive into app-private storage (filesDir/jre/current).
 *
 * Verifies ARM64 Mach-O header (little-endian thin 64-bit binary or Fat/Universal binary containing an ARM64 slice):
 *   thin magic == 0xFEEDFACF, cputype == 0x0100000C (CPU_TYPE_ARM64)
 *   x86_64 (cputype == 0x01000007) is rejected.
 *
 * Extraction uses a strict, dependency-free ustar/PAX/GNU-longname TAR reader over GZIPInputStream:
 *   - rejects absolute paths, path traversal (".."), null bytes, and canonical path escapes;
 *   - rejects special files (FIFO, char/block devices) and links whose target escapes the destination;
 *   - never creates OS symlinks or hardlinks (in-tree links are skipped safely and reported);
 *   - enforces per-file, total extracted size, and entry-count limits;
 *   - extracts to a staging directory and validates before atomically replacing any previous JRE.
 */
class ImportJre {

    data class ValidationResult(
        val valid: Boolean,
        val reason: String,
        val javaArch: String = "unknown",
        val jvmLibPath: String? = null,
        val jliLibPath: String? = null,
        val javaVersion: String? = null,
    )

    data class ImportResult(
        val ok: Boolean,
        val jreDir: File?,
        val message: String,
        val detail: String = "",
        val javaVersion: String? = null,
        val skippedLinks: Int = 0,
        val fileCount: Int = 0,
        val totalBytes: Long = 0L,
    )

    companion object {
        const val TAG = "ImportJre"
        const val JRE_DIR = "jre"
        const val CURRENT_DIR_NAME = "current"
        private const val PREFS_NAME = "machlator_jre"
        private const val KEY_IMPORTED_JRE_PATH = "imported_jre_path"
        private const val KEY_IMPORTED_JRE_SOURCE = "imported_jre_source"

        /** Safety limits for .tar.gz extraction. */
        const val MAX_TOTAL_BYTES: Long = 1024L * 1024L * 1024L  // 1 GiB
        const val MAX_FILE_BYTES: Long = 512L * 1024L * 1024L    // 512 MiB
        const val MAX_ENTRIES: Int = 20_000
        private const val MAX_LONG_NAME_BYTES: Int = 4096
        private const val MAX_PAX_BYTES: Int = 64 * 1024
        private const val TAR_BLOCK_SIZE = 512
        private const val IO_BUFFER_SIZE = 64 * 1024

        /** Mach-O magic constants. */
        private const val MACH_O_MAGIC_64: Int = 0xFEEDFACF.toInt()
        private const val FAT_MAGIC: Int = 0xCAFEBABE.toInt()
        private const val FAT_CIGAM: Int = 0xBEBAFECA.toInt()

        /** Mach-O CPU types. */
        private const val CPU_ARM64: Int = 0x0100000C
        private const val CPU_X86_64: Int = 0x01000007

        // ------------------------------------------------------------------ storage & preferences

        @JvmStatic
        fun baseDir(ctx: Context): File = File(ctx.filesDir, JRE_DIR)

        @JvmStatic
        fun currentSlotDir(ctx: Context): File = File(baseDir(ctx), CURRENT_DIR_NAME)

        private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** Returns the saved imported JRE root directory if configured and inside app-private JRE storage. */
        @JvmStatic
        fun getSavedJreFolder(ctx: Context): File? {
            val raw = prefs(ctx).getString(KEY_IMPORTED_JRE_PATH, null)?.trim().orEmpty()
            if (raw.isEmpty()) return null
            val candidate = File(raw)
            val baseCanon = runCatching { baseDir(ctx).canonicalFile }.getOrNull() ?: return null
            val candCanon = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
            return if (isInsideDir(candCanon, baseCanon)) candidate else null
        }

        @JvmStatic
        fun getSavedJreSource(ctx: Context): String? =
            prefs(ctx).getString(KEY_IMPORTED_JRE_SOURCE, null)?.takeIf { it.isNotBlank() }

        private fun saveJreFolder(ctx: Context, jreRoot: File, sourceName: String) {
            prefs(ctx).edit()
                .putString(KEY_IMPORTED_JRE_PATH, jreRoot.absolutePath)
                .putString(KEY_IMPORTED_JRE_SOURCE, sourceName)
                .apply()
        }

        /** Removes the imported JRE from private storage and clears saved preferences. */
        @JvmStatic
        fun deleteImportedJre(ctx: Context): Boolean {
            val base = baseDir(ctx)
            val deleted = if (base.exists()) base.deleteRecursively() else true
            prefs(ctx).edit()
                .remove(KEY_IMPORTED_JRE_PATH)
                .remove(KEY_IMPORTED_JRE_SOURCE)
                .apply()
            return deleted
        }

        // ------------------------------------------------------------------ Mach-O inspection

        /** Parse first 8 bytes of a thin 64-bit Mach-O file as little-endian magic + cputype. */
        @JvmStatic
        fun parseMachOHeader(bytes: ByteArray): String {
            require(bytes.size >= 8) { "Need at least 8 bytes, got ${bytes.size}" }
            val magic = readLe32(bytes, 0)
            val cputype = readLe32(bytes, 4)

            return when {
                magic == MACH_O_MAGIC_64 && cputype == CPU_ARM64 -> "arm64"
                magic == MACH_O_MAGIC_64 && cputype == CPU_X86_64 -> "x86_64"
                else -> "unknown"
            }
        }

        /** Inspects a Mach-O file (thin 64-bit or Fat/Universal binary) and reports its architecture. */
        @JvmStatic
        fun parseMachOFile(file: File): String {
            if (!file.isFile) return "missing"
            val fileLen = file.length()
            if (fileLen < 8L) return "too_small"
            return try {
                FileInputStream(file).use { input ->
                    val hdr = readExactOrNull(input, 8) ?: return "too_small"
                    val magicLe = readLe32(hdr, 0)
                    if (magicLe == MACH_O_MAGIC_64) {
                        return parseMachOHeader(hdr)
                    }
                    // Fat / Universal Mach-O header is big-endian (0xCAFEBABE or byte-swapped 0xBEBAFECA).
                    if (magicLe == FAT_MAGIC || magicLe == FAT_CIGAM) {
                        val swap = (magicLe == FAT_CIGAM)
                        val nfatRaw = readLe32(hdr, 4)
                        val nfat = if (swap) Integer.reverseBytes(nfatRaw) else nfatRaw
                        if (nfat <= 0 || nfat > 32) return "unknown"
                        var foundArm64 = false
                        var foundX86 = false
                        for (i in 0 until nfat) {
                            val archEntry = readExactOrNull(input, 20) ?: break
                            val cpuRaw = readLe32(archEntry, 0)
                            val offRaw = readLe32(archEntry, 8)
                            val sizeRaw = readLe32(archEntry, 12)
                            val cpu = if (swap) Integer.reverseBytes(cpuRaw) else cpuRaw
                            val off = (if (swap) Integer.reverseBytes(offRaw) else offRaw).toLong() and 0xFFFFFFFFL
                            val sz = (if (swap) Integer.reverseBytes(sizeRaw) else sizeRaw).toLong() and 0xFFFFFFFFL
                            if (off + sz <= fileLen && sz >= 8L) {
                                if (cpu == CPU_ARM64) foundArm64 = true
                                if (cpu == CPU_X86_64) foundX86 = true
                            }
                        }
                        return when {
                            foundArm64 -> "arm64"
                            foundX86 -> "x86_64"
                            else -> "unknown"
                        }
                    }
                    "unknown"
                }
            } catch (e: IOException) {
                Log.w(TAG, "Failed to read Mach-O header of ${file.absolutePath}: ${e.message}")
                "unreadable"
            }
        }

        // ------------------------------------------------------------------ JRE validation & root discovery

        /** Validates that [jreRoot] has the expected macOS ARM64 JRE structure and ARM64 Mach-O binaries. */
        @JvmStatic
        fun validateJreFolder(jreRoot: File): ValidationResult {
            if (!jreRoot.exists() || !jreRoot.isDirectory) {
                return ValidationResult(false, "JRE directory not found: ${jreRoot.absolutePath}")
            }
            val binDir = File(jreRoot, "bin")
            val libDir = File(jreRoot, "lib")
            if (!binDir.isDirectory) {
                return ValidationResult(false, "Missing bin/ directory in ${jreRoot.absolutePath}")
            }
            if (!libDir.isDirectory) {
                return ValidationResult(false, "Missing lib/ directory in ${jreRoot.absolutePath}")
            }
            val javaFile = File(binDir, "java")
            if (!javaFile.isFile || javaFile.length() == 0L) {
                return ValidationResult(false, "Missing or empty bin/java in ${jreRoot.absolutePath}")
            }

            val javaArch = parseMachOFile(javaFile)
            if (javaArch != "arm64") {
                return ValidationResult(
                    valid = false,
                    reason = "bin/java is not ARM64 Mach-O (detected: $javaArch)",
                    javaArch = javaArch,
                )
            }

            val jvmCandidates = listOf(
                File(libDir, "server/libjvm.dylib"),
                File(libDir, "client/libjvm.dylib"),
            )
            val jvmLib = jvmCandidates.firstOrNull { it.isFile && it.length() > 0L }
                ?: return ValidationResult(
                    valid = false,
                    reason = "Missing lib/server/libjvm.dylib (or lib/client/libjvm.dylib)",
                    javaArch = javaArch,
                )
            val jvmArch = parseMachOFile(jvmLib)
            if (jvmArch != "arm64") {
                return ValidationResult(
                    valid = false,
                    reason = "${jvmLib.name} is not ARM64 Mach-O (detected: $jvmArch)",
                    javaArch = javaArch,
                    jvmLibPath = jvmLib.absolutePath,
                )
            }

            val jliCandidates = listOf(
                File(libDir, "libjli.dylib"),
                File(libDir, "jli/libjli.dylib"),
            )
            val jliLib = jliCandidates.firstOrNull { it.isFile && it.length() > 0L }
            if (jliLib != null) {
                val jliArch = parseMachOFile(jliLib)
                if (jliArch != "arm64") {
                    return ValidationResult(
                        valid = false,
                        reason = "${jliLib.name} is not ARM64 Mach-O (detected: $jliArch)",
                        javaArch = javaArch,
                        jvmLibPath = jvmLib.absolutePath,
                        jliLibPath = jliLib.absolutePath,
                    )
                }
            }

            val version = readJavaVersion(jreRoot)
            return ValidationResult(
                valid = true,
                reason = "Valid macOS ARM64 JRE" + (if (version != null) " ($version)" else ""),
                javaArch = javaArch,
                jvmLibPath = jvmLib.absolutePath,
                jliLibPath = jliLib?.absolutePath,
                javaVersion = version,
            )
        }

        /** Finds the JRE root containing bin/java and lib/ even when nested (e.g. Contents/Home/). */
        @JvmStatic
        fun findJreRoot(extractDir: File, maxDepth: Int = 6): File? {
            val baseCanon = runCatching { extractDir.canonicalFile }.getOrNull() ?: return null
            val queue = ArrayDeque<Pair<File, Int>>()
            queue.add(extractDir to 0)
            while (queue.isNotEmpty()) {
                val (dir, depth) = queue.removeFirst()
                val dirCanon = runCatching { dir.canonicalFile }.getOrNull() ?: continue
                if (!isInsideDir(dirCanon, baseCanon)) continue
                val javaFile = File(dir, "bin/java")
                val libDir = File(dir, "lib")
                if (javaFile.isFile && libDir.isDirectory) {
                    return dir
                }
                if (depth >= maxDepth) continue
                val children = dir.listFiles { f ->
                    f.isDirectory && f.name != "__MACOSX" && !f.name.startsWith("._")
                }?.sortedBy { it.name } ?: continue
                for (child in children) {
                    queue.add(child to (depth + 1))
                }
            }
            return null
        }

        private fun readJavaVersion(jreRoot: File): String? {
            val releaseFile = File(jreRoot, "release")
            if (!releaseFile.isFile || releaseFile.length() > 64 * 1024) return null
            return runCatching {
                releaseFile.useLines(Charsets.UTF_8) { lines ->
                    lines.firstOrNull { it.startsWith("JAVA_VERSION=") }
                        ?.substringAfter("JAVA_VERSION=")
                        ?.trim()
                        ?.trim('"')
                        ?.takeIf { it.isNotEmpty() }
                }
            }.getOrNull()
        }

        // ------------------------------------------------------------------ import workflow

        /** Imports a macOS ARM64 JRE .tar.gz archive from an Android SAF content [uri]. */
        @JvmStatic
        fun importFromUri(
            ctx: Context,
            uri: Uri,
            sourceName: String,
            onProgress: ((String) -> Unit)? = null,
        ): ImportResult {
            val input = try {
                ctx.contentResolver.openInputStream(uri)
            } catch (e: Exception) {
                return ImportResult(false, null, "Could not open selected archive", e.message.orEmpty())
            } ?: return ImportResult(false, null, "Could not open selected archive", "openInputStream returned null")

            return input.use { stream ->
                importFromStream(ctx, stream, sourceName, onProgress)
            }
        }

        /** Imports a macOS ARM64 JRE .tar.gz archive from a local [archive] file. */
        @JvmStatic
        fun importFromFile(
            ctx: Context,
            archive: File,
            sourceName: String = archive.name,
            onProgress: ((String) -> Unit)? = null,
        ): ImportResult {
            if (!archive.isFile) {
                return ImportResult(false, null, "Archive file not found", archive.absolutePath)
            }
            return try {
                FileInputStream(archive).use { stream ->
                    importFromStream(ctx, stream, sourceName, onProgress)
                }
            } catch (e: Exception) {
                ImportResult(false, null, "Failed to read archive", e.message.orEmpty())
            }
        }

        private fun importFromStream(
            ctx: Context,
            rawStream: InputStream,
            sourceName: String,
            onProgress: ((String) -> Unit)? = null,
        ): ImportResult {
            val base = baseDir(ctx)
            if (!base.exists() && !base.mkdirs()) {
                return ImportResult(false, null, "Failed to create JRE storage directory", base.absolutePath)
            }
            val stamp = System.currentTimeMillis()
            val stagingDir = File(base, "staging_$stamp")
            val backupDir = File(base, "previous_$stamp")
            val currentDir = currentSlotDir(ctx)

            var backupCreated = false
            try {
                if (!stagingDir.mkdirs()) {
                    throw IOException("Cannot create staging directory: ${stagingDir.absolutePath}")
                }
                onProgress?.invoke("Extracting archive…")
                val stats = extractTarGzSafe(rawStream, stagingDir)

                onProgress?.invoke("Validating JRE structure and ARM64 binaries…")
                val stagedRoot = findJreRoot(stagingDir)
                    ?: throw IOException("Archive does not contain a JRE layout with bin/java and lib/")
                val validation = validateJreFolder(stagedRoot)
                if (!validation.valid) {
                    throw IOException(validation.reason)
                }

                // Ensure bin/java is executable.
                File(stagedRoot, "bin/java").setExecutable(true, false)

                // Compute the relative path of the JRE root inside stagingDir so we can preserve layout cleanly.
                val stagingCanon = stagingDir.canonicalFile
                val rootCanon = stagedRoot.canonicalFile
                val relPath = rootCanon.relativeTo(stagingCanon).path

                // Atomic swap: move old current -> backup, move staging -> current, save prefs, delete backup.
                if (currentDir.exists()) {
                    if (!currentDir.renameTo(backupDir)) {
                        throw IOException("Failed to back up existing JRE before replacement")
                    }
                    backupCreated = true
                }
                if (!stagingDir.renameTo(currentDir)) {
                    // Restore previous JRE if rename fails.
                    if (backupCreated && backupDir.exists()) {
                        backupDir.renameTo(currentDir)
                        backupCreated = false
                    }
                    throw IOException("Failed to activate newly imported JRE")
                }

                val finalJreRoot = if (relPath.isEmpty()) currentDir else File(currentDir, relPath)
                val finalCheck = validateJreFolder(finalJreRoot)
                if (!finalCheck.valid) {
                    // Roll back cleanly.
                    currentDir.deleteRecursively()
                    if (backupCreated && backupDir.exists()) {
                        backupDir.renameTo(currentDir)
                        backupCreated = false
                    }
                    throw IOException("Post-move validation failed: ${finalCheck.reason}")
                }

                saveJreFolder(ctx, finalJreRoot, sourceName)
                if (backupCreated && backupDir.exists()) {
                    backupDir.deleteRecursively()
                }
                // Remove any orphaned staging/previous directories from interrupted earlier attempts.
                base.listFiles()?.forEach { f ->
                    if (f != currentDir && (f.name.startsWith("staging_") || f.name.startsWith("previous_"))) {
                        f.deleteRecursively()
                    }
                }

                val versionText = finalCheck.javaVersion ?: "ARM64"
                Log.i(
                    TAG,
                    "Imported JRE ($versionText) from $sourceName to ${finalJreRoot.absolutePath} " +
                        "(${stats.fileCount} files, ${stats.totalBytes} bytes, ${stats.skippedLinks} skipped links)"
                )
                return ImportResult(
                    ok = true,
                    jreDir = finalJreRoot,
                    message = "Imported ARM64 JRE ($versionText)",
                    detail = finalJreRoot.absolutePath,
                    javaVersion = finalCheck.javaVersion,
                    skippedLinks = stats.skippedLinks,
                    fileCount = stats.fileCount,
                    totalBytes = stats.totalBytes,
                )
            } catch (e: SecurityException) {
                Log.e(TAG, "Security check rejected JRE archive: ${e.message}")
                stagingDir.deleteRecursively()
                if (backupCreated && !currentDir.exists() && backupDir.exists()) {
                    backupDir.renameTo(currentDir)
                }
                return ImportResult(false, null, "Unsafe archive rejected", e.message.orEmpty())
            } catch (e: Exception) {
                Log.e(TAG, "JRE import failed: ${e.message}", e)
                stagingDir.deleteRecursively()
                if (backupCreated && !currentDir.exists() && backupDir.exists()) {
                    backupDir.renameTo(currentDir)
                }
                return ImportResult(false, null, "Failed to import JRE", e.message.orEmpty())
            }
        }

        // ------------------------------------------------------------------ safe .tar.gz extractor

        data class ExtractStats(
            val fileCount: Int,
            val totalBytes: Long,
            val skippedLinks: Int,
        )

        /**
         * Safely extracts a .tar.gz stream into [targetDir].
         * Pure Kotlin implementation with no external archive dependencies.
         */
        @JvmStatic
        fun extractTarGzSafe(
            rawStream: InputStream,
            targetDir: File,
            maxTotalBytes: Long = MAX_TOTAL_BYTES,
            maxFileBytes: Long = MAX_FILE_BYTES,
            maxEntries: Int = MAX_ENTRIES,
        ): ExtractStats {
            val buffered = BufferedInputStream(rawStream, IO_BUFFER_SIZE)
            buffered.mark(2)
            val b0 = buffered.read()
            val b1 = buffered.read()
            if (b0 != 0x1F || b1 != 0x8B) {
                throw IOException("Selected file is not a valid gzip (.tar.gz) archive")
            }
            buffered.reset()

            val targetCanon = targetDir.canonicalFile
            if (!targetCanon.exists() && !targetCanon.mkdirs()) {
                throw IOException("Failed to create extraction directory: ${targetCanon.absolutePath}")
            }

            var fileCount = 0
            var entryCount = 0
            var totalBytes = 0L
            var skippedLinks = 0
            var pendingLongName: String? = null
            var pendingLongLink: String? = null
            var pendingPaxPath: String? = null
            var pendingPaxLinkPath: String? = null

            val header = ByteArray(TAR_BLOCK_SIZE)
            val ioBuf = ByteArray(IO_BUFFER_SIZE)

            GZIPInputStream(buffered, IO_BUFFER_SIZE).use { gz ->
                while (true) {
                    val readHeader = readBlockOrEof(gz, header)
                    if (!readHeader) break
                    if (isAllZero(header)) break

                    verifyTarChecksum(header)

                    val typeFlag = header[156].toInt().toChar()
                    val size = parseTarOctal(header, 124, 12)
                    if (size < 0L) {
                        throw IOException("Invalid negative TAR entry size")
                    }
                    val mode = parseTarOctal(header, 100, 8).toInt()
                    val baseName = parseTarString(header, 0, 100)
                    val prefix = parseTarString(header, 345, 155)
                    val rawLinkName = parseTarString(header, 157, 100)

                    // Handle GNU LongName ('L') and LongLink ('K') metadata entries.
                    if (typeFlag == 'L' || typeFlag == 'K') {
                        if (size > MAX_LONG_NAME_BYTES) {
                            throw SecurityException("TAR long name exceeds limit ($size bytes)")
                        }
                        val data = readExactBytes(gz, size.toInt())
                        skipTarPadding(gz, size)
                        val text = data.toString(Charsets.UTF_8).trimEnd('\u0000')
                        if (typeFlag == 'L') pendingLongName = text else pendingLongLink = text
                        continue
                    }

                    // Handle PAX extended header (extracts "path=" and "linkpath=" overrides).
                    if (typeFlag == 'x') {
                        if (size > MAX_PAX_BYTES) {
                            throw SecurityException("TAR PAX header exceeds limit ($size bytes)")
                        }
                        val data = readExactBytes(gz, size.toInt())
                        skipTarPadding(gz, size)
                        val paxText = data.toString(Charsets.UTF_8)
                        parsePaxValue(paxText, "path")?.let { pendingPaxPath = it }
                        parsePaxValue(paxText, "linkpath")?.let { pendingPaxLinkPath = it }
                        continue
                    }

                    // Ignore global PAX headers ('g') and macOS extended attribute headers safely.
                    if (typeFlag == 'g') {
                        skipFully(gz, size)
                        skipTarPadding(gz, size)
                        continue
                    }

                    val entryName = pendingPaxPath
                        ?: pendingLongName
                        ?: if (prefix.isNotEmpty()) "$prefix/$baseName" else baseName
                    val effectiveLinkName = pendingPaxLinkPath ?: pendingLongLink ?: rawLinkName
                    pendingPaxPath = null
                    pendingLongName = null
                    pendingPaxLinkPath = null
                    pendingLongLink = null

                    entryCount++
                    if (entryCount > maxEntries) {
                        throw SecurityException("Archive contains too many entries (limit: $maxEntries)")
                    }

                    val normalized = sanitizeTarPath(entryName)
                    if (normalized.isEmpty()) {
                        // Archive root directory "."
                        skipFully(gz, size)
                        skipTarPadding(gz, size)
                        continue
                    }

                    // Skip AppleDouble metadata files safely.
                    val leaf = normalized.substringAfterLast('/')
                    if (leaf.startsWith("._")) {
                        skipFully(gz, size)
                        skipTarPadding(gz, size)
                        continue
                    }

                    val dest = File(targetCanon, normalized)
                    val destCanon = dest.canonicalFile
                    if (!isInsideDir(destCanon, targetCanon)) {
                        throw SecurityException("Archive entry escapes destination directory: $entryName")
                    }

                    when (typeFlag) {
                        '5' -> { // Directory
                            if (!destCanon.exists() && !destCanon.mkdirs()) {
                                throw IOException("Failed to create directory: $normalized")
                            }
                            skipFully(gz, size)
                            skipTarPadding(gz, size)
                        }
                        '0', '\u0000' -> { // Regular file
                            if (size > maxFileBytes) {
                                throw SecurityException("File exceeds per-file limit ($size bytes): $normalized")
                            }
                            if (totalBytes > maxTotalBytes - size) {
                                throw SecurityException("Archive exceeds maximum extracted size ($maxTotalBytes bytes)")
                            }
                            val parent = destCanon.parentFile
                            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                                throw IOException("Failed to create parent directory for: $normalized")
                            }
                            // Ensure parent itself is inside targetCanon.
                            if (parent != null && !isInsideDir(parent.canonicalFile, targetCanon)) {
                                throw SecurityException("Parent directory escapes destination: $normalized")
                            }
                            var written = 0L
                            FileOutputStream(destCanon).use { out ->
                                var remaining = size
                                while (remaining > 0L) {
                                    val want = minOf(remaining, ioBuf.size.toLong()).toInt()
                                    val n = gz.read(ioBuf, 0, want)
                                    if (n < 0) throw EOFException("Unexpected end of TAR archive while reading $normalized")
                                    written += n.toLong()
                                    totalBytes += n.toLong()
                                    if (written > maxFileBytes || totalBytes > maxTotalBytes) {
                                        throw SecurityException("Extracted size limit exceeded while reading $normalized")
                                    }
                                    out.write(ioBuf, 0, n)
                                    remaining -= n.toLong()
                                }
                            }
                            skipTarPadding(gz, size)
                            // Preserve executable permissions for bin/* and files with POSIX +x bit.
                            if ((mode and 0b001001001) != 0 || normalized.contains("/bin/") || normalized.startsWith("bin/")) {
                                destCanon.setExecutable(true, false)
                            }
                            fileCount++
                        }
                        '2', '1' -> { // Symlink ('2') or hardlink ('1')
                            validateLinkTarget(normalized, effectiveLinkName, targetCanon, isHardLink = (typeFlag == '1'))
                            skippedLinks++
                            skipFully(gz, size)
                            skipTarPadding(gz, size)
                        }
                        else -> {
                            throw SecurityException("Unsupported TAR entry type '$typeFlag' for entry: $entryName")
                        }
                    }
                }
            }
            return ExtractStats(fileCount = fileCount, totalBytes = totalBytes, skippedLinks = skippedLinks)
        }

        /**
         * Validates and normalizes a TAR entry path.
         * Throws [SecurityException] on absolute paths, null bytes, backslashes, or ".." traversal.
         */
        @JvmStatic
        fun sanitizeTarPath(rawPath: String): String {
            if (rawPath.indexOf('\u0000') >= 0) {
                throw SecurityException("TAR entry path contains null byte")
            }
            if (rawPath.startsWith("/") || rawPath.startsWith("\\")) {
                throw SecurityException("Absolute path rejected in archive: $rawPath")
            }
            if (rawPath.length >= 2 && rawPath[0].isLetter() && rawPath[1] == ':') {
                throw SecurityException("Drive-qualified path rejected in archive: $rawPath")
            }
            val cleaned = rawPath.replace('\\', '/')
            val parts = cleaned.split('/')
            val kept = ArrayList<String>(parts.size)
            for (part in parts) {
                when (part) {
                    "", "." -> continue
                    ".." -> throw SecurityException("Path traversal rejected in archive: $rawPath")
                    else -> kept.add(part)
                }
            }
            return kept.joinToString("/")
        }

        /** Ensures a symlink or hardlink target does not point outside [targetCanon] or to an absolute path. */
        @JvmStatic
        fun validateLinkTarget(entryRelPath: String, linkTarget: String, targetCanon: File, isHardLink: Boolean) {
            if (linkTarget.indexOf('\u0000') >= 0) {
                throw SecurityException("Link target contains null byte for $entryRelPath")
            }
            if (linkTarget.startsWith("/") || linkTarget.startsWith("\\")) {
                throw SecurityException("Absolute link target rejected ($entryRelPath -> $linkTarget)")
            }
            if (isHardLink) {
                val cleanTarget = sanitizeTarPath(linkTarget)
                val resolved = File(targetCanon, cleanTarget).canonicalFile
                if (!isInsideDir(resolved, targetCanon)) {
                    throw SecurityException("Hardlink target escapes destination ($entryRelPath -> $linkTarget)")
                }
            } else {
                val parent = File(targetCanon, entryRelPath).parentFile ?: targetCanon
                val resolved = File(parent, linkTarget).canonicalFile
                if (!isInsideDir(resolved, targetCanon)) {
                    throw SecurityException("Symlink target escapes destination ($entryRelPath -> $linkTarget)")
                }
            }
        }

        private fun isInsideDir(fileCanon: File, dirCanon: File): Boolean {
            val dirPath = dirCanon.path
            val filePath = fileCanon.path
            return filePath == dirPath || filePath.startsWith(dirPath + File.separator)
        }

        // ------------------------------------------------------------------ low-level TAR/binary helpers

        private fun readLe32(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        private fun readExactOrNull(input: InputStream, count: Int): ByteArray? {
            val buf = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buf, read, count - read)
                if (n <= 0) return null
                read += n
            }
            return buf
        }

        private fun readExactBytes(input: InputStream, count: Int): ByteArray {
            return readExactOrNull(input, count) ?: throw EOFException("Unexpected EOF in TAR metadata")
        }

        private fun readBlockOrEof(input: InputStream, block: ByteArray): Boolean {
            var read = 0
            while (read < block.size) {
                val n = input.read(block, read, block.size - read)
                if (n < 0) {
                    if (read == 0) return false
                    throw EOFException("Truncated TAR header block")
                }
                read += n
            }
            return true
        }

        private fun isAllZero(block: ByteArray): Boolean {
            for (b in block) {
                if (b.toInt() != 0) return false
            }
            return true
        }

        private fun verifyTarChecksum(header: ByteArray) {
            val stored = parseTarOctal(header, 148, 8)
            var sum = 0L
            for (i in header.indices) {
                val v = if (i in 148..155) 32L else (header[i].toInt() and 0xFF).toLong()
                sum += v
            }
            if (stored != sum) {
                throw IOException("Invalid TAR header checksum (expected $stored, computed $sum)")
            }
        }

        private fun parseTarString(header: ByteArray, offset: Int, length: Int): String {
            var end = offset
            val limit = offset + length
            while (end < limit && header[end].toInt() != 0) end++
            return String(header, offset, end - offset, Charsets.UTF_8)
        }

        private fun parseTarOctal(header: ByteArray, offset: Int, length: Int): Long {
            var i = offset
            val limit = offset + length
            while (i < limit && (header[i].toInt() == 0 || header[i].toInt() == ' '.code)) i++
            var result = 0L
            while (i < limit) {
                val b = header[i].toInt()
                if (b == 0 || b == ' '.code) break
                if (b < '0'.code || b > '7'.code) {
                    throw IOException("Invalid octal digit in TAR header")
                }
                result = (result shl 3) or (b - '0'.code).toLong()
                i++
            }
            return result
        }

        private fun parsePaxValue(paxData: String, key: String): String? {
            val prefix = "$key="
            var pos = 0
            while (pos < paxData.length) {
                val space = paxData.indexOf(' ', pos)
                if (space <= pos) break
                val len = paxData.substring(pos, space).toIntOrNull() ?: break
                if (len <= 0 || pos + len > paxData.length) break
                val record = paxData.substring(space + 1, pos + len).trimEnd('\n')
                if (record.startsWith(prefix)) {
                    return record.substring(prefix.length)
                }
                pos += len
            }
            return null
        }

        private fun skipTarPadding(input: InputStream, size: Long) {
            val rem = (size % TAR_BLOCK_SIZE).toInt()
            if (rem != 0) skipFully(input, (TAR_BLOCK_SIZE - rem).toLong())
        }

        private fun skipFully(input: InputStream, count: Long) {
            var remaining = count
            val discard = ByteArray(minOf(remaining, 8192L).toInt().coerceAtLeast(1))
            while (remaining > 0L) {
                val skipped = input.skip(remaining)
                if (skipped > 0L) {
                    remaining -= skipped
                } else {
                    val want = minOf(remaining, discard.size.toLong()).toInt()
                    val n = input.read(discard, 0, want)
                    if (n < 0) throw EOFException("Unexpected EOF while skipping TAR padding")
                    remaining -= n.toLong()
                }
            }
        }
    }
}

/**
 * Unit tests for Mach-O header parsing and safe TAR path validation.
 * Can be run via kotlinc/java in CI.
 */
object MachOHeaderTest {
    @JvmStatic
    fun main() {
        // Test 1: arm64 - cf fa ed fe 0c 00 00 01 -> accept
        val arm64Bytes = byteArrayOf(
            0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
            0x0C.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
        )
        val result1 = ImportJre.parseMachOHeader(arm64Bytes)
        assert(result1 == "arm64") { "Expected arm64, got $result1" }
        println("TEST 1 PASSED: cf fa ed fe 0c 00 00 01 -> arm64 (accepted)")

        // Test 2: x86_64 - cf fa ed fe 07 00 00 01 -> reject
        val x86Bytes = byteArrayOf(
            0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
            0x07.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
        )
        val result2 = ImportJre.parseMachOHeader(x86Bytes)
        assert(result2 == "x86_64") { "Expected x86_64, got $result2" }
        println("TEST 2 PASSED: cf fa ed fe 07 00 00 01 -> x86_64 (rejected for arm64 probe)")

        // Test 3: wrong magic -> unknown
        val wrongBytes = byteArrayOf(
            0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
            0x0C.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
        )
        val result3 = ImportJre.parseMachOHeader(wrongBytes)
        assert(result3 == "unknown") { "Expected unknown, got $result3" }
        println("TEST 3 PASSED: wrong magic -> unknown")

        // Test 4: path traversal rejection
        var traversalBlocked = false
        try {
            ImportJre.sanitizeTarPath("jre/../../etc/passwd")
        } catch (_: SecurityException) {
            traversalBlocked = true
        }
        assert(traversalBlocked) { "Expected SecurityException on path traversal" }
        println("TEST 4 PASSED: path traversal rejected")

        // Test 5: absolute path rejection
        var absBlocked = false
        try {
            ImportJre.sanitizeTarPath("/usr/bin/java")
        } catch (_: SecurityException) {
            absBlocked = true
        }
        assert(absBlocked) { "Expected SecurityException on absolute path" }
        println("TEST 5 PASSED: absolute path rejected")

        // Test 6: normal nested path preserved
        val clean = ImportJre.sanitizeTarPath("./zulu-17.jre/Contents/Home/bin/java")
        assert(clean == "zulu-17.jre/Contents/Home/bin/java") { "Unexpected sanitized path: $clean" }
        println("TEST 6 PASSED: valid nested path sanitized")

        println("\nAll unit tests passed!")
    }
}
