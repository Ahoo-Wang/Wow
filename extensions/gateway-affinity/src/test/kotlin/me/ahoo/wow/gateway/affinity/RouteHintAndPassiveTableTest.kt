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
            "c=" + "a".repeat(520),
            "state=unavailable",
            "s=42;m=64;o=node-1",
            "c=;s=1;m=64;o=node-1",
            "c=" + "a".repeat(129) + ";s=1;m=64;o=node-1",
            "c=ctx;s=1;m=64;o=" + "a".repeat(257),
            "c=bad=ctx;s=1;m=64;o=node-1",
            "c=ctx\u007F;s=1;m=64;o=node-1",
            "c=ctx;c=ctx2;s=1;m=64;o=node-1",
            "c=ctx;s=;m=64;o=node-1",
            "c=ctx;s=123456;m=64;o=node-1",
            "c=ctx;s=12a;m=64;o=node-1",
            "c=ctx;s=4096;m=64;o=node-1",
            "c=ctx;s=-1;m=64;o=node-1",
            "c=ctx;s=1;m=63;o=node-1",
            "c=ctx;s=1;m=0;o=node-1",
            "c=ctx;s=1;m=8192;o=node-1",
            "c=ctx;s=1;m=64;m=64;o=node-1",
            "c=ctx;s=1;m=64;o=",
            "c=ctx;s=1;m=64;o=node=1",
            "c=ctx;s=1;m=64;o=node 1",
            "c=ctx;s=1;m=64;o=node\r\n1",
            "c=ctx;s=1;m=64;o=node-1;o=node-2",
            "c=ctx;s=1;s=2;m=64;o=node-1",
            "c=ctx;s=1;m=64;o=node-1;x=foo",
            "c=ctx;s=1;m=64;o=node-1;",
            "c=ctx;badseg;s=1;m=64;o=node-1",
            "=val;s=1;m=64;o=node-1",
            "c=ctx;s=1;m=64",
            "c=ctx;o=node-1",
            "c=ctx;s=1;o=node-1",
        ).forEach { raw ->
            RouteHintParser.parse(raw).assert().describedAs("malformed hint: $raw").isNull()
        }
    }

    @Test
    fun `RouteHint preserves value equality, hashCode and toString`() {
        val h1 = RouteHint("ctx", 12, 64, "pod-1")
        val h2 = RouteHint("ctx", 12, 64, "pod-1")
        (h1 == h1).assert().isTrue()
        (h1.equals("other")).assert().isFalse()
        h1.assert().isEqualTo(h2)
        h1.hashCode().assert().isEqualTo(h2.hashCode())
        h1.toString().assert().isEqualTo("RouteHint(context=ctx, slot=12, modulus=64, ownerNode=pod-1)")
        h1.assert().isNotEqualTo(RouteHint("ctx2", 12, 64, "pod-1"))
        h1.assert().isNotEqualTo(RouteHint("ctx", 13, 64, "pod-1"))
        h1.assert().isNotEqualTo(RouteHint("ctx", 12, 128, "pod-1"))
        h1.assert().isNotEqualTo(RouteHint("ctx", 12, 64, "pod-2"))
    }

    @Test
    fun `PassiveRouteTable rejects out-of-range slots or moduli and replaces table on another modulus`() {
        val table = PassiveRouteTable()
        table.modulus.assert().isEqualTo(0)
        table.lookup(-1).assert().isNull()
        table.lookup(4096).assert().isNull()
        table.lookup(5).assert().isNull()

        table.record(slot = -1, modulus = 64, ownerNode = "bad")
        table.record(slot = 4096, modulus = 64, ownerNode = "bad")
        table.record(slot = 5, modulus = 63, ownerNode = "bad")
        table.record(slot = 5, modulus = 0, ownerNode = "bad")
        table.modulus.assert().isEqualTo(0)

        // First hint initializes compact modulus=64 table.
        table.record(slot = 5, modulus = 64, ownerNode = "node-a")
        table.modulus.assert().isEqualTo(64)
        table.lookup(5).assert().isEqualTo("node-a")
        table.lookup(69).assert().isEqualTo("node-a") // 69 & 63 == 5

        // Another modulus replaces the table without copying prior entries.
        table.record(slot = 69, modulus = 128, ownerNode = "node-b")
        table.modulus.assert().isEqualTo(128)
        table.lookup(5).assert().isNull()
        table.lookup(69).assert().isEqualTo("node-b")

        // A smaller modulus replaces the table in the same way.
        table.record(slot = 133, modulus = 32, ownerNode = "node-c")
        table.modulus.assert().isEqualTo(32)
        table.lookup(133).assert().isEqualTo("node-c")
        table.lookup(5).assert().isEqualTo("node-c") // 133 & 31 == 5
        table.lookup(6).assert().isNull()
    }

    @Test
    fun `PassiveRouteTableRegistry enforces monotonic TTL expiry, refresh and bounded entry caps`() {
        val clock = AtomicLong(1_000_000_000L)
        val ttlRegistry = PassiveRouteTableRegistry(
            mismatchSkipTtl = Duration.ofSeconds(10),
            cooldownTtl = Duration.ofSeconds(5),
            maxTables = 2,
            maxSkipEntries = 4,
            maxCooldownEntries = 4,
            nanoTime = clock::get,
        )

        // TTL expiry and write-refresh tested strictly below capacity so eviction cannot mask expiry.
        ttlRegistry.markSkipped("svc", "ctx", "agg-1")
        ttlRegistry.markSkipped("svc", "ctx", "agg-2")
        clock.addAndGet(Duration.ofSeconds(5).toNanos())
        ttlRegistry.markSkipped("svc", "ctx", "agg-2") // refresh agg-2 to t+15s; agg-1 still expires at t+10s

        // At t+11s: agg-1 has expired, while agg-2 survives past its original t+10s deadline because of refresh.
        clock.addAndGet(Duration.ofSeconds(6).toNanos())
        ttlRegistry.isSkipped("svc", "ctx", "agg-1").assert().isFalse()
        ttlRegistry.isSkipped("svc", "ctx", "agg-2").assert().isTrue()

        // At t+16s: agg-2 expires after its refreshed deadline.
        clock.addAndGet(Duration.ofSeconds(5).toNanos())
        ttlRegistry.isSkipped("svc", "ctx", "agg-2").assert().isFalse()

        // Cooldown TTL expiry + hasCooldowns fast path.
        ttlRegistry.hasCooldowns().assert().isFalse()
        ttlRegistry.markCooledDown("svc", "node-1")
        ttlRegistry.hasCooldowns().assert().isTrue()
        ttlRegistry.isCooledDown("svc", "node-1").assert().isTrue()
        clock.addAndGet(Duration.ofSeconds(6).toNanos())
        ttlRegistry.isCooledDown("svc", "node-1").assert().isFalse()
        ttlRegistry.hasCooldowns().assert().isFalse()

        // Bounded capacity eviction for skip set and cooldowns tested independently without clock advance.
        val bounded = PassiveRouteTableRegistry(
            mismatchSkipTtl = Duration.ofSeconds(60),
            cooldownTtl = Duration.ofSeconds(60),
            maxTables = 2,
            maxSkipEntries = 2,
            maxCooldownEntries = 2,
            nanoTime = clock::get,
        )
        bounded.markSkipped("svc", "ctx", "agg-1")
        bounded.markSkipped("svc", "ctx", "agg-2")
        bounded.markSkipped("svc", "ctx", "agg-3")
        listOf("agg-1", "agg-2", "agg-3").count { bounded.isSkipped("svc", "ctx", it) }
            .assert().isEqualTo(2)

        bounded.markCooledDown("svc", "node-a")
        bounded.markCooledDown("svc", "node-b")
        bounded.markCooledDown("svc", "node-c")
        listOf("node-a", "node-b", "node-c").count { bounded.isCooledDown("svc", it) }
            .assert().isEqualTo(2)

        // Bounded tables cap across two-level map + tableOf lookups.
        ttlRegistry.tableOf("missing-svc", "ctx-1").assert().isNull()
        ttlRegistry.record("svc", "ctx-1", 1, 64, "node-1")
        ttlRegistry.tableOf("svc", "missing-ctx").assert().isNull()
        ttlRegistry.record("svc", "ctx-2", 1, 64, "node-2")
        ttlRegistry.record("svc", "ctx-3", 1, 64, "node-3")
        ttlRegistry.lookup("svc", "ctx-1", 1).assert().isEqualTo("node-1")
        ttlRegistry.lookup("svc", "ctx-3", 1).assert().isNull()
    }
}
