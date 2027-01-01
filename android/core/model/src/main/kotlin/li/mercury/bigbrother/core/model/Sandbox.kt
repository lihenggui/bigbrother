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

package li.mercury.bigbrother.core.model

/**
 * A kind of data the sandbox can keep from an app (`bbd/src/sandbox/items.rs`),
 * by the name the daemon gives it.
 */
enum class SandboxItem(val id: String) {
    STORAGE("storage"),
    CPU_INFO("cpu_info"),
    CONTACTS("contacts"),
    MESSAGES("messages"),
    CALENDAR("calendar"),
    CLIPBOARD("clipboard"),
    ACCOUNTS("accounts"),
    LOCATION("location"),
    CAMERA("camera"),
    MICROPHONE("microphone"),
    BODY_SENSORS("body_sensors"),
    DEVICE_IDS("device_ids"),
    DEBUG_STATE("debug_state"),
    INSTALLED_APPS("installed_apps"),
    NEARBY_DEVICES("nearby_devices"),
    NOTIFICATION_CONTENT("notification_content"),
    SCREEN_CONTENT("screen_content"),
    ROOT_STATE("root_state"),
    BOOTLOADER_STATE("bootloader_state"),
    ACCESSIBILITY_STATE("accessibility_state"),

    /** On, the app is kept from the network: from anything but the device itself. */
    NETWORK("network"),

    /** On, the destinations the app connects to are recorded. Set per app only. */
    NETWORK_RECORD("network_record"),
    ;

    /** The mode it has unless set otherwise: the network is left to the app, and not recorded. */
    val default: SandboxMode
        get() = when (this) {
            NETWORK, NETWORK_RECORD -> SandboxMode.OFF
            else -> SandboxMode.ON
        }

    /** The fixed modes, default first. Installed apps also accepts a list of package names. */
    val modes: List<SandboxMode>
        get() = when (this) {
            CLIPBOARD -> listOf(SandboxMode.ON, SandboxMode.ASK, SandboxMode.OFF)
            STORAGE -> listOf(SandboxMode.ON, SandboxMode.SELECTED_PHOTOS, SandboxMode.PHOTOS, SandboxMode.OFF)
            LOCATION -> listOf(SandboxMode.ON, SandboxMode.COARSE, SandboxMode.FOREGROUND, SandboxMode.OFF)
            CAMERA, MICROPHONE -> listOf(SandboxMode.ON, SandboxMode.FOREGROUND, SandboxMode.OFF)
            NETWORK, NETWORK_RECORD -> listOf(SandboxMode.OFF, SandboxMode.ON)
            else -> listOf(SandboxMode.ON, SandboxMode.OFF)
        }

    /**
     * What carries it out for every app (`Settings::unmet` in
     * `bbd/src/sandbox/items.rs`): it is in effect only with all of them.
     * The permission hook is one only for an app the system grants a
     * permission the item withholds, which bbd names for that app.
     */
    val parts: Set<SandboxPart>
        get() = when (this) {
            STORAGE -> setOf(SandboxPart.MOUNTS, SandboxPart.APP_OPS, SandboxPart.URI_GRANTS_HOOK)

            CPU_INFO, ROOT_STATE, BOOTLOADER_STATE -> setOf(SandboxPart.MOUNTS)

            DEVICE_IDS -> setOf(
                SandboxPart.APP_OPS,
                SandboxPart.ANDROID_ID_HOOK,
                SandboxPart.AD_ID_HOOK,
                SandboxPart.PERMISSIONS_HOOK,
                SandboxPart.LEGACY_ACCESS_HOOK,
            )

            DEBUG_STATE -> setOf(SandboxPart.MOUNTS, SandboxPart.USB_STATE_HOOK)

            ACCESSIBILITY_STATE -> setOf(SandboxPart.ACCESSIBILITY_HOOK)

            INSTALLED_APPS -> setOf(SandboxPart.APP_OPS, SandboxPart.APP_LIST_HOOK, SandboxPart.APP_NAMES_HOOK)

            // The mount is the one over the resolver's socket: without it,
            // connections fail but name lookups still go through.
            NETWORK -> setOf(SandboxPart.PACKET_FILTER, SandboxPart.MOUNTS)

            NETWORK_RECORD -> emptySet()

            else -> setOf(SandboxPart.APP_OPS)
        }

    /**
     * Those of the parts not in place, [unmet], without which it is not in
     * effect. Storage, installed apps, debugging status and network blocking
     * remain in effect without their secondary parts.
     */
    fun failing(unmet: Set<SandboxPart>): Set<SandboxPart> = when (this) {
        STORAGE -> unmet - SandboxPart.URI_GRANTS_HOOK
        INSTALLED_APPS -> unmet - SandboxPart.APP_NAMES_HOOK - SandboxPart.LOCAL_SERVICES
        NEARBY_DEVICES -> unmet - SandboxPart.LAN_FILTER
        DEBUG_STATE -> unmet - SandboxPart.DEBUG_PORTS
        NETWORK -> unmet - SandboxPart.MOUNTS
        else -> unmet
    }

    /**
     * The permissions an app has to name to get this data at all: ask for
     * them, or, for the notifications and the screen, bind a service with
     * them, and for the microphone and the screen, the privileged ones that
     * capture them, and `DUMP` and the logs' for what the services' dumps
     * and the logs hold (`Item::withheld` in `bbd/src/sandbox/items.rs`).
     * Empty for what every app can read: its effect is shown for every app.
     */
    val permissions: List<String>
        get() = when (this) {
            CONTACTS -> listOf("android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS")

            MESSAGES -> listOf("android.permission.READ_SMS", "android.permission.RECEIVE_SMS", "android.permission.READ_CALL_LOG")

            CALENDAR -> listOf("android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR")

            LOCATION -> listOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION", DUMP) + LOGS

            CAMERA -> listOf("android.permission.CAMERA")

            MICROPHONE -> listOf(
                "android.permission.RECORD_AUDIO",
                "android.permission.CAPTURE_AUDIO_OUTPUT",
                "android.permission.CAPTURE_MEDIA_OUTPUT",
                "android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT",
                "android.permission.CALL_AUDIO_INTERCEPTION",
                "android.permission.CAPTURE_AUDIO_HOTWORD",
            )

            BODY_SENSORS -> listOf(
                "android.permission.BODY_SENSORS",
                "android.permission.ACTIVITY_RECOGNITION",
                // What Android 16 splits the body sensors permission into.
                "android.permission.health.READ_HEART_RATE",
                "android.permission.health.READ_SKIN_TEMPERATURE",
                "android.permission.health.READ_OXYGEN_SATURATION",
            )

            NEARBY_DEVICES -> listOf(
                "android.permission.BLUETOOTH_SCAN",
                "android.permission.BLUETOOTH_CONNECT",
                "android.permission.NEARBY_WIFI_DEVICES",
                DUMP,
            )

            NOTIFICATION_CONTENT -> listOf("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", DUMP) + LOGS

            SCREEN_CONTENT -> listOf(
                "android.permission.BIND_ACCESSIBILITY_SERVICE",
                "android.permission.CAPTURE_VIDEO_OUTPUT",
                "android.permission.CAPTURE_SECURE_VIDEO_OUTPUT",
                "android.permission.MANAGE_MEDIA_PROJECTION",
                "android.permission.ADD_MIRROR_DISPLAY",
                "android.permission.READ_FRAME_BUFFER",
                DUMP,
            )

            NETWORK, NETWORK_RECORD -> listOf("android.permission.INTERNET")

            STORAGE, CPU_INFO, CLIPBOARD, ACCOUNTS, DEVICE_IDS, INSTALLED_APPS,
            DEBUG_STATE, ROOT_STATE, BOOTLOADER_STATE, ACCESSIBILITY_STATE,
            -> emptyList()
        }

    /** Whether an app whose manifest names [requested] can get this data. */
    fun concerns(requested: Set<String>): Boolean = permissions.isEmpty() || permissions.any { it in requested }

    companion object {
        private const val DUMP = "android.permission.DUMP"
        private val LOGS = listOf("android.permission.READ_LOGS", "android.permission.READ_DROPBOX_DATA")

        fun fromId(id: String): SandboxItem? = entries.firstOrNull { it.id == id }
    }
}

/** What carries out an item, by the name the daemon gives it. */
enum class SandboxPart(val id: String) {
    /** Mounts made as the app starts. */
    MOUNTS("mounts"),
    MOUNT_START_FAILED("mount_start_failed"),
    MOUNT_SETUP_FAILED("mount_setup_failed"),
    MOUNT_TIMED_OUT("mount_timed_out"),
    MOUNT_LAUNCH_REFUSED("mount_launch_refused"),

    /** The app's app ops, held by the daemon. */
    APP_OPS("app_ops"),

    /** The daemon has no current AppOps readback for this installation. */
    APP_OPS_UNKNOWN("app_ops_unknown"),

    /** The LSPosed hook in system_server, answering ANDROID_ID. */
    ANDROID_ID_HOOK("android_id_hook"),

    /** The LSPosed hook in system_server, hiding the installed apps. */
    APP_LIST_HOOK("app_list_hook"),

    /** The package manager can identify individual apps for exceptions. */
    VISIBLE_APPS_HOOK("visible_apps_hook"),

    /**
     * The LSPosed hook in system_server, holding the app to the file grants
     * of the moment rather than those it kept from before.
     */
    URI_GRANTS_HOOK("uri_grants_hook"),
    CLIPBOARD_HOOK("clipboard_hook"),
    CONTACTS_HOOK("contacts_hook"),
    CONTACTS_UNKNOWN("contacts_unknown"),

    /**
     * The LSPosed hook in system_server, keeping from the app the services
     * and providers that give advertising and device identifiers.
     */
    AD_ID_HOOK("ad_id_hook"),

    /**
     * The LSPosed hook in system_server, answering that the app does not
     * hold the permissions its items withhold, such as the advertising ID's.
     */
    PERMISSIONS_HOOK("permissions_hook"),

    /**
     * The LSPosed hook in system_server, refusing device identifier and phone
     * number checks granted through `LegacyPermissionManagerService`.
     */
    LEGACY_ACCESS_HOOK("legacy_access_hook"),

    /**
     * The LSPosed hook in system_server, answering that an app may not capture
     * the screen without asking.
     */
    PROJECTION_HOOK("projection_hook"),

    /**
     * The LSPosed hook in system_server, leaving withheld permissions' groups
     * out of starting processes.
     */
    GROUPS_HOOK("groups_hook"),

    /**
     * The LSPosed hook in system_server, observing answers cached by native
     * services.
     */
    KEPT_ANSWERS_HOOK("kept_answers_hook"),

    /** audioserver has not yet taken the permission hook's updated answers. */
    AUDIO_ANSWERS("audio_answers"),

    /** The kernel's packet filter, refusing the app's connections. */
    PACKET_FILTER("packet_filter"),

    DNS_NAMES("dns_names"),
    RECORDING("recording"),

    /**
     * A native service, such as SurfaceFlinger, keeps the answer it was
     * given before that the app holds a permission the item withholds,
     * until it restarts.
     */
    ANSWER_KEPT("answer_kept"),

    /**
     * The LSPosed hook in system_server that hides USB debugging in the
     * settings and in the broadcast of the USB port's state.
     */
    USB_STATE_HOOK("usb_state_hook"),

    /** The LSPosed hook in system_server that hides the accessibility services of other apps. */
    ACCESSIBILITY_HOOK("accessibility_hook"),

    /**
     * The LSPosed hook in system_server that leaves the names of hidden apps
     * out of other answers than the list of the installed ones.
     */
    APP_NAMES_HOOK("app_names_hook"),

    /** The app can still connect to the ports of USB debugging. */
    DEBUG_PORTS("debug_ports"),

    /** Loopback TCP services of hidden third-party apps. */
    LOCAL_SERVICES("local_services"),

    /** Direct local-network traffic on physical Wi-Fi and Ethernet interfaces. */
    LAN_FILTER("lan_filter"),

    /** A running process of the app still sees the status of the device. */
    DEVICE_STATE("device_state"),
    ;

    companion object {
        fun fromId(id: String): SandboxPart? = entries.firstOrNull { it.id == id }
    }
}

/** Health reported by system_server for each sandbox hook part. */
enum class SandboxHookState(val id: String) {
    NOT_LOADED("not_loaded"),
    INCOMPATIBLE("incompatible"),
    DEGRADED("degraded"),
    WORKING("working"),
    ;

    companion object {
        fun fromId(id: String): SandboxHookState? = entries.firstOrNull { it.id == id }
    }
}

/** What an item does to the app. */
sealed class SandboxMode(val id: String) {
    /** The app gets what the system gives it. */
    data object OFF : SandboxMode("off")

    /** An empty, made-up or separate answer, with the permission shown as granted. */
    data object ON : SandboxMode("on")

    /** For location: an approximate one only. */
    data object COARSE : SandboxMode("coarse")

    /** For location, camera and microphone: only while the app is in use. */
    data object FOREGROUND : SandboxMode("foreground")

    /** For storage on Android 14+: isolated storage with user-selected photos readable. */
    @Suppress("ktlint:standard:class-naming") // Keep the fixed modes named like the original enum constants.
    data object SELECTED_PHOTOS : SandboxMode("selected_photos")

    /** For storage on Android 13+: isolated storage with photos and videos governed by Android. */
    data object PHOTOS : SandboxMode("photos")
    data object ASK : SandboxMode("ask")

    /** Only these additional package names pass through to Android's visibility check. */
    class Allow(packages: Set<String>) : SandboxMode("allow:" + packages.sorted().joinToString("+")) {
        val packages: Set<String> = packages.toSet()

        init {
            require(validSelection(packages))
        }

        override fun equals(other: Any?): Boolean = other is Allow && id == other.id
        override fun hashCode(): Int = id.hashCode()
        override fun toString(): String = "Allow(${packages.size})"
    }

    /** An empty selection shares no rows. */
    class SelectedContacts(grants: Set<ContactGrant>) : SandboxMode("selected:" + grants.sortedBy { it.rowId }.joinToString("+") { it.token }) {
        val rows = grants.associateBy { it.rowId }
        init {
            require(grants.size <= ContactGrant.MAX_ROWS && rows.size == grants.size)
        }
        override fun equals(other: Any?) = other is SelectedContacts && id == other.id
        override fun hashCode() = id.hashCode()
        override fun toString() = "SelectedContacts(${rows.size})"

        companion object {
            fun parse(id: String): SelectedContacts? {
                if (!id.startsWith("selected:") || id.length > 9 + ContactGrant.MAX_ROWS * 53) return null
                val body = id.removePrefix("selected:")
                if (body.isEmpty()) return SelectedContacts(emptySet())
                val grants = body.split('+').map { ContactGrant.parse(it) ?: return null }
                if (grants.size > ContactGrant.MAX_ROWS || grants.distinctBy { it.rowId }.size != grants.size) return null
                return SelectedContacts(grants.toSet())
            }
        }
    }

    /** For the processor information: [chip] in place of the device's. [ON] is [Chip.DEFAULT]. */
    data class Processor(val chip: Chip) : SandboxMode(PROCESSOR_PREFIX + chip.id)

    /** Whether the item keeps anything from the app. */
    val isOn: Boolean get() = this != OFF

    /** The chip an app is shown when this is the mode of [SandboxItem.CPU_INFO], or null for the device's own. */
    val shownChip: Chip?
        get() = when (this) {
            OFF -> null
            is Processor -> chip
            else -> Chip.DEFAULT
        }

    companion object {
        private const val MAX_VISIBLE_BYTES = 16 * 1024
        private const val PROCESSOR_PREFIX = "chip:"
        private val packageName = Regex("[A-Za-z][A-Za-z0-9_]*(?:[.][A-Za-z][A-Za-z0-9_]*)+")

        fun validSelection(names: Set<String>): Boolean = names.isNotEmpty() &&
            names.sumOf { it.length + 1 } - 1 <= MAX_VISIBLE_BYTES &&
            names.all { it.length <= 255 && packageName.matches(it) }

        fun fromId(id: String): SandboxMode? = when (id) {
            OFF.id -> OFF
            ON.id -> ON
            COARSE.id -> COARSE
            FOREGROUND.id -> FOREGROUND
            SELECTED_PHOTOS.id -> SELECTED_PHOTOS
            PHOTOS.id -> PHOTOS
            ASK.id -> ASK
            else -> parseAllow(id) ?: SelectedContacts.parse(id) ?: parseProcessor(id)
        }

        /** The mode of [SandboxItem.CPU_INFO] that shows [chip]. */
        fun showing(chip: Chip): SandboxMode = if (chip == Chip.DEFAULT) ON else Processor(chip)

        private fun parseProcessor(id: String): SandboxMode? = id.takeIf { it.startsWith(PROCESSOR_PREFIX) }
            ?.let { Chip.fromId(it.removePrefix(PROCESSOR_PREFIX)) }
            ?.let(::showing)

        private fun parseAllow(id: String): Allow? {
            if (!id.startsWith("allow:") || id.length > MAX_VISIBLE_BYTES + "allow:".length) return null
            return id.removePrefix("allow:").split('+').toSet().takeIf(::validSelection)?.let(::Allow)
        }
    }
}

/** An answer remembered by the active hook. A zero deadline lasts until the user resets it. */
data class ClipboardDecision(val allowed: Boolean, val untilElapsedMillis: Long)

/** An app in the sandbox, or one that was and kept its settings. */
data class SandboxedApp(
    val uid: Int,
    val packageName: String,
    val enabled: Boolean,
    /** When it was first put in the sandbox, in seconds since the epoch. */
    val created: Long,
    /** The items it has a mode of its own for. */
    val settings: Map<SandboxItem, SandboxMode>,
    /** What applies to it: its own settings over the global ones. */
    val items: Map<SandboxItem, SandboxMode>,
    /**
     * For an app in the sandbox, the items that are on but not fully in
     * effect, each with the parts not in place, as the daemon found them.
     */
    val unmet: Map<SandboxItem, Set<SandboxPart>> = emptyMap(),
    /** How many destinations have saved rules. */
    val networkRules: Int = 0,
    val nameRulesNotInEffect: Int = 0,
    /** Since when its connections are recorded, in seconds since the epoch; null if they are not. */
    val recordingSince: Long? = null,
    /** Whether the daemon is still checking this app's Android restrictions. */
    val appOpsChecking: Boolean = false,
    val hookHealth: Map<SandboxPart, SandboxHookState> = emptyMap(),
    /** Installation cookie for this sandbox entry, used to guard release and storage actions. */
    val installId: String = "",
    /** When auto-isolation put this app in Jail, in seconds since the epoch; null for manually added apps. */
    val autoIsolatedAt: Long? = null,
    val clipboardDecision: ClipboardDecision? = null,
    val clipboardWriteDecision: ClipboardDecision? = null,
    /** The folders of the device's storage it reads and writes although its storage is isolated, such as `Documents/Notes`. */
    val sharedFolders: List<String> = emptyList(),
) {
    val userId: Int get() = userIdOf(uid)

    /** The mode of [item] that applies. */
    fun modeOf(item: SandboxItem): SandboxMode = items[item] ?: item.default

    /** The parts of [item] not in place, without the app ops while they are still being checked. */
    fun knownUnmet(item: SandboxItem): Set<SandboxPart> = unmet[item].orEmpty().known(appOpsChecking)

    /** What each item that is on is known to lack. */
    val lacking: Map<SandboxItem, Set<SandboxPart>> get() = unmet.keys.filter { modeOf(it).isOn }.associateWith(::knownUnmet)

    /** In the sandbox with an item on that takes app ops. */
    val needsAppOps: Boolean
        get() = enabled && SandboxItem.entries.any {
            SandboxPart.APP_OPS in it.parts && modeOf(it).isOn && !(it == SandboxItem.CLIPBOARD && modeOf(it) == SandboxMode.ASK)
        }
}

/** Of these parts, reported as not in place, those known to be: app ops are not while [appOpsChecking]. */
fun Set<SandboxPart>.known(appOpsChecking: Boolean): Set<SandboxPart> = if (appOpsChecking) this - SandboxPart.APP_OPS else this

/** Which parts of the sandbox work on this device. */
data class SandboxStatus(
    /** Starting apps can be given their mounts (storage, processor information). */
    val gate: Boolean,
    /**
     * App ops are held. The daemon runs what holds them only while an app
     * needs them, and reports false otherwise: see [relevantTo].
     */
    val appOps: Boolean,
    /** The hook answers ANDROID_ID. */
    val androidIdHook: Boolean,
    /** The hook hides the installed apps. */
    val appListHook: Boolean,
    /** The hook holds apps to the file grants of the moment. */
    val uriGrantsHook: Boolean,
    /** The hook keeps the identifier services and providers from apps. */
    val adIdHook: Boolean,
    /** The hook answers that apps do not hold the permissions their items withhold. */
    val permissionsHook: Boolean,
    /** The hook refuses device identifiers and phone number via LegacyPermissionManagerService. */
    val legacyAccessHook: Boolean = permissionsHook,
    /** The hook answers whether an app may capture the screen without asking. */
    val projectionHook: Boolean = permissionsHook,
    /** The hook strips withheld permissions' supplementary groups on process start. */
    val groupsHook: Boolean = permissionsHook,
    /** The hook observes native services' cached permission answers. */
    val keptAnswersHook: Boolean = permissionsHook,
    /** Newly installed apps not isolated yet, with isolating new apps on. */
    val newAppsPending: Int = 0,
    /** Whether those are kept from starting until they are isolated. */
    val newAppsHeld: Boolean = false,
    /** The packet filter can keep apps from the network. */
    val network: Boolean = false,
    /** The destinations apps connect to can be recorded. */
    val netRecord: Boolean = false,
    /** The names apps look up can be read: destinations have their domain names. */
    val dnsNames: Boolean = false,
    /** How much data goes to each destination can be counted. */
    val traffic: Boolean = false,
    /** Newly installed apps allowed to start after automatic isolation failed. */
    val newAppsFailed: Int = 0,
    val hookHealth: Map<SandboxPart, SandboxHookState> = emptyMap(),
    /** The chips with instructions this device lacks: an app may use them and crash. */
    val exceedingChips: Set<Chip> = emptySet(),
) {
    /** The parts of [item] not in place on this device, for every app. */
    fun unmet(item: SandboxItem, mode: SandboxMode = item.default): Set<SandboxPart> {
        if (mode is SandboxMode.SelectedContacts) return emptySet() // Reported per installation in the app list.
        val missing = item.parts.filterTo(mutableSetOf(), ::lacks)
        if (item == SandboxItem.INSTALLED_APPS && mode is SandboxMode.Allow && appListHook && lacks(SandboxPart.VISIBLE_APPS_HOOK)) {
            missing.add(SandboxPart.VISIBLE_APPS_HOOK)
        }
        if (item == SandboxItem.CLIPBOARD && mode == SandboxMode.ASK) {
            // Ask intercepts reads in the hook instead of holding the clipboard app op.
            missing.remove(SandboxPart.APP_OPS)
            if (lacks(SandboxPart.CLIPBOARD_HOOK)) missing.add(SandboxPart.CLIPBOARD_HOOK)
        }
        return missing
    }

    /** What each item that is on under these [global] settings lacks. */
    fun lacking(global: Map<SandboxItem, SandboxMode>): Map<SandboxItem, Set<SandboxPart>> = SandboxItem.entries
        .associateWith { global[it] ?: it.default }
        .filterValues { it.isOn }
        .mapValues { (item, mode) -> unmet(item, mode) }

    /** The hooks in system_server not in place on this device, whichever items need them. Only one mode needs the clipboard's: see [unmet]. */
    val unmetHooks: Set<SandboxPart> get() = (SYSTEM_HOOKS - SandboxPart.CLIPBOARD_HOOK).filterTo(mutableSetOf(), ::lacks)

    /** Whether [part] is not in place on this device. */
    fun lacks(part: SandboxPart): Boolean = when (part) {
        SandboxPart.MOUNTS -> !gate

        SandboxPart.MOUNT_START_FAILED,
        SandboxPart.MOUNT_SETUP_FAILED,
        SandboxPart.MOUNT_TIMED_OUT,
        SandboxPart.MOUNT_LAUNCH_REFUSED,
        SandboxPart.ANSWER_KEPT,
        SandboxPart.DEBUG_PORTS,
        SandboxPart.LOCAL_SERVICES,
        SandboxPart.LAN_FILTER,
        SandboxPart.DEVICE_STATE,
        -> false

        SandboxPart.APP_OPS -> !appOps

        SandboxPart.APP_OPS_UNKNOWN, SandboxPart.CONTACTS_UNKNOWN, SandboxPart.CONTACTS_HOOK -> false

        SandboxPart.ANDROID_ID_HOOK -> !androidIdHook

        SandboxPart.APP_LIST_HOOK -> !appListHook

        SandboxPart.VISIBLE_APPS_HOOK,
        SandboxPart.CLIPBOARD_HOOK,
        SandboxPart.USB_STATE_HOOK,
        SandboxPart.ACCESSIBILITY_HOOK,
        SandboxPart.APP_NAMES_HOOK,
        -> hookHealth[part] != SandboxHookState.WORKING

        SandboxPart.URI_GRANTS_HOOK -> !uriGrantsHook

        SandboxPart.AD_ID_HOOK -> !adIdHook

        SandboxPart.PERMISSIONS_HOOK -> !permissionsHook

        SandboxPart.LEGACY_ACCESS_HOOK -> !legacyAccessHook

        SandboxPart.PROJECTION_HOOK -> !projectionHook

        SandboxPart.GROUPS_HOOK -> !groupsHook

        SandboxPart.KEPT_ANSWERS_HOOK -> !keptAnswersHook

        SandboxPart.AUDIO_ANSWERS -> false

        SandboxPart.PACKET_FILTER -> !network

        SandboxPart.DNS_NAMES -> !dnsNames

        SandboxPart.RECORDING -> !netRecord
    }

    /**
     * This status as it bears on [apps]. App ops not held is a fault only
     * while one of them needs them: otherwise the daemon has no reason to
     * hold any, and nothing goes without.
     */
    fun relevantTo(apps: List<SandboxedApp>): SandboxStatus = if (apps.any { it.needsAppOps }) this else copy(appOps = true)
}

/** An app installed for the current user. */
class InstalledApp(
    val packageName: String,
    val uid: Int,
    val info: AppInfo,
) {
    val userId: Int get() = userIdOf(uid)
}
