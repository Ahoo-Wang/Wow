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

package me.ahoo.wow.runtime.matrix

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.kernel.eachEvent
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.matrix.EventVersions.CART
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.sink.PublishedSinks
import me.ahoo.wow.runtime.sink.RecordMasks
import me.ahoo.wow.runtime.sink.SinkSubscription
import me.ahoo.wow.runtime.sink.TopicSink
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * One cell of the event half of the version matrix (#7611), end to end through the production code:
 *
 * 1. **The writer**, version W: a [Kernel] with W's model commits each command, so the log holds each event as W
 *    writes it, its name and revision.
 * 2. **The publisher**, version P: the transport sink's [SinkSubscription] with P's model, as [PublishedSinks] builds
 *    it, turns the log's entry into the published record (upgrade, former names, retired events, masks) and writes it
 *    to the topic through its [TopicSink], encoded by the `EnvelopeCodec`.
 *    A publisher of N fails a commit of N+1 it cannot read before it writes anything, with the
 *    [UnreadableEventException] its read of the state throws, naming the record, which its subscription retries and
 *    parks the aggregate with; the row says on which commits ([EventVersions.unreadByN]), and any other failure, or a
 *    publication of such a commit, fails the cell. Nothing resumes that publication but a retry of the parked entry: the
 *    ledger's automatic one (the default `ParkedRetrySpec` runs the first three minutes after the failure) or an
 *    operator's, run by the owner of the partition at the time. On a node of N it fails again; on a node of N+1, once
 *    the upgrade moved the partition there, it publishes the commit and the stream's later ones. The cell stands for
 *    that retry on a node of N+1: N+1's sink handles the same entry.
 * 3. **The consumer**, contract C: a [ServiceNode] whose [ContractDirectory] holds C's contract, with a typed handler of
 *    C's classes called as the generated bindings call it ([eachEvent]), reading the topic from its start: the
 *    envelope decoded, the peer's events decoded by its contract, a commit without one of the handler's type skipped,
 *    a revision the contract does not declare failed, the subscription's retries and parks. Each event it receives is
 *    compared, class and values, with the one its contract is promised for that commit ([EventVersions.promised]).
 *
 * Nothing sleeps: each stream ends with a sentinel the handler always takes, and one aggregate's commits are handled in
 * order, so once the sentinel was handled, or the aggregate parked, every commit before it was decided. A parked
 * aggregate is then retried by the operator once the consumer holds contract N+1, on a node of N+1 when it held N, as
 * the guide's order says (the producer first, then the consumers on its contract, then retry what parked).
 */
internal class EventCell(private val row: EventRow, private val column: EventColumn) {
    private val topics = InMemoryTopics(PARTITIONS).also { it.create(TOPIC, PARTITIONS) }
    private val sent = CopyOnWriteArrayList<TopicMessage>()
    private val log = InMemoryEventLog(PARTITIONS)
    private val producers = Version.entries.associateWith { Producer(it) }
    private val commands = AtomicInteger()

    private val channel = LoopbackClusterChannel()
    private val backends = InMemoryBackends()
    private val consumers = CopyOnWriteArrayList<ServiceNode>()

    /** What the typed handler received, with the aggregate each came from. */
    private val received = CopyOnWriteArrayList<Pair<AggregateRef, CartEvent>>()

    /**
     * A commit of the row's event: its number, commit pair, writer/publisher, what was published of it, its event name,
     * and the non-null field names written in its stored body.
     */
    private class Committed(
        val n: Int,
        val commit: Commit,
        val writer: Version,
        val publisher: Version,
        val published: String,
        val eventName: String,
        val writtenFields: Set<String>,
    )

    /** One stream the producer committed: its aggregate, and each commit of the row's event. */
    private class Stream(val ref: AggregateRef) {
        val commits = ArrayList<Committed>()
    }

    /** What the consumer made of one stream. */
    private sealed interface Outcome {
        data object Delivered : Outcome

        /** The consumer succeeded while skipping [skipped] values (retired events or unmapped defaulted fields). */
        data class Skipped(val skipped: List<String>) : Outcome

        data object Parked : Outcome

        /** The commits whose events the handler never received ([lost]), or received otherwise ([altered]). */
        data class Broken(val lost: List<String>, val altered: List<String>) : Outcome
    }

    suspend fun answer(): EventAnswer = try {
        val streams = column.streams.mapIndexed { index, commits -> produce("${column.key}-$index", commits) }
        if (row == EventRow.SENSITIVE_ADDED) {
            val raw = sent.filter { EventVersions.SECRET in it.value.decodeToString() }
            if (raw.isNotEmpty()) throw AssertionError("$row × $column published the raw card: ${raw.size} messages")
        }
        consume(streams)
    } finally {
        consumers.forEach { it.stop() }
    }

    private suspend fun produce(id: String, commits: List<Commit>): Stream {
        val stream = Stream(CART.ref(TENANT, id))
        // Once a publisher could not read a commit, a node of N+1 publishes the stream from there on.
        var publisher: Version? = null
        for (commit in commits) {
            val n = commands.incrementAndGet()
            val written = producers.getValue(commit.writer).commit(stream.ref, Add(n)) ?: continue
            val storedEvent = written.events.single()
            val writtenFields = nonNullFields(WowJson.mapper.readTree(storedEvent.body) as ObjectNode)
            val (record, by) = publish(written, commit, publisher, rowEvent = true)
            val events = record.events.joinToString { "${it.name}@${it.revision}" }.ifEmpty { "nothing" }
            if (by == commit.publisher) {
                stream.commits += Committed(
                    n,
                    commit,
                    commit.writer,
                    by,
                    "$commit: $events",
                    storedEvent.name,
                    writtenFields,
                )
            } else {
                publisher = by
                stream.commits += Committed(
                    n,
                    commit,
                    commit.writer,
                    by,
                    "$commit, published by ${by.key}: $events",
                    storedEvent.name,
                    writtenFields,
                )
            }
        }
        val last = commits.last()
        val sentinel = checkNotNull(producers.getValue(last.writer).commit(stream.ref, Mark(SENTINEL)))
        publish(sentinel, last, publisher, rowEvent = false)
        return stream
    }

    /**
     * Publishes [written] by [commit]'s publisher, unless [instead] took the stream over; the record and who
     * published it. A publisher of N fails a [rowEvent] commit of N+1 it cannot read ([EventVersions.unreadByN]) with
     * that failure alone, and a node of N+1 publishes it, as the parked entry's retry on the partition's next owner
     * does; any other failure, and a publication of a commit it cannot read, fails the cell.
     */
    private suspend fun publish(
        written: EventStreamRecord,
        commit: Commit,
        instead: Version?,
        rowEvent: Boolean,
    ): Pair<StateEventRecord, Version> {
        val publisher = instead ?: commit.publisher
        val unread = EventVersions.unreadByN(row)
            .takeIf { rowEvent && publisher == Version.N && commit.writer == Version.N1 }
        val record = runCatching { producers.getValue(publisher).publish(written) }
        if (unread == null) return record.getOrThrow() to publisher
        val failure = record.exceptionOrNull() ?: throw AssertionError(
            "${row.key} × ${column.key}: a publisher of n published $commit, which it cannot read: ${record.getOrNull()}",
        )
        val unreadable = failure as? UnreadableEventException
        if (unreadable == null || EventVersions.Unread.of(unreadable) != unread) {
            val message = "${row.key} × ${column.key}: a publisher of n failed $commit otherwise than $unread"
            throw AssertionError(message, failure)
        }
        return producers.getValue(Version.N1).publish(written) to Version.N1
    }

    private suspend fun consume(streams: List<Stream>): EventAnswer {
        val consumer = started(column.consumer)
        val outcomes = streams.associateWith { outcomeOf(consumer, it, column.consumer) }.toMutableMap()
        val parked = outcomes.filterValues { it == Outcome.Parked }.keys
        if (parked.isEmpty()) return answerOf(outcomes.values, null)
        // The operator retries what parked once the consumer holds contract N+1.
        val retrying = if (column.consumer == Version.N1) {
            consumer
        } else {
            consumer.stop()
            started(Version.N1)
        }
        val retried = parked.map { stream ->
            eventually { retrying.parked.owns(SUBSCRIPTION, stream.ref) }
            when (retrying.parked.retry(SUBSCRIPTION, stream.ref)) {
                ParkedOps.Outcome.PARKED -> Outcome.Parked
                ParkedOps.Outcome.RESOLVED -> outcomeOf(retrying, stream, Version.N1)
                else -> throw AssertionError("$row × $column: a retry of ${stream.ref} on its owner did not run")
            }
        }
        return answerOf(outcomes.values.filter { it != Outcome.Parked } + retried, retried)
    }

    private fun answerOf(outcomes: Collection<Outcome>, retried: List<Outcome>?): EventAnswer {
        val broken = outcomes.filterIsInstance<Outcome.Broken>()
        val lost = broken.flatMap { it.lost }
        val altered = broken.flatMap { it.altered }
        val skipped = outcomes.filterIsInstance<Outcome.Skipped>().flatMap { it.skipped }
        return when {
            lost.isNotEmpty() -> EventAnswer.Lost(lost)
            altered.isNotEmpty() -> EventAnswer.Altered(altered)
            skipped.isNotEmpty() && retried != null ->
                EventAnswer.Altered(skipped.map { "skipped alongside parked retry: $it" })

            skipped.isNotEmpty() -> EventAnswer.ValueSkipped(skipped)
            retried == null -> EventAnswer.Delivered
            Outcome.Parked in retried -> EventAnswer.FailedVisibly(Retried.PARKED_AGAIN)
            else -> EventAnswer.FailedVisibly(Retried.DELIVERED)
        }
    }

    /**
     * What [consumer], holding contract [version], made of [stream] once its sentinel was handled or the aggregate
     * parked: delivered when the handler took, once and in order, each event and written field its contract is
     * promised for the stream's commits ([EventVersions.promised]), or [Outcome.Skipped] when a retired event or
     * written field was skipped.
     */
    private suspend fun outcomeOf(consumer: ServiceNode, stream: Stream, version: Version): Outcome {
        eventually { sentinelOf(stream.ref) || consumer.parked.get(SUBSCRIPTION, stream.ref) != null }
        if (consumer.parked.get(SUBSCRIPTION, stream.ref) != null) return Outcome.Parked
        val taken = received.filter { it.first == stream.ref && it.second !is CartEvent.Marked }.map { it.second }
        val check = StreamCheck()
        stream.commits.forEach { commit -> checkCommit(stream.ref, version, commit, taken, check) }
        if (check.lost.isNotEmpty() || check.altered.isNotEmpty()) return Outcome.Broken(check.lost, check.altered)
        if (taken != check.promised) {
            throw AssertionError("$row × $column: ${stream.ref} took $taken, promised ${check.promised}")
        }
        return if (check.skipped.isNotEmpty()) Outcome.Skipped(check.skipped) else Outcome.Delivered
    }

    private class StreamCheck {
        val lost = ArrayList<String>()
        val altered = ArrayList<String>()
        val skipped = ArrayList<String>()
        val promised = ArrayList<CartEvent>()
    }

    private fun checkCommit(
        ref: AggregateRef,
        version: Version,
        commit: Committed,
        taken: List<CartEvent>,
        check: StreamCheck,
    ) {
        val event = EventVersions.promised(row, version, commit.writer, commit.publisher, commit.n)
        val got = taken.filter { it.n == commit.n }
        if (event == null) {
            if (got.isEmpty()) {
                check.skipped += "${commit.commit}: retired ${commit.eventName}"
            } else {
                check.altered += "${commit.published}: received $got, promised retired"
            }
            return
        }
        check.promised += event
        when {
            got.isEmpty() -> check.lost += commit.published
            got.size > 1 -> throw AssertionError("$row × $column: $ref took $got for ${commit.published}")
            got.single() != event -> check.altered += "${commit.published}: received ${got.single()}, promised $event"
            else -> collectSkippedFields(commit, got.single(), check.skipped)
        }
    }

    private fun collectSkippedFields(commit: Committed, receivedEvent: CartEvent, skipped: MutableList<String>) {
        val receivedTree = WowJson.mapper.valueToTree<ObjectNode>(receivedEvent)
        commit.writtenFields.filter { !receivedTree.has(it) }.sorted().forEach { field ->
            skipped += "${commit.commit}: field $field"
        }
    }

    private fun nonNullFields(tree: ObjectNode): Set<String> =
        tree.properties().filter { !it.value.isNull }.map { it.key }.toSet()

    private fun sentinelOf(ref: AggregateRef): Boolean =
        received.any { it.first == ref && it.second == CartEvent.Marked(SENTINEL) }

    private suspend fun started(version: Version): ServiceNode {
        val name = "consumer-${version.key}"
        val contract = ManifestFragment(CONTRACT, EventVersions.contractOf(row, version))
        val node = ServiceNode(
            NODE_SERVICE,
            name,
            "$name.internal:9090",
            listOf(accountModel(BANK)),
            MANIFEST,
            backends,
            channel,
            options = fastNodeOptions(),
            subscriptions = SubscriptionBindings(mapOf(BANK to listOf(handlerOf(version)))),
            contracts = ContractDirectory(MANIFEST, listOf(contract)),
            topics = SourceTopics(topics, PREFIX),
        )
        consumers += node
        channel.bind(node.address, node.forwardHandler)
        node.start()
        node.topicSubscriptions.getValue(TOPIC).awaitStarted()
        return node
    }

    /** The consumer's typed handler: each of its contract's events of the cart, as the generated bindings call it. */
    private val handler = ProcessorBinding.project<Any?>(
        PROCESSOR,
        FUNCTION,
        null,
        aggregates = listOf(CART.toString()),
        eventType = CartEvent::class.java,
    ) { event, context ->
        eachEvent(event, CartEvent::class.java, context) { typed, _ -> received += typed.ref to typed.event }
    }

    /**
     * The handler of a consumer holding [version]'s contract: N+1's binds the upgrade its event class carries
     * ([EventVersions.travelling]), as the compiler binds it for a typed handler of another context (#7644).
     */
    private fun handlerOf(version: Version): ProcessorBinding<Any?> {
        val (type, upgrade) = EventVersions.travelling(row)?.takeIf { version == Version.N1 } ?: return handler
        return handler.upgrading(type, 2, mapOf(1 to upgrade))
    }

    /** A node of the producer's [version]: its writer and its transport sink, over the cell's one log. */
    private inner class Producer(version: Version) {
        private val model = EventVersions.model(row, version)
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec = codec)
        private val views = SharedStates(codec, mapOf(SINK to setOf(CART)))
        private val executor = Executor(kernel, views = views)
        private val written = CopyOnWriteArrayList<StateEventRecord>()
        private val recording = object : TopicProducer {
            override suspend fun send(topic: String, messages: List<TopicMessage>) {
                sent += messages
                topics.send(topic, messages)
            }
        }
        private val topic = TopicSink(recording, TOPIC, PARTITIONS)
        private val sink = SinkSubscription(
            name = SINK,
            type = CART,
            sink = Sink { records ->
                written += records
                topic.write(records)
            },
            reader = SharedStateReader(SINK, listOf(model), kernel, codec, views),
            includeState = false,
            masks = RecordMasks(EventVersions.masksOf(row, version), CART, revealsDisplay = false),
            everyCommit = true,
            published = true,
        )

        /** Commits [body] to [ref]; null when this version's model decides no such command. */
        suspend fun commit(ref: AggregateRef, body: Any): EventStreamRecord? {
            if (model.findCommandType(body.javaClass) == null) return null
            val id = commands.incrementAndGet()
            val command = Command("c-$id", "r-$id", ref, body)
            return (executor.execute(model, command) as CommandOutcome.Committed).stream
        }

        /**
         * Publishes [stream]'s entry as the transport sink handles it, the record it wrote: one for every commit, the
         * sink of every commit's, even one whose events this version retired.
         */
        suspend fun publish(stream: EventStreamRecord): StateEventRecord {
            written.clear()
            val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
            sink.subscription.handle(entry)
            return written.single()
        }
    }

    private companion object {
        const val PARTITIONS = 2
        const val TENANT = "t"
        const val BANK = "bank"
        const val PREFIX = "test."
        const val TOPIC = PREFIX + EventVersions.TOPIC
        const val SINK = PublishedSinks.TRANSPORT_SINK + ".cart"
        const val PROCESSOR = "Matrix"
        const val FUNCTION = "onCart"
        const val SENTINEL = 0
        const val CONTRACT = "shop-api.jar!/META-INF/wow/contract.json"
        val SUBSCRIPTION = SubscriptionId(BANK, "$PROCESSOR.$FUNCTION")

        /** The consumer's own service: the bank's accounts, and its handler of the cart's stream. */
        val MANIFEST: Manifest = accountsManifest(BANK).let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map {
                    it.copyWith(
                        subscriptions = listOf(
                            SubscriptionManifest(
                                name = "$PROCESSOR.$FUNCTION",
                                kind = SubscriptionKind.PROJECTION,
                                source = SubscriptionSource(CART.context, listOf(CART.name), nullableState = true),
                                function = FunctionManifest(FunctionKind.PROJECT, BANK, PROCESSOR, FUNCTION),
                            ),
                        ),
                    )
                },
            )
        }
    }
}
