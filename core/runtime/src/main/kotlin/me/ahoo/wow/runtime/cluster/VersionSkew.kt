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

package me.ahoo.wow.runtime.cluster

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.spi.subscription.Member
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.time.Duration

/**
 * The major and minor numbers of a Wow version: patch releases, pre-releases (`-rc.32`, `-SNAPSHOT`) and build metadata
 * (`+...`) belong to their minor (#10495). Two versions may run side by side within one service only when their majors
 * match and their minors differ by at most one.
 */
internal data class WowMinor(val major: Int, val minor: Int) {
    fun runsBeside(other: WowMinor): Boolean = major == other.major && abs(minor - other.minor) <= 1

    companion object {
        // Major and minor capped at 9 digits so toInt() and abs(minor - other.minor) never overflow.
        private val VERSION =
            Regex("""(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})(?:\.(?:0|[1-9]\d*))?(?:[-+][0-9A-Za-z.+-]+)?""")

        fun of(version: String?): WowMinor? = version?.let(VERSION::matchEntire)?.let { match ->
            WowMinor(match.groupValues[1].toInt(), match.groupValues[2].toInt())
        }
    }
}

/**
 * Holds a starting or activating node of [service] to Wow's adjacent-minor rule (#10495): beside any live member of the
 * service running another major version or more than one minor version away (older or newer), [check] refuses the join
 * with an [IllegalStateException] naming the incompatible live nodes, their versions, and `wow.cluster.member-ttl`.
 *
 * A missing or unparseable version on this node or on a live member warns once and passes. One instance is shared by
 * the pre-join read across every lease store and the first [ServiceMembership.join] read after this node's own
 * heartbeat, so no warning is logged twice.
 */
internal class VersionSkew(
    private val service: String,
    private val node: String,
    private val ownVersion: String?,
    private val memberTtl: Duration,
) {
    private val ownMinor: WowMinor? = WowMinor.of(ownVersion)
    private val ownWarned = AtomicBoolean(false)
    private val warnedNodes = ConcurrentHashMap.newKeySet<String>()

    /** Warns once and returns true when this node's own version is missing or unparseable, so no check can refuse. */
    fun warnIfOwnUnusable(): Boolean {
        if (ownMinor != null) {
            return false
        }
        if (ownWarned.compareAndSet(false, true)) {
            logger.warn {
                "Node $node of $service cannot check Wow version compatibility against the service's live members " +
                    "because its own Wow version is ${describe(ownVersion)}; continuing."
            }
        }
        return true
    }

    /** Refuses with [IllegalStateException] when any live peer in [members] runs an incompatible Wow version. */
    fun check(members: Collection<Member>) {
        if (warnIfOwnUnusable()) {
            return
        }
        val current = checkNotNull(ownMinor)
        val incompatible = TreeMap<String, String>()
        members.forEach { member ->
            if (member.node == node) {
                return@forEach
            }
            val peerMinor = WowMinor.of(member.wowVersion)
            if (peerMinor == null) {
                if (warnedNodes.add(member.node)) {
                    logger.warn {
                        "Node $node of $service (Wow $ownVersion) cannot check compatibility with live member " +
                            "${member.node} because its Wow version is ${describe(member.wowVersion)}; continuing."
                    }
                }
            } else if (!current.runsBeside(peerMinor)) {
                incompatible[member.node] = checkNotNull(member.wowVersion)
            }
        }
        if (incompatible.isEmpty()) {
            return
        }
        val listed = incompatible.entries.joinToString(", ") { (id, version) -> "$id (Wow $version)" }
        check(false) {
            "Node $node of $service runs Wow $ownVersion and does not join the service's live nodes [$listed]: " +
                "one service runs one minor version of Wow, or two adjacent ones of one major version. Upgrade or " +
                "go back one minor at a time, or stop every node of the service first. A killed node stays a live " +
                "member for up to $memberTtl after its last heartbeat (wow.cluster.member-ttl): if the nodes named " +
                "are gone, start this one again after that."
        }
    }

    private fun describe(version: String?): String = if (version == null) "missing" else "unreadable ('$version')"

    private companion object {
        val logger = KotlinLogging.logger {}
    }
}
