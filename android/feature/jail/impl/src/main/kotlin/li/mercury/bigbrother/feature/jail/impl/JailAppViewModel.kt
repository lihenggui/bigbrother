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

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import li.mercury.bigbrother.core.common.di.ApplicationScope
import li.mercury.bigbrother.core.common.di.CurrentUserId
import li.mercury.bigbrother.core.common.dispatchers.BigBrotherDispatchers.DEFAULT
import li.mercury.bigbrother.core.common.dispatchers.Dispatcher
import li.mercury.bigbrother.core.data.RecordsException
import li.mercury.bigbrother.core.data.repository.AccessRepository
import li.mercury.bigbrother.core.data.repository.AppInfoRepository
import li.mercury.bigbrother.core.data.repository.HookStatusRepository
import li.mercury.bigbrother.core.data.repository.InstalledAppRepository
import li.mercury.bigbrother.core.data.repository.NetworkRepository
import li.mercury.bigbrother.core.data.repository.SandboxRepository
import li.mercury.bigbrother.core.data.repository.SandboxStorageRepository
import li.mercury.bigbrother.core.data.toLoadFailure
import li.mercury.bigbrother.core.model.AppInfo
import li.mercury.bigbrother.core.model.AppSummary
import li.mercury.bigbrother.core.model.Chip
import li.mercury.bigbrother.core.model.HookScopes
import li.mercury.bigbrother.core.model.LoadFailure
import li.mercury.bigbrother.core.model.SandboxItem
import li.mercury.bigbrother.core.model.SandboxMode
import li.mercury.bigbrother.core.model.SandboxPart
import li.mercury.bigbrother.core.model.SandboxedApp
import li.mercury.bigbrother.core.model.SystemHooks
import li.mercury.bigbrother.core.model.TimeRange
import li.mercury.bigbrother.core.model.labelOrPackageName
import li.mercury.bigbrother.core.model.userIdOf
import li.mercury.bigbrother.core.ui.ITEM_ORDER
import li.mercury.bigbrother.core.ui.SandboxItemGroup
import li.mercury.bigbrother.core.ui.ScopeMonitor
import li.mercury.bigbrother.feature.jail.impl.storage.AppStorageSummaryState
import li.mercury.bigbrother.feature.jail.impl.storage.ReleasePrompt

@Immutable
data class JailAppUiState(
    val packageName: String = "",
    /**
     * Null until read. Once the app has left the sandbox, the one read last:
     * the page shows the app as it was while it leaves.
     */
    val app: SandboxedApp? = null,
    val info: AppInfo? = null,
    /** The Android user the app belongs to, if not the one this app runs as. */
    val otherUser: Int? = null,
    val global: Map<SandboxItem, SandboxMode> = emptyMap(),
    /**
     * The permissions the app asks for: which items are folded away. Null if not
     * known, for an app not installed for this app's user.
     */
    val requested: Set<String>? = null,
    /** How many destinations it reached in the last 24 hours; null if not read. */
    val destinations: Int? = null,
    val destinationsFailure: LoadFailure? = null,
    /** What the app accessed in the last 24 hours, for the link to its records; null if nothing or not read. */
    val records: AppSummary? = null,
    /** Latest recorded access (epochSeconds) within the last hour for each sandbox item. */
    val recentActivity: Map<SandboxItem, Long> = emptyMap(),
    /** The chips with instructions this device lacks; empty if not read. */
    val exceedingChips: Set<Chip> = emptySet(),
    /** Summary of files stored inside this app's isolated storage directory; null if omitted. */
    val storage: AppStorageSummaryState? = null,
    val loading: Boolean = true,
    val releasing: Boolean = false,
    val releasePrompt: ReleasePrompt? = null,
    val failure: LoadFailure? = null,
    /** Why the last change was not made, to be told once. */
    val error: LoadFailure? = null,
    /** Set when export-before-release could not move every file, to be told once. */
    val releaseIncomplete: Boolean = false,
    /**
     * The app is no longer in the sandbox, taken out from here or elsewhere,
     * or uninstalled: the page leaves.
     */
    val left: Boolean = false,
    val scopes: HookScopes = HookScopes(),
) {
    val name: String get() = info.labelOrPackageName(packageName)

    /** The mode the global settings give [item]. */
    fun globalMode(item: SandboxItem): SandboxMode = global[item] ?: item.default

    /**
     * Whether [item] is custom for the app: it has a setting of its own,
     * which keeps applying whatever the global settings later say, even
     * one that equals the global mode now.
     */
    fun isCustom(item: SandboxItem): Boolean = app?.settings?.containsKey(item) == true

    /** The global mode a custom [item] can be reset to; null when it is not custom. */
    fun resetTo(item: SandboxItem): SandboxMode? = globalMode(item).takeIf { isCustom(item) }

    /** Whether any item that resetting all of them covers is custom. */
    val hasCustomItems: Boolean get() = RESET_ITEMS.any(::isCustom)

    internal val hooks: SystemHooks = scopes.systemHooks(app?.hookHealth.orEmpty())

    /** What the closed advanced options have to report. */
    internal val advancedUnmet: UnmetItems = app?.let { SandboxItemGroup.ADVANCED.unmetItems(it::modeOf, it::knownUnmet, hooks) } ?: UnmetItems()

    /** Why hooks that the items of this app need are not in place. */
    internal val hookNotices: List<HookNotice> = hooks.notices(listOfNotNull(app?.lacking))
}

/** The items "Reset all to global settings" has follow the global settings again. */
private val RESET_ITEMS: List<SandboxItem> = ITEM_ORDER + SandboxItem.NETWORK

/** What the sandbox keeps from one app, item by item. */
@HiltViewModel(assistedFactory = JailAppViewModel.Factory::class)
class JailAppViewModel @AssistedInject constructor(
    @Assisted private val uid: Int,
    @Assisted private val packageName: String,
    private val sandboxRepository: SandboxRepository,
    private val storageRepository: SandboxStorageRepository,
    private val appInfoRepository: AppInfoRepository,
    private val installedAppRepository: InstalledAppRepository,
    private val networkRepository: NetworkRepository,
    private val accessRepository: AccessRepository,
    hookStatusRepository: HookStatusRepository,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @CurrentUserId currentUserId: Int,
    @Dispatcher(DEFAULT) private val defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(uid: Int, packageName: String): JailAppViewModel
    }

    private val initial = JailAppUiState(
        packageName = packageName,
        otherUser = userIdOf(uid).takeIf { it != currentUserId },
        storage = AppStorageSummaryState.Loading,
    )
    private val load = MutableStateFlow(initial)
    private val monitor = ScopeMonitor(hookStatusRepository.scopes)
    private var storageReadJob: Job? = null

    /** Taken out from here: the page leaves even if the list is not read again. */
    private val releasedHere = MutableStateFlow(false)

    val uiState: StateFlow<JailAppUiState> = combine(
        sandboxRepository.apps,
        sandboxRepository.global,
        combine(load, sandboxRepository.status, monitor.scopes) { loaded, status, scopes ->
            loaded.copy(exceedingChips = status?.exceedingChips.orEmpty(), scopes = scopes ?: HookScopes())
        },
        releasedHere,
    ) { apps, global, loaded, released ->
        val app = apps?.firstOrNull { it.uid == uid && it.enabled }
        loaded.copy(
            app = app,
            global = global.orEmpty(),
            left = released || (!loaded.loading && loaded.failure == null && apps != null && app == null),
        )
    }.runningReduce { shown, next ->
        // Going straight from the app to leaving: not by a page without it.
        if (next.left && next.app == null) next.copy(app = shown.app) else next
    }.flowOn(defaultDispatcher).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)

    fun refresh() {
        monitor.refresh()
        viewModelScope.launch {
            try {
                // Read again each time: what is in effect for the app is
                // found when the list is read.
                sandboxRepository.refresh()
                val info = appInfoRepository.getAppInfo(packageName)
                val requested = installedAppRepository.getRequestedPermissions(packageName)
                load.update { it.copy(info = info, requested = requested, loading = false, failure = null) }
                coroutineScope {
                    launch { readDestinations() }
                    launch { readRecentActivity() }
                    launch { readRecords() }
                    launch { readStatus() }
                    val storageJob = launch { readStorageSummary() }
                    storageReadJob = storageJob
                }
            } catch (e: RecordsException) {
                load.update { it.copy(loading = false, failure = e.toLoadFailure()) }
            }
        }
    }

    fun pause() = monitor.pause()

    /** While the page is visible, read back restrictions that the daemon may recover. */
    fun watchAppOps(): Job = viewModelScope.launch {
        while (true) {
            val app = sandboxRepository.apps.map(::appRecovering).filterNotNull().first()
            delay(if (app.appOpsChecking) CHECKING_REFRESH_MS else RECOVERY_REFRESH_MS)
            if (appRecovering(sandboxRepository.apps.value) != null) {
                try {
                    sandboxRepository.refresh()
                    load.update { it.copy(failure = null) }
                } catch (e: RecordsException) {
                    load.update { it.copy(failure = e.toLoadFailure()) }
                }
            }
        }
    }

    private fun appRecovering(apps: List<SandboxedApp>?): SandboxedApp? = apps?.firstOrNull { app -> app.uid == uid && app.enabled && app.unmet.values.any { parts -> parts.any(::recovers) } }

    /**
     * Whether the daemon or the hook can still put [part] in place: app ops
     * held again, audioserver taking permission answers, or the contacts
     * provider acknowledging a renewed selection after a restart.
     */
    private fun recovers(part: SandboxPart): Boolean = when (part) {
        SandboxPart.APP_OPS, SandboxPart.APP_OPS_UNKNOWN, SandboxPart.AUDIO_ANSWERS,
        SandboxPart.CONTACTS_HOOK, SandboxPart.CONTACTS_UNKNOWN,
        -> true

        else -> false
    }

    /**
     * Turns [item] on or off. On, it takes the global mode if that is on,
     * and is on otherwise.
     */
    fun setOn(item: SandboxItem, on: Boolean) {
        val global = uiState.value.globalMode(item)
        val mode = if (on) global.takeIf { it.isOn } ?: SandboxMode.ON else SandboxMode.OFF
        choose(item, mode.takeUnless { it == global })
    }

    /**
     * Sets [item] to [mode], or with null to follow the global settings.
     * Saving a contact or app list makes it independent of later global changes,
     * even when the lists match. Other items follow the global setting when
     * the chosen mode matches it.
     */
    fun choose(item: SandboxItem, mode: SandboxMode?) {
        val pinned = item == SandboxItem.INSTALLED_APPS || item == SandboxItem.CONTACTS
        change(mapOf(item to mode?.takeIf { pinned || it != uiState.value.globalMode(item) }))
    }

    /** Clears this app's remembered clipboard prompt choice without changing custom vs global inheritance. */
    fun clearClipboardChoice() {
        val app = shownApp() ?: return
        change(mapOf(SandboxItem.CLIPBOARD to app.settings[SandboxItem.CLIPBOARD]))
    }

    /**
     * Has every isolation item and the network follow the global settings
     * again. Recording and destination rules have no global setting.
     */
    fun reset() {
        change(RESET_ITEMS.associateWith { null })
    }

    /** Records the app's connections, or stops; there is no global setting to follow. */
    fun setRecording(on: Boolean) {
        change(mapOf(SandboxItem.NETWORK_RECORD to if (on) SandboxMode.ON else SandboxMode.OFF))
    }

    /**
     * Counts the destinations of the last 24 hours, for an app whose
     * connections are recorded or that has something blocked.
     */
    private suspend fun readDestinations() {
        val app = sandboxRepository.apps.value?.firstOrNull { it.uid == uid && it.enabled }
        if (app == null || (!app.modeOf(SandboxItem.NETWORK_RECORD).isOn && app.networkRules == 0 && app.recordingSince == null)) {
            load.update { it.copy(destinations = null, destinationsFailure = null) }
            return
        }
        try {
            val now = System.currentTimeMillis() / 1000
            val activity = networkRepository.getActivity(packageName, app.userId, now - DAY)
            load.update { it.copy(destinations = activity.domains.size + activity.addresses.size, destinationsFailure = null) }
        } catch (e: RecordsException) {
            load.update { it.copy(destinations = null, destinationsFailure = e.toLoadFailure()) }
        }
    }

    /** Reads what the app accessed in the range its records open in, to say it on the link to them. */
    private suspend fun readRecords() {
        val records = try {
            val apps = accessRepository.getApps(RECORDS_RANGE)
            // Every app that accessed anything is in the list: not a scan for the main thread.
            withContext(defaultDispatcher) { apps.firstOrNull { it.uid == uid } }
        } catch (_: RecordsException) {
            // The link still opens the records, which say why they cannot be read.
            null
        }
        load.update { it.copy(records = records) }
    }

    private suspend fun readStatus() {
        try {
            sandboxRepository.refreshStatus()
        } catch (_: RecordsException) {
            // Only the warning beside a chip is missing without it.
        }
    }

    /** Reads the last hour's records so isolated items touched recently can be highlighted. */
    private suspend fun readRecentActivity() {
        val app = sandboxRepository.apps.value?.firstOrNull { it.uid == uid && it.enabled }
        if (app == null) {
            load.update { it.copy(recentActivity = emptyMap()) }
            return
        }
        val recent = try {
            sandboxRepository.getRecentActivity(packageName, app.userId)
        } catch (e: RecordsException.ModuleOutdated) {
            load.update { it.copy(error = e.toLoadFailure()) }
            emptyMap()
        } catch (_: RecordsException) {
            // Recording may be stopped or unreadable; keep Jail settings usable without hints.
            emptyMap()
        }
        load.update { it.copy(recentActivity = recent) }
    }

    /** Summarizes saved files inside this exact sandbox without scanning sibling sandboxes. */
    private suspend fun readStorageSummary() {
        val app = sandboxRepository.apps.value?.firstOrNull { it.uid == uid && it.enabled }
        if (app == null) {
            load.update { it.copy(storage = AppStorageSummaryState.Unavailable()) }
            return
        }
        val state = try {
            val listing = storageRepository.listFiles(uid, packageName)
            AppStorageSummaryState.Ready(
                fileCount = listing.files.size,
                totalBytes = listing.totalBytes,
                truncated = listing.truncated,
                omitted = listing.omitted,
                installId = listing.installId,
            )
        } catch (e: RecordsException.CommandFailed) {
            val failure = e.toLoadFailure()
            if (failure == LoadFailure.Operation.STORAGE_LOCKED) {
                AppStorageSummaryState.Locked
            } else {
                AppStorageSummaryState.Unavailable(failure)
            }
        } catch (e: RecordsException.ModuleOutdated) {
            val failure = e.toLoadFailure()
            load.update { it.copy(error = failure) }
            AppStorageSummaryState.Unavailable(failure)
        } catch (e: RecordsException) {
            // Keep Jail settings usable while recording why storage could not be checked.
            AppStorageSummaryState.Unavailable(e.toLoadFailure())
        }
        load.update { it.copy(storage = state) }
    }

    /**
     * Decides whether ending isolation can proceed immediately or needs confirmation
     * because isolated storage has files (or could not be verified).
     */
    fun requestRelease() {
        shownApp() ?: return
        if (load.value.releasing) return
        viewModelScope.launch {
            load.update { it.copy(releasing = true) }
            try {
                // Join an in-flight scan, or re-scan right before releasing so files
                // saved after the screen opened are never missed.
                val inFlight = storageReadJob
                if (inFlight?.isActive == true) {
                    inFlight.join()
                    if (load.value.storage is AppStorageSummaryState.Loading) readStorageSummary()
                } else {
                    readStorageSummary()
                }
            } finally {
                load.update { it.copy(releasing = false) }
            }
            val app = shownApp() ?: return@launch
            when (val storage = load.value.storage) {
                is AppStorageSummaryState.Ready -> {
                    val installId = storage.installId.ifBlank { app.installId }
                    if (storage.hasContent) {
                        load.update {
                            it.copy(
                                releasePrompt = ReleasePrompt.WithFiles(
                                    fileCount = storage.fileCount,
                                    totalBytes = storage.totalBytes,
                                    omitted = storage.omitted,
                                    truncated = storage.truncated,
                                    installId = installId,
                                ),
                            )
                        }
                    } else {
                        release()
                    }
                }

                AppStorageSummaryState.Locked -> {
                    load.update {
                        it.copy(
                            releasePrompt = ReleasePrompt.StorageUnavailable(
                                failure = LoadFailure.Operation.STORAGE_LOCKED,
                                installId = app.installId,
                            ),
                        )
                    }
                }

                is AppStorageSummaryState.Unavailable -> {
                    load.update {
                        it.copy(
                            releasePrompt = ReleasePrompt.StorageUnavailable(
                                failure = storage.failure,
                                installId = app.installId,
                            ),
                        )
                    }
                }

                AppStorageSummaryState.Loading, null -> {
                    load.update {
                        it.copy(
                            releasePrompt = ReleasePrompt.StorageUnavailable(
                                failure = LoadFailure.Operation.COMMAND_FAILED,
                                installId = app.installId,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun dismissReleasePrompt() {
        load.update { it.copy(releasePrompt = null) }
    }

    fun release() {
        val app = shownApp() ?: return
        if (load.value.releasing) return
        val installId = currentInstallId(app)
        // Refuse stale confirmations if a replacement installation already took this UID.
        if (installId != null && app.installId.isNotBlank() && app.installId != installId) {
            load.update { it.copy(releasePrompt = null, error = LoadFailure.Operation.COMMAND_FAILED) }
            return
        }
        load.update { it.copy(releasing = true, releasePrompt = null, error = null, releaseIncomplete = false) }
        viewModelScope.launch {
            try {
                sandboxRepository.release(app.packageName, app.userId, uid = uid, installId = installId)
                releasedHere.value = true
            } catch (e: RecordsException) {
                load.update { it.copy(releasing = false, error = e.toLoadFailure()) }
            }
        }
    }

    /**
     * Exports and moves all isolated files before ending isolation. Runs on
     * [applicationScope] so navigating away cannot abandon release after files moved.
     */
    fun exportAndRelease() {
        val app = shownApp() ?: return
        if (load.value.releasing) return
        val installId = currentInstallId(app)
        if (installId != null && app.installId.isNotBlank() && app.installId != installId) {
            load.update { it.copy(releasePrompt = null, error = LoadFailure.Operation.COMMAND_FAILED) }
            return
        }
        load.update { it.copy(releasing = true, releasePrompt = null, error = null, releaseIncomplete = false) }
        val work = applicationScope.async { runExportAndRelease(app, installId) }
        viewModelScope.launch {
            when (val outcome = work.await()) {
                ExportAndReleaseOutcome.Released -> releasedHere.value = true

                ExportAndReleaseOutcome.Incomplete -> {
                    readStorageSummary()
                    load.update { it.copy(releasing = false, releaseIncomplete = true) }
                }

                is ExportAndReleaseOutcome.Failed -> {
                    readStorageSummary()
                    load.update { it.copy(releasing = false, error = outcome.failure) }
                }
            }
        }
    }

    private fun currentInstallId(app: SandboxedApp): String? {
        val fromPrompt = when (val prompt = load.value.releasePrompt) {
            is ReleasePrompt.WithFiles -> prompt.installId
            is ReleasePrompt.StorageUnavailable -> prompt.installId
            null -> ""
        }
        return fromPrompt.ifBlank {
            (load.value.storage as? AppStorageSummaryState.Ready)?.installId.orEmpty()
        }.ifBlank { app.installId }.takeIf { it.isNotBlank() }
    }

    private suspend fun runExportAndRelease(app: SandboxedApp, installId: String?): ExportAndReleaseOutcome = try {
        val exported = storageRepository.exportFiles(uid, app.packageName, paths = null, move = true, installId = installId)
        if (exported.partialFailure != null) {
            ExportAndReleaseOutcome.Failed(exported.partialFailure!!)
        } else if (exported.truncated || exported.kept > 0 || exported.skipped > 0) {
            ExportAndReleaseOutcome.Incomplete
        } else {
            // Re-check isolated storage after export in case the app saved new files while export ran.
            val remaining = storageRepository.listFiles(uid, app.packageName, installId)
            if (remaining.files.isNotEmpty() || remaining.omitted > 0 || remaining.truncated) {
                ExportAndReleaseOutcome.Incomplete
            } else {
                val verifiedInstallId = installId ?: remaining.installId.takeIf { it.isNotBlank() }
                sandboxRepository.release(app.packageName, app.userId, uid = uid, installId = verifiedInstallId)
                // Sweep any file written in the race window between the pre-release check
                // and isolation ending; the app can no longer write into isolated storage now.
                sweepPostReleaseLeftovers(app.packageName, verifiedInstallId)
                ExportAndReleaseOutcome.Released
            }
        }
    } catch (e: RecordsException) {
        ExportAndReleaseOutcome.Failed(e.toLoadFailure())
    }

    private suspend fun sweepPostReleaseLeftovers(packageName: String, installId: String?) {
        try {
            val afterRelease = storageRepository.listFiles(uid, packageName, installId)
            if (afterRelease.files.isNotEmpty()) {
                storageRepository.exportFiles(uid, packageName, paths = null, move = true, installId = installId)
            }
        } catch (_: RecordsException) {
            // Best-effort post-release sweep; any remaining files stay accessible under Released apps' storage.
        }
    }

    fun dismissError() {
        load.update { it.copy(error = null, releaseIncomplete = false) }
    }

    private sealed interface ExportAndReleaseOutcome {
        data object Released : ExportAndReleaseOutcome
        data object Incomplete : ExportAndReleaseOutcome
        data class Failed(val failure: LoadFailure) : ExportAndReleaseOutcome
    }

    /** The app, while it is in the sandbox: once it has left, nothing is changed. */
    private fun shownApp(): SandboxedApp? = uiState.value.takeUnless { it.left }?.app

    /**
     * Has the app read and write [folder]; null is one the picker offers that
     * cannot be shared. Android can end this app while the picker is open, so
     * the page may still be loading when the folder arrives.
     */
    fun shareFolder(folder: String?) {
        if (folder == null) {
            load.update { it.copy(error = LoadFailure.Operation.FOLDER_NOT_SHAREABLE) }
            return
        }
        viewModelScope.launch {
            uiState.first { !it.loading }
            setFolder(folder, shared = true)
        }
    }

    fun showPickerOff() {
        load.update { it.copy(error = LoadFailure.Operation.FILE_PICKER_OFF) }
    }

    fun unshareFolder(folder: String) {
        viewModelScope.launch { setFolder(folder, shared = false) }
    }

    private suspend fun setFolder(folder: String, shared: Boolean) {
        val app = shownApp() ?: return
        try {
            sandboxRepository.setFolder(app.packageName, app.userId, folder, shared)
        } catch (e: RecordsException) {
            load.update { it.copy(error = e.toLoadFailure()) }
        }
    }

    fun saveSelection(item: SandboxItem, mode: SandboxMode, onResult: (LoadFailure?) -> Unit) {
        change(mapOf(item to mode), onResult)
    }

    private fun change(changes: Map<SandboxItem, SandboxMode?>, onResult: ((LoadFailure?) -> Unit)? = null) {
        val app = shownApp()
        if (app == null) {
            onResult?.invoke(LoadFailure.Operation.APP_MISSING)
            return
        }
        viewModelScope.launch {
            try {
                sandboxRepository.setItems(app.packageName, app.userId, changes)
                onResult?.invoke(null)
            } catch (e: RecordsException) {
                if (onResult != null) onResult(e.toLoadFailure()) else load.update { it.copy(error = e.toLoadFailure()) }
            }
        }
    }

    private companion object {
        const val DAY = 86_400L
        const val CHECKING_REFRESH_MS = 1_000L
        const val RECOVERY_REFRESH_MS = 30_000L
    }
}

/** The range an app's records open in from its page in the jail. */
internal val RECORDS_RANGE = TimeRange.DAY
