/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.cocache

import kotlinx.coroutines.delay
import me.ahoo.cocache.api.CacheWriteException
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/** The key of what the owners of a type declare sensitive, in its state view cache ([StateViewSensitivities]). */
internal data object SensitivityKey : MetadataKey {
    override val text: String get() = "sensitivity"
    override val role: String get() = "names what the owners that write it declare sensitive"
}

/**
 * What the owners that write a type's shared cache now declare sensitive in its states: the sensitivity fingerprint of
 * each release that writes it, with the time its lease ends, as `{"fingerprints":{"<fingerprint>":<epoch millis>}}`.
 *
 * Releases that differ only in `@Sensitive`, its level or its mask write states of one schema fingerprint, and each
 * node's records and Manifest agree with each other, so no node can tell alone that another release masks otherwise.
 * An owner announces its fingerprint here before it writes, and learns whether another release's is live ([hasForeign]).
 *
 * - **A lease lasts [LEASE]**, and an owner that writes renews its release's once [REFRESH] of it has passed: at most
 *   one write each [REFRESH], whichever of its nodes makes it. A release that stopped is live no longer than that.
 * - **A merge is atomic**: each write is at the version after the one read, which CoCache writes only over that one, so
 *   of two owners that merge at once, one reads again and keeps the other's fingerprint.
 * - **What cannot be told is foreign**: an entry of another form, a later version's, or one that others keep writing.
 */
internal class StateViewSensitivities(private val entries: MetadataEntries) {
    /** Announces [own], live at [now], and answers whether another fingerprint is live, or cannot be told not to be. */
    suspend fun hasForeign(own: String, now: Long): Boolean {
        repeat(MAX_MERGES) { attempt ->
            // The other write reaches this node's local copy of the entry a moment after it was made.
            if (attempt > 0) delay(RETRY.toMillis() * attempt)
            val held = entries.held(SensitivityKey)
            val leases = if (held == null) emptyMap() else leasesOf(held.value) ?: return true
            val live = leases.filterValues { it > now }
            val renewed = (live[own] ?: now) > now + LEASE.minus(REFRESH).toMillis()
            if (renewed || announced(live + (own to now + LEASE.toMillis()), (held?.version ?: 0L) + 1)) {
                return live.keys.any { it != own }
            }
        }
        return true
    }

    /** Writes [leases] at [version]: false when another owner wrote that version first. */
    private suspend fun announced(leases: Map<String, Long>, version: Long): Boolean = try {
        entries.put(SensitivityKey, treeOf(leases), version, LEASE)
    } catch (failed: CacheWriteException) {
        throw entries.unavailable(SensitivityKey, "written", failed.message, failed)
    }

    override fun toString(): String = "StateViewSensitivities($entries)"

    companion object {
        /** How long an owner is live after it announced its fingerprint: three fills of a reader. */
        val LEASE: Duration = StateViewCaches.FILL_TTL.multipliedBy(3)

        /** How old what an owner knows of the others may get, and its own lease before it renews it: half a fill. */
        val REFRESH: Duration = StateViewCaches.FILL_TTL.dividedBy(2)

        private const val MAX_MERGES = 8
        private val RETRY: Duration = Duration.ofMillis(5)
        private const val FINGERPRINTS = "fingerprints"

        fun treeOf(leases: Map<String, Long>): JsonNode = WowJson.mapper.createObjectNode().also { entry ->
            val named = entry.putObject(FINGERPRINTS)
            leases.forEach { (fingerprint, until) -> named.put(fingerprint, until) }
        }

        /** The leases [entry] names; null when it is of no form this version reads. */
        fun leasesOf(entry: JsonNode): Map<String, Long>? {
            val named = entry.path(FINGERPRINTS) as? ObjectNode ?: return null
            val leases = LinkedHashMap<String, Long>()
            for ((fingerprint, until) in named.properties()) {
                if (!until.isIntegralNumber) return null
                leases[fingerprint] = until.longValue()
            }
            return leases
        }
    }
}
