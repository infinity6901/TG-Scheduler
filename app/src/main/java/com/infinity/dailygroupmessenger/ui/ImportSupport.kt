package com.infinity.dailygroupmessenger.ui

import java.io.File
import java.io.IOException
import java.io.InputStream

/** Pure, JVM-testable helpers for files picked through the Storage Access Framework. */
internal object ImportSupport {
    const val MAX_SCRIPT_BYTES = 512 * 1024L
    const val MAX_HELPER_BYTES = 512 * 1024L
    const val MAX_ENV_BYTES = 128 * 1024L

    private val HELPER_NAME = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}\\.py")

    /**
     * A content provider chooses the display name, so it is untrusted input. Only a plain file name
     * (no separators, no `..`, no control characters, `.py` extension) is accepted; anything else is null.
     */
    fun sanitizeHelperName(raw: String?): String? {
        val name = raw?.trim().orEmpty()
        return if (HELPER_NAME.matches(name)) name else null
    }

    /** True when [child] resolves to a location inside [dir] (symlinks and `..` resolved). */
    fun isInside(dir: File, child: File): Boolean =
        child.canonicalFile.toPath().startsWith(dir.canonicalFile.toPath())

    /**
     * Streams [input] into [target] through a temporary file, so a failure or an oversized provider
     * document never leaves a truncated file behind. Returns the number of bytes written.
     */
    fun copyBounded(input: InputStream, target: File, maxBytes: Long): Long {
        val dir = target.parentFile ?: throw IOException("Target has no parent directory")
        dir.mkdirs()
        val tmp = File(dir, "${target.name}.${System.nanoTime()}.part")
        var total = 0L
        try {
            tmp.outputStream().use { out ->
                val buffer = ByteArray(8 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) throw IOException("File is larger than ${maxBytes / 1024} KiB")
                    out.write(buffer, 0, n)
                }
            }
            if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
        } finally {
            tmp.delete()
        }
        return total
    }

    fun readTextBounded(input: InputStream, maxBytes: Long): String {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("File is larger than ${maxBytes / 1024} KiB")
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
