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

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/** Only the sandbox worker reads and replaces this file. No package names or clipboard data. */
internal class ClipboardStore(private val directory: File) {
    private val file = File(directory, "clipboard")

    fun read(): Map<ClipboardDecisionKey, ClipboardChoice> {
        try {
            check(Files.size(file.toPath()) <= 4_500_000L)
        } catch (_: NoSuchFileException) {
            return emptyMap()
        }
        return buildMap {
            file.forEachLine { line ->
                val fields = line.split(' ')
                check(fields.size == 3 || fields.size == 4)
                val key = checkNotNull(ClipboardKey.parse(fields[0], fields[1]))
                val (operation, actionField) = if (fields.size == 3) {
                    ClipboardOperation.READ to fields[2]
                } else {
                    checkNotNull(ClipboardOperation.parse(fields[2])) to fields[3]
                }
                val decisionKey = ClipboardDecisionKey(key, operation)
                check(decisionKey !in this)
                val allow = when (actionField) {
                    "allow" -> true
                    "deny" -> false
                    else -> error("invalid decision")
                }
                put(decisionKey, ClipboardChoice(allow, 0L))
            }
        }
    }

    fun write(choices: Map<ClipboardDecisionKey, ClipboardChoice>) {
        val permanent = choices.filterValues { it.until == 0L }
        if (permanent.isEmpty()) {
            Files.deleteIfExists(file.toPath())
            return
        }
        val ordered = permanent.entries.sortedWith(
            compareBy({ it.key.key.uid }, { it.key.operation.ordinal }),
        )
        val temporary = File.createTempFile("clipboard", ".tmp", directory)
        try {
            FileOutputStream(temporary).use { output ->
                val text = buildString {
                    for ((decisionKey, choice) in ordered) {
                        val action = if (choice.allowed) "allow" else "deny"
                        append("${decisionKey.key.uid} ${decisionKey.key.token} ${decisionKey.operation.wire} $action\n")
                    }
                }
                output.write(text.encodeToByteArray())
                output.fd.sync()
            }
            check(temporary.renameTo(file))
        } finally {
            // A successful rename already removed the temporary name.
            temporary.delete()
        }
    }
}

/** All disk access is sequenced with verified policy reloads on the sandbox worker. */
internal class ClipboardPersistence(private val gate: ClipboardConsent, private val store: ClipboardStore, private val onFailure: () -> Unit) {
    private var saved: Map<ClipboardDecisionKey, ClipboardChoice>? = null
    private var reported = false

    fun reload(snapshot: SandboxList.Snapshot) {
        // The hook can start before the daemon publishes the first policy of this boot.
        if (saved == null && snapshot.revision == "none") {
            gate.replace(snapshot)
            return
        }
        val initial = if (saved == null) {
            try {
                store.read().also { saved = it }
            } catch (_: Exception) {
                report()
                emptyMap()
            }
        } else {
            emptyMap()
        }
        gate.replace(snapshot, initial)
        save()
    }

    fun save() {
        // A failed read is not evidence that no previous choices exist.
        if (saved == null) return
        val permanent = gate.choices().filterValues { it.until == 0L }
        if (permanent == saved) return
        try {
            store.write(permanent)
            saved = permanent
        } catch (_: Exception) {
            report()
        }
    }

    private fun report() {
        if (!reported) onFailure()
        reported = true
    }
}

internal fun ClipboardConsent.choiceStatus(): String = buildString {
    val ordered = choices().entries.sortedWith(
        compareBy({ it.key.key.uid }, { it.key.operation.ordinal }),
    )
    for ((decisionKey, choice) in ordered) {
        val answer = if (choice.allowed) "allow" else "deny"
        append("clipboard_choice=${decisionKey.key.uid} ${decisionKey.operation.wire} $answer ${choice.until}\n")
    }
}
