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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test

/**
 * The [EventLog] contract (documentation/designs/03-log-and-snapshot.md §1) every backend passes. A backend's
 * test extends it and supplies a fresh, empty log from [createLog].
 *
 * The cases come in families, each a parent class of this one ([EventLogFixtures] lists them); this class holds
 * the uniqueness and concurrency cases.
 */
@WowSpi
abstract class EventLogSpec : EventLogVoidCases() {
    @Test
    fun `a request id reused by another command type finds the stream committed for it`(): Unit = runBlocking {
        // One partition: a request key may be unique within a partition only.
        val log = createLog(partitions = 1)
        log.append(stream("a", 1, requestId = "request", commandType = "$context.aggregate.Open"))
        val again = log.append(stream("b", 1, requestId = "request", commandType = "$context.aggregate.Close"))
        (again as AppendOutcome.AlreadyCommitted).existing.commandType.assert().isEqualTo("$context.aggregate.Open")
    }

    @Test
    fun `two tenants may use the same aggregate id`(): Unit = runBlocking {
        val log = createLog()
        log.append(stream("same", 1, tenant = "t1")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream("same", 1, tenant = "t2")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.read(type.ref("t1", "same")).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a request id reused in a tenant and aggregate type answers the first commit, in another tenant it commits`(): Unit =
        runBlocking {
            // One partition: a request key may be unique within a partition only.
            val log = createLog(partitions = 1)
            val first = stream("a", 1, requestId = "request")
            log.append(first)
            val again = log.append(stream("b", 1, requestId = "request")) as AppendOutcome.AlreadyCommitted
            again.existing.ref.assert().isEqualTo(first.ref)
            again.existing.requestId.assert().isEqualTo("request")
            log.append(stream("a", 1, requestId = "request", tenant = "other"))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.findByRequestId(type, "tenant", "request").committed()?.ref.assert().isEqualTo(first.ref)
            log.findByRequestId(type, "tenant", "missing").committed().assert().isNull()
            log.findByRequestId(type, "nobody", "request").committed().assert().isNull()
            log.findByRequestId(type, "tenant", "request").committed()?.ref.assert().isEqualTo(first.ref)
            log.findByRequestId(type, "tenant", "missing").committed().assert().isNull()
            log.findByRequestId(type, "nobody", "request").committed().assert().isNull()
            log.findByRequestId(other, "tenant", "request").committed().assert().isNull()
            // The lookup by an aggregate finds what an append of it meets: here the first commit.
            log.findByRequestId(type.ref("tenant", "b"), "request").committed()?.ref.assert().isEqualTo(first.ref)
            log.findByRequestId(type.ref("tenant", "b"), "missing").committed().assert().isNull()
            log.findByRequestId(
                type.ref("other", "b"),
                "request"
            ).committed()?.ref.assert().isEqualTo(type.ref("other", "a"))
        }

    @Test
    fun `a request id reused by aggregates of two partitions meets the first commit as far as the request key spans`():
        Unit = runBlocking {
        val log = createLog(partitions = 4)
        val first = stream("a", 1, requestId = "request")
        log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val elsewhere = generateSequence(1) { it + 1 }.map { "b-$it" }
            .first { Partitioner.partitionOf(type.ref("tenant", it), 4) != Partitioner.partitionOf(first.ref, 4) }
        val again = log.append(stream(elsewhere, 1, requestId = "request"))
        if (requestKeySpansType) {
            (again as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(first.ref)
        } else {
            // A request key unique within a partition, as MongoDB's, does not meet the other partition's: it commits.
            again.assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.findByRequestId(type.ref("tenant", elsewhere), "request").committed()?.ref.assert()
                .isEqualTo(type.ref("tenant", elsewhere))
        }
        log.findByRequestId(first.ref, "request").committed()?.ref.assert().isEqualTo(first.ref)
    }

    /**
     * What the log says of two aggregates ([EventLog.sharesRequestKey]) against what it does with one request sent to
     * both. A reserved key rests on the answer: a log that wrongly says yes lets two aggregates commit with one key.
     */
    @Test
    fun `sharesRequestKey says whether the appends and voids of one request to two aggregates meet`(): Unit =
        runBlocking {
            val partitions = 4
            val log = createLog(partitions = partitions)
            val one = type.ref("tenant", "one")
            fun another(aggregate: AggregateType, tenant: String, samePartition: Boolean): AggregateRef =
                generateSequence(1) { it + 1 }.map { aggregate.ref(tenant, "two-$it") }.first {
                    (Partitioner.partitionOf(it, partitions) == Partitioner.partitionOf(one, partitions)) ==
                        samePartition
                }

            val versions = HashMap<AggregateRef, Int>()
            suspend fun append(ref: AggregateRef, request: String): AppendOutcome {
                val version = (versions[ref] ?: 0) + 1
                return log.append(stream(ref.id, version, request, ref.tenantId, aggregate = ref.type))
                    .also { if (it is AppendOutcome.Committed) versions[ref] = version }
            }

            val cases = listOf(
                Triple("the same aggregate", one, true),
                Triple("another of its partition", another(type, "tenant", samePartition = true), true),
                Triple("another partition's", another(type, "tenant", samePartition = false), requestKeySpansType),
                Triple("another tenant's", another(type, "other", samePartition = true), false),
                Triple("another type's", another(other, "tenant", samePartition = true), false),
            )
            for ((name, two, meet) in cases) {
                for ((order, pair) in listOf("sent" to (one to two), "sent back" to (two to one))) {
                    val (first, second) = pair
                    val case = "$name, $order"
                    log.sharesRequestKey(first, second).assert().describedAs(case).isEqualTo(meet)
                    append(first, "committed $case").assert().describedAs(case)
                        .isInstanceOf(AppendOutcome.Committed::class.java)
                    append(second, "committed $case").assert().describedAs(case).isInstanceOf(
                        if (meet) AppendOutcome.AlreadyCommitted::class.java else AppendOutcome.Committed::class.java,
                    )
                    log.voidRequest(
                        first,
                        "voided $case",
                        null
                    ).assert().describedAs(case).isEqualTo(RequestLookup.Voided.of(null))
                    append(second, "voided $case").assert().describedAs(case).isInstanceOf(
                        if (meet) AppendOutcome.Voided::class.java else AppendOutcome.Committed::class.java,
                    )
                }
            }
        }

    @Test
    fun `the attempts of one creation, drawn in two partitions, commit one aggregate under the request's claim`(): Unit =
        runBlocking {
            // The id the first attempt drew, and the retry's, in two partitions: MongoDB's request key never meets them.
            val log = createLog(partitions = 4)
            val first = "a"
            val elsewhere = generateSequence(1) { it + 1 }.map { "b-$it" }.first {
                Partitioner.partitionOf(type.ref("tenant", it), 4) !=
                    Partitioner.partitionOf(type.ref("tenant", first), 4)
            }
            val alice = Scope("alice", "home")
            // The retry on another node where the backend opens one store per context: a claim is the store's.
            val retrying = writers(log).last()
            log.hasCreationClaims(type).assert().isFalse()
            log.hasCreationClaims(other).assert().isFalse()
            val claimed = log.claimCreation(type, "tenant", "request", CreationClaim.of(first, alice))
            claimed.assert().isEqualTo(CreationClaim.of(first, alice))
            log.hasCreationClaims(type).assert().isEqualTo(!requestKeySpansType)
            retrying.hasCreationClaims(type).assert().isEqualTo(!requestKeySpansType)
            log.hasCreationClaims(other).assert().isFalse()
            val again = retrying.claimCreation(type, "tenant", "request", CreationClaim.of(elsewhere, Scope("bob")))
            // A log that claims hands every later attempt the first claim; one whose key spans the type, its own.
            again.assert().isIn(claimed, CreationClaim.of(elsewhere, Scope("bob")))
            // Another tenant's or another type's request of the same id claims apart.
            log.claimCreation(type, "other", "request", CreationClaim.of(elsewhere, Scope.NONE))
                .assert().isEqualTo(CreationClaim.of(elsewhere, Scope.NONE))
            log.claimCreation(other, "tenant", "request", CreationClaim.of(elsewhere, alice))
                .aggregateId.assert().isEqualTo(elsewhere)
            val outcomes = listOf(log to claimed, retrying to again)
                .map { (node, claim) -> node.append(stream(claim.aggregateId, 1, requestId = "request")) }
            outcomes.count { it is AppendOutcome.Committed }.assert().describedAs(outcomes.toString()).isEqualTo(1)
            (outcomes[1] as AppendOutcome.AlreadyCommitted).existing.ref.id.assert().isEqualTo(first)
        }

    @Test
    fun `the attempts of one creation aimed at its request's partition commit one aggregate, with no claim`(): Unit =
        runBlocking {
            // Wow's UUIDv7 ids aimed at the request's partition: every log's request key meets the attempts there.
            val log = createLog(partitions = 4)
            val partition = Partitioner.partitionOfRequest(type, "tenant", "request", 4)
            val attempts = (1..2).map { AggregateIdGenerator.UUID_V7.nextIn(type, "tenant", partition, 4)!! }
            attempts.toSet().assert().hasSize(2)
            val outcomes = attempts.map { log.append(stream(it, 1, requestId = "request")) }
            outcomes.count { it is AppendOutcome.Committed }.assert().describedAs(outcomes.toString()).isEqualTo(1)
            (outcomes[1] as AppendOutcome.AlreadyCommitted).existing.ref.id.assert().isEqualTo(attempts[0])
        }

    @Test
    fun `concurrent appends to one version let exactly one win`(): Unit = runBlocking {
        val log = createLog()
        log.append(stream("a", 1))
        // Of two nodes where the backend opens one store per context: the store's key decides, not a node's memory.
        val nodes = writers(log)
        val outcomes = coroutineScope {
            (1..8).map { attempt -> async { nodes[attempt % nodes.size].append(stream("a", 2)) } }.awaitAll()
        }
        outcomes.count { it is AppendOutcome.Committed }.assert().isEqualTo(1)
        outcomes.filterIsInstance<AppendOutcome.Conflict>().size.assert().isEqualTo(7)
    }

    /** The request key alone, across nodes: each attempt creates another aggregate, so no version key meets them. */
    @Test
    fun `concurrent appends of one request to several aggregates of a partition commit once, the others are duplicates`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val nodes = writers(log)
            val attempts = (1..8).map { stream("r-$it", 1, requestId = "request") }
            val outcomes = coroutineScope {
                attempts.mapIndexed { index, attempt -> async { nodes[index % nodes.size].append(attempt) } }.awaitAll()
            }
            assertOneCommitted(attempts, outcomes)
        }

    @Test
    fun `a retry of a request at the version it committed is a duplicate, not a conflict`(): Unit = runBlocking {
        val log = createLog()
        log.append(stream("a", 1))
        val first = stream("a", 2, requestId = "request")
        log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        // Both keys collide: the request key decides.
        val retry = log.append(first.copyWith(commandId = "retry", commitTime = first.commitTime + 1))
        (retry as AppendOutcome.AlreadyCommitted).existing.assertSameAs(first)
    }

    @Test
    fun `appendAll reports a retry of a request at the version it committed as a duplicate`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (retried, fresh) = idsInPartitionZero(2, 4)
        val first = stream(retried, 1, requestId = "request")
        log.append(first)
        val outcomes = log.appendAll(
            listOf(Append.of(first.copyWith(commandId = "group")), Append.of(stream(fresh, 1)))
        )
        (outcomes[0] as AppendOutcome.AlreadyCommitted).existing.assertSameAs(first)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `concurrent appends of one request at one version commit once, the others are duplicates`(): Unit =
        runBlocking {
            val log = createLog()
            log.append(stream("a", 1))
            val nodes = writers(log)
            val attempts = (1..8).map { stream("a", 2, requestId = "request").copyWith(commandId = "attempt-$it") }
            val outcomes = coroutineScope {
                attempts.mapIndexed { index, attempt -> async { nodes[index % nodes.size].append(attempt) } }.awaitAll()
            }
            assertOneCommitted(attempts, outcomes)
            val winner = attempts[outcomes.indexOfFirst { it is AppendOutcome.Committed }]
            log.read(winner.ref, 2, 2).toList().single().appendId.assert().isEqualTo(winner.appendId)
        }

    @Test
    fun `a request id is unique within its tenant and aggregate type`(): Unit = runBlocking {
        // One partition: a request key may be unique within a partition only.
        val log = createLog(partitions = 1)
        val first = stream("a", 1, requestId = "request")
        log.append(first).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (log.append(stream("b", 1, requestId = "request")) as AppendOutcome.AlreadyCommitted)
            .existing.ref.assert().isEqualTo(first.ref)
        // Another aggregate type of the context keeps its own request key.
        log.append(stream("c", 1, requestId = "request", aggregate = other))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (log.append(stream("d", 1, requestId = "request", aggregate = other)) as AppendOutcome.AlreadyCommitted)
            .existing.ref.assert().isEqualTo(other.ref("tenant", "c"))
        // The lookup by aggregate type finds that type's stream only.
        log.findByRequestId(type, "tenant", "request").committed()?.ref.assert().isEqualTo(first.ref)
        log.findByRequestId(other, "tenant", "request").committed()?.ref.assert().isEqualTo(other.ref("tenant", "c"))
    }
}
