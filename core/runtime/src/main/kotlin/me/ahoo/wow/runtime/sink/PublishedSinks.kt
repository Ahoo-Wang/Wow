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

package me.ahoo.wow.runtime.sink

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.StateSink
import me.ahoo.wow.spi.transport.TopicProducer

/**
 * The built-in sink subscriptions of a node: one [SinkSubscription] per stream a context publishes
 * ([published], by context: the Manifest's `published`), named `<processor>.<aggregate>`, each
 * writing to the sink [sinkOf] gives its stream, with or without the state as the stream says
 * ([PublishedManifest.includeState]), and always with it to a sink that asks for it ([StateSink]).
 *
 * [masks] are what each record is masked by before its sink writes it, its state and each event's body. The transport
 * sink, which publishes the records to other contexts, takes the node's masks ([PublicationMasks]): every `CONFIDENTIAL`
 * value is masked, and every `DISPLAY` value unless the stream reveals them ([PublicationMasks.revealsDisplay]). Null
 * for sinks that write each value as it was committed: a store of the owner's own, which masks what a read of it
 * returns (the warehouse's), or a sink that masks the states itself (the state view cache's).
 *
 * The host gives it to the node through its [factory], beside the application's subscriptions (a Spring host does so
 * for every `PublishedSinks` bean): each sink subscription is one of its context's state readers, under its own
 * name, of its aggregate type, so the context's executor keeps the views it reads. A context that
 * publishes an aggregate it has no model of fails the node's assembly.
 */
class PublishedSinks @InternalWowApi constructor(
    private val published: Map<String, List<PublishedManifest>>,
    private val processor: String,
    private val masks: PublicationMasks?,
    /**
     * Whether the sinks publish the records to the readers of other contexts, as the transport sink ([topics]) does,
     * whatever its [processor] is called: every commit, without the client's request facts, and a wait only where a
     * reader of the stream may answer it ([SinkSubscription]).
     */
    private val publishing: Boolean = false,
    private val sinkOf: (context: String, stream: PublishedManifest) -> Sink,
) {
    init {
        require(processor.isNotBlank()) { "The sinks are named after a processor." }
    }

    /** The name of the subscription that publishes [stream]: `<processor>.<aggregate>`. */
    fun nameOf(stream: PublishedManifest): String = "$processor.${stream.aggregate}"

    /** The sinks as the node takes them: a [SubscriptionFactory] of one sink subscription per published stream. */
    @InternalWowApi
    val factory: SubscriptionFactory = object : SubscriptionFactory {
        override fun viewTypes(context: String, models: List<AggregateModel<*>>): Set<AggregateType> =
            stateReaders(context, models).values.flatMapTo(LinkedHashSet()) { it }

        override fun stateReaders(context: String, models: List<AggregateModel<*>>): Map<String, Set<AggregateType>> =
            published[context].orEmpty().associate { stream -> nameOf(stream) to setOf(typeOf(context, stream, models)) }

        override fun subscriptions(context: ContextNode): List<Subscription> =
            published[context.context].orEmpty().map { stream ->
                val name = nameOf(stream)
                val type = typeOf(context.context, stream, context.models)
                val sink = sinkOf(context.context, stream)
                // A sink that keeps the stamps of the history it writes is one more store the walks stamp.
                val stamps = sink as? AccessStamps
                val walking = context.accessWalking?.takeIf { stamps != null }
                stamps?.let { walking?.target(type, it, name) }
                SinkSubscription(
                    name = name,
                    type = type,
                    sink = sink,
                    reader = context.stateReader(name),
                    includeState = stream.includeState || sink is StateSink,
                    masks = masks?.let { RecordMasks(it.masks, type, it.revealsDisplay(stream)) },
                    // The transport sink publishes every commit: an aggregate's versions on its topic are contiguous.
                    everyCommit = publishing,
                    // And its records reach other contexts, without the client's address and User-Agent, and with a
                    // wait only while a reader of the stream may answer it, its deadline by the node's clock.
                    published = publishing,
                    clock = context.coordinator.clock,
                    history = (sink as? MarkingSink)?.let { marking ->
                        SinkHistory(name, marking, context.logGroups.first { type in it.types }.log)
                    },
                    afterRetry = walking?.let { walks -> { ref -> walks.stampRetried(ref, stamps) } },
                    accessEpochOf = context.accessEpochs::get,
                    budget = context.sinkHeap.budget(),
                ).subscription
            }

        override fun toString(): String = this@PublishedSinks.toString()
    }

    private fun typeOf(context: String, stream: PublishedManifest, models: List<AggregateModel<*>>): AggregateType {
        val type = AggregateType(context, stream.aggregate)
        require(models.any { it.type == type }) { "Context $context publishes $type, which it has no model of." }
        return type
    }

    override fun toString(): String = "PublishedSinks($processor)"

    companion object {
        /** The processor name of the transport sink's subscriptions: `wow.transport-sink.<aggregate>`. */
        const val TRANSPORT_SINK: String = "wow.transport-sink"

        /** The streams [manifest]'s contexts publish, by context; a context that publishes none is left out. */
        fun publishedOf(manifest: Manifest): Map<String, List<PublishedManifest>> =
            manifest.contexts.filter { it.published.isNotEmpty() }.associate { it.name to it.published }

        /**
         * The transport sink: every stream [manifest] publishes, written to its topic
         * ([PublishedManifest.topic], after [topicPrefix]) through [producer], masked by [masks], the node's, each
         * record to its aggregate's partition among the log's [partitions] ([TopicSink]). Its records reach other
         * contexts' readers under any [processor] name, so they are published ([publishing]).
         */
        @InternalWowApi
        fun topics(
            manifest: Manifest,
            producer: TopicProducer,
            masks: PublicationMasks,
            partitions: Int,
            topicPrefix: String = "",
            processor: String = TRANSPORT_SINK,
        ): PublishedSinks = PublishedSinks(publishedOf(manifest), processor, masks, publishing = true) { _, stream ->
            TopicSink(producer, topicPrefix + stream.topic, partitions)
        }
    }
}
