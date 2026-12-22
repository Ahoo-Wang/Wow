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

package me.ahoo.wow.spi.log

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.random.Random

/** The partition hash is part of the storage format: these values must never change. */
class PartitionerTest {
    @Test
    fun `hash is 64-bit FNV-1a and mix is MurmurHash3 fmix64`() {
        Partitioner.hash("").assert().isEqualTo(0xcbf29ce484222325uL.toLong())
        Partitioner.hash("a").assert().isEqualTo(0xaf63dc4c8601ec8cuL.toLong())
        Partitioner.hash("foobar").assert().isEqualTo(0x85944171f73967e8uL.toLong())
        listOf("", "a", "foobar", "node-1/0", "example.cart/tenant/id-1").forEach { text ->
            val raw = referenceFnv1a64(text)
            Partitioner.hash(text).assert().describedAs("hash($text)").isEqualTo(raw.toLong())
            Partitioner.mix(raw.toLong()).assert().describedAs("mix(hash($text))")
                .isEqualTo(referenceFmix64(raw).toLong())
        }
    }

    @Test
    fun `the partition key spells out context, aggregate, tenant and id`() {
        Partitioner.key(AggregateType("example", "cart").ref("tenant", "id-1"))
            .assert().isEqualTo("example.cart/tenant/id-1")
    }

    @Test
    fun `golden vectors pin slotOf and partitionOf across ASCII, multi-byte, surrogate pairs and empty tenant`() {
        data class Vector(
            val context: String,
            val aggregate: String,
            val tenant: String,
            val id: String,
            val slot: Int,
            val p2: Int,
            val p8: Int,
            val p32: Int,
            val p64: Int,
        )

        // Computed once by an independent unsigned 64-bit FNV-1a + MurmurHash3 fmix64 implementation.
        val vectors = listOf(
            Vector("example", "cart", "tenant", "id-1", slot = 326, p2 = 0, p8 = 6, p32 = 6, p64 = 6),
            Vector("example", "cart", "(0)", "id-1", slot = 3594, p2 = 0, p8 = 2, p32 = 10, p64 = 10),
            Vector("example", "cart", "a/b", "c", slot = 3845, p2 = 1, p8 = 5, p32 = 5, p64 = 5),
            Vector("example", "cart", "a", "b/c", slot = 3845, p2 = 1, p8 = 5, p32 = 5, p64 = 5),
            Vector("example", "cart", "t", "50%", slot = 924, p2 = 0, p8 = 4, p32 = 28, p64 = 28),
            Vector("c", "a", "t", "a", slot = 3561, p2 = 1, p8 = 1, p32 = 9, p64 = 41),
            Vector("c", "a", "t", "A", slot = 4030, p2 = 0, p8 = 6, p32 = 30, p64 = 62),
            Vector("shop", "order", "café", "straße", slot = 2507, p2 = 1, p8 = 3, p32 = 11, p64 = 11),
            Vector("shop", "order", "租户", "订单-1", slot = 2697, p2 = 1, p8 = 1, p32 = 9, p64 = 9),
            Vector("shop", "order", "tenant", "\uD83D\uDE00-1", slot = 1010, p2 = 0, p8 = 2, p32 = 18, p64 = 50),
        )

        vectors.forEach { v ->
            val ref = AggregateType(v.context, v.aggregate).ref(v.tenant, v.id)
            val key = Partitioner.key(ref)
            referenceSlot(key).assert().describedAs("reference slot of $key").isEqualTo(v.slot)
            Partitioner.slotOf(ref).assert().describedAs("slot of $key").isEqualTo(v.slot)
            Partitioner.partitionOf(ref, 1).assert().describedAs("p1 of $key").isEqualTo(0)
            Partitioner.partitionOf(ref, 2).assert().describedAs("p2 of $key").isEqualTo(v.p2)
            Partitioner.partitionOf(ref, 8).assert().describedAs("p8 of $key").isEqualTo(v.p8)
            Partitioner.partitionOf(ref, 32).assert().describedAs("p32 of $key").isEqualTo(v.p32)
            Partitioner.partitionOf(ref, 64).assert().describedAs("p64 of $key").isEqualTo(v.p64)
            Partitioner.partitionOf(ref, 4096).assert().describedAs("p4096 of $key").isEqualTo(v.slot)
        }
        // Empty-tenant key at the hash/mix layer (AggregateRef rejects blank tenants).
        val emptyTenantKey = "example.cart//id-1"
        referenceSlot(emptyTenantKey).assert().isEqualTo(763)
        Math.floorMod(Partitioner.mix(Partitioner.hash(emptyTenantKey)), Partitioner.SLOTS).assert().isEqualTo(763)
    }

    @Test
    fun `golden vectors pin partitionOfRequest across ASCII, multi-byte, surrogate pairs and empty tenant`() {
        data class RequestVector(
            val context: String,
            val aggregate: String,
            val tenant: String,
            val requestId: String,
            val slot: Int,
            val p2: Int,
            val p8: Int,
            val p32: Int,
            val p64: Int,
        )

        val vectors = listOf(
            RequestVector("example", "cart", "tenant", "request-1", slot = 2219, p2 = 1, p8 = 3, p32 = 11, p64 = 43),
            RequestVector("example", "cart", "tenant", "request-2", slot = 994, p2 = 0, p8 = 2, p32 = 2, p64 = 34),
            RequestVector("example", "cart", "other", "request-1", slot = 3201, p2 = 1, p8 = 1, p32 = 1, p64 = 1),
            RequestVector("example", "cart", "(0)", "request-1", slot = 105, p2 = 1, p8 = 1, p32 = 9, p64 = 41),
            RequestVector("example", "cart", "", "request-1", slot = 1384, p2 = 0, p8 = 0, p32 = 8, p64 = 40),
            RequestVector("shop", "order", "租户", "请求-1", slot = 591, p2 = 1, p8 = 7, p32 = 15, p64 = 15),
            RequestVector("shop", "order", "tenant", "\uD83D\uDE00-req", slot = 2474, p2 = 0, p8 = 2, p32 = 10, p64 = 42),
        )

        vectors.forEach { v ->
            val type = AggregateType(v.context, v.aggregate)
            val key = "${v.context}.${v.aggregate}/${v.tenant}?${v.requestId}"
            referenceSlot(key).assert().describedAs("reference slot of $key").isEqualTo(v.slot)
            Partitioner.slotOfRequest(type, v.tenant, v.requestId)
                .assert().describedAs("slot of $key").isEqualTo(v.slot)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 1).assert().isEqualTo(0)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 2).assert().isEqualTo(v.p2)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 8).assert().isEqualTo(v.p8)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 32).assert().isEqualTo(v.p32)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 64).assert().isEqualTo(v.p64)
            Partitioner.partitionOfRequest(type, v.tenant, v.requestId, 4096).assert().isEqualTo(v.slot)
        }
        assertThrows<IllegalArgumentException> {
            Partitioner.partitionOfRequest(AggregateType("example", "cart"), "tenant", "request-1", 3)
        }.message.assert().contains("3 partitions")
    }

    @Test
    fun `the partition key is built from the fields, whatever the ref's own text escapes`() {
        val cart = AggregateType("example", "cart")
        // A '/' or '%' in a tenant or an id stays as it is: the key is not the ref's text (D408).
        Partitioner.key(cart.ref("a/b", "c")).assert().isEqualTo("example.cart/a/b/c")
        Partitioner.key(cart.ref("t", "50%")).assert().isEqualTo("example.cart/t/50%")
        Partitioner.slotOf(cart.ref("a/b", "c")).assert().isEqualTo(Partitioner.slotOf(cart.ref("a", "b/c")))
    }

    @Test
    fun `keys that differ only in a character's high bits spread over the partitions at P = 2, 8 and 32`() {
        val type = AggregateType("c", "a")
        // 1,024 ids whose characters are 'a' (0x61) or 'A' (0x41), differing only in bit 5.
        // Without a finishing mixer, unmixed FNV-1a maps all 1,024 to one partition at P = 2, 8 and 32.
        val ids = (0 until 1024).map { bits ->
            CharArray(10) { i -> if ((bits shr i) and 1 == 0) 'a' else 'A' }.concatToString()
        }
        listOf(2, 8, 32).forEach { partitions ->
            val aggregateParts = IntArray(partitions)
            val requestParts = IntArray(partitions)
            ids.forEach { id ->
                aggregateParts[Partitioner.partitionOf(type.ref("t", id), partitions)]++
                requestParts[Partitioner.partitionOfRequest(type, "t", id, partitions)]++
            }
            aggregateParts.min().assert().describedAs("aggregate min at P=$partitions").isGreaterThan(0)
            requestParts.min().assert().describedAs("request min at P=$partitions").isGreaterThan(0)
            val expected = ids.size.toDouble() / partitions
            val aggChi = aggregateParts.sumOf { (it - expected).let { d -> d * d / expected } }
            val reqChi = requestParts.sumOf { (it - expected).let { d -> d * d / expected } }
            // Well above 5 sigma for df <= 31 (critical value ~75); unmixed FNV-1a gives (P - 1) * 1024 >= 1024.
            aggChi.assert().describedAs("aggregate chi-square at P=$partitions").isLessThan(100.0)
            reqChi.assert().describedAs("request chi-square at P=$partitions").isLessThan(100.0)
        }
    }

    @Test
    fun `a slot is the mixed hash modulo 4096, and every valid count matches floorMod and the split property`() {
        val random = Random(240)
        val keys = (0 until 1_000).map { "order-$it" } +
            (0 until 1_000).map { UUID(random.nextLong(), random.nextLong()).toString() } +
            (0 until 1_000).map { snowflake(it) } +
            listOf("订单-1", "\u0000", "\uD83D\uDE00", "\uD83D", "\uDE00", "a/b", "50%", "a".repeat(300))
        val tenants = listOf("tenant", "(0)", "租户")
        Partitioner.SLOTS.assert().isEqualTo(4096)
        for (key in keys) {
            for (tenant in tenants) {
                val ref = AggregateType("ctx", "agg").ref(tenant, key)
                val mixed = Partitioner.mix(Partitioner.hash(Partitioner.key(ref)))
                val slot = Partitioner.slotOf(ref)
                slot.assert().isEqualTo(Math.floorMod(mixed, Partitioner.SLOTS))
                validCounts.forEach { partitions ->
                    val partition = Partitioner.partitionOf(ref, partitions)
                    partition.assert().isEqualTo(slot % partitions)
                    partition.assert().isEqualTo(Math.floorMod(mixed, partitions))
                    if (partitions < Partitioner.SLOTS) {
                        val doubled = Partitioner.partitionOf(ref, partitions * 2)
                        (doubled == partition || doubled == partition + partitions).assert()
                            .describedAs("split from $partitions to ${partitions * 2} for $ref")
                            .isTrue()
                    }
                }
            }
        }
        // Each partition splits into both p and p + P when P doubles.
        val type = AggregateType("shop", "order")
        val sample = (0 until 2_000).map { type.ref("tenant", "order-$it") }
        listOf(1, 2, 4, 8, 16, 32).forEach { partitions ->
            val children = sample.map { Partitioner.partitionOf(it, partitions * 2) }.toSet()
            children.assert().describedAs("all children populated at ${partitions * 2}").hasSize(partitions * 2)
        }
        // Request partitions obey the same split property.
        (0 until 200).forEach { i ->
            val req = "req-$i"
            validCounts.filter { it < Partitioner.SLOTS }.forEach { partitions ->
                val p = Partitioner.partitionOfRequest(type, "tenant", req, partitions)
                val p2 = Partitioner.partitionOfRequest(type, "tenant", req, partitions * 2)
                (p2 == p || p2 == p + partitions).assert().isTrue()
            }
        }
    }

    @Test
    fun `a partition count is a power of two that divides 4096`() {
        validCounts.assert().hasSize(13)
        validCounts.forEach { Partitioner.isValidPartitions(it).assert().isTrue() }
        validCounts.forEach { Partitioner.requirePartitions(it).assert().isEqualTo(it) }
        val ref = AggregateType("c", "a").ref("t", "1")
        listOf(Int.MIN_VALUE, -64, -1, 0, 3, 6, 12, 48, 63, 65, 100, 1000, 4095, 4097, 8192, Int.MAX_VALUE)
            .forEach { invalid ->
                Partitioner.isValidPartitions(invalid).assert().isFalse()
                // The count an operator chooses here stays: nothing in the refusal says it can be raised later.
                assertThrows<IllegalArgumentException> { Partitioner.partitionOf(ref, invalid) }
                    .message.assert().contains("$invalid partitions").contains("power of two")
                    .contains("fixed once the log holds entries").doesNotContain("split")
            }
        (1..Partitioner.SLOTS).count { Partitioner.isValidPartitions(it) }.assert().isEqualTo(13)
    }

    @Test
    fun `sequences, UUIDs and snowflakes spread uniformly over the slots and at P = 2`() {
        val perSlot = 64
        val total = Partitioner.SLOTS * perSlot
        val random = Random(4096)
        val generators = listOf<Pair<String, (Int) -> String>>(
            "numeric sequence" to { "$it" },
            "prefixed sequence" to { "order-$it" },
            "UUID" to { UUID(random.nextLong(), random.nextLong()).toString() },
            "snowflake" to { snowflake(it) },
        )
        generators.forEach { (kind, id) ->
            val slotCounts = IntArray(Partitioner.SLOTS)
            val twoCounts = IntArray(2)
            repeat(total) {
                val ref = AggregateType("shop", "order").ref("tenant", id(it))
                slotCounts[Partitioner.slotOf(ref)]++
                twoCounts[Partitioner.partitionOf(ref, 2)]++
            }
            // Chi-square over 4095 degrees of freedom: about 4095 ± 90 for a uniform spread; 4,600 is over 5 sigma.
            val chiSquare = slotCounts.sumOf { (it - perSlot).toDouble().let { d -> d * d / perSlot } }
            chiSquare.assert().describedAs("$kind slot chi-square").isLessThan(4_600.0)
            slotCounts.min().assert().describedAs("$kind min slot count").isGreaterThan(0)
            // Chi-square over 1 degree of freedom for P = 2: 25.0 is 5 sigma.
            val half = total / 2.0
            val chiTwo = twoCounts.sumOf { (it - half).let { d -> d * d / half } }
            chiTwo.assert().describedAs("$kind P=2 chi-square").isLessThan(25.0)
        }
    }

    @Test
    fun `the hash continued over texts and the bytes between them is the hash of the whole, whatever the characters`() {
        val random = Random(4096)
        // ASCII, two-byte, three-byte and four-byte characters, and lone surrogates, which UTF-8 spells `?`.
        val pool = listOf("a", "/", "%", "\u0000", "\u007F", "\u0080", "é", "ß", "\u07FF", "\u0800", "租", "户", "\uFFFF") +
            listOf("\uD83D\uDE00", "\uD83D", "\uDE00")
        fun text() = (0 until random.nextInt(8)).joinToString("") { pool[random.nextInt(pool.size)] }
        // As a key's parts: texts with an ASCII separator between them, so that no two of them join into one character.
        repeat(2_000) {
            val (head, tail) = text() to text()
            Partitioner.hash(Partitioner.hash(Partitioner.hash(Partitioner.EMPTY, head), '/'.code), tail).assert()
                .describedAs("$head / $tail").isEqualTo(Partitioner.hash("$head/$tail"))
            Partitioner.hash(Partitioner.EMPTY, head).assert().describedAs(head).isEqualTo(Partitioner.hash(head))
        }
        Partitioner.hash(Partitioner.EMPTY, "").assert().isEqualTo(Partitioner.hash(""))
        Partitioner.hash(Partitioner.hash(Partitioner.EMPTY, "a"), '/'.code).assert().isEqualTo(Partitioner.hash("a/"))
    }

    @Test
    fun `cross-language golden fixture pins constants, raw hashes, aggregates and requests`() {
        val fixture = loadGoldenFixture()
        fixture["slots"].intValue().assert().isEqualTo(Partitioner.SLOTS)
        fixture["fnv1a64"]["offsetBasis"].stringValue().assert().isEqualTo("0xcbf29ce484222325")
        fixture["fnv1a64"]["prime"].stringValue().assert().isEqualTo("0x100000001b3")
        fixture["fmix64"]["shift"].intValue().assert().isEqualTo(33)
        fixture["fmix64"]["mul1"].stringValue().assert().isEqualTo("0xff51afd7ed558ccd")
        fixture["fmix64"]["mul2"].stringValue().assert().isEqualTo("0xc4ceb9fe1a85ec53")

        val raw = fixture["raw"]
        raw.size().assert().isGreaterThan(0)
        for (entry in raw) {
            val text = entry["text"].stringValue()
            assertHashAndMix(text, entry)
        }

        val aggregates = fixture["aggregates"]
        aggregates.size().assert().isGreaterThan(0)
        for (entry in aggregates) {
            val context = entry["context"].stringValue()
            val aggregate = entry["aggregate"].stringValue()
            val tenant = entry["tenant"].stringValue()
            val id = entry["id"].stringValue()
            val ref = AggregateType(context, aggregate).ref(tenant, id)
            val key = entry["key"].stringValue()
            Partitioner.key(ref).assert().describedAs("key of $ref").isEqualTo(key)
            assertHashAndMix(key, entry)
            val slot = entry["slot"].intValue()
            Partitioner.slotOf(ref).assert().describedAs("slot of $key").isEqualTo(slot)
            Partitioner.slotOf(context, aggregate, tenant, id)
                .assert().describedAs("raw slot of $key").isEqualTo(slot)
            Partitioner.partitionOf(ref, 1).assert().describedAs("p1 of $key").isEqualTo(0)
            Partitioner.partitionOf(ref, 2).assert().describedAs("p2 of $key").isEqualTo(entry["p2"].intValue())
            Partitioner.partitionOf(ref, 8).assert().describedAs("p8 of $key").isEqualTo(entry["p8"].intValue())
            Partitioner.partitionOf(ref, 32).assert().describedAs("p32 of $key").isEqualTo(entry["p32"].intValue())
            Partitioner.partitionOf(ref, 64).assert().describedAs("p64 of $key").isEqualTo(entry["p64"].intValue())
            Partitioner.partitionOf(ref, 4096).assert().describedAs("p4096 of $key").isEqualTo(slot)
        }

        val requests = fixture["requests"]
        requests.size().assert().isGreaterThan(0)
        for (entry in requests) {
            val context = entry["context"].stringValue()
            val aggregate = entry["aggregate"].stringValue()
            val type = AggregateType(context, aggregate)
            val tenant = entry["tenant"].stringValue()
            val requestId = entry["requestId"].stringValue()
            val key = entry["key"].stringValue()
            "${type.context}.${type.name}/$tenant?$requestId".assert().isEqualTo(key)
            assertHashAndMix(key, entry)
            val slot = entry["slot"].intValue()
            Partitioner.slotOfRequest(type, tenant, requestId).assert().describedAs("slot of $key").isEqualTo(slot)
            Partitioner.slotOfRequest(context, aggregate, tenant, requestId)
                .assert().describedAs("raw request slot of $key").isEqualTo(slot)
            Partitioner.partitionOfRequest(type, tenant, requestId, 1).assert().isEqualTo(0)
            Partitioner.partitionOfRequest(type, tenant, requestId, 2).assert().isEqualTo(entry["p2"].intValue())
            Partitioner.partitionOfRequest(type, tenant, requestId, 8).assert().isEqualTo(entry["p8"].intValue())
            Partitioner.partitionOfRequest(type, tenant, requestId, 32).assert().isEqualTo(entry["p32"].intValue())
            Partitioner.partitionOfRequest(type, tenant, requestId, 64).assert().isEqualTo(entry["p64"].intValue())
            Partitioner.partitionOfRequest(type, tenant, requestId, 4096).assert().isEqualTo(slot)
        }
    }

    @Test
    fun `four-arg slotOf and slotOfRequest match reference across empty, control, multi-byte and surrogate inputs`() {
        val parts = listOf(
            "",
            " ",
            "a",
            "\u0000",
            "\u0001\r\n\t\u001F",
            "a/b?c.d%20",
            "café",
            "straße",
            "租户",
            "订单-1",
            "\uE000",
            "\uFFFF",
            "\uD800\uDC00",
            "\uD83D\uDE00-1",
            "\uD83D",
            "\uDE00",
        )
        // Empty-tenant golden case that AggregateRef itself cannot represent.
        Partitioner.slotOf("example", "cart", "", "id-1").assert().isEqualTo(763)
        Partitioner.slotOfRequest("example", "cart", "", "request-1").assert().isEqualTo(1384)
        for (context in listOf("", "example", "租户上下文", "\u0000ctx", "\uD83D\uDE00")) {
            for (aggregate in listOf("", "cart", "订单", "agg\n1")) {
                for (tenant in parts) {
                    for (id in parts) {
                        val aggKey = "$context.$aggregate/$tenant/$id"
                        Partitioner.slotOf(context, aggregate, tenant, id).assert()
                            .describedAs("slotOf($aggKey)")
                            .isEqualTo(referenceSlot(aggKey))
                        val reqKey = "$context.$aggregate/$tenant?$id"
                        Partitioner.slotOfRequest(context, aggregate, tenant, id).assert()
                            .describedAs("slotOfRequest($reqKey)")
                            .isEqualTo(referenceSlot(reqKey))
                    }
                }
            }
        }
    }

    private companion object {
        val validCounts = (0..12).map { 1 shl it }

        fun loadGoldenFixture(): JsonNode {
            val resource = PartitionerTest::class.java.getResourceAsStream("/protocols/partitioner-golden.json")
            val stream = checkNotNull(resource) { "Missing /protocols/partitioner-golden.json test resource." }
            return stream.use { WowJson.mapper.readTree(it) }
        }

        fun assertHashAndMix(text: String, entry: JsonNode) {
            val expectedHash = parseHex64(entry["fnv1a64"].stringValue())
            val expectedMixed = parseHex64(entry["mixed"].stringValue())
            val expectedSlot = entry["slot"].intValue()

            val actualHash = Partitioner.hash(text)
            val actualMixed = Partitioner.mix(actualHash)
            actualHash.assert().describedAs("fnv1a64($text)").isEqualTo(expectedHash.toLong())
            actualMixed.assert().describedAs("mixed($text)").isEqualTo(expectedMixed.toLong())
            Math.floorMod(actualMixed, Partitioner.SLOTS).assert().describedAs("slot($text)").isEqualTo(expectedSlot)

            referenceFnv1a64(text).assert().describedAs("ref fnv1a64($text)").isEqualTo(expectedHash)
            referenceFmix64(expectedHash).assert().describedAs("ref mixed($text)").isEqualTo(expectedMixed)
            referenceSlot(text).assert().describedAs("ref slot($text)").isEqualTo(expectedSlot)
        }

        fun parseHex64(hex: String): ULong = hex.removePrefix("0x").toULong(16)

        /** A 64-bit snowflake id (41-bit timestamp, 10-bit worker, 12-bit sequence) formatted as decimal text. */
        fun snowflake(index: Int): String =
            (((1_700_000_000_000L + (index / 64)) shl 22) or (3L shl 12) or (index % 64).toLong()).toString()

        /** Independent unsigned 64-bit FNV-1a over UTF-8 bytes, written apart from [Partitioner]. */
        fun referenceFnv1a64(text: String): ULong {
            var hash = 0xcbf29ce484222325uL
            for (byte in text.toByteArray(Charsets.UTF_8)) {
                hash = (hash xor byte.toUByte().toULong()) * 0x100000001b3uL
            }
            return hash
        }

        /** Independent unsigned MurmurHash3 64-bit mixer (`fmix64`), written apart from [Partitioner]. */
        fun referenceFmix64(hash: ULong): ULong {
            var h = hash
            h = (h xor (h shr 33)) * 0xff51afd7ed558ccduL
            h = (h xor (h shr 33)) * 0xc4ceb9fe1a85ec53uL
            return h xor (h shr 33)
        }

        fun referenceSlot(key: String): Int =
            (referenceFmix64(referenceFnv1a64(key)) and 0xFFFuL).toInt()
    }
}
