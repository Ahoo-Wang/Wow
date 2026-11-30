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

package me.ahoo.wow.runtime.contract

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.state.StateEventPayload

/**
 * The events of the contexts a service knows, decoded into their api classes: an event of a
 * published stream, `context.aggregate.Event`, is decoded into the class its context's contract names for it
 * (`#/$defs/<binary name>`) when that class is on [classLoader] and the event is of the revision the contract
 * declares; otherwise it is a [PublishedEvent] of its name, revision and JSON text. A matched class that does not
 * decode the payload fails the handling, as a state that does not decode does.
 *
 * Each aggregate's events are known by every name a record of that aggregate's stream may carry them under
 * ([namesOf]): an event's name and its former ones (`@Alias`), since a topic keeps the records published under a
 * former name, those before the rename and those a node of the producer's earlier code publishes until it is upgraded
 * (#7567). A former name, simple or full, is a name of its own aggregate's stream alone, as the producer's kernel reads
 * it: the same full name on two aggregates' streams is each aggregate's own event. A record under a former name is
 * decoded into the renamed event's class at the contract's revision alone, as one under the current name is; any other
 * revision, or a class not on [classLoader], stays a [PublishedEvent] of the name and revision it was published under.
 *
 * Two events of one aggregate that claim one name are refused when it is built ([conflictsOf]), so a name of a stream
 * is one event's; [ContractDirectory] refuses the same, naming the contract, where the contracts are read.
 */
@InternalWowApi
class PeerEvents(
    contexts: List<ContextManifest>,
    private val classLoader: ClassLoader = PeerEvents::class.java.classLoader,
) {
    private class Known(val binary: String, val revision: Int)

    init {
        val conflicts = conflictsOf(contexts)
        require(conflicts.isEmpty()) { conflicts.joinToString("; ") }
    }

    /** Each aggregate's events (`context.aggregate`), by every name a record of its stream may carry them under. */
    private val known: Map<String, Map<String, Known>> = contexts.flatMap { context ->
        context.aggregates.map { aggregate ->
            "${context.name}.${aggregate.name}" to aggregate.events.flatMap { event ->
                val known = Known(Manifest.schemaKey(event.schema), event.revision)
                namesOf(context.name, aggregate.name, event).map { it to known }
            }.toMap()
        }
    }.toMap()

    private val classes = java.util.concurrent.ConcurrentHashMap<String, Class<*>?>()

    /**
     * [events], a published stream's of the aggregate [type], each decoded into its api class or kept as a
     * [PublishedEvent].
     */
    fun decode(type: AggregateType, events: List<Any>, codec: EventCodec): List<Any> {
        val names = known[type.toString()].orEmpty()
        return events.map { event -> if (event is StateEventPayload) decode(names, event, codec) else event }
    }

    /**
     * Refuses [events], a published stream's of the aggregate [aggregate], when one of them is an event a handler of
     * [type] takes, at a revision its contract does not declare (#7604): the handling fails, so the subscription retries
     * and parks the aggregate, as the service's own subscriptions do for a revision their model cannot read, rather than
     * passing the commit over as if it held another event. It is asked once a commit, before any call, so a commit is
     * handled whole or not at all. A handler of no type, the whole stream's, takes every revision, as a [PublishedEvent].
     */
    fun requireRevisions(aggregate: AggregateType, events: List<StateEventPayload>, type: Class<*>?) {
        if (type == null) return
        val names = known[aggregate.toString()].orEmpty()
        events.forEach { event ->
            val known = names[event.name]?.takeIf { it.revision != event.revision } ?: return@forEach
            val declared = classOf(known.binary)?.takeIf { type.isAssignableFrom(it) } ?: return@forEach
            throw PeerRevisionException(event.name, event.revision, known.revision, declared)
        }
    }

    private fun decode(names: Map<String, Known>, event: StateEventPayload, codec: EventCodec): Any {
        val known = names[event.name]?.takeIf { it.revision == event.revision }
        val type = known?.let { classOf(it.binary) }
            ?: return PublishedEvent(event.name, event.revision, event.body.toString())
        return codec.decodeTree(event.body, type)
    }

    private fun classOf(binary: String): Class<*>? = classes.computeIfAbsent(binary) {
        runCatching { Class.forName(binary, false, classLoader) }.getOrNull()
    }

    @InternalWowApi
    companion object {
        /** Knows no context: every event is a [PublishedEvent]. */
        @JvmField
        val NONE: PeerEvents = PeerEvents(emptyList())

        /** The events of the contexts [contracts] knows: the service's own and its peers'. */
        @JvmStatic
        fun of(
            contracts: ContractDirectory,
            classLoader: ClassLoader = PeerEvents::class.java.classLoader
        ): PeerEvents =
            PeerEvents(contracts.allContexts, classLoader)

        /**
         * The full names a record of [event], of [aggregate] in [context], may carry on that aggregate's stream: its
         * name and each former name, `context.aggregate.<name>` for one without a dot and as it is written for one with
         * a dot, as the kernel reads an alias, each once.
         */
        internal fun namesOf(context: String, aggregate: String, event: EventManifest): List<String> =
            (listOf(event.name) + event.aliases).map { if ('.' in it) it else "$context.$aggregate.$it" }.distinct()

        /**
         * The names two events of one aggregate of [contexts] claim, by their names or former ones ([namesOf]): a record
         * of that aggregate's stream under such a name could be read as either. Wow's merger refuses the same when it
         * writes a Manifest; a contract written otherwise may hold it.
         */
        internal fun conflictsOf(contexts: List<ContextManifest>): List<String> = contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.events.flatMap { event ->
                    val owner = "${context.name}.${aggregate.name}.${event.name}"
                    namesOf(context.name, aggregate.name, event).map { it to owner }
                }.groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.map { (name, events) ->
                    "events ${events.joinToString(" and ")} of ${context.name}.${aggregate.name} both claim the name " +
                        "$name: a record of its stream under it cannot be read as one event"
                }
            }
        }
    }
}

/**
 * A published record holds the event [name] at revision [found], while the contract on the node's class path declares
 * it at [declared], as the class [type] a handler takes: the handler cannot read it, so its handling fails and the
 * subscription parks the aggregate (#7604). A [newer] revision is read once the consumer takes the producer's new
 * contract and the entry is retried. An older one, which a consumer that took the contract first or reads a topic's
 * history meets, no later contract reads, so a retry does not help: an operator skips the entry, or reads the event
 * with a handler of the whole stream, which takes every revision; nothing publishes the history again.
 */
internal class PeerRevisionException(val name: String, val found: Int, val declared: Int, val type: Class<*>) :
    IllegalStateException(
        "$name is at revision $found, and the contract on the class path declares revision $declared, which " +
            "${type.name} is: a handler of it cannot read the event. " +
            if (found > declared) {
                "Take the producer's contract of revision $found, then retry what parked."
            } else {
                "No later contract reads an earlier revision, so a retry does not help: skip the entry to go on " +
                    "without it, or read the event with a handler of the whole stream, which takes every revision; " +
                    "nothing publishes the history again at revision $declared."
            },
    ) {
    /** Whether the record is newer than the contract, which a later contract reads, rather than older. */
    val newer: Boolean get() = found > declared
}
