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
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * One cell of the event half of the version matrix (#7611), end to end through the production code:
 *
 * 1. **The writer**, version W: a [Kernel] with W's model commits each command, so the log holds each event as W
 *    writes it, its name and revision.
 * 2. **The publisher**, version P: the transport sink's [SinkSubscription] with P's model, as [PublishedSinks] builds
 *    it, turns the log's entry into the published record (upgrade, former names, retired events, masks) and writes it
 *    to the topic through its [TopicSink], encoded by the `EnvelopeCodec`. A publisher that cannot read a newer node's
 *    commit fails its entry, which its subscription retries and parks: a node of N+1 then publishes it and the stream's
 *    later commits, as the newer node that owns the partition does next.
 * 3. **The consumer**, contract C: a [ServiceNode] whose [ContractDirectory] holds C's contract, with a typed handler of
 *    C's classes called as the generated bindings call it ([eachEvent]), reading the topic from its start: the
 *    envelope decoded, the peer's events decoded by its contract, a commit without one of the handler's type skipped,
 *    a revision the contract does not declare failed, the subscription's retries and parks.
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

    /** One stream the producer committed: its aggregate, and each row event's commit with its published record. */
    private class Stream(val ref: AggregateRef) {
        val commits = ArrayList<Pair<Int, String>>()
    }

    /** What the consumer made of one stream. */
    private sealed interface Outcome {
        data object Delivered : Outcome

        data object Parked : Outcome

        data class Lost(val commits: List<String>) : Outcome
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
            val (record, by) = publish(written, commit, publisher)
            val events = record.events.joinToString { "${it.name}@${it.revision}" }.ifEmpty { "nothing" }
            if (by == commit.publisher) {
                stream.commits += n to "$commit: $events"
            } else {
                publisher = by
                stream.commits += n to "$commit, published by ${by.key}: $events"
            }
        }
        val last = commits.last()
        publish(checkNotNull(producers.getValue(last.writer).commit(stream.ref, Mark(SENTINEL))), last, publisher)
        return stream
    }

    /**
     * Publishes [written] by [commit]'s publisher, unless [instead] took the stream over; the record and who
     * published it. A publisher of N fails a commit of N+1 it cannot read, which a node of N+1 publishes instead.
     */
    private suspend fun publish(
        written: EventStreamRecord,
        commit: Commit,
        instead: Version?,
    ): Pair<StateEventRecord, Version> {
        val publisher = instead ?: commit.publisher
        val record = runCatching { producers.getValue(publisher).publish(written) }
        if (record.isSuccess) return record.getOrThrow() to publisher
        if (publisher != Version.N || commit.writer != Version.N1) throw record.exceptionOrNull()!!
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
        val lost = outcomes.filterIsInstance<Outcome.Lost>().flatMap { it.commits }
        return when {
            lost.isNotEmpty() -> EventAnswer.Lost(lost)
            retried == null -> EventAnswer.Delivered
            Outcome.Parked in retried -> EventAnswer.FailedVisibly(Retried.PARKED_AGAIN)
            else -> EventAnswer.FailedVisibly(Retried.DELIVERED)
        }
    }

    /**
     * What [consumer], holding contract [version], made of [stream] once its sentinel was handled or the aggregate
     * parked: delivered when the handler took each committed event its contract declares, once and in order.
     */
    private suspend fun outcomeOf(consumer: ServiceNode, stream: Stream, version: Version): Outcome {
        eventually { sentinelOf(stream.ref) || consumer.parked.get(SUBSCRIPTION, stream.ref) != null }
        if (consumer.parked.get(SUBSCRIPTION, stream.ref) != null) return Outcome.Parked
        val expected = if (EventVersions.eventOf(row, version) == null) emptyList() else stream.commits.map { it.first }
        val taken = received.filter { it.first == stream.ref && it.second !is CartEvent.Marked }.map { it.second.n }
        if (taken == expected) return Outcome.Delivered
        val missing = stream.commits.filter { it.first in expected && it.first !in taken }
        if (missing.isEmpty()) throw AssertionError("$row × $column: ${stream.ref} took $taken, expected $expected")
        return Outcome.Lost(missing.map { it.second })
    }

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
            subscriptions = SubscriptionBindings(mapOf(BANK to listOf(handler))),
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
