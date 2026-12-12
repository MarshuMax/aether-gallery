package com.midrive.core.micloud.util

/**
 * Enforces Xiaomi Cloud Drive filename & folder name validation and sanitization rules
 * per verified API spec §6 (error code 10002).
 *
 * Rules:
 * - Character length <= 200 AND UTF-8 byte length <= 380 (server rejects at ~381-383 bytes)
 * - Disallowed characters: / \ : * ? < > | " and ASCII control chars (0x00..0x1F, 0x7F)
 * - Disallowed names: empty, ".", "..", "...", leading or trailing ASCII space
 * - Allowed: leading/trailing dot (e.g. ".hidden", "end."), NBSP, emoji, CJK, Windows reserved names
 */
object MiDriveNameRules {

    const val MAX_CHARS: Int = 200
    const val MAX_UTF8_BYTES: Int = 380

    private const val FALLBACK_NAME: String = "unnamed"
    private const val MAX_PRESERVED_EXT_CHARS: Int = 32
    private const val MAX_PRESERVED_EXT_BYTES: Int = 64

    private val FORBIDDEN_EXACT_NAMES: Set<String> = setOf(".", "..", "...")

    private fun isIllegalChar(ch: Char): Boolean = when (ch) {
        '/', '\\', ':', '*', '?', '<', '>', '|', '"' -> true
        else -> ch.code < 0x20 || ch.code == 0x7F
    }

    /**
     * Returns true iff [name] satisfies all Xiaomi Cloud Drive name rules.
     */
    fun validateName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name in FORBIDDEN_EXACT_NAMES) return false
        if (name.first() == ' ' || name.last() == ' ') return false
        if (name.length > MAX_CHARS) return false
        if (name.toByteArray(Charsets.UTF_8).size > MAX_UTF8_BYTES) return false
        for (i in name.indices) {
            if (isIllegalChar(name[i])) return false
        }
        return true
    }

    /**
     * Sanitizes [rawName] into a valid Xiaomi Cloud Drive file or folder name:
     * - Strips illegal characters and control characters
     * - Trims leading/trailing ASCII spaces
     * - Avoids empty string and ".", "..", "..."
     * - Truncates safely on Unicode code point boundaries preserving file extension
     *   so result is <= 200 UTF-16 chars AND <= 380 UTF-8 bytes
     */
    fun sanitizeFileName(rawName: String): String {
        val stripped = buildString(rawName.length) {
            for (i in rawName.indices) {
                val ch = rawName[i]
                if (!isIllegalChar(ch)) {
                    append(ch)
                }
            }
        }

        val trimmed = stripped.trim { it == ' ' }
        if (trimmed.isEmpty() || trimmed in FORBIDDEN_EXACT_NAMES) {
            return FALLBACK_NAME
        }

        val truncated = truncatePreservingExtension(trimmed)
        val finalName = truncated.trim { it == ' ' }
        return if (finalName.isEmpty() || finalName in FORBIDDEN_EXACT_NAMES) {
            FALLBACK_NAME
        } else {
            finalName
        }
    }

    private fun truncatePreservingExtension(name: String): String {
        if (name.length <= MAX_CHARS && name.toByteArray(Charsets.UTF_8).size <= MAX_UTF8_BYTES) {
            return name
        }

        val lastDot = name.lastIndexOf('.')
        val hasPreservableExtension = lastDot > 0 && lastDot < name.length - 1
        val ext = if (hasPreservableExtension) {
            val candidate = name.substring(lastDot)
            val candidateBytes = candidate.toByteArray(Charsets.UTF_8).size
            if (candidate.length <= MAX_PRESERVED_EXT_CHARS && candidateBytes <= MAX_PRESERVED_EXT_BYTES) {
                candidate
            } else {
                ""
            }
        } else {
            ""
        }

        val stem = if (ext.isNotEmpty()) name.substring(0, lastDot) else name
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        val maxStemChars = MAX_CHARS - ext.length
        val maxStemBytes = MAX_UTF8_BYTES - extBytes

        val truncatedStem = truncateByCodePoint(stem, maxStemChars, maxStemBytes).trimEnd { it == ' ' }
        return if (ext.isNotEmpty()) {
            truncatedStem + ext
        } else {
            truncatedStem
        }
    }

    private fun truncateByCodePoint(text: String, maxChars: Int, maxUtf8Bytes: Int): String {
        if (maxChars <= 0 || maxUtf8Bytes <= 0 || text.isEmpty()) return ""
        val sb = StringBuilder(minOf(text.length, maxChars))
        var usedChars = 0
        var usedBytes = 0
        var idx = 0
        while (idx < text.length) {
            val cp = Character.codePointAt(text, idx)
            val cpChars = Character.charCount(cp)
            val cpBytes = utf8ByteLength(cp)
            if (usedChars + cpChars > maxChars || usedBytes + cpBytes > maxUtf8Bytes) {
                break
            }
            sb.appendCodePoint(cp)
            usedChars += cpChars
            usedBytes += cpBytes
            idx += cpChars
        }
        return sb.toString()
    }

    private fun utf8ByteLength(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}
