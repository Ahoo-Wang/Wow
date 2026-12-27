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

package me.ahoo.wow.tck.log
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test

/**
 * The access cases of the [EventLog] contract: stamping access attributes over streams already appended, paging a
 * type's aggregates, and claiming and advancing the walk that stamps them. They read only [EventLogFixtures]' fixtures,
 * hooks and constants; see [EventLogFixtures] for the chain of families this class is part of.
 */
@WowSpi
abstract class EventLogAccessCases internal constructor() : EventLogRecordCases() {
    @Test
    fun `a stamp writes the attributes over its range but the streams stamped later, however often it runs`(): Unit =
        runBlocking {
            val log = createLog()
            val stamps = log.accessWalks
            Assumptions.assumeTrue(stamps != null, "This log keeps no stamps.")
            checkNotNull(stamps)
            fun access(region: String) = linkedMapOf<String, Any?>(
                "owner" to "owner",
                "space" to null,
                "region" to region
            )
            val (east, west, north) = listOf(access("east"), access("west"), access("north"))
            val appended = log.appendWhole(
                listOf(
                    wholeStream("a", 1),
                    wholeStream("a", 2, access = east).copyWith(accessEpoch = 1),
                    wholeStream("a", 3, access = east).copyWith(accessEpoch = 1),
                    wholeStream("a", 4, access = west).copyWith(accessEpoch = 1),
                ),
            )
            // Another aggregate, stamped lower than every stamp below: one that reached past its ref would write it.
            val untouched = log.appendWhole(
                listOf(wholeStream("untouched", 1, access = east).copyWith(accessEpoch = 1)),
            )
            val ref = type.ref("tenant", "a")
            fun stamped() = runBlocking { log.read(ref).toList().map { it.access } }
            fun versions() = runBlocking { log.read(ref).toList().map { it.accessVersion } }
            fun epochs() = runBlocking { log.read(ref).toList().map { it.accessEpoch } }

            versions().assert().containsExactly(null, 2, 3, 4)
            epochs().assert().containsExactly(0, 1, 1, 1)
            // The commit at 4 changed them: the streams before it take them, the unstamped one too.
            val toWest = AccessStamp(ref, west, asOf = 4, epoch = 1, from = 1, until = 4)
            stamps.stamp(toWest).assert().isEqualTo(3)
            stamped().assert().containsExactly(west, west, west, west)
            versions().assert().containsExactly(4, 4, 4, 4)
            epochs().assert().containsExactly(1, 1, 1, 1)
            log.assertHolds(appended.stampedBy(toWest))
            // A replay of the earlier change writes nothing over a later stamp.
            stamps.stamp(AccessStamp(ref, east, asOf = 2, epoch = 2, from = 1, until = 2)).assert().isEqualTo(0)
            // A stamp as of the same version and same or higher epoch writes again.
            val toNorth = AccessStamp(ref, north, asOf = 4, epoch = 1, from = 1, until = 3)
            stamps.stamp(toNorth).assert().isEqualTo(2)
            stamped().assert().containsExactly(north, north, west, west)
            // A range past the history, and an aggregate without one, hold nothing to write.
            stamps.stamp(AccessStamp(ref, east, asOf = 9, epoch = 1, from = 5, until = 9)).assert().isEqualTo(0)
            stamps.stamp(AccessStamp(type.ref("tenant", "b"), east, asOf = 2, epoch = 1, from = 1, until = 2))
                .assert().isEqualTo(0)
            // The entries and the request keys read what the stamps wrote, and every other fact and position as appended;
            // the other aggregate is as it was, its attributes too.
            val expected = appended.stampedBy(toWest).stampedBy(toNorth)
            expected.map { it.stream.access }.assert().containsExactly(north, north, west, west)
            log.assertHolds(expected)
            log.assertHolds(untouched)
            // A tail read, the subscriptions', reads the stamps too; the other aggregate may share the partition.
            val partition = Partitioner.partitionOf(ref, log.partitions)
            val inPartition = (expected + untouched).filter { it.position.partition == partition }
                .sortedBy { it.position.sequence }
            withTimeout(tailTimeout) { log.tail(partition).take(inPartition.size).toList() }
                .assertSameEntries(inPartition)
        }

    @Test
    fun `of two stamps of one version, the later claim's stays`(): Unit = runBlocking {
        val log = createLog()
        val stamps = log.accessWalks
        Assumptions.assumeTrue(stamps != null, "This log keeps no stamps.")
        checkNotNull(stamps)
        fun access(region: String) = linkedMapOf<String, Any?>(
            "owner" to "owner",
            "space" to null,
            "region" to region,
        )
        val (east, west) = listOf(access("east"), access("west"))
        val ref = type.ref("tenant", "a")
        (1..3).forEach { log.append(stream("a", it)) }

        // Stamp at (asOf=3, epoch=2) wins over a later-arriving (asOf=3, epoch=1).
        stamps.stamp(AccessStamp(ref, west, asOf = 3, epoch = 2, from = 1, until = 4)).assert().isEqualTo(3)
        stamps.stamp(AccessStamp(ref, east, asOf = 3, epoch = 1, from = 1, until = 4)).assert().isEqualTo(0)
        log.read(ref).toList().forEach {
            it.access.assert().isEqualTo(west)
            it.accessVersion.assert().isEqualTo(3)
            it.accessEpoch.assert().isEqualTo(2)
        }

        // Equal-content stamp at a higher epoch still advances the stored epoch.
        stamps.stamp(AccessStamp(ref, west, asOf = 3, epoch = 3, from = 1, until = 4)).assert().isEqualTo(3)
        log.read(ref).toList().forEach {
            it.access.assert().isEqualTo(west)
            it.accessVersion.assert().isEqualTo(3)
            it.accessEpoch.assert().isEqualTo(3)
        }
    }

    @Test
    fun `a page's stamps are written together, each under its own guard, the later of two that overlap kept`(): Unit =
        runBlocking {
            val log = createLog()
            val stamps = log.accessWalks
            Assumptions.assumeTrue(stamps != null, "This log keeps no stamps.")
            checkNotNull(stamps)
            fun access(
                region: String
            ) = linkedMapOf<String, Any?>("owner" to "owner", "space" to null, "region" to region)
            val (east, west) = listOf(access("east"), access("west"))
            val (ofA, ofB, ofC) = listOf("a", "b", "c").map { id ->
                log.appendWhole((1..3).map { wholeStream(id, it) })
            }
            val (a, b, c) = listOf("a", "b", "c").map { type.ref("tenant", it) }
            // b's first stream is stamped as of a later version already.
            val later = AccessStamp(b, west, asOf = 9, epoch = 1, from = 1, until = 2)
            stamps.stamp(later).assert().isEqualTo(1)
            val firstOfA = AccessStamp(a, east, asOf = 3, epoch = 1, from = 1, until = 3)
            val restOfA = AccessStamp(a, east, asOf = 3, epoch = 1, from = 3, until = 4)
            val allOfB = AccessStamp(b, east, asOf = 3, epoch = 1, from = 1, until = 4)
            val ofNone = AccessStamp(type.ref("tenant", "none"), east, asOf = 1, epoch = 1, from = 1, until = 2)
            stamps.stampAll(listOf(firstOfA, restOfA, allOfB, ofNone)).assert().isEqualTo(5)
            suspend fun versions(ref: AggregateRef) = log.read(ref).toList().map { it.accessVersion }
            versions(a).assert().containsExactly(3, 3, 3)
            versions(b).assert().containsExactly(9, 3, 3)
            log.read(b).toList().map { it.access }.assert().containsExactly(west, east, east)
            versions(c).assert().containsExactly(null, null, null)
            // No other fact or position of theirs is written; c, which the page does not name, is as appended.
            val stampedA = ofA.stampedBy(firstOfA).stampedBy(restOfA)
            val stampedB = ofB.stampedBy(allOfB).stampedBy(later)
            log.assertHolds(stampedA)
            log.assertHolds(stampedB)
            log.assertHolds(ofC)
            // Two that overlap leave the later (asOf, epoch), in whatever order they are given.
            val kept = AccessStamp(c, west, asOf = 7, epoch = 2, from = 1, until = 4)
            stamps.stampAll(listOf(kept, AccessStamp(c, east, asOf = 7, epoch = 1, from = 1, until = 4)))
            versions(c).assert().containsExactly(7, 7, 7)
            log.read(c).toList().map { it.accessEpoch }.distinct().assert().containsExactly(2)
            log.read(c).toList().map { it.access }.distinct().assert().containsExactly(west)
            log.assertHolds(ofC.stampedBy(kept))
            // Lexicographic (asOf, epoch): a higher asOf beats a higher epoch at a lower asOf.
            val higher = AccessStamp(c, east, asOf = 8, epoch = 1, from = 1, until = 4)
            stamps.stamp(higher).assert().isEqualTo(3)
            versions(c).assert().containsExactly(8, 8, 8)
            log.read(c).toList().map { it.accessEpoch }.distinct().assert().containsExactly(1)
            log.read(c).toList().map { it.access }.distinct().assert().containsExactly(east)
            stamps.stampAll(emptyList()).assert().isEqualTo(0)
            // Each aggregate holds its own stamps alone, whatever was stamped on the others since.
            listOf(stampedA, stampedB, ofC.stampedBy(higher)).forEach { log.assertHolds(it) }
        }

    /** A [stream] that holds every fact a stream may hold, so that a stamp that wrote over any of them would show. */
    private fun wholeStream(id: String, version: Int, access: Map<String, Any?>? = null): EventStreamRecord = stream(
        id,
        version,
        scope = Scope("owner ü", "space"),
        causation = Causation("root", "$context.aggregate/tenant/cause@3"),
        headers = mapOf("app" to "console", "quote" to "\" é"),
        operator = Operator("alice ü", "home", actedElsewhere = true),
        access = access,
    ).copyWith(
        keyChanges = KeyChanges.of(reserved = listOf(reservedKey("user-name", "$id-$version")), hold = "$id-$version"),
    )

    /** Appends [streams], one aggregate's from its first, each with a transport: the entries the log then holds. */
    private suspend fun EventLog.appendWhole(streams: List<EventStreamRecord>): List<LogEntry> {
        val transport = TransportCodec.encode(Transport(trace = mapOf("traceparent" to "t")))
        streams.forEach { append(it, transport).assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val positions = readEntries(streams.first().ref, 1, streams.size).toList().map { it.position }
        positions.size.assert().isEqualTo(streams.size)
        val entries = positions.zip(streams) { position, stream -> LogEntry(position, stream, transport) }
        assertHolds(entries)
        return entries
    }

    /** These entries as [stamp] leaves them: the attributes of the streams in its range written, and nothing else. */
    private fun List<LogEntry>.stampedBy(stamp: AccessStamp): List<LogEntry> = map { entry ->
        val stream = entry.stream
        if (stream.version in stamp.from until stamp.until) {
            entry.copyWith(
                stream = stream.copyWith(
                    access = stamp.access,
                    accessVersion = stamp.asOf,
                    accessEpoch = stamp.epoch,
                ),
            )
        } else {
            entry
        }
    }

    /** Every read of one aggregate gives [expected], all of its entries: each fact as given, at its position. */
    private suspend fun EventLog.assertHolds(expected: List<LogEntry>) {
        val ref = expected.first().stream.ref
        val streams = expected.map { it.stream }
        readEntries(ref, 1, expected.size).toList().assertSameEntries(expected)
        listOf(
            read(ref).toList(),
            readTail(ref, fromVersion = 1, earlier = 0).streams,
            streams.map { checkNotNull(findByRequestId(ref, it.requestId).committed()) },
            streams.map { checkNotNull(findByRequestId(ref.type, ref.tenantId, it.requestId).committed()) },
        ).forEach { it.assertSameStreams(streams) }
    }

    private fun List<LogEntry>.assertSameEntries(expected: List<LogEntry>) {
        map { it.position }.assert().isEqualTo(expected.map { it.position })
        map { it.transport?.toList() }.assert().isEqualTo(expected.map { it.transport?.toList() })
        map { it.stream }.assertSameStreams(expected.map { it.stream })
    }

    private fun List<EventStreamRecord>.assertSameStreams(expected: List<EventStreamRecord>) {
        size.assert().isEqualTo(expected.size)
        zip(expected).forEach { (stream, original) -> stream.assertSameAs(original) }
    }

    @Test
    fun `a type's aggregates are paged once each, in the log's order, whatever their tenants`(): Unit =
        runBlocking {
            val log = createLog(partitions = 4)
            val walks = log.accessWalks
            Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
            checkNotNull(walks)
            val refs = (1..7).flatMap { listOf(type.ref("tenant", "a-$it"), type.ref("tenant ü", "a-$it")) }
            refs.forEach { ref ->
                log.append(stream(ref.id, 1, tenant = ref.tenantId))
                log.append(stream(ref.id, 2, tenant = ref.tenantId))
            }
            log.append(stream("a-1", 1, aggregate = other))

            val full = walks.aggregates(type, after = null, limit = refs.size + 1)
            full.next.assert().isNull()
            full.refs.assert().containsExactlyInAnyOrderElementsOf(refs)
            val ordered = full.refs
            // A log uses its own key order (e.g. (id, tenant), (tenant, id), or (partition, id, tenant)),
            // ascending by id within any partition and tenant, and stable across reads and page sizes.
            ordered.groupBy { Partitioner.partitionOf(it, log.partitions) to it.tenantId }.values
                .filter { it.size > 1 }
                .also { it.assert().describedAs("multiple aggregates share a partition and tenant").isNotEmpty() }
                .forEach { group -> group.map { it.id }.assert().isEqualTo(group.map { it.id }.sorted()) }
            walks.aggregates(type, after = null, limit = refs.size + 1).assert().isEqualTo(full)

            val maxPages = refs.size + 1
            val pages = walks.pageAll(type, after = null, limit = 3, maxPages = maxPages)
            pages.flatMap { it.refs }.assert().isEqualTo(ordered)
            pages.dropLast(1).forEach {
                it.refs.assert().hasSize(3)
                it.next.assert().isNotNull()
            }
            pages.last().refs.assert().hasSize(refs.size % 3)
            pages.last().next.assert().isNull()

            // A page size that evenly divides the aggregate count preserves the same order and terminates cleanly.
            val byTwo = walks.pageAll(type, after = null, limit = 2, maxPages = maxPages)
            byTwo.flatMap { it.refs }.assert().isEqualTo(ordered)
            byTwo.dropLast(1).forEach { it.refs.assert().hasSize(2) }
            byTwo.last().next.assert().isNull()

            // Resuming from any intermediate cursor yields the exact remaining suffix in the log's order.
            var seen = 0
            pages.dropLast(1).forEach { page ->
                seen += page.refs.size
                val cursor = page.next!!
                val suffix = ordered.drop(seen)
                walks.aggregates(type, cursor, limit = refs.size + 1).assert().isEqualTo(AggregatePage(suffix, null))
                walks.pageAll(type, after = cursor, limit = 2, maxPages = maxPages)
                    .flatMap { it.refs }.assert().isEqualTo(suffix)
            }

            // Appending a later version of an already-walked aggregate keeps its order and cursor position.
            val first = ordered.first()
            log.append(stream(first.id, 3, tenant = first.tenantId))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            walks.aggregates(type, after = null, limit = refs.size + 1).assert().isEqualTo(full)
            walks.aggregates(type, pages.first().next, limit = refs.size + 1).assert()
                .isEqualTo(AggregatePage(ordered.drop(3), null))

            val none = walks.aggregates(AggregateType(context, "none"), null, limit = 3)
            none.assert().isEqualTo(AggregatePage(emptyList(), null))
        }

    private suspend fun AccessWalks.pageAll(
        type: AggregateType,
        after: String?,
        limit: Int,
        maxPages: Int,
    ): List<AggregatePage> {
        val pages = ArrayList<AggregatePage>()
        var cursor = after
        do {
            (pages.size < maxPages).assert().describedAs("aggregates paging exceeded $maxPages pages").isTrue()
            val page = aggregates(type, cursor, limit = limit)
            pages += page
            cursor = page.next
        } while (cursor != null)
        return pages
    }

    @Test
    fun `an aggregate whose first append conflicted is none of its type's aggregates`(): Unit = runBlocking {
        val log = createLog()
        val walks = log.accessWalks
        Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
        checkNotNull(walks)
        log.append(stream("ghost", 2)).assert().isEqualTo(AppendOutcome.Conflict(0))
        walks.aggregates(type, null, limit = 3).assert().isEqualTo(AggregatePage(emptyList(), null))
        log.append(stream("a-1", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        walks.aggregates(type, null, limit = 3).refs.assert().containsExactly(type.ref("tenant", "a-1"))
    }

    @Test
    fun `a type the log holds no history of has no walk and claims none, and its first append creates its store`(): Unit =
        runBlocking {
            val log = createLog()
            val walks = log.accessWalks
            Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
            checkNotNull(walks)
            (log.accessWalks === walks).assert().isTrue()
            val walk = AccessWalk.first("", mapOf(0 to 1L))
            walks.holds(type).assert().isFalse()
            walks.walk(type).assert().isNull()
            walks.replace(type, before = null, after = walk).assert().isFalse()
            walks.replace(type, before = walk, after = walk.copy(completed = true)).assert().isFalse()
            walks.aggregates(type, null, limit = 3).assert().isEqualTo(AggregatePage(emptyList(), null))
            // None of them created the type's store.
            walks.holds(type).assert().isFalse()

            log.append(stream("a-1", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            walks.holds(type).assert().isTrue()
            walks.holds(other).assert().isFalse()
            if (opensOneStorePerContext) {
                // Another node of the service finds the store its first append created.
                checkNotNull(createLog().accessWalks).holds(type).assert().isTrue()
            }
            walks.replace(type, before = null, after = walk).assert().isTrue()
            walks.walk(type).assert().isEqualTo(walk)
            val ref = type.ref("tenant", "a-1")
            val expectedPosition = checkNotNull(log.positionOf(ref, 1))
            walks.afterClaim(type) { claimed ->
                claimed.walk.assert().isEqualTo(walk)
                claimed.read(ref).toList().map { it.version }.assert().containsExactly(1)
                claimed.positionOf(ref, 1).assert().isEqualTo(expectedPosition)
                claimed.aggregates(null, limit = 3).refs.assert().containsExactly(ref)
            }
            walks.aggregates(type, null, limit = 3).refs.assert().containsExactly(ref)
        }

    @Test
    fun `a log told its node's schema records the walk completed as it creates a type's store, an existing one kept`(): Unit =
        runBlocking {
            val log = createLog()
            val walks = log.accessWalks
            Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
            checkNotNull(walks)
            walks.serve(mapOf(type to "region:string"))
            walks.walk(type).assert().isNull()
            log.append(stream("a-1", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            walks.walk(type).assert().isEqualTo(AccessWalk.created("region:string"))
            // A type it serves no schema for records none.
            log.append(stream("b-1", 1, aggregate = other))
            walks.walk(other).assert().isNull()
            if (opensOneStorePerContext) {
                // Another node, of another schema, makes sure of the store the first created: the walk stays.
                val second = createLog()
                val secondWalks = checkNotNull(second.accessWalks)
                secondWalks.serve(mapOf(type to "teams:string[]"))
                second.append(stream("a-2", 1))
                secondWalks.walk(type).assert().isEqualTo(AccessWalk.created("region:string"))
            }
        }

    @Test
    fun `a walk is replaced atomically across all fields, once among concurrent first claims`(): Unit =
        runBlocking {
            val log = createLog()
            val walks = log.accessWalks
            Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
            checkNotNull(walks)
            log.append(stream("a-1", 1))
            walks.walk(type).assert().isNull()
            val first = AccessWalk.first("region:string", mapOf(0 to 4L, 1 to 0L))
            walks.replace(type, before = first, after = first.copy(completed = true)).assert().isFalse()
            // Of two nodes where the backend opens one store per context: the store decides the claim.
            val claimants = writers(log).map { checkNotNull(it.accessWalks) }
            val claims = (1..4).map { async { claimants[it % claimants.size].replace(type, null, first) } }
                .awaitAll()
            claims.count { it }.assert().isEqualTo(1)
            walks.walk(type).assert().isEqualTo(first)
            walks.walk(other).assert().isNull()

            val stepped = first.copy(cursor = "2:a-b", walked = 2)
            walks.replace(type, first, stepped).assert().isTrue()
            walks.walk(type).assert().isEqualTo(stepped)
            walks.replace(type, first, stepped.copy(walked = 3)).assert().isFalse()
            walks.replace(type, stepped.copy(schema = "other"), stepped.copy(completed = true)).assert().isFalse()
            walks.replace(other, stepped, stepped.copy(completed = true)).assert().isFalse()

            // Bumping crossings refuses a stale completion CAS.
            val crossed = stepped.joined()
            walks.replace(type, stepped, crossed).assert().isTrue()
            walks.replace(type, stepped, stepped.copy(completed = true)).assert().isFalse()

            // A new schema takes the place of the recorded one, advancing epoch and resetting crossings.
            val second = crossed.claimed("region:string,teams:string[]", mapOf(0 to 9L))
            second.epoch.assert().isEqualTo(2)
            second.crossings.assert().isEqualTo(0)
            walks.replace(type, null, second).assert().isFalse()
            walks.replace(type, crossed, second).assert().isTrue()
            walks.walk(type).assert().isEqualTo(second)
            val done = second.copy(walked = 5, completed = true)
            walks.replace(type, second, done).assert().isTrue()
            walks.walk(type).assert().isEqualTo(done)
        }

    @Test
    fun `replace refuses any stale field of the expected walk`(): Unit = runBlocking {
        val log = createLog()
        val walks = log.accessWalks
        Assumptions.assumeTrue(walks != null, "This log keeps no walks.")
        checkNotNull(walks)
        log.append(stream("a-1", 1))
        val initial = AccessWalk.first("region:string", mapOf(0 to 4L, 1 to 0L))
        walks.replace(type, null, initial).assert().isTrue()

        val page1 = initial.copy(cursor = "3:a-1tenant", walked = 1)
        walks.replace(type, initial, page1).assert().isTrue()
        walks.replace(type, initial, page1.copy(cursor = "3:a-0tenant")).assert().isFalse()
        walks.replace(type, page1.copy(walked = 0), page1.copy(walked = 2)).assert().isFalse()
        walks.replace(type, page1.copy(heads = mapOf(0 to 5L, 1 to 0L)), page1.copy(walked = 2)).assert().isFalse()
        walks.replace(type, page1.copy(epoch = 2), page1.copy(walked = 2)).assert().isFalse()
        walks.replace(type, page1.copy(crossings = 1), page1.copy(walked = 2)).assert().isFalse()
        walks.walk(type).assert().isEqualTo(page1)

        val done = page1.copy(walked = 4, completed = true)
        walks.replace(type, page1, done).assert().isTrue()
        walks.replace(type, page1, page1.copy(walked = 2)).assert().isFalse()
        walks.walk(type).assert().isEqualTo(done)
    }
}
