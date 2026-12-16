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

internal fun previewText(value: CharSequence?): String? {
    if (value !is String || value.length !in 1..512) return null
    // Reject invisible directional overrides and control sequences rather than render misleading text.
    return value.takeUnless { it.any { c -> c.category == CharCategory.FORMAT || (c.isISOControl() && c !in "\n\r\t") } }
}

/** Strips bidi overrides, control characters and newlines from an app label shown in the prompt. */
internal fun sanitizeAppLabel(label: CharSequence?, fallback: String): String {
    val raw = label?.toString().orEmpty()
    val cleaned = buildString(minOf(raw.length, MAX_LABEL_LENGTH)) {
        var lastWasSpace = false
        var i = 0
        while (i < raw.length && length < MAX_LABEL_LENGTH) {
            val codePoint = Character.codePointAt(raw, i)
            val charCount = Character.charCount(codePoint)
            i += charCount
            if (Character.getType(codePoint) == Character.FORMAT.toInt()) continue
            val isSpace = Character.isISOControl(codePoint) || Character.isWhitespace(codePoint)
            if (isSpace) {
                if (!lastWasSpace && isNotEmpty()) {
                    append(' ')
                    lastWasSpace = true
                }
            } else {
                if (length + charCount > MAX_LABEL_LENGTH) break
                appendCodePoint(codePoint)
                lastWasSpace = false
            }
        }
    }.trim()
    return cleaned.ifEmpty { fallback }
}

private const val MAX_LABEL_LENGTH = 64
