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

import java.net.URLDecoder

/*
 * The decisions behind the sandbox hooks, kept free of framework classes so
 * that they can be tested on the JVM. SandboxHook.kt applies them inside
 * system_server.
 */

/** Android multi-user layout: uid = user * 100000 + app id. */
internal const val PER_USER_RANGE = 100_000

/** The first app id given to an installed app; lower ones belong to the system. */
internal const val FIRST_APPLICATION_UID = 10_000

/** The directory identity is verified before the list becomes readable. */
internal data class SandboxOwner(val packageName: String, val device: Long, val inode: Long) {
    companion object {
        fun parse(fields: List<String>): SandboxOwner? {
            val device = fields[3].toLongOrNull() ?: return null
            val inode = fields[4].toLongOrNull() ?: return null
            return SandboxOwner(fields[2], device, inode)
        }
    }
}

/**
 * Only changes to this installation or its Ask setting can invalidate a pending choice. An app with [pasteOnly] is
 * refused the clipboard by Android and gets what the user pastes into it ([ClipboardPaste]).
 */
internal data class ClipboardPolicy(val uid: Int, val owner: SandboxOwner?, val key: ClipboardKey?, val pasteOnly: Boolean = false)

/**
 * Hook settings for one uid. [ownAndroidId] selects its private [androidId].
 * With [hidesApps] enabled, [visiblePackages] lists exceptions to the default
 * filter. With [isolatesStorage] enabled, only temporary file grants apply
 * ([strengthOfTheMoment]), but for documents in [sharedFolders]. With [hidesDebugging] enabled, USB debugging and
 * the developer options look turned off, and with [hidesAccessibility] so do
 * the accessibility services of other apps. The daemon supplies
 * [withheldPermissions] and [selfOps], the app ops held whose checks by the
 * app itself get what its permission says ([SelfOpHooker]).
 */
internal data class SandboxedUid(
    val androidId: String,
    val ownAndroidId: Boolean = true,
    val hidesApps: Boolean = true,
    val visiblePackages: Set<String> = emptySet(),
    val isolatesStorage: Boolean = false,
    val hidesDebugging: Boolean = false,
    val hidesAccessibility: Boolean = false,
    val clipboard: ClipboardPolicy? = null,
    val withheldPermissions: Set<String> = emptySet(),
    val selfOps: Set<String> = emptySet(),
    val sharedFolders: Set<String> = emptySet(),
) {
    /** How its reads of the settings are answered, or null to leave them as they are. */
    val settingsPolicy: SettingsPolicy? = SettingsPolicy(
        androidId.takeIf { ownAndroidId },
        hidesApps = hidesApps,
        hidesDebugging = hidesDebugging,
        hidesAccessibility = hidesAccessibility,
    ).takeIf { it != SettingsPolicy() }
}

/**
 * Parses the sandbox list the daemon writes (keep in sync with
 * `bbd/src/sandbox/identity.rs`): one `<uid> <android id>` pair per line,
 * separated by white space, the id being 16 hexadecimal digits; a line
 * `items <uid> <item>[,<item>]` naming the hook's items that are on for the
 * uid (`device_ids`, `installed_apps`, `storage`, `clipboard`, `debug_state`,
 * `accessibility_state`), `none` if there are none. A `visible <uid> <package>[+<package>]` line lists
 * the exceptions for installed apps. A line
 * `withhold <uid> <permission>[,<permission>]` names the permissions the uid is
 * answered it does not hold, and [PROJECT_MEDIA_OP] if it is answered it may
 * not capture the screen without asking, `none` if there are none. A line
 * `self_ops <uid> <op>[,<op>]` names the app ops of [SandboxedUid.selfOps];
 * with `android:read_clipboard` among them, the user can still paste into the
 * app ([ClipboardPolicy.pasteOnly]). A line `folders <uid> <folder>[+<folder>]`
 * names the [SandboxedUid.sharedFolders], with `%XX` for special characters.
 * A uid without an `items` line has `device_ids` and
 * `installed_apps`, as before there was storage. One without a `withhold`
 * line was listed by a daemon from before it, which a hook updated with
 * the app can read until the app updates the module: the advertising ID's
 * permission is withheld with `device_ids`, as that daemon's hook did.
 *
 * Lines that do not have this shape are skipped rather than failing the
 * whole list, and so are uids of system components, which the daemon never
 * sandboxes: hiding apps from them would break the system. If a uid appears
 * twice, the last line wins.
 */
internal fun parseSandboxList(text: String): Map<Int, SandboxedUid> {
    val ids = mutableMapOf<Int, String>()
    val owners = mutableMapOf<Int, SandboxOwner>()
    val keys = mutableMapOf<Int, ClipboardKey>()
    val items = mutableMapOf<Int, Set<String>>()
    val withheld = mutableMapOf<Int, Set<String>>()
    val selfOps = mutableMapOf<Int, Set<String>>()
    val visible = mutableMapOf<Int, Set<String>>()
    val folders = mutableMapOf<Int, Set<String>>()
    // The same global selection can apply to hundreds of callers.
    val selections = mutableMapOf<String, Set<String>>()
    for (line in text.lineSequence()) {
        val fields = line.trim().split(WHITE_SPACE)
        if (fields.size == 3 && fields[0] == "ask") {
            ClipboardKey.parse(fields[1], fields[2])?.let { keys[it.uid] = it }
            continue
        }
        if (fields.size == 5 && fields[0] == "owner") {
            val uid = fields[1].toIntOrNull()
            val owner = if (uid != null) SandboxOwner.parse(fields) else null
            if (uid != null && owner != null) owners[uid] = owner
            continue
        }
        if (fields.size == 3 && fields[0] == "visible") {
            val uid = fields[1].toIntOrNull() ?: continue
            visible[uid] = selections.getOrPut(fields[2]) { fields[2].split('+').toHashSet() }
            continue
        }
        if (fields.size == 3 && fields[0] == "folders") {
            val uid = fields[1].toIntOrNull() ?: continue
            folders[uid] = fields[2].split('+').mapNotNullTo(mutableSetOf(), ::decodeFolder)
            continue
        }
        val named = when {
            fields.size == 2 -> null
            fields.size == 3 && fields[0] == ITEMS -> items
            fields.size == 3 && fields[0] == WITHHOLD -> withheld
            fields.size == 3 && fields[0] == SELF_OPS -> selfOps
            else -> continue
        }
        val uid = fields[if (named == null) 0 else 1].toIntOrNull() ?: continue
        if (uid < 0 || uid % PER_USER_RANGE < FIRST_APPLICATION_UID) continue
        if (named != null) {
            named[uid] = fields[2].split(',').toSet()
            continue
        }
        if (!ANDROID_ID.matches(fields[1])) continue
        ids[uid] = fields[1].lowercase()
    }
    return ids.mapValues { (uid, androidId) ->
        val named = items[uid] ?: setOf(DEVICE_IDS, INSTALLED_APPS)
        val ownAndroidId = DEVICE_IDS in named
        SandboxedUid(
            androidId,
            ownAndroidId = ownAndroidId,
            hidesApps = INSTALLED_APPS in named,
            visiblePackages = if (INSTALLED_APPS in named) visible[uid].orEmpty() else emptySet(),
            isolatesStorage = STORAGE in named,
            hidesDebugging = DEBUG_STATE in named,
            hidesAccessibility = ACCESSIBILITY_STATE in named,
            clipboard = when {
                "clipboard" in named -> ClipboardPolicy(uid, owners[uid], keys[uid])

                // Not listed if the user had already denied the app the clipboard in Android.
                READ_CLIPBOARD_OP in selfOps[uid].orEmpty() -> ClipboardPolicy(uid, owners[uid], key = null, pasteOnly = true)

                else -> null
            },
            withheldPermissions = withheld[uid]?.minus(NONE)
                ?: if (ownAndroidId) setOf(AD_ID_PERMISSION) else emptySet(),
            selfOps = selfOps[uid].orEmpty(),
            sharedFolders = if (STORAGE in named) folders[uid].orEmpty() else emptySet(),
        )
    }
}

private fun decodeFolder(text: String): String? = try {
    URLDecoder.decode(text, "UTF-8").takeIf { it.isNotEmpty() }
} catch (_: IllegalArgumentException) {
    null
}

/**
 * Parses the `# audio <mic> <dump>` header line written by the daemon
 * (`bbd/src/sandbox/identity.rs`), or returns null when absent or malformed.
 */
internal fun parseAudioHeader(text: String): Pair<String, String>? = text.lineSequence()
    .firstOrNull { it.startsWith("# audio ") }
    ?.removePrefix("# audio ")
    ?.trim()
    ?.split(' ')
    ?.takeIf { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() }
    ?.let { it[0] to it[1] }

/** The words that start a line of items, of permissions and of app ops in the sandbox list. */
private const val ITEMS = "items"
private const val WITHHOLD = "withhold"
private const val SELF_OPS = "self_ops"
private const val READ_CLIPBOARD_OP = "android:read_clipboard"

/** What a line of items or of permissions names when there are none. */
private const val NONE = "none"

/** The items of the sandbox the hook carries out (`bbd/src/sandbox/items.rs`). */
private const val DEVICE_IDS = "device_ids"
private const val INSTALLED_APPS = "installed_apps"
private const val STORAGE = "storage"
private const val DEBUG_STATE = "debug_state"
private const val ACCESSIBILITY_STATE = "accessibility_state"

/** `Intent.FLAG_GRANT_READ_URI_PERMISSION` and `FLAG_GRANT_WRITE_URI_PERMISSION`. */
private const val READ_AND_WRITE = 0x1 or 0x2

/**
 * Strengths `UriPermission.getStrength` answers with (its `STRENGTH_*`,
 * compiled into the callers and so not to be read at run time).
 */
internal const val STRENGTH_NONE = 0
internal const val STRENGTH_OWNED = 1
internal const val STRENGTH_GLOBAL = 2

/**
 * How strong a grant to an app whose storage is isolated is for [modeFlags],
 * given the modes it was granted for the moment: [ownedModeFlags], held for
 * as long as what it was granted through (the activity the user picked a
 * file for), and [globalModeFlags], until the device restarts. The modes it
 * keeps across restarts (persisted) do not count: those reach real files
 * the app may have been let pick before its storage was isolated, and the
 * app itself can take them again at any time to make them look new. The
 * moment's grants are made by the system as the user picks a file, which
 * the app cannot do on its own.
 *
 * Mirrors `UriPermission.getStrength` without its persistable modes.
 */
internal fun strengthOfTheMoment(modeFlags: Int, ownedModeFlags: Int, globalModeFlags: Int): Int {
    val wanted = modeFlags and READ_AND_WRITE
    return when {
        globalModeFlags and wanted == wanted -> STRENGTH_GLOBAL
        ownedModeFlags and wanted == wanted -> STRENGTH_OWNED
        else -> STRENGTH_NONE
    }
}

/** The provider of the files on the device's storage in Android's file picker. */
internal const val STORAGE_DOCUMENTS = "com.android.externalstorage.documents"

/** What the ids of its documents on the device's own storage start with. */
private const val PRIMARY_ROOT = "primary:"

/**
 * Whether the document or the tree at [path], the segments of a URI of
 * [STORAGE_DOCUMENTS], is one of [folders] or in one. The provider itself
 * makes sure that a document of a tree is in the tree.
 */
internal fun isInFolders(folders: Set<String>, path: List<String>): Boolean {
    if (path.size < 2 || path[0] !in setOf("tree", "document")) return false
    val document = path[1].takeIf { it.startsWith(PRIMARY_ROOT) }?.removePrefix(PRIMARY_ROOT)?.trimEnd('/') ?: return false
    if (document.split('/').any { it == "." || it == ".." }) return false
    // Shared storage does not tell upper from lower case.
    return folders.any { document.equals(it, ignoreCase = true) || document.startsWith("$it/", ignoreCase = true) }
}

/**
 * Android checks visibility both when listing apps and when accessing a
 * provider or service. Filtering system packages here could break WebView,
 * the media and contacts providers, the file picker or Google Play services.
 * Packages with the caller's app ID also pass through. For other user apps,
 * Android decides visibility only if [visiblePackages] includes the package.
 */
internal inline fun hideFromSandboxed(
    callingUid: Int,
    targetAppId: Int,
    targetIsSystem: Boolean,
    visiblePackages: Set<String>,
    packageName: () -> String?,
): Boolean = !targetIsSystem && targetAppId >= FIRST_APPLICATION_UID && targetAppId != callingUid % PER_USER_RANGE &&
    (visiblePackages.isEmpty() || packageName() !in visiblePackages)

/**
 * The permission Google Play services checks before it gives an app that
 * targets Android 13 or later its advertising ID; to an app without it, it
 * gives one of zeros, as to every app once the user deleted the ID.
 */
internal const val AD_ID_PERMISSION = "com.google.android.gms.permission.AD_ID"

/**
 * The app op that lets an app capture the screen without the user being
 * asked, named in the sandbox list among the permissions withheld.
 */
internal const val PROJECT_MEDIA_OP = "android:project_media"

/** The first release whose apps Play services asks for [AD_ID_PERMISSION]. */
private const val AD_ID_PERMISSION_SINCE = 33

/**
 * Whether Play services gives a uid whose packages target these releases
 * its advertising ID without asking for [AD_ID_PERMISSION]: it does for a
 * package that targets one before Android 13, and the uid gets the ID if
 * any of its packages does.
 */
internal fun playServicesGivesIdUnasked(targetSdks: List<Int>): Boolean = targetSdks.any { it < AD_ID_PERMISSION_SINCE }

/** What gives the identifier a service in [ID_SERVICES] gives. */
internal enum class IdServiceKind {
    /**
     * Google Play services' advertising ID, which an app that targets
     * Android 13 or later is held from by [AD_ID_PERMISSION] instead: it
     * then gets an ID of zeros rather than none.
     */
    PLAY_SERVICES,

    /** Any other: Android's own advertising ID, or a vendor's (OAID). */
    OTHER,
}

/**
 * A service that gives an advertising or device identifier, as an app
 * binds it: in [packageName] (any package if null), with [action] or by
 * [className]. Either is enough, and neither names another service.
 */
private data class IdService(
    val packageName: String?,
    val action: String?,
    val className: String?,
    val kind: IdServiceKind = IdServiceKind.OTHER,
)

/**
 * The services that give advertising and device identifiers. Those of
 * the vendors are those the identifier SDKs (MSA and its open
 * reimplementations) bind; the package alone is not enough, as the same
 * package serves accounts, push messages and the like.
 */
private val ID_SERVICES = listOf(
    IdService(
        "com.google.android.gms",
        "com.google.android.gms.ads.identifier.service.START",
        "com.google.android.gms.ads.identifier.service.AdvertisingIdService",
        IdServiceKind.PLAY_SERVICES,
    ),
    // Android's AdServices (`AdIdManager`), from Android 13.
    IdService(null, "android.adservices.ADID_SERVICE", "com.android.adservices.adid.AdIdService"),
    // Huawei (HMS), in com.huawei.hwid and its variants.
    IdService(null, "com.uodis.opendevice.OPENIDS_SERVICE", null),
    // OPPO, OnePlus and realme.
    IdService("com.heytap.openid", "action.com.heytap.openid.OPEN_ID_SERVICE", "com.heytap.openid.IdentifyService"),
    IdService("com.coloros.mcs", "action.com.oplus.stdid.ID_SERVICE", "com.oplus.stdid.IdentifyService"),
    IdService("com.samsung.android.deviceidservice", null, "com.samsung.android.deviceidservice.DeviceIdService"),
    // Lenovo and Motorola.
    IdService("com.zui.deviceidservice", null, "com.zui.deviceidservice.DeviceidService"),
    IdService("com.asus.msa.SupplementaryDID", "com.asus.msa.action.ACCESS_DID", "com.asus.msa.SupplementaryDID.SupplementaryDIDService"),
    IdService("com.coolpad.deviceidsupport", null, "com.coolpad.deviceidsupport.DeviceIdService"),
    IdService("com.qiku.id", "qiku.service.action.id", null),
    IdService("com.android.creator", "android.service.action.msa", null),
    IdService("com.mdid.msa", "com.bun.msa.action.bindto.service", "com.mdid.msa.service.MsaIdService"),
)

/**
 * The providers that give vendors' device identifiers, by authority: vivo,
 * Meizu, nubia, and Xiaomi's Security Center, which the system's
 * `com.android.id.impl.IdProviderImpl` queries in the app's own process.
 */
private val ID_PROVIDERS = setOf("com.vivo.vms.IdProvider", "com.meizu.flyme.openidsdk", "cn.nubia.identity", "com.miui.idprovider")

/**
 * Which identifier service an app binding a service reaches, or null if
 * none: [packageName] is the package of the intent's component, or the
 * package the intent is limited to (a service is bound with one or the
 * other), [className] the component's class.
 */
internal fun idServiceBound(packageName: String?, className: String?, action: String?): IdServiceKind? = ID_SERVICES.firstOrNull { service ->
    (service.packageName == null || service.packageName == packageName) &&
        ((service.action != null && service.action == action) || (service.className != null && service.className == className))
}?.kind

/**
 * Whether the provider an app asks for by [name] (an authority, which may
 * name the user, `0@authority`) gives a device identifier.
 */
internal fun isIdProvider(name: String): Boolean = name.substringAfterLast('@') in ID_PROVIDERS

/**
 * The self-check the daemon reads (keep in sync with
 * `bbd/src/sandbox/identity.rs`): which hooks attached, on which release,
 * whether the sandbox list could be read, whether audioserver has taken
 * the answers of the permission hook, whether the hook answers if an app
 * may capture the screen without asking, whether it leaves the groups of
 * the permissions withheld out of a starting process, whether it sees the
 * answers native services keep and those it saw kept, and in which boot
 * this was written.
 * A status left by an earlier boot, in which the hook may have been there
 * and no longer is, is told by its [bootId].
 */
internal fun sandboxStatusText(
    parts: Map<HookPart, HookState>,
    api: Int,
    listReadable: Boolean,
    audioAnswers: Boolean,
    kept: List<KeptAnswer>,
    bootId: String,
): String = buildString {
    fun write(part: HookPart) {
        val state = parts.getValue(part)
        append(part.key).append('=').append(if (state == HookState.WORKING) 1 else 0).append('\n')
        append(part.key).append("_health=").append(state.id).append('\n')
    }
    val (first, last) = HookPart.entries.partition { it < HookPart.PROJECTION }
    first.forEach(::write)
    append("api=").append(api).append('\n')
    append("list=").append(if (listReadable) 1 else 0).append('\n')
    append("audio_answers=").append(if (audioAnswers) 1 else 0).append('\n')
    last.forEach(::write)
    for (answer in kept) append("kept=").append(answer.line).append('\n')
    append("boot=").append(bootId).append('\n')
}

/**
 * The parts of the hook that work or fail each on its own, in the order of
 * the status: [key] names one there, [label] in the log.
 */
internal enum class HookPart(val key: String, val label: String) {
    ANDROID_ID("android_id", "ANDROID_ID"),
    APP_LIST("app_list", "app list"),
    VISIBLE_APPS("visible_apps", "visible apps"),
    URI_GRANTS("uri_grants", "file grants"),
    CLIPBOARD("clipboard", "clipboard"),
    AD_ID("ad_id", "advertising ID"),
    PERMISSIONS("permissions", "permissions"),
    LEGACY_ACCESS("legacy_access", "legacy access"),
    PROJECTION("projection", "media projection"),
    GROUPS("groups", "groups"),
    KEPT_ANSWERS("kept_answers", "kept answers"),
    SELF_OPS("self_ops", "app-op self-checks"),
    USB_STATE("usb_state", "USB state"),
    ACCESSIBILITY("accessibility", "accessibility"),
    APP_NAMES("app_names", "app names"),
}

internal enum class HookState(val id: String) {
    INCOMPATIBLE("incompatible"),
    DEGRADED("degraded"),
    WORKING("working"),
}

/**
 * The state to report for each part, from that of its own hooks ([hooks]).
 * The app list also needs the Android ID hook, which hides the settings
 * that name apps, and its exceptions and the names in other answers need the
 * app list. The USB state and accessibility need the Android ID hook for the
 * settings that tell of them. Every part but the answers kept needs the
 * sandbox list.
 */
internal fun effectiveStates(hooks: Map<HookPart, HookState>, listReady: Boolean): Map<HookPart, HookState> {
    val settings = hooks.getValue(HookPart.ANDROID_ID)
    val appList = combinedHealth(hooks.getValue(HookPart.APP_LIST), settings)
    return hooks.mapValues { (part, state) ->
        when (part) {
            HookPart.APP_LIST -> appList.withListReady(listReady)
            HookPart.VISIBLE_APPS, HookPart.APP_NAMES -> combinedHealth(appList, state).withListReady(listReady)
            HookPart.USB_STATE, HookPart.ACCESSIBILITY -> combinedHealth(state, settings).withListReady(listReady)
            HookPart.KEPT_ANSWERS -> state
            else -> state.withListReady(listReady)
        }
    }
}

/**
 * Combines a primary hook state with a required dependency hook state.
 * A non-working dependency marks the combined feature unavailable so status
 * reports reflect actual enforcement.
 */
internal fun combinedHealth(primary: HookState, dependency: HookState): HookState = when {
    primary != HookState.WORKING -> primary
    else -> dependency
}

private val WHITE_SPACE = Regex("\\s+")
private val ANDROID_ID = Regex("[0-9a-fA-F]{16}")
