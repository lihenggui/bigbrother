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

package li.mercury.bigbrother.core.data.bbd

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import li.mercury.bigbrother.core.model.BucketSize

@Serializable
private data class RawNetReplyStatus(
    val ok: Boolean = true,
    val error: String = "",
)

@Serializable
private data class RawNetworkClearResult(
    val deleted: Int = 0,
)

@Serializable
private data class RawNetworkRecording(
    val on: Boolean = false,
    val since: Long? = null,
)

@Serializable
private data class RawNetworkRule(
    val target: String,
    val created: Long = 0L,
    val manual: Boolean = false,
)

@Serializable
private data class RawNetworkActivityBucket(
    @SerialName("t") val time: Long,
    @SerialName("conn") val connections: Int = 0,
    val refused: Int = 0,
)

@Serializable
private data class RawHostActivity(
    val name: String,
    @SerialName("conn") val connections: Int = 0,
    val refused: Int = 0,
    val sent: Long? = null,
    @SerialName("recv") val received: Long? = null,
    val rule: String? = null,
)

@Serializable
private data class RawPortActivity(
    val port: Int,
    @SerialName("conn") val connections: Int = 0,
    val refused: Int = 0,
    val sent: Long? = null,
    @SerialName("recv") val received: Long? = null,
    val rule: String? = null,
)

@Serializable
private data class RawDestination(
    val site: String? = null,
    val addr: String? = null,
    val hosts: List<RawHostActivity> = emptyList(),
    val addrs: List<String> = emptyList(),
    @SerialName("addr_count") val addrCount: Int? = null,
    val ports: List<RawPortActivity> = emptyList(),
    @SerialName("conn") val connections: Int = 0,
    val refused: Int = 0,
    val sent: Long? = null,
    @SerialName("recv") val received: Long? = null,
    val first: Long = 0L,
    val last: Long = 0L,
    val rule: String? = null,
)

@Serializable
private data class RawNetworkActivity(
    val since: Long,
    val until: Long,
    val bucket: Int = BucketSize.HOUR.seconds,
    val recording: RawNetworkRecording? = null,
    val network: String = "",
    val traffic: Boolean = false,
    val names: Boolean = false,
    val buckets: List<RawNetworkActivityBucket> = emptyList(),
    val destinations: List<RawDestination> = emptyList(),
    val rules: List<RawNetworkRule> = emptyList(),
)

@Serializable
private data class RawDestinationDetail(
    val buckets: List<RawNetworkActivityBucket> = emptyList(),
    val bucket: Int = BucketSize.HOUR.seconds,
)

internal fun JsonObject.netReplyError(): String? {
    val status = bbdJson.decodeFromJsonElement<RawNetReplyStatus>(this)
    return if (status.ok) null else status.error
}

internal fun JsonObject.toBbdNetworkClearResult(): BbdNetworkClearResult = BbdNetworkClearResult(deleted = bbdJson.decodeFromJsonElement<RawNetworkClearResult>(this).deleted)

internal fun JsonObject.toBbdNetworkActivity(): BbdNetworkActivity {
    val decoded = bbdJson.decodeFromJsonElement<RawNetworkActivity>(this)
    return BbdNetworkActivity(
        since = decoded.since,
        until = decoded.until,
        bucketSeconds = decoded.bucket,
        recording = BbdNetworkRecording(
            on = decoded.recording?.on == true,
            since = decoded.recording?.since,
        ),
        network = decoded.network,
        traffic = decoded.traffic,
        names = decoded.names,
        buckets = decoded.buckets.map { BbdActivityBucket(it.time, it.connections, it.refused) },
        destinations = decoded.destinations.map(RawDestination::toModel),
        rules = decoded.rules.map { BbdNetworkRule(it.target, it.created, it.manual) },
    )
}

internal fun JsonObject.toBbdDestinationDetail(): BbdDestinationDetail {
    val destination = bbdJson.decodeFromJsonElement<RawDestination>(this).toModel()
    val detail = bbdJson.decodeFromJsonElement<RawDestinationDetail>(this)
    return BbdDestinationDetail(
        destination = destination,
        buckets = detail.buckets.map { BbdActivityBucket(it.time, it.connections, it.refused) },
        bucketSeconds = detail.bucket,
    )
}

private fun RawDestination.toModel(): BbdDestinationActivity {
    val resolvedSite = site?.ifEmpty { null }
    val resolvedAddr = if (resolvedSite == null) addr ?: throw SerializationException("missing addr") else null
    return BbdDestinationActivity(
        site = resolvedSite,
        address = resolvedAddr,
        hosts = hosts.map { BbdHostActivity(it.name, it.connections, it.refused, it.sent, it.received, it.rule) },
        addresses = addrs,
        addressCount = addrCount ?: addrs.size,
        ports = ports.map { BbdPortActivity(it.port, it.connections, it.refused, it.sent, it.received, it.rule) },
        connections = connections,
        refused = refused,
        sent = sent,
        received = received,
        first = first,
        last = last,
        rule = rule,
    )
}
