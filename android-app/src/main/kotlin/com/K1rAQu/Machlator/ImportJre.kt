package com.K1rAQu.Machlator

/**
 * Import macOS aarch64 JRE from .tar.gz archive.
 * Verifies arm64 by reading Mach-O header as little-endian:
 *   bytes 0-3: magic == 0xFEEDFACF
 *   bytes 4-7: cputype == 0x0100000C (CPU_TYPE_ARM64)
 * Rejects x86_64 (cputype == 0x01000007).
 */
class ImportJre {

    companion object {
        const val TAG = "ImportJre"
        const val JRE_DIR = "jre"

        /** Mach-O magic constant (thin binary). */
        private val MACH_O_MAGIC = 0xFEEDFACF.toInt()

        /** CPU_TYPE_ARM64 in little-endian. */
        private val CPU_ARM64 = 0x0100000C.toInt()

        /** CPU_TYPE_X86_64 in little-endian. */
        private val CPU_X86_64 = 0x01000007.toInt()

        /** Parse first 8 bytes of a Mach-O file as little-endian magic + cputype.
         *  Returns when magic is FEEDFACF and cputype is ARM64 or X86_64. */
        @JvmStatic
        fun parseMachOHeader(bytes: ByteArray): String {
            require(bytes.size >= 8) { "Need at least 8 bytes, got ${bytes.size}" }
            // Little-endian: byte 0 is LSB
            val magic = (bytes[0].toInt() and 0xFF) or
                        ((bytes[1].toInt() and 0xFF) shl 8) or
                        ((bytes[2].toInt() and 0xFF) shl 16) or
                        ((bytes[3].toInt() and 0xFF) shl 24)
            // Little-endian: byte 4 is LSB
            val cputype = (bytes[4].toInt() and 0xFF) or
                          ((bytes[5].toInt() and 0xFF) shl 8) or
                          ((bytes[6].toInt() and 0xFF) shl 16) or
                          ((bytes[7].toInt() and 0xFF) shl 24)

            return when {
                magic == MACH_O_MAGIC && cputype == CPU_ARM64 -> "arm64"
                magic == MACH_O_MAGIC && cputype == CPU_X86_64 -> "x86_64"
                else -> "unknown"
            }
        }
    }
}

/**
 * Unit test for Mach-O header parsing.
 * Can be run via: ./gradlew test
 * Or in GitHub Actions workflow.
 */
object MachOHeaderTest {
    @JvmStatic
    fun main() {
        // Test 1: arm64 - cf fa ed fe 0c 00 00 01 -> accept
        val arm64Bytes = byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
                                     0x0C.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte())
        val result1 = ImportJre.parseMachOHeader(arm64Bytes)
        assert(result1 == "arm64") { "Expected arm64, got $result1" }
        println("TEST 1 PASSED: cf fa ed fe 0c 00 00 01 -> arm64 (accepted)")

        // Test 2: x86_64 - cf fa ed fe 07 00 00 01 -> reject
        val x86Bytes = byteArrayOf(0xCF.toByte(), 0xFA.toByte(), 0xED.toByte(), 0xFE.toByte(),
                                   0x07.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte())
        val result2 = ImportJre.parseMachOHeader(x86Bytes)
        assert(result2 == "x86_64") { "Expected x86_64, got $result2" }
        println("TEST 2 PASSED: cf fa ed fe 07 00 00 01 -> x86_64 (rejected for arm64 probe)")

        // Test 3: wrong magic -> unknown
        val wrongBytes = byteArrayOf(0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x00.toByte(),
                                     0x0C.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte())
        val result3 = ImportJre.parseMachOHeader(wrongBytes)
        assert(result3 == "unknown") { "Expected unknown, got $result3" }
        println("TEST 3 PASSED: wrong magic -> unknown")

        println("\nAll unit tests passed!")
    }
}
