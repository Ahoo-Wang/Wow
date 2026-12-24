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
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.PeerUpgrades
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.spi.state.StateEventPayload
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The events of the contexts a service knows, decoded into their api classes: an event of a
 * published stream, `context.aggregate.Event`, is decoded into the class its context's contract names for it
 * (`#/$defs/<binary name>`) when that class is on [classLoader] and the event is of the revision the contract
 * declares, or of an earlier one the upgrades a handler bound for the class read (#7644), upgraded first; otherwise it
 * is a [PublishedEvent] of its name, revision and JSON text. A matched class that does not decode the payload fails
 * the handling, as a state that does not decode does.
 *
 * Each aggregate's events are known by every name a record of that aggregate's stream may carry them under
 * ([EventManifest.namesIn]): an event's name and its former ones (`@Alias`), since a topic keeps the records published
 * under a former name, those before the rename and those a node of the producer's earlier code publishes until it is
 * upgraded (#7567). A former name, simple or full, is a name of its own aggregate's stream alone, as the producer's kernel reads
 * it: the same full name on two aggregates' streams is each aggregate's own event. A record under a former name is
 * read as one under the current name is, at the contract's revision or one the bound upgrades read; any other
 * revision, or a class not on [classLoader], stays a [PublishedEvent] of the name and revision it was published under.
 *
 * Two events of one aggregate that claim one name are refused when it is built ([conflictsOf]), so a name of a stream
 * is one event's; [ContractDirectory] refuses the same, naming the contract, where the contracts are read.
 */
@InternalWowApi
class PeerEvents(
    manifests: List<Manifest>,
    private val classLoader: ClassLoader = PeerEvents::class.java.classLoader,
) {
    private class Known(val binary: String, val revision: Int)

    init {
        val conflicts = conflictsOf(manifests.flatMap { it.contexts })
        require(conflicts.isEmpty()) { conflicts.joinToString("; ") }
    }

    /** Each aggregate's events (`context.aggregate`), by every name a record of its stream may carry them under. */
    private val known: Map<String, Map<String, Known>> = manifests.flatMap { manifest ->
        manifest.contexts.flatMap { context ->
            context.aggregates.map { aggregate ->
                "${context.name}.${aggregate.name}" to aggregate.events.flatMap { event ->
                    val binary = schemaClassName(event.schema, manifest.defs) ?: return@flatMap emptyList()
                    val known = Known(binary, event.revision)
                    event.namesIn(context.name, aggregate.name).map { it to known }
                }.toMap()
            }
        }
    }.toMap()

    private val classes = ConcurrentHashMap<String, Optional<Class<*>>>()

    /**
     * [events], a published stream's of the aggregate [type], each decoded into its api class or kept as a
     * [PublishedEvent]. A record at an earlier revision than its contract's is decoded too when [upgrades], the
     * handler's, hold its class's chain and the chain reads it ([PeerUpgrades.reads], #7644): a copy of its payload is
     * upgraded, then read as the class.
     */
    fun decode(
        type: AggregateType,
        events: List<Any>,
        codec: EventCodec,
        upgrades: Map<Class<*>, PeerUpgrades> = emptyMap(),
    ): List<Any> {
        val names = known[type.toString()].orEmpty()
        return events.map { event -> if (event is StateEventPayload) decode(names, event, codec, upgrades) else event }
    }

    /**
     * Refuses [events], a published stream's of the aggregate [aggregate], when one of them is an event a handler of
     * [type] takes, at a revision its contract does not declare (#7604): the handling fails, so the subscription retries
     * and parks the aggregate, as the service's own subscriptions do for a revision their model cannot read, rather than
     * passing the commit over as if it held another event. It is asked once a commit, before any call, so a commit is
     * handled whole or not at all. A handler of no type, the whole stream's, takes every revision, as a [PublishedEvent].
     * An earlier revision that the handler's [upgrades] read is not refused (#7644).
     */
    fun requireRevisions(
        aggregate: AggregateType,
        events: List<StateEventPayload>,
        type: Class<*>?,
        upgrades: Map<Class<*>, PeerUpgrades> = emptyMap(),
    ) {
        if (type == null) return
        val names = known[aggregate.toString()].orEmpty()
        events.forEach { event ->
            val known = names[event.name]?.takeIf { it.revision != event.revision } ?: return@forEach
            val declared = classOf(known.binary)?.takeIf { type.isAssignableFrom(it) } ?: return@forEach
            val chain = upgrades[declared]?.takeIf { it.revision == known.revision }
            if (chain?.reads(event.revision, known.revision) == true) return@forEach
            throw PeerRevisionException(event.name, event.revision, known.revision, declared, chain?.floor)
        }
    }

    private fun decode(
        names: Map<String, Known>,
        event: StateEventPayload,
        codec: EventCodec,
        upgrades: Map<Class<*>, PeerUpgrades>,
    ): Any {
        val known = names[event.name]
        val type = known?.let { classOf(it.binary) }
        if (known != null && type != null) {
            if (known.revision == event.revision) {
                return codec.decodeTree(event.body, type)
            }
            val chain = upgrades[type]
            if (chain != null && chain.reads(event.revision, known.revision)) {
                return codec.decodeUpgraded(event.body, event.revision, chain, event.name)
            }
        }
        return PublishedEvent(event.name, event.revision, event.body.toString())
    }

    private fun classOf(binary: String): Class<*>? = classes.computeIfAbsent(binary) {
        Optional.ofNullable(loadClass(binary))
    }.orElse(null)

    private fun loadClass(binary: String): Class<*>? = try {
        Class.forName(binary, false, classLoader)
    } catch (_: ClassNotFoundException) {
        null
    } catch (_: LinkageError) {
        null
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
            PeerEvents(contracts.allManifests, classLoader)

        /**
         * The names two events of one aggregate of [contexts] claim, by their names or former ones
         * ([EventManifest.namesIn]): a record of that aggregate's stream under such a name could be read as either.
         * Wow's merger refuses the same when it writes a Manifest; a contract written otherwise may hold it.
         */
        internal fun conflictsOf(contexts: List<ContextManifest>): List<String> = contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                aggregate.events.flatMap { event ->
                    val owner = "${context.name}.${aggregate.name}.${event.name}"
                    event.namesIn(context.name, aggregate.name).map { it to owner }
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
 * contract and the entry is retried. An older one is read from the revision the upgrades [type] carries on itself read
 * from ([readsFrom]: [declared] when it carries none, #7644): a contract whose class carries an upgrade from [found]
 * reads it once the entry is retried; otherwise an operator skips the entry, or reads the event with a handler of the
 * whole stream, which takes every revision; nothing publishes the history again.
 */
internal class PeerRevisionException(
    val name: String,
    val found: Int,
    val declared: Int,
    val type: Class<*>,
    floor: Int? = null,
) : IllegalStateException(
    "$name is at revision $found, and the contract on the class path declares revision $declared, which " +
        "${type.name} is: a handler of it cannot read the event. " +
        if (found > declared) {
            "Take the producer's contract of revision $found, then retry what parked."
        } else {
            "${type.name} reads revision ${floor ?: declared} on, through the upgrades it carries: take a contract " +
                "whose class carries an upgrade from revision $found, then retry; or skip the entry to go on without " +
                "it, or read the event with a handler of the whole stream, which takes every revision. Nothing " +
                "publishes the history again at revision $declared."
        },
),
    AggregateOwnFailure {
    /** Whether the record is newer than the contract, which a later contract reads, rather than older. */
    val newer: Boolean get() = found > declared

    /** The earliest revision the class reads: the floor of the upgrades it carries, else [declared]. */
    val readsFrom: Int = floor ?: declared
}
