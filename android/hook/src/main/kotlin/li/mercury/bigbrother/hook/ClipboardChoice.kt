/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.hook

internal enum class ClipboardOperation(val wire: String) {
    READ("read"),
    WRITE("write"),
    ;

    companion object {
        fun parse(value: String): ClipboardOperation? = entries.firstOrNull { it.wire == value }
    }
}

internal sealed interface ClipboardPromptContent {
    val operation: ClipboardOperation

    data class Read(val text: String) : ClipboardPromptContent {
        override val operation: ClipboardOperation get() = ClipboardOperation.READ
    }

    data class Write(val text: String?) : ClipboardPromptContent {
        override val operation: ClipboardOperation get() = ClipboardOperation.WRITE
    }

    data object WriteSensitive : ClipboardPromptContent {
        override val operation: ClipboardOperation get() = ClipboardOperation.WRITE
    }

    data object Clear : ClipboardPromptContent {
        override val operation: ClipboardOperation get() = ClipboardOperation.WRITE
    }
}

internal enum class Remember(val minutes: Int) {
    ONCE(0),
    FIVE(5),
    HOUR(60),
    ALWAYS(-1),
    ;

    fun choice(allow: Boolean, now: Long): ClipboardChoice? = when (this) {
        ONCE -> null
        ALWAYS -> ClipboardChoice(allow, 0L)
        else -> ClipboardChoice(allow, now + minutes * 60_000L)
    }
}

internal data class ClipboardChoice(val allowed: Boolean, val until: Long) {
    fun valid(now: Long): Boolean = until == 0L || now < until
}

internal data class ClipboardKey(val uid: Int, val token: String) {
    companion object {
        private val validToken = Regex("[0-9a-f]{32}")

        fun parse(uid: String, token: String): ClipboardKey? {
            val app = uid.toIntOrNull() ?: return null
            if (app !in FIRST_APPLICATION_UID until PER_USER_RANGE || !validToken.matches(token)) return null
            return ClipboardKey(app, token)
        }
    }
}

internal data class ClipboardDecisionKey(val key: ClipboardKey, val operation: ClipboardOperation)

internal fun previewText(value: CharSequence?): String? {
    if (value !is String || value.length !in 1..512) return null
    // Reject invisible directional overrides and control sequences rather than render misleading text.
    return value.takeUnless { it.any { c -> c.category == CharCategory.FORMAT || (c.isISOControl() && c !in "\n\r\t") } }
}

/**
 * Produces a display-safe preview of text an app is about to write to the clipboard.
 * Strips directional overrides and control characters and truncates long clips instead
 * of blocking the write, because the user may intentionally copy long or rich text.
 */
internal fun writePreviewText(value: CharSequence?): String? {
    if (value == null || value.isEmpty()) return null
    val out = StringBuilder(minOf(value.length, WRITE_PREVIEW_LIMIT + 1))
    val scanLimit = minOf(value.length, WRITE_SCAN_LIMIT)
    var truncated = false
    var i = 0
    while (i < scanLimit) {
        val cp = Character.codePointAt(value, i)
        val step = Character.charCount(cp)
        if (i + step > scanLimit) break
        val type = Character.getType(cp)
        if (type == Character.FORMAT.toInt() || (Character.isISOControl(cp) && cp != '\n'.code && cp != '\r'.code && cp != '\t'.code)) {
            i += step
            continue
        }
        if (out.length + step > WRITE_PREVIEW_LIMIT) {
            truncated = true
            break
        }
        out.appendCodePoint(cp)
        i += step
    }
    if (i < value.length && !truncated) truncated = true
    if (out.isBlank()) return null
    if (truncated) out.append('\u2026')
    return out.toString()
}

private const val WRITE_PREVIEW_LIMIT = 512
private const val WRITE_SCAN_LIMIT = 4096

/** Cleans an untrusted application label before rendering it inside system_server. */
internal fun sanitizeAppLabel(label: CharSequence?, fallback: String): String {
    val raw = label?.toString().orEmpty()
    val cleaned = buildString(raw.length) {
        var space = false
        for (c in raw) {
            when {
                c.category == CharCategory.FORMAT -> Unit

                c.isWhitespace() || c.isISOControl() -> {
                    if (isNotEmpty()) space = true
                }

                else -> {
                    if (space) {
                        append(' ')
                        space = false
                    }
                    append(c)
                }
            }
        }
    }
    if (cleaned.isEmpty()) return fallback
    if (cleaned.length <= MAX_APP_LABEL_LENGTH) return cleaned
    val end = if (Character.isHighSurrogate(cleaned[MAX_APP_LABEL_LENGTH - 1])) MAX_APP_LABEL_LENGTH - 1 else MAX_APP_LABEL_LENGTH
    return cleaned.substring(0, end)
}

private const val MAX_APP_LABEL_LENGTH = 64
