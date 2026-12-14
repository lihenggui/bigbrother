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

import android.content.ContentResolver
import android.os.Bundle

private typealias ContactCell = (String) -> String?

/** Parse once per request. Only approved values are evaluated, never SQL on a real provider. */
internal fun interface ContactFilter {
    fun matches(cell: ContactCell): Boolean

    companion object {
        private val all = ContactFilter { true }
        private val none = ContactFilter { false }
        private val token = Regex("""\s+|[a-zA-Z_0-9.]+|'[^']*'|>=|<=|<>|!=|==|[=><(),?]""")

        fun parse(bundle: Bundle?): ContactFilter {
            val sql = bundle?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION) ?: return all
            val args = bundle.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS).orEmpty()
            if (sql.length > 4096 || args.size > 256) return none
            val tokens = mutableListOf<String>()
            var start = 0
            while (start < sql.length) {
                val next = token.matchAt(sql, start) ?: return none
                if (next.value.isNotBlank()) tokens += next.value
                start = next.range.last + 1
            }
            if (tokens.isEmpty()) return all
            return try {
                Parser(tokens, args.iterator()).parse()
            } catch (_: IllegalArgumentException) {
                // An unsupported predicate matches no rows.
                none
            }
        }
    }
}

private class Parser(private val tokens: List<String>, private val values: Iterator<String>) {
    private var position = 0

    fun parse(): ContactFilter {
        val filter = expression(0)
        require(position == tokens.size && !values.hasNext())
        return filter
    }

    private fun take() = requireNotNull(tokens.getOrNull(position++))
    private fun accept(word: String): Boolean {
        if (!word.equals(tokens.getOrNull(position), true)) return false
        position++
        return true
    }

    private fun value(): String {
        val text = take()
        if (text == "?") {
            require(values.hasNext())
            return requireNotNull(values.next())
        }
        if (text.startsWith('\'')) return text.removeSurrounding("'")
        require(text.all(Char::isDigit))
        return text
    }

    private fun expression(depth: Int): ContactFilter {
        require(depth <= 16)
        val alternatives = mutableListOf<List<ContactFilter>>()
        do {
            val group = mutableListOf<ContactFilter>()
            do {
                group += if (accept("(")) {
                    val nested = expression(depth + 1)
                    require(accept(")"))
                    nested
                } else {
                    predicate()
                }
            } while (accept("and"))
            alternatives += group
        } while (accept("or"))
        return ContactFilter { cell -> alternatives.any { group -> group.all { it.matches(cell) } } }
    }

    private fun predicate(): ContactFilter {
        val name = take().substringAfterLast('.').lowercase()
        if (name == "1") {
            if (accept("=")) require(accept("1"))
            return ContactFilter { true }
        }
        if (accept("is")) {
            val negated = accept("not")
            require(accept("null"))
            return ContactFilter { cell -> (cell(name) == null) != negated }
        }
        if (accept("in")) {
            require(accept("("))
            val choices = mutableSetOf<String>()
            do {
                choices += value()
            } while (accept(","))
            require(accept(")"))
            return ContactFilter { cell -> cell(name) in choices }
        }
        val op = take().lowercase()
        require(op in listOf("=", "==", "!=", "<>", ">", "<", ">=", "<=", "like"))
        val expected = value()
        return ContactFilter { cell -> cell(name)?.let { compare(it, op, expected) } ?: false }
    }

    private fun compare(actual: String, op: String, expected: String): Boolean {
        when (op) {
            "=", "==" -> return actual == expected

            "!=", "<>" -> return actual != expected

            "like" -> {
                val text = expected.trim('%')
                if ('%' in text || '_' in text) return false
                return when {
                    expected.startsWith('%') && expected.endsWith('%') -> actual.contains(text, true)
                    expected.startsWith('%') -> actual.endsWith(text, true)
                    expected.endsWith('%') -> actual.startsWith(text, true)
                    else -> actual.equals(text, true)
                }
            }
        }
        val a = actual.toLongOrNull() ?: return false
        val b = expected.toLongOrNull() ?: return false
        return when (op) {
            ">" -> a > b
            "<" -> a < b
            ">=" -> a >= b
            else -> a <= b
        }
    }
}
