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

package li.mercury.bigbrother.feature.jail.impl

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import li.mercury.bigbrother.core.common.di.ApplicationScope
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.ui.GlobalPreset
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import javax.inject.Inject
import javax.inject.Singleton

/** Preset selector override while global Jail writes are queued or running. */
sealed interface PendingPreset {
    /** No override: derive the active preset from daemon readback. */
    data object None : PendingPreset

    /** Show [preset] as selected while its write is in flight. */
    data class Selected(val preset: GlobalPreset) : PendingPreset

    /** A manual edit to a preset item is queued, so neither built-in preset stays checked. */
    data object Custom : PendingPreset
}

internal data class GlobalMutationState(
    val applyingPreset: Boolean = false,
    val pendingPreset: PendingPreset = PendingPreset.None,
)

private sealed interface GlobalMutation {
    data class Preset(
        val preset: GlobalPreset,
        val sdkInt: Int,
        val onError: (LoadFailure) -> Unit,
        val onSettled: () -> Unit,
    ) : GlobalMutation

    data class Action(
        val block: suspend () -> Unit,
        val onError: (LoadFailure) -> Unit,
        val onSettled: () -> Unit,
    ) : GlobalMutation
}

/** What applying the preset to the [global] settings sets. The chosen chip is part of no preset and stays while its item is on. */
internal fun GlobalPreset.changes(global: Map<SandboxItem, SandboxMode>, sdkInt: Int = Build.VERSION.SDK_INT): Map<SandboxItem, SandboxMode> {
    val chip = global[SandboxItem.CPU_INFO]?.takeIf { it.isOn } ?: return modes(sdkInt)
    return modes(sdkInt) + (SandboxItem.CPU_INFO to chip)
}

/**
 * Serializes global Jail writes in user order across ViewModel lifecycles so
 * leaving and reopening Jail settings cannot let an older preset overwrite a newer choice.
 */
@Singleton
class JailGlobalMutations @Inject constructor(
    private val sandboxRepository: SandboxRepository,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val queueLock = Any()
    private val pendingMutations = ArrayDeque<GlobalMutation>()
    private var draining = false

    private val mutableState = MutableStateFlow(GlobalMutationState())
    internal val state: StateFlow<GlobalMutationState> = mutableState.asStateFlow()

    fun choose(
        item: SandboxItem,
        mode: SandboxMode,
        onError: (LoadFailure) -> Unit,
        onSettled: () -> Unit,
        onApplied: () -> Unit = {},
    ) {
        val shouldDrain = synchronized(queueLock) {
            pendingMutations.addLast(
                GlobalMutation.Action(
                    block = {
                        sandboxRepository.setGlobal(mapOf(item to mode))
                        onApplied()
                    },
                    onError = onError,
                    onSettled = onSettled,
                ),
            )
            // Only edits to items covered by the built-in presets can invalidate the pending preset. The chosen chip is part of none.
            if (item in ITEM_ORDER && !(item == SandboxItem.CPU_INFO && mode.isOn) && (draining || mutableState.value.pendingPreset != PendingPreset.None)) {
                mutableState.update { it.copy(pendingPreset = PendingPreset.Custom) }
            }
            !draining.also { draining = true }
        }
        if (shouldDrain) drain()
    }

    fun applyPreset(
        preset: GlobalPreset,
        sdkInt: Int,
        onError: (LoadFailure) -> Unit,
        onSettled: () -> Unit,
    ) {
        val shouldDrain = synchronized(queueLock) {
            val replacement = GlobalMutation.Preset(preset, sdkInt, onError, onSettled)
            // Coalesce consecutive queued presets without reordering ahead of any manual edit.
            if (pendingMutations.lastOrNull() is GlobalMutation.Preset) {
                pendingMutations[pendingMutations.lastIndex] = replacement
            } else {
                pendingMutations.addLast(replacement)
            }
            mutableState.update { it.copy(applyingPreset = true, pendingPreset = PendingPreset.Selected(preset)) }
            !draining.also { draining = true }
        }
        if (shouldDrain) drain()
    }

    fun enqueue(
        onError: (LoadFailure) -> Unit,
        onSettled: () -> Unit,
        block: suspend () -> Unit,
    ) {
        val shouldDrain = synchronized(queueLock) {
            pendingMutations.addLast(GlobalMutation.Action(block, onError, onSettled))
            !draining.also { draining = true }
        }
        if (shouldDrain) drain()
    }

    private fun drain() {
        appScope.launch {
            var lastSettled: (() -> Unit)? = null
            try {
                while (true) {
                    val mutation = synchronized(queueLock) {
                        if (pendingMutations.isEmpty()) {
                            draining = false
                            mutableState.update { it.copy(applyingPreset = false, pendingPreset = PendingPreset.None) }
                            null
                        } else {
                            pendingMutations.removeFirst()
                        }
                    } ?: break
                    try {
                        when (mutation) {
                            is GlobalMutation.Preset -> {
                                // Send the full preset map so the daemon diffs against its authoritative
                                // settings even if the cached global map became stale via CLI changes.
                                // Only the chosen chip comes from that map.
                                sandboxRepository.setGlobal(mutation.preset.changes(sandboxRepository.global.value.orEmpty(), mutation.sdkInt))
                                lastSettled = mutation.onSettled
                            }

                            is GlobalMutation.Action -> {
                                mutation.block()
                                lastSettled = mutation.onSettled
                            }
                        }
                    } catch (e: RecordsException) {
                        val failure = e.toLoadFailure()
                        when (mutation) {
                            is GlobalMutation.Preset -> mutation.onError(failure)
                            is GlobalMutation.Action -> mutation.onError(failure)
                        }
                    }
                    synchronized(queueLock) {
                        if (mutation is GlobalMutation.Preset && pendingMutations.none { it is GlobalMutation.Preset }) {
                            mutableState.update { current ->
                                current.copy(
                                    applyingPreset = false,
                                    pendingPreset = if (pendingMutations.isEmpty()) PendingPreset.None else current.pendingPreset,
                                )
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                synchronized(queueLock) {
                    pendingMutations.clear()
                    draining = false
                    mutableState.update { it.copy(applyingPreset = false, pendingPreset = PendingPreset.None) }
                }
                throw e
            }
            lastSettled?.invoke()
        }
    }
}
