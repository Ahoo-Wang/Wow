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

package me.ahoo.wow.gateway.affinity

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalWowApi::class)
class RouteHintAndPassiveTableTest {
    @Test
    fun `RouteHintParser parses valid compact headers, unavailable state and rejects malformed ones`() {
        RouteHintParser.parse("c=eshop-ordering;s=42;m=64;o=ordering-pod-1")
            .assert().isEqualTo(RouteHint("eshop-ordering", 42, 64, "ordering-pod-1"))
        RouteHintParser.parse("o=node-2; s=4095; c=catalog; m=4096")
            .assert().isEqualTo(RouteHint("catalog", 4095, 4096, "node-2"))

        RouteHintParser.isUnavailableState(RouteHintParser.STATE_UNAVAILABLE).assert().isTrue()
        RouteHintParser.isUnavailableState(" state=unavailable ").assert().isTrue()
        RouteHintParser.isUnavailableState("STATE=unavailable").assert().isFalse()
        RouteHintParser.isUnavailableState("state=unavailable;x=1").assert().isFalse()
        RouteHintParser.isUnavailableState("c=eshop-ordering;s=1;m=64;o=node-1").assert().isFalse()
        RouteHintParser.isUnavailableState(null).assert().isFalse()

        listOf(
            null,
            "",
            "state=unavailable",
            "s=42;m=64;o=node-1",
            "c=;s=1;m=64;o=node-1",
            "c=bad=ctx;s=1;m=64;o=node-1",
            "c=ctx;s=4096;m=64;o=node-1",
            "c=ctx;s=-1;m=64;o=node-1",
            "c=ctx;s=1;m=63;o=node-1",
            "c=ctx;s=1;m=0;o=node-1",
            "c=ctx;s=1;m=64;o=",
            "c=ctx;s=1;m=64;o=node=1",
            "c=ctx;s=1;m=64;o=node 1",
            "c=ctx;s=1;m=64;o=node\r\n1",
            "c=ctx;s=1;s=2;m=64;o=node-1",
            "c=ctx;s=1;m=64;o=node-1;x=foo",
            "c=ctx;s=1;m=64",
        ).forEach { raw ->
            RouteHintParser.parse(raw).assert().describedAs("malformed hint: $raw").isNull()
        }
    }

    @Test
    fun `PassiveRouteTable handles cold miss, steady update, 2x split expansion and discards stale lower modulus`() {
        val table = PassiveRouteTable()
        table.modulus.assert().isEqualTo(0)
        table.lookup(5).assert().isNull()

        // First hint initializes compact modulus=64 table.
        table.record(slot = 5, modulus = 64, ownerNode = "node-a")
        table.modulus.assert().isEqualTo(64)
        table.lookup(5).assert().isEqualTo("node-a")
        table.lookup(69).assert().isEqualTo("node-a") // 69 & 63 == 5

        // 2x online split: modulus grows 64 -> 128, preserving parent and recording split child.
        table.record(slot = 69, modulus = 128, ownerNode = "node-b")
        table.modulus.assert().isEqualTo(128)
        table.lookup(5).assert().isEqualTo("node-a")
        table.lookup(69).assert().isEqualTo("node-b")

        // Stale in-flight hint with modulus < current.modulus is discarded (no 4096 sparse downgrade).
        table.record(slot = 133, modulus = 64, ownerNode = "node-stale")
        table.modulus.assert().isEqualTo(128)
        table.lookup(5).assert().isEqualTo("node-a")
        table.lookup(69).assert().isEqualTo("node-b")
        table.lookup(133).assert().isEqualTo("node-a") // 133 & 127 == 5
    }

    @Test
    fun `PassiveRouteTableRegistry enforces monotonic TTL expiry, throttled eviction and bounded entry caps`() {
        val clock = AtomicLong(1_000_000_000L)
        val registry = PassiveRouteTableRegistry(
            mismatchSkipTtl = Duration.ofSeconds(10),
            cooldownTtl = Duration.ofSeconds(5),
            maxTables = 2,
            maxSkipEntries = 2,
            maxCooldownEntries = 2,
            nanoTime = clock::get,
        )

        // Bounded skip set + TTL expiry.
        registry.markSkipped("svc", "ctx", "agg-1")
        registry.markSkipped("svc", "ctx", "agg-2")
        registry.markSkipped("svc", "ctx", "agg-3") // capped at 2 while live
        registry.isSkipped("svc", "ctx", "agg-1").assert().isTrue()
        registry.isSkipped("svc", "ctx", "agg-3").assert().isFalse()

        clock.addAndGet(Duration.ofSeconds(11).toNanos())
        registry.isSkipped("svc", "ctx", "agg-1").assert().isFalse()
        registry.markSkipped("svc", "ctx", "agg-3") // now admitted after throttled expiry eviction
        registry.isSkipped("svc", "ctx", "agg-3").assert().isTrue()

        // Bounded 503 cooldown + hasCooldowns fast path + TTL expiry.
        registry.hasCooldowns().assert().isFalse()
        registry.markCooledDown("svc", "node-1")
        registry.hasCooldowns().assert().isTrue()
        registry.isCooledDown("svc", "node-1").assert().isTrue()
        clock.addAndGet(Duration.ofSeconds(6).toNanos())
        registry.isCooledDown("svc", "node-1").assert().isFalse()
        registry.hasCooldowns().assert().isFalse()

        // Bounded tables cap across two-level map.
        registry.record("svc", "ctx-1", 1, 64, "node-1")
        registry.record("svc", "ctx-2", 1, 64, "node-2")
        registry.record("svc", "ctx-3", 1, 64, "node-3")
        registry.lookup("svc", "ctx-1", 1).assert().isEqualTo("node-1")
        registry.lookup("svc", "ctx-3", 1).assert().isNull()
    }
}
