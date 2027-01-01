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

package me.ahoo.wow.mongo.log

import com.mongodb.ClientSessionOptions
import com.mongodb.MongoClientSettings
import com.mongodb.MongoNamespace
import com.mongodb.ReadConcern
import com.mongodb.ServerAddress
import com.mongodb.WriteConcern
import com.mongodb.client.ClientSession
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNames
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_CLOSED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_SEALED
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.GAP_TO
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.lastPositionId
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.positionId
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import org.bson.BsonDocument
import org.bson.Document
import org.bson.conversions.Bson
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/**
 * Unit tests for [TailWindowBudget] and bounded, adaptive tail reads in [MongoTailReads] (#11613):
 * - cold-start cursor `batchSize` slow-start (`16 -> 32 -> 64 -> 128 -> 256 -> 500`) on small events
 * - high-end byte-budget trimming across multi-collection interleavings (both small-first and large-first)
 * - decaying-maximum cursor sizing (budget cut never raises `cursorBatch`), idle-head window widening with zero
 *   `beyond` probes, sealed-block reads after shrinks, UTF-8 & access-attribute sizing, chunked `mongos` confirm
 *   budgeting, position-only `readThrough` with replica-set failover guard, and rate-limited warnings
 */
class MongoTailWindowBudgetTest {
    private val context = "shop"
    private val documents = MongoLogDocuments(context)

    @Test
    fun `TailWindowBudget validates constructor arguments`() {
        assertThrownBy<IllegalArgumentException> { TailWindowBudget(maxWindow = 0, context = context) }
        assertThrownBy<IllegalArgumentException> {
            TailWindowBudget(maxWindow = 10, context = context, byteBudget = 0L)
        }
        assertThrownBy<IllegalArgumentException> {
            TailWindowBudget(maxWindow = 10, context = context, initialCursorBatch = 0)
        }
        assertThrownBy<IllegalArgumentException> {
            TailWindowBudget(maxWindow = 10, context = context, largeDocumentBytes = 0L)
        }
        assertThrownBy<IllegalArgumentException> {
            TailWindowBudget(maxWindow = 10, context = context, warnRepeat = (-1).seconds)
        }
    }

    @Test
    fun `estimatedEntryBytes measures exact UTF-8 deltas for events, transport, headers, keyChanges, and access`() {
        val type = AggregateType(context, "order")
        fun entry(
            body: String = "{}",
            transport: ByteArray? = null,
            headers: Map<String, String> = emptyMap(),
            keyChanges: KeyChanges? = null,
            access: Map<String, Any?>? = null,
        ) = LogEntry(
            LogPosition(0, 1L),
            EventStreamRecord(
                ref = type.ref("t-1", "o-1"),
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "$type.Place",
                commitTime = 1L,
                events = listOf(EventRecord("Placed", 1, body)),
                headers = headers,
                keyChanges = keyChanges,
                access = access,
                scope = Scope.NONE,
                appendId = "append-1",
            ),
            transport = transport,
        )

        val base = TailWindowBudget.estimatedEntryBytes(entry())
        // 1-byte ASCII, 2-byte Latin ("é"), 3-byte CJK ("中"), 4-byte surrogate pair ("😀").
        TailWindowBudget.utf8Bytes("aé中😀").assert().isEqualTo(1L + 2L + 3L + 4L)
        (TailWindowBudget.estimatedEntryBytes(entry(body = "{\"v\":\"中😀\"}")) - base)
            .assert().isEqualTo(TailWindowBudget.utf8Bytes("{\"v\":\"中😀\"}") - 2L)
        (TailWindowBudget.estimatedEntryBytes(entry(transport = ByteArray(2_000))) - base)
            .assert().isEqualTo(2_000L)
        (TailWindowBudget.estimatedEntryBytes(entry(headers = mapOf("k" to "中文"))) - base)
            .assert().isEqualTo(1L + 6L)
        (TailWindowBudget.estimatedEntryBytes(entry(keyChanges = KeyChanges.ofText("ns:中"))) - base)
            .assert().isEqualTo(6L)
        val accessDelta = TailWindowBudget.estimatedEntryBytes(
            entry(
                access = mapOf(
                    "owner" to null,
                    "space" to null,
                    "tags" to listOf("中", 42L),
                    "meta" to mapOf("a" to null),
                ),
            ),
        ) - base
        // "owner"(5)+null(8) + "space"(5)+null(8) + "tags"(4)+"中"(3)+42L(8) + "meta"(4)+"a"(1)+null(8) = 54.
        accessDelta.assert().isEqualTo(54L)
    }

    @Test
    fun `cold-start slow-start ramps cursor batchSize 16 to 500 on small events while preserving full 500-sequence window`() {
        val harness = Harness(count = 2, tailBatch = 500)
        val expectedBatchSizes = listOf(16, 32, 64, 128, 256, 500)
        val total = 500 * expectedBatchSizes.size
        for (seq in 1..total) {
            harness.store(collectionIndex = seq % 2, doc = streamDoc(0, seq.toLong(), "s-$seq", harness.types[seq % 2]))
        }
        harness.reserved = total.toLong()

        val delivered = ArrayList<Long>(total)
        var last = 0L

        expectedBatchSizes.forEach { expectedBatchSize ->
            val beforeFinds = harness.collectionFinds[harness.names[0]]!!.size
            val batch = harness.reads.read(partition = 0, last = last)
            batch.entries.size.assert().isEqualTo(500)
            batch.through.assert().isEqualTo(last + 500)
            batch.missing.assert().isNull()
            batch.again.assert().isTrue()
            delivered += batch.entries.map { it.position.sequence }
            last = batch.through

            val recorded = harness.collectionFinds[harness.names[0]]!![beforeFinds]
            recorded.limit.assert().isEqualTo(500)
            recorded.batchSize.assert().isEqualTo(expectedBatchSize)
            toBson(recorded.sort!!).assert().isEqualTo(toBson(Sorts.ascending(ID)))
        }

        delivered.assert().containsExactlyElementsOf((1L..total.toLong()).toList())
        harness.budget.windowFor(0).assert().isEqualTo(500)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(500)
    }

    @Test
    fun `cold-start read across 255 final seal placeholders steps over the whole block in one read without expanding cursor batchSize`() {
        val harness = Harness(count = 1, tailBatch = 500)
        for (seq in 2L..256L) {
            harness.store(0, sealedDoc(0, seq))
        }
        harness.reserved = 256L

        val batch = harness.reads.read(partition = 0, last = 1L)
        batch.entries.assert().isEmpty()
        batch.through.assert().isEqualTo(256L)
        batch.missing.assert().isNull()
        harness.collectionFinds[harness.names[0]]!!.single().let { find ->
            find.limit.assert().isEqualTo(500)
            find.batchSize.assert().isEqualTo(16)
        }
        harness.budget.cursorBatchFor(0).assert().isEqualTo(16)
    }

    @Test
    fun `large 300 KiB documents trigger mid-window cutoff on cold start, close cursor early, and stabilize at 13 docs`() {
        val harness = Harness(count = 1, tailBatch = 500)
        val payloadBytes = 300_000
        val totalDocs = 40
        for (seq in 1..totalDocs) {
            harness.store(0, streamDoc(0, seq.toLong(), "big-$seq", harness.types[0], payloadBytes = payloadBytes))
        }
        harness.reserved = totalDocs.toLong()

        // Cold-start read 1 requests batchSize 16 (~4.8 MiB), hits 4 MiB mid-window at doc 14, and closes cursor early.
        val first = harness.reads.read(partition = 0, last = 0)
        first.entries.size.assert().isEqualTo(14)
        first.through.assert().isEqualTo(14L)
        first.missing.assert().isNull()
        first.again.assert().isTrue()

        val firstFind = harness.collectionFinds[harness.names[0]]!![0]
        firstFind.limit.assert().isEqualTo(500)
        firstFind.batchSize.assert().isEqualTo(16)
        firstFind.docsConsumed.assert().isEqualTo(14)
        firstFind.cursorClosed.assert().isTrue()

        // Read 2 uses adapted window 13 (4 MiB / ~300.6 KiB = 13) with exact limit=13 and batchSize=13.
        val second = harness.reads.read(partition = 0, last = first.through)
        second.entries.size.assert().isEqualTo(13)
        second.through.assert().isEqualTo(27L)
        second.again.assert().isTrue()
        harness.collectionFinds[harness.names[0]]!![1].let { find ->
            find.limit.assert().isEqualTo(13)
            find.batchSize.assert().isEqualTo(13)
        }

        // Read 3 stabilizes at 13 (zero oscillation) and drains remaining 13 docs (28..40) in strict order.
        val third = harness.reads.read(partition = 0, last = second.through)
        third.entries.size.assert().isEqualTo(13)
        third.through.assert().isEqualTo(40L)
        third.again.assert().isTrue()
        harness.collectionFinds[harness.names[0]]!![2].let { find ->
            find.limit.assert().isEqualTo(13)
            find.batchSize.assert().isEqualTo(13)
        }

        val allSequences = (first.entries + second.entries + third.entries).map { it.position.sequence }
        allSequences.assert().containsExactlyElementsOf((1L..totalDocs.toLong()).toList())
    }

    @Test
    fun `idle head polls and sealed blocks after a large-document shrink widen sequence window while keeping small cursorBatch`() {
        val harness = Harness(count = 2, tailBatch = 500)
        val openBlock = MongoSequencer.OpenBlock("owner", 1L, 256L, listOf(harness.names[0], harness.names[1]))
        harness.openBlocks = listOf(openBlock)
        harness.reserved = 256L
        // 10 large 300 KiB streams at the head (partial window: !cutByBudget && !reachedEnd).
        for (seq in 1L..10L) {
            harness.store(0, streamDoc(0, seq, "head-$seq", harness.types[0], payloadBytes = 300_000))
        }
        val catchUp = harness.reads.read(0, 0)
        catchUp.through.assert().isEqualTo(10L)
        // Window stays 500 at head while cursorBatch shrinks to 13!
        harness.budget.windowFor(0).assert().isEqualTo(500)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)

        // Idle poll at last=10 with open block 1..256 sends ZERO beyond() limit-1 probes.
        val findsBeforeIdle = harness.collectionFinds.values.sumOf { it.size }
        val idle = harness.reads.read(0, 10)
        idle.entries.assert().isEmpty()
        idle.missing.assert().isNull()
        val idleFinds = harness.collectionFinds.values.sumOf { it.size } - findsBeforeIdle
        // Exactly 1 window find per collection (2 total), zero beyond probes!
        idleFinds.assert().isEqualTo(2)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)

        // After a giant 5 MiB doc shrinks window=1, cursorBatch=1, an empty/placeholder read widens window back to 500
        // so a 255-placeholder sealed block completes in 2 reads instead of 255 passes!
        val sealedHarness = Harness(count = 1, tailBatch = 500, byteBudget = 100_000L)
        sealedHarness.store(0, streamDoc(0, 1L, "giant-1", sealedHarness.types[0], payloadBytes = 300_000))
        for (seq in 2L..256L) {
            sealedHarness.store(0, sealedDoc(0, seq))
        }
        sealedHarness.reserved = 256L
        sealedHarness.reads.read(0, 0).through.assert().isEqualTo(1L)
        sealedHarness.budget.windowFor(0).assert().isEqualTo(1)
        sealedHarness.budget.cursorBatchFor(0).assert().isEqualTo(1)

        // First placeholder-only read advances 1 and widens window -> 500 (keeping cursorBatch = 1).
        val step1 = sealedHarness.reads.read(0, 1L)
        step1.through.assert().isEqualTo(2L)
        sealedHarness.budget.windowFor(0).assert().isEqualTo(500)
        sealedHarness.budget.cursorBatchFor(0).assert().isEqualTo(1)
        // Second read steps over all remaining 254 placeholders in ONE read!
        val step2 = sealedHarness.reads.read(0, step1.through)
        step2.through.assert().isEqualTo(256L)
        sealedHarness.budget.cursorBatchFor(0).assert().isEqualTo(1)
    }

    @Test
    fun `large-first multi-collection interleaving trims from high end and drains without refetch amplification`() {
        val harness = Harness(count = 2, tailBatch = 500)
        val totalEntries = 100
        // Collection 0 (read FIRST) holds ~300 KiB streams at even sequences; collection 1 holds ~600 B at odd ones.
        for (seq in 1..totalEntries) {
            if (seq % 2 == 0) {
                harness.store(0, streamDoc(0, seq.toLong(), "large-$seq", harness.types[0], payloadBytes = 300_000))
            } else {
                harness.store(1, streamDoc(0, seq.toLong(), "small-$seq", harness.types[1]))
            }
        }
        harness.reserved = totalEntries.toLong()

        val delivered = ArrayList<Long>(totalEntries)
        val perReadCounts = ArrayList<Int>()
        var last = 0L
        while (last < totalEntries) {
            val batch = harness.reads.read(0, last)
            batch.entries.assert().isNotEmpty()
            perReadCounts += batch.entries.size
            delivered += batch.entries.map { it.position.sequence }
            last = batch.through
        }

        delivered.assert().containsExactlyElementsOf((1L..totalEntries.toLong()).toList())
        // 50 large docs (~15 MB) + 50 small docs fit in ~4 reads (~26-28 entries/read), never 1-2 entries/read!
        perReadCounts.size.assert().isLessThanOrEqualTo(5)
        perReadCounts.dropLast(1).forEach { count -> count.assert().isGreaterThanOrEqualTo(20) }
        // Total documents consumed across both collections stays near 1.0x (never 13x refetch amplification).
        val totalConsumed = harness.collectionFinds.values.flatten().sumOf { it.docsConsumed }
        totalConsumed.assert().isLessThanOrEqualTo(115)
    }

    @Test
    fun `budget cut with mixed small and large docs never raises cursorBatch and sizes from decaying max`() {
        val budget = TailWindowBudget(maxWindow = 500, context = context)
        // Cold start: 200 small (600 B) + 14 large (300 KiB) -> avg ~20 KiB, max 300 KiB, cutByBudget = true.
        val afterCut = budget.record(
            partition = 0,
            entryCount = 214,
            totalBytes = 4_320_000L,
            maxEntryBytes = 300_600L,
            cutByBudget = true,
            reachedEnd = true,
        )
        afterCut.window.assert().isEqualTo(207)
        // Must shrink to 13 (4 MiB / 300.6 KiB), NEVER jump up from initial 16!
        afterCut.cursorBatch.assert().isEqualTo(13)

        // Even if a synthetic cut had targetCursor > current cursorBatch (16), cutByBudget never raises cursorBatch.
        val budget2 = TailWindowBudget(maxWindow = 500, context = context, initialCursorBatch = 16)
        val syntheticCut = budget2.record(
            partition = 0,
            entryCount = 200,
            totalBytes = 4_200_000L,
            maxEntryBytes = 25_000L,
            cutByBudget = true,
            reachedEnd = true,
        )
        syntheticCut.cursorBatch.assert().isEqualTo(16)
    }

    @Test
    fun `oversized non-ASCII UTF-8 stream documents warn accurately with zero business values`() {
        val warnings = ArrayList<String>()
        val time = TestTimeSource()
        val harness = Harness(count = 2, tailBatch = 500, time = time, warnings = warnings)
        // 200,000 CJK chars = 600,000 UTF-8 bytes (> 256 KiB threshold) even though char length < 262,144!
        val cjkBody = "{\"t\":\"${"中".repeat(200_000)}\"}"
        harness.store(0, streamDocWithBody(0, 1L, "secret-order-1", harness.types[0], cjkBody))
        harness.store(0, streamDocWithBody(0, 2L, "secret-order-2", harness.types[0], cjkBody))
        harness.store(1, streamDocWithBody(0, 3L, "secret-refund-3", harness.types[1], cjkBody))
        harness.reserved = 3L

        harness.reads.read(partition = 0, last = 0).through.assert().isEqualTo(3L)
        warnings.assert().hasSize(2)
        warnings[0].assert()
            .contains(harness.names[0])
            .contains("partition 0")
            .contains("sequence 1")
            .doesNotContain("secret-order-1")
            .doesNotContain("tenant")
        warnings[1].assert()
            .contains(harness.names[1])
            .contains("sequence 3")
            .doesNotContain("secret-refund-3")

        // After the 1-minute repeat interval elapses, collection 0 warns again.
        time += 1.minutes
        harness.store(0, streamDocWithBody(0, 4L, "secret-order-4", harness.types[0], cjkBody))
        harness.reserved = 4L
        harness.reads.read(partition = 0, last = 3L).through.assert().isEqualTo(4L)
        warnings.assert().hasSize(3)
    }

    @Test
    fun `sudden transition from small events to large events cuts mid-window and recovers when small events return`() {
        val harness = Harness(count = 1, tailBatch = 500)
        // Warm cursor batchSize up to 500 on five small-event windows (5 x 500 = 2,500 docs).
        var seq = 1L
        repeat(2_500) {
            harness.store(0, streamDoc(0, seq, "small-$seq", harness.types[0]))
            seq++
        }
        val largeStart = seq
        repeat(30) {
            harness.store(0, streamDoc(0, seq, "spike-$seq", harness.types[0], payloadBytes = 300_000))
            seq++
        }
        repeat(1_000) {
            harness.store(0, streamDoc(0, seq, "recover-$seq", harness.types[0]))
            seq++
        }
        harness.reserved = seq - 1

        var last = 0L
        repeat(5) {
            last = harness.reads.read(0, last).through
        }
        last.assert().isEqualTo(largeStart - 1)
        harness.budget.windowFor(0).assert().isEqualTo(500)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(500)

        // Sudden spike: stops mid-window at doc 14, closes cursor, shrinks window & cursorBatch to 13.
        val spikeBatch = harness.reads.read(0, last)
        spikeBatch.entries.size.assert().isEqualTo(14)
        spikeBatch.through.assert().isEqualTo(largeStart + 13)
        spikeBatch.again.assert().isTrue()
        harness.budget.windowFor(0).assert().isEqualTo(13)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)
        harness.collectionFinds[harness.names[0]]!!.last().let { find ->
            find.docsConsumed.assert().isEqualTo(14)
            find.cursorClosed.assert().isTrue()
        }

        // Drain spike + recovery streams, verifying exact sequence continuity and full recovery back to 500 / 500.
        last = spikeBatch.through
        val delivered = ArrayList<Long>()
        while (last < harness.reserved) {
            val next = harness.reads.read(0, last)
            next.entries.assert().isNotEmpty()
            delivered += next.entries.map { it.position.sequence }
            last = next.through
        }
        delivered.assert().containsExactlyElementsOf(((largeStart + 14)..harness.reserved).toList())
        harness.budget.windowFor(0).assert().isEqualTo(500)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(500)
    }

    @Test
    fun `multi-collection high-end trimming handles range placeholders past cutAt and narrows later finds`() {
        val harness = Harness(count = 3, tailBatch = 32, byteBudget = 100_000L)
        // Coll 0 holds 10 KiB docs at 1, 5, 10, 20 and a range gap 3..4 (starts <= cutAt=4, gap_to=4) + range 6..7.
        harness.store(0, streamDoc(0, 1L, "c0-1", harness.types[0], payloadBytes = 10_000))
        harness.store(0, rangeGapDoc(0, 3L, 4L))
        harness.store(0, streamDoc(0, 5L, "c0-5", harness.types[0], payloadBytes = 10_000))
        harness.store(0, rangeGapDoc(0, 6L, 7L))
        harness.store(0, streamDoc(0, 10L, "c0-10", harness.types[0], payloadBytes = 10_000))
        harness.store(0, streamDoc(0, 20L, "c0-20", harness.types[0], payloadBytes = 10_000))
        // Coll 1 holds 45 KiB docs at 2 and 8: seq 2 (total 85k) + seq 8 (total 130k >= 100k) -> drops 20,10 -> cut=8.
        harness.store(1, streamDoc(0, 2L, "c1-2", harness.types[1], payloadBytes = 45_000))
        harness.store(1, streamDoc(0, 8L, "c1-8", harness.types[1], payloadBytes = 45_000))
        // Coll 2 holds a range placeholder 9..11 (outside 1..8) and a stream at 12.
        harness.store(2, streamDoc(0, 11L, "c2-11", harness.types[2], payloadBytes = 10_000))
        harness.reserved = 20L

        val first = harness.reads.read(0, 0)
        first.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            1L to "c0-1",
            2L to "c1-2",
            5L to "c0-5",
            8L to "c1-8",
        )
        first.through.assert().isEqualTo(8L)
        first.missing.assert().isNull()
        first.again.assert().isTrue()

        // Collection 2 received the narrowed 1..8 window filter and limit=8.
        harness.collectionFinds[harness.names[2]]!!.single().limit.assert().isEqualTo(8)

        // Range placeholder starting at or before cutAt whose gap_to extends PAST cutAt still steps over cleanly.
        val rangeHarness = Harness(count = 1, tailBatch = 32, byteBudget = 100_000L)
        rangeHarness.store(0, streamDoc(0, 1L, "r-1", rangeHarness.types[0], payloadBytes = 120_000))
        rangeHarness.store(0, rangeGapDoc(0, 2L, 10L))
        rangeHarness.reserved = 10L
        val r1 = rangeHarness.reads.read(0, 0)
        r1.through.assert().isEqualTo(1L)
        r1.again.assert().isTrue()
        // Now seq 2 has range gap 2..10 starting inside narrowed window: jumps past 10 cleanly.
        val r2 = rangeHarness.reads.read(0, 1L)
        r2.through.assert().isEqualTo(10L)
        r2.again.assert().isTrue()
    }

    @Test
    fun `ordered single-find mongos confirmation bounds warm partitions and never skips unconfirmed seals`() {
        val warnings = ArrayList<String>()
        // Warm small-stream partition (cursorBatch = 500) hits 20 hidden 300 KiB streams in a sealed block:
        // confirm uses bounded batchSize <= 16, stops at 14 streams (4.2 MiB), narrows end=14, never skips 15..20.
        val warm = Harness(count = 2, tailBatch = 500, mongos = true, warnings = warnings)
        repeat(5) { warm.budget.record(0, entryCount = 500, totalBytes = 300_000L, maxEntryBytes = 600L) }
        warm.budget.cursorBatchFor(0).assert().isEqualTo(500)
        warm.reserved = 20L
        for (seq in 1L..20L) {
            warm.store(0, sealedDoc(0, seq))
            warm.confirmStored[warm.names[1]]!! +=
                streamDoc(0, seq, "rec-$seq", warm.types[1], payloadBytes = 300_000)
        }

        val first = warm.reads.read(0, 0)
        first.entries.map { it.position.sequence }.assert().containsExactlyElementsOf((1L..14L).toList())
        first.through.assert().isEqualTo(14L)
        first.missing.assert().isNull()
        first.again.assert().isTrue()
        warm.budget.windowFor(0).assert().isEqualTo(13)
        warm.budget.cursorBatchFor(0).assert().isEqualTo(13)
        warnings.assert().hasSize(1)

        val confirmFindsWarm = warm.collectionFinds.values.flatten().filter { it.session != null }
        // One confirming find per collection (2 total), batchSize capped at 16 (not 500), cursor closed at doc 14.
        confirmFindsWarm.assert().hasSize(2)
        confirmFindsWarm.forEach { it.batchSize.assert().isEqualTo(TailWindowBudget.DEFAULT_INITIAL_CURSOR_BATCH) }
        val coll1Confirm = warm.collectionFinds[warm.names[1]]!!.single { it.session != null }
        coll1Confirm.docsConsumed.assert().isEqualTo(14)
        coll1Confirm.cursorClosed.assert().isTrue()

        val second = warm.reads.read(0, first.through)
        second.entries.map { it.position.sequence }.assert().containsExactlyElementsOf((15L..20L).toList())
        second.through.assert().isEqualTo(20L)
    }

    @Test
    fun `mongos confirmation over 256 sealed placeholders followed by large streams sends one find per collection with zero refetch`() {
        val sealedThenLarge = Harness(count = 2, tailBatch = 500, mongos = true)
        sealedThenLarge.reserved = 270L
        for (seq in 1L..256L) {
            sealedThenLarge.store(0, sealedDoc(0, seq))
        }
        for (seq in 257L..270L) {
            sealedThenLarge.store(0, streamDoc(0, seq, "post-$seq", sealedThenLarge.types[0], payloadBytes = 300_000))
        }

        val drained = sealedThenLarge.reads.read(0, 0)
        drained.entries.map { it.position.sequence }.assert().containsExactlyElementsOf((257L..270L).toList())
        drained.through.assert().isEqualTo(270L)
        drained.missing.assert().isNull()
        drained.again.assert().isTrue()
        // Exactly 1 confirming find per collection (2 total, never 16 x 2 = 32), and 14 large docs decoded once.
        sealedThenLarge.collectionFinds[sealedThenLarge.names[0]]!!.count { it.session != null }.assert().isEqualTo(1)
        sealedThenLarge.collectionFinds[sealedThenLarge.names[1]]!!.count { it.session != null }.assert().isEqualTo(1)
        sealedThenLarge.collectionFinds[sealedThenLarge.names[0]]!!
            .single { it.session == null }.docsConsumed.assert().isEqualTo(270)
    }

    @Test
    fun `mid-window budget cut combines cleanly with mongos causal confirmation`() {
        val combo = Harness(count = 2, tailBatch = 10, byteBudget = 200_000L, mongos = true)
        combo.reserved = 10L
        combo.store(0, sealedDoc(0, 1L))
        combo.store(0, streamDoc(0, 2L, "big-2", combo.types[0], payloadBytes = 300_000))
        combo.store(0, streamDoc(0, 3L, "big-3", combo.types[0], payloadBytes = 300_000))
        combo.confirmStored[combo.names[1]]!! += streamDoc(0, 1L, "hidden-1", combo.types[1])

        val comboBatch = combo.reads.read(0, 0)
        comboBatch.entries.map { it.position.sequence to it.stream.ref.id }.assert().containsExactly(
            1L to "hidden-1",
            2L to "big-2",
        )
        comboBatch.through.assert().isEqualTo(2L)
        comboBatch.again.assert().isTrue()
    }

    @Test
    fun `doneBlocks readThrough uses full-batch position projection, ignores byteBudget, and honors primary failover guard`() {
        val time = TestTimeSource()
        val grace = 30.seconds
        val harness = Harness(
            count = 1,
            tailBatch = 300,
            byteBudget = 50_000L,
            doneBlocks = DoneBlocks(grace, time),
        )
        val block = MongoSequencer.OpenBlock("stopped", 1L, 256L, listOf(harness.names[0]))
        harness.openBlocks = listOf(block)
        harness.reserved = 256L
        for (seq in 1L..256L) {
            harness.store(0, streamDoc(0, seq, "done-$seq", harness.types[0], payloadBytes = 10_000))
        }

        harness.reads.read(0, 256)
        time += grace
        harness.reads.read(0, 256)

        harness.removedBlocks.assert().containsExactly(0 to block)
        val readThroughFind = harness.collectionFinds[harness.names[0]]!!.last()
        toBson(readThroughFind.projection!!).assert().isEqualTo(toBson(POSITION_PROJECTION))
        // Position-only read requests the full block size in one batch (never capped at 16 or 128).
        readThroughFind.limit.assert().isEqualTo(256)
        readThroughFind.batchSize.assert().isEqualTo(256)
        readThroughFind.docsConsumed.assert().isEqualTo(256)

        // Replica-set failover guard (#7619) in positionWindow: primary change mid-readThrough keeps seal non-final
        // even when readThrough's counter no longer lists the block.
        val primaryA = ElectedPrimary(ServerAddress("a"), ObjectId())
        val primaryB = ElectedPrimary(ServerAddress("b"), ObjectId())
        var primaryCalls = 0
        var counterCalls = 0
        val sealBlock = MongoSequencer.OpenBlock(
            "other",
            1L,
            2L,
            listOf(MongoNames.of(MongoEventLog.PREFIX, context, "agg0")),
        )
        val failover = Harness(
            count = 1,
            tailBatch = 10,
            doneBlocks = DoneBlocks(grace, time),
            primary = {
                // Calls 1..4 are main read 1 & main read 2 (stable primaryA); calls 5..6 are readThrough (A -> B).
                if (++primaryCalls <= 5) primaryA else primaryB
            },
            blocksProvider = {
                // Calls 1..2 are main reads (listing sealBlock); call 3 is readThrough's counter (no longer listing it).
                if (++counterCalls <= 2) listOf(sealBlock) else emptyList()
            },
        )
        failover.reserved = 5L
        failover.store(0, streamDoc(0, 1L, "s-1", failover.types[0]))
        failover.store(0, sealedDoc(0, 2L))

        failover.reads.read(0, 2)
        time += grace
        failover.reads.read(0, 2)
        failover.removedBlocks.assert().isEmpty()
        primaryCalls.assert().isEqualTo(6)
        counterCalls.assert().isEqualTo(3)
    }

    @Test
    fun `adaptive window state is isolated per partition and beyond uses narrowed end`() {
        val harness = Harness(count = 1, tailBatch = 500)
        for (seq in 1L..20L) {
            harness.store(0, streamDoc(0, seq, "p0-$seq", harness.types[0], payloadBytes = 300_000))
        }
        for (seq in 1L..32L) {
            harness.store(0, streamDoc(1, seq, "p1-$seq", harness.types[0]))
        }
        harness.reserved = 50L

        harness.reads.read(partition = 0, last = 0)
        harness.reads.read(partition = 1, last = 0)

        harness.budget.windowFor(0).assert().isEqualTo(13)
        harness.budget.cursorBatchFor(0).assert().isEqualTo(13)
        harness.budget.windowFor(1).assert().isEqualTo(500)
        harness.budget.cursorBatchFor(1).assert().isEqualTo(32)

        // When adapted window is 1 and docs lie beyond end, beyond() probes past 1 and detects missing = 1.
        val emptyHarness = Harness(count = 1, tailBatch = 32, byteBudget = 100_000L)
        emptyHarness.budget.record(partition = 0, entryCount = 1, totalBytes = 300_000L, cutByBudget = true)
        emptyHarness.store(0, streamDoc(0, 10L, "far-10", emptyHarness.types[0]))
        emptyHarness.reserved = 50L

        val emptyBatch = emptyHarness.reads.read(0, 0)
        emptyBatch.entries.assert().isEmpty()
        emptyBatch.missing.assert().isEqualTo(1L)
        val beyondFind = emptyHarness.collectionFinds[emptyHarness.names[0]]!![1]
        toBson(beyondFind.filter).assert().isEqualTo(
            toBson(
                Filters.and(
                    Filters.eq(PARTITION, 0),
                    Filters.gt(ID, positionId(0, 1)),
                    Filters.lte(ID, lastPositionId(0)),
                ),
            ),
        )
    }

    private fun toBson(bson: Bson): BsonDocument =
        bson.toBsonDocument(Document::class.java, MongoClientSettings.getDefaultCodecRegistry())

    private fun rangeGapDoc(partition: Int, from: Long, to: Long): Document =
        Document(ID, positionId(partition, from))
            .append(PARTITION, partition)
            .append(SEQUENCE, from)
            .append(GAP, GAP_CLOSED)
            .append(GAP_TO, to)

    private fun sealedDoc(partition: Int, sequence: Long): Document =
        Document(ID, positionId(partition, sequence))
            .append(PARTITION, partition)
            .append(SEQUENCE, sequence)
            .append(GAP, GAP_SEALED)

    private fun streamDoc(
        partition: Int,
        sequence: Long,
        id: String,
        type: AggregateType,
        payloadBytes: Int = 0,
    ): Document {
        val body = if (payloadBytes > 0) "{\"p\":\"${"x".repeat(payloadBytes)}\"}" else "{}"
        return streamDocWithBody(partition, sequence, id, type, body)
    }

    private fun streamDocWithBody(
        partition: Int,
        sequence: Long,
        id: String,
        type: AggregateType,
        body: String,
    ): Document {
        val stream = EventStreamRecord(
            ref = type.ref("tenant", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "$type.Act",
            commitTime = 1_700_000_000_000L,
            events = listOf(EventRecord("$type.Acted", 1, body)),
            scope = Scope.NONE,
        )
        return documents.documentOf(partition, stream, transport = null)
            .append(ID, positionId(partition, sequence))
            .append(SEQUENCE, sequence)
    }

    private data class RecordedFind(
        val filter: Bson,
        val session: ClientSession?,
        var projection: Bson? = null,
        var sort: Bson? = null,
        var hint: Bson? = null,
        var limit: Int? = null,
        var batchSize: Int? = null,
        var docsConsumed: Int = 0,
        var cursorClosed: Boolean = false,
    )

    private inner class Harness(
        count: Int,
        tailBatch: Int = 500,
        byteBudget: Long = TailWindowBudget.DEFAULT_BYTE_BUDGET,
        initialCursorBatch: Int = TailWindowBudget.DEFAULT_INITIAL_CURSOR_BATCH,
        mongos: Boolean = false,
        doneBlocks: DoneBlocks = DoneBlocks(),
        time: TestTimeSource = TestTimeSource(),
        warnings: MutableList<String> = ArrayList(),
        primary: () -> ElectedPrimary? = { FIXED_PRIMARY },
        private val blocksProvider: (() -> List<MongoSequencer.OpenBlock>)? = null,
    ) {
        val types = (0 until count).map { AggregateType(context, "agg$it") }
        val names = types.map { MongoNames.of(MongoEventLog.PREFIX, context, it.name) }
        var reserved: Long = 0L
        var openBlocks: List<MongoSequencer.OpenBlock> = emptyList()
        val removedBlocks = ArrayList<Pair<Int, MongoSequencer.OpenBlock>>()
        val confirmStored = names.associateWith { ArrayList<Document>() }
        val collectionFinds = names.associateWith { ArrayList<RecordedFind>() }
        private val stored = names.associateWith { ArrayList<Document>() }

        fun store(collectionIndex: Int, doc: Document) {
            stored.getValue(names[collectionIndex]) += doc
        }

        val budget = TailWindowBudget(
            maxWindow = tailBatch,
            context = context,
            byteBudget = byteBudget,
            initialCursorBatch = initialCursorBatch,
            time = time,
            onLargeDocument = { warnings += it },
        )

        private val session: ClientSession = mockk(relaxed = true)
        private val client: MongoClient = mockk {
            every { startSession(any<ClientSessionOptions>()) } returns session
        }
        private val committedCounters: MongoCollection<Document> = mockk {
            every { find(any<Bson>()) } answers { foundOf(listOf(counterDoc())) }
            every { find(any<ClientSession>(), any<Bson>()) } answers { foundOf(listOf(counterDoc())) }
        }
        private val committedRegistry: MongoCollection<Document> = mockk {
            every { namespace } returns MongoNamespace("wow", MongoEventLog.REGISTRY)
            every { find(any<Bson>()) } answers { foundOf(emptyList()) }
        }
        private val database: MongoDatabase = mockk {
            every { getCollection(any()) } answers {
                val colName = firstArg<String>()
                val committed = mockk<MongoCollection<Document>>(relaxed = true) {
                    every { find(any<Bson>()) } answers {
                        val filter = firstArg<Bson>()
                        val recorded = RecordedFind(filter, session = null)
                        collectionFinds.getValue(colName) += recorded
                        findIterableOf(matching(stored.getValue(colName), filter), recorded)
                    }
                    every { find(any<ClientSession>(), any<Bson>()) } answers {
                        val filter = secondArg<Bson>()
                        val recorded = RecordedFind(filter, session = firstArg())
                        collectionFinds.getValue(colName) += recorded
                        val source = confirmStored.getValue(colName).ifEmpty { stored.getValue(colName) }
                        findIterableOf(matching(source, filter), recorded)
                    }
                }
                mockk(relaxed = true) {
                    every { withReadConcern(ReadConcern.MAJORITY) } returns committed
                    every { withWriteConcern(WriteConcern.MAJORITY) } returns this
                    every { withTimeout(any(), any()) } returns this
                }
            }
        }
        private val known = types.zip(names).map { (type, name) ->
            AggregateCollection(type.name, name, database, 5_000L, context)
        }
        private val collections: MongoLogCollections = mockk {
            every { knownOrNull() } returns known
            every { known() } returns known
            every { register() } returns known
            every { register(any()) } returns known
        }
        private val sequencer: MongoSequencer = mockk(relaxed = true) {
            every { openBlocks(any()) } answers {
                firstArg<Document?>()
                    ?.getList(MongoSequencer.BLOCKS, Document::class.java)
                    ?.map(MongoSequencer.OpenBlock::of)
                    .orEmpty()
            }
            every { remove(any(), any()) } answers {
                removedBlocks += firstArg<Int>() to secondArg<MongoSequencer.OpenBlock>()
            }
        }
        val reads = MongoTailReads(
            client = client,
            committedCounters = committedCounters,
            collections = collections,
            sequencer = sequencer,
            documents = documents,
            tailBatch = tailBatch,
            committedRegistry = committedRegistry,
            context = context,
            doneBlocks = doneBlocks,
            mongos = mongos,
            primary = primary,
            budget = budget,
        )

        private fun counterDoc(): Document {
            val currentBlocks = blocksProvider?.invoke() ?: openBlocks
            val encoded = currentBlocks.map { b ->
                Document("node", b.node)
                    .append("from", b.from)
                    .append("to", b.to)
                    .append("collections", b.collections)
            }
            return Document(SEQUENCE, reserved).append(MongoSequencer.BLOCKS, encoded)
        }

        private fun flattenAnd(doc: BsonDocument): List<BsonDocument> {
            val andArray = doc["\$and"]?.takeIf { it.isArray }?.asArray() ?: return listOf(doc)
            return andArray.flatMap { flattenAnd(it.asDocument()) }
        }

        private fun matching(source: List<Document>, filter: Bson): List<Document> {
            val conditions = flattenAnd(toBson(filter))
            val partition = conditions.firstNotNullOf { it[PARTITION]?.asInt32()?.value }
            val minId = lowerBoundOf(conditions)
            val maxId = upperBoundOf(conditions)
            val inIds = inIdsOf(conditions)
            val requireVersion = conditions.any { it.containsKey(VERSION) }
            return source
                .filter { doc ->
                    val id = doc.getLong(ID)
                    doc.getInteger(PARTITION) == partition &&
                        id in minId..maxId &&
                        (inIds == null || id in inIds) &&
                        (!requireVersion || doc.containsKey(VERSION))
                }
                .sortedBy { it.getLong(ID) }
        }

        private fun lowerBoundOf(conditions: List<BsonDocument>): Long {
            var minId = Long.MIN_VALUE
            for (cond in conditions) {
                val range = cond[ID]?.takeIf { it.isDocument }?.asDocument() ?: continue
                range["\$gt"]?.let { minId = maxOf(minId, it.asNumber().longValue() + 1L) }
                range["\$gte"]?.let { minId = maxOf(minId, it.asNumber().longValue()) }
            }
            return minId
        }

        private fun upperBoundOf(conditions: List<BsonDocument>): Long {
            var maxId = Long.MAX_VALUE
            for (cond in conditions) {
                val range = cond[ID]?.takeIf { it.isDocument }?.asDocument() ?: continue
                range["\$lte"]?.let { maxId = minOf(maxId, it.asNumber().longValue()) }
            }
            return maxId
        }

        private fun inIdsOf(conditions: List<BsonDocument>): Set<Long>? {
            for (cond in conditions) {
                val array = cond[ID]?.takeIf { it.isDocument }?.asDocument()?.get("\$in") ?: continue
                return array.asArray().mapTo(HashSet()) { it.asNumber().longValue() }
            }
            return null
        }
    }

    private fun findIterableOf(docs: List<Document>, recorded: RecordedFind): FindIterable<Document> {
        fun limited(): List<Document> = recorded.limit?.let { docs.take(it) } ?: docs
        fun cursor(): MongoCursor<Document> {
            val inner = limited().iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { inner.hasNext() }
                every { next() } answers {
                    recorded.docsConsumed++
                    inner.next()
                }
                every { close() } answers { recorded.cursorClosed = true }
            }
        }
        return mockk(relaxed = true) {
            every { projection(any()) } answers {
                recorded.projection = firstArg()
                this@mockk
            }
            every { sort(any()) } answers {
                recorded.sort = firstArg()
                this@mockk
            }
            every { limit(any()) } answers {
                recorded.limit = firstArg()
                this@mockk
            }
            every { hint(any<Bson>()) } answers {
                recorded.hint = firstArg()
                this@mockk
            }
            every { batchSize(any()) } answers {
                recorded.batchSize = firstArg()
                this@mockk
            }
            every { first() } answers { limited().firstOrNull() }
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }
}
