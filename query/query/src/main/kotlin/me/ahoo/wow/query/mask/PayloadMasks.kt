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

package me.ahoo.wow.query.mask

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.named
import me.ahoo.wow.spi.read.CodecConformingMasks
import me.ahoo.wow.spi.read.StateMasks
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The response masks of the payloads a state read and the `events` model return outside a snapshot query:
 * an aggregate's [state] and an event's [body], masked by the `x-wow-sensitive` and `x-wow-mask`
 * keywords of their schemas in [manifest]'s `$defs`, as a snapshot query masks its records ([SchemaMasker]): every
 * sensitive value, whatever its level, is replaced by its mask for every caller. A payload that declares nothing
 * sensitive is returned as it is.
 *
 * **What the node finds no schema for is masked whole**: an event the Manifest does not know, by
 * its name or by a revision newer than the Manifest's ([EventManifest.revision][me.ahoo.wow.manifest.EventManifest]),
 * such as one a newer node wrote during a rolling upgrade, is answered with the body JSON `null`, never as it is: the
 * node cannot tell what in it is sensitive. An event or a state the node's own Manifest lists has its schema: a node
 * does not start on a fragment that names a schema it does not hold, or names one otherwise than `#/$defs/<key>` (its
 * `ManifestLoader` refuses one, as the build does). Of a Manifest built otherwise, an event listed without its schema
 * declares nothing sensitive here, and is returned as it is. Wow's own events (`wow.lifecycle.*`, `wow.schedule.*`) are known to every node, whatever the
 * Manifest lists.
 *
 * Each schema is compiled once, on first use; [strategies] resolves the custom mask strategies, and one it does not
 * know fails the read of a state or an event rather than return the raw value; a scheduled command's schema that does
 * not compile, for this or any reason, masks the command whole instead (below). A read that reveals `DISPLAY` values
 * ([me.ahoo.wow.query.QueryCaller.revealsDisplay]) is masked by the schema's `CONFIDENTIAL` masks alone, compiled on
 * its first such read.
 *
 * **A read answers only what its schema describes** ([DeclaredOnly]): a property of a closed object that the schema
 * does not declare is removed from a state, from the body of an event the Manifest knows at its revision, and from a
 * scheduled command, such as one a newer node's version added, which could be sensitive there; and a value of another
 * JSON kind than its schema admits is left out (a property removed, an array's element `null`, a payload's root `null`).
 * An open object, a typed map's or a free one, keeps its properties, each held to its values' schema.
 *
 * They are the node's [StateMasks] too ([stateMaskOf], [eventMaskOf]): a writer that stores or publishes a state or an
 * event's body where a reader takes it as a read, the state view cache's sink or the transport sink, masks it by the
 * very masks a read applies, what the schema does not describe left out as a read leaves it (#7827). The node's own
 * serialisation is not trusted to be what its schema describes: wherever Wow's JSON writes a value otherwise than the
 * generated schema says (a value class over a class, a `@JsonValue` member, a value held as an interface), a writer that
 * kept it would publish and cache a value no read answers, a `CONFIDENTIAL` one among them. A writer's mask is not null
 * wherever the schema describes a structure, so such a state is parsed and walked before it is written; it answers null
 * for a payload it changed nothing of, one it left nothing out of whose schema masks no value, so the writer writes the
 * codec's text as it is, its bytes kept ([StateMasks]). What a mask
 * leaves out is told once per schema and path ([Drops]), a writer's undeclared names too. An event is found by its name
 * once, then by the name it was asked by.
 *
 * A schedule's event, `wow.schedule.ScheduleSet`, holds the body of the command it will send: that `command` is masked
 * as a body of its command type (`commandType`, `context.aggregate.Command`) is, by its schema in [manifest] or, for a
 * command of another context, in one of [peers], the contracts of the contexts the node sends commands to: the first
 * that names the type and holds its schema in its `$defs`. A `DISPLAY` reveal covers only the revealing context's own
 * commands (from [manifest] with the same context): a command of another context keeps its `DISPLAY` masks on both
 * reads and published streams. A command whose type none of them names with its schema (a
 * contract may list a command without its definition), or that names no type, or that is not an object, is masked
 * whole, `null`, as an event the Manifest does not know is: the node cannot tell what in it is sensitive. So is one
 * whose schema the first of them that names the type holds and the node cannot compile (a removal below a union, a
 * recursive type that holds a write-only value; one WARN line names the type), whatever a later one names it by. So is a
 * command of Wow's own types (`wow.schedule.SetSchedule`, `wow.lifecycle.*`), which no Manifest names as a
 * `context.aggregate.Command`, and a command it holds with it: matched, such a type's free `command` would answer the
 * command inside it as stored. A command is answered with what its schema declares, whether or not the schema masks
 * anything: a property of a closed object that the schema does not declare is left out. A writer's mask does the same,
 * as a read does: the command is the serialisation of whichever node scheduled it, of a type with no revision, so a
 * node of an older version publishes one a newer node scheduled without the properties its own schema does not
 * declare, a `@Sensitive` one among them.
 *
 * [NONE] masks nothing, not even what it knows no schema for ([masksUnknown] false): it is for a read that is not
 * masked at all.
 */
@InternalWowApi
class PayloadMasks(
    private val manifest: Manifest,
    strategies: MaskStrategyResolver = MaskStrategyResolver.NONE,
    peers: List<Manifest> = emptyList(),
    private val masksUnknown: Boolean = true,
) : StateMasks, CodecConformingMasks {
    /** The application's strategies, a failure of theirs named after them ([named]). */
    private val strategies: MaskStrategyResolver = strategies.named()

    /** The node's Manifest, then its peers': where a scheduled command's schema is found, by [MaskKey.source]. */
    private val manifests: List<Manifest> = listOf(manifest) + peers

    private val maskers = ConcurrentHashMap<MaskKey, Optional<SchemaMasker>>()

    /** Each schema compiled as a snapshot's `state` is ([declared]), by where it is; empty when its Manifest has none. */
    private val schemas = ConcurrentHashMap<SchemaKey, Optional<QueryModelSchema>>()

    /** The schema of each scheduled command type, by its name; empty when no Manifest names it. */
    private val commandSchemas = ConcurrentHashMap<String, Optional<CommandSchema>>()

    /** The schema of each event by the type and the name it was asked by; empty when the Manifest has none. */
    private val eventSchemas = ConcurrentHashMap<EventKey, Optional<EventSchema>>()

    /**
     * [state], a state of [type], masked in place where it can be; the masked value. With [revealsDisplay], its
     * `DISPLAY` values are left raw.
     */
    @JvmOverloads
    fun state(type: AggregateType, state: JsonNode, revealsDisplay: Boolean = false): JsonNode {
        val aggregate = aggregate(type) ?: return state
        return mask(MaskKey(type.context, aggregate.state.schema, revealsDisplay), state)
    }

    /**
     * Compiles the masks of each payload [manifest] names, a state and each event's body, a read's and a writer's, with
     * the application's mask strategies, and keeps them (#7725). Every host calls it as the node starts, reads on or
     * off: of what a start compiles (the floor, `ManifestLoader`, what the fragment alone decides; every host, this;
     * a host with reads on, its query gateways' models, [me.ahoo.wow.query.engine.QueryEngine.requireModels]), this is
     * what the floor, taking every strategy as registered, cannot see (a strategy no resolver supplies). A refusal fails
     * the start, an [IllegalStateException] listing each, naming the aggregate, the payload, its schema and the read
     * side's reason, which names the place; a failure that is no refusal (a resolver that throws) fails it as itself,
     * the refusals met beside it listed ([StartRefusals]). Still met after the start: a stored value a mask cannot walk,
     * at its read.
     */
    @Suppress("TooGenericExceptionCaught") // Each failure is asked whether it is a refusal; any other is thrown again.
    fun requireCompiled() {
        val refusals = StartRefusals("The read side refuses payloads of the node's Manifest:")
        manifest.contexts.forEach { context ->
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                listOf("the state of $owner" to aggregate.state.schema) +
                    aggregate.events.map { "the body of event ${it.name} of $owner" to it.schema }
            }.forEach { (payload, schema) ->
                try {
                    masker(MaskKey(context.name, schema))
                    masker(MaskKey(context.name, schema, writer = true))
                } catch (failure: RuntimeException) {
                    refusals.failed("$payload, $schema", failure)
                }
            }
        }
        refusals.complete()
    }

    override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?)? {
        val aggregate = aggregate(type) ?: return null
        return maskOf(MaskKey(type.context, aggregate.state.schema, revealsDisplay, writer = true))
    }

    override fun stateConforms(
        type: AggregateType,
        revealsDisplay: Boolean,
        stateType: Class<*>,
        mapper: JsonMapper,
    ): Boolean {
        val aggregate = aggregate(type) ?: return true
        val masker = masker(MaskKey(type.context, aggregate.state.schema, revealsDisplay, writer = true)) ?: return true
        return masker.conforms(stateType, mapper)
    }

    /** The masked fields of a state of [type], by their paths within the state: those [state] masks it at. */
    internal fun stateFields(type: AggregateType): MaskedPaths {
        val aggregate = aggregate(type) ?: return MaskedPaths.NONE
        return fieldsOf(SchemaKey(type.context, aggregate.state.schema))
    }

    /**
     * The masked fields of the bodies of [type]'s events, each event's the Manifest lists, by their paths within a
     * body: those [event] masks them at.
     */
    internal fun eventFields(type: AggregateType): MaskedPaths =
        aggregate(type)?.events.orEmpty().fold(MaskedPaths.NONE) { fields, event ->
            fields + fieldsOf(SchemaKey(type.context, event.schema))
        }

    /**
     * The masked fields of what [body], the body of an event of [type] named [name], holds beside the event's own
     * properties, by their paths within the body: a schedule's command (`command.<path>`), by its command type's
     * schema, as [event] and [eventMaskOf] mask it. A command of another context never reveals `DISPLAY` values under
     * [type]'s reveal, so its `display` list is empty. None for any other event, nor for a command masked whole (one
     * whose schema the node does not hold, or of Wow's own types): nothing of it is answered, so the audit lists none
     * of its fields.
     */
    internal fun heldFields(type: AggregateType, name: String, body: JsonNode): MaskedPaths {
        if (name != Schedules.SCHEDULE_SET) return MaskedPaths.NONE
        val schema = body.get(COMMAND_TYPE)?.takeIf { it.isString }?.stringValue()?.let(::commandSchema)
        if (schema == null || body.get(COMMAND)?.isObject != true) return MaskedPaths.NONE
        val fields = fieldsOf(SchemaKey(schema.context, schema.ref, schema.source))
        val scoped = if (schema.ownOf(type.context)) fields else MaskedPaths(fields.masked, emptyList())
        return scoped.under(COMMAND)
    }

    /** The masked fields of [key]'s schema, by their paths within the payload it describes. */
    private fun fieldsOf(key: SchemaKey): MaskedPaths {
        val schema = schema(key) ?: return MaskedPaths.NONE
        return MaskedPaths(schema.maskedFields.map(::withinPayload), schema.displayFields.map(::withinPayload))
    }

    private fun withinPayload(path: String): String =
        if (path == PAYLOAD.path) "" else path.removePrefix("${PAYLOAD.path}.")

    /**
     * [body], the body of [type]'s event named [name] stored at [revision], masked in place where it can be; `null`
     * when the Manifest does not know the event at that revision. [name] is the event's name in the log
     * (`<context>.<aggregate>.<Name>`) or the Manifest's, or one of its aliases. With [revealsDisplay], its `DISPLAY`
     * values are left raw.
     */
    @JvmOverloads
    fun event(
        type: AggregateType,
        name: String,
        revision: Int,
        body: JsonNode,
        revealsDisplay: Boolean = false,
    ): JsonNode {
        if (name == Schedules.SCHEDULE_SET) {
            return scheduled(type.context, body, revealsDisplay)
        }
        if (name in FRAMEWORK_EVENTS) {
            return body
        }
        val schema = eventSchema(type, name)?.takeIf { revision <= it.revision } ?: return unknown(body)
        return mask(MaskKey(type.context, schema.ref, revealsDisplay), body)
    }

    /**
     * The mask of the body of [type]'s event named [event], at its current revision, as [event] masks it: one that
     * masks the body whole when the Manifest does not know the event; null when its schema masks and leaves out
     * nothing. A schedule's event is masked as a read masks it, its command answering only what its command type's
     * schema describes.
     */
    override fun eventMaskOf(type: AggregateType, event: String, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?)? {
        if (event == Schedules.SCHEDULE_SET) {
            return { body -> scheduledWritten(type.context, body, revealsDisplay) }
        }
        if (event in FRAMEWORK_EVENTS) {
            return null
        }
        val schema = eventSchema(type, event) ?: return if (masksUnknown) WHOLE else null
        return maskOf(MaskKey(type.context, schema.ref, revealsDisplay, writer = true))
    }

    override fun eventConforms(
        type: AggregateType,
        event: String,
        revealsDisplay: Boolean,
        eventType: Class<*>,
        mapper: JsonMapper,
    ): Boolean {
        if (event == Schedules.SCHEDULE_SET) return false
        if (event in FRAMEWORK_EVENTS) return true
        val schema = eventSchema(type, event) ?: return !masksUnknown
        val masker = masker(MaskKey(type.context, schema.ref, revealsDisplay, writer = true)) ?: return true
        return masker.conforms(eventType, mapper)
    }

    /**
     * [body], a schedule's event of [context], with the command it holds masked as a body of its command type,
     * answering only what that schema describes; masked in place. A reveal covers only [context]'s own commands. A read
     * and a writer alike ([scheduledWritten]): the command is another node's serialisation.
     */
    private fun scheduled(context: String, body: JsonNode, revealsDisplay: Boolean): JsonNode {
        val event = body as? ObjectNode ?: return unknown(body)
        val command = event.get(COMMAND) ?: return event
        val schema = commandSchemaOf(event)
        if (schema == null || !command.isObject) {
            event.set(COMMAND, unknown(command))
            return event
        }
        val reveals = revealsDisplay && schema.ownOf(context)
        event.set(COMMAND, mask(MaskKey(schema.context, schema.ref, reveals, schema.source), command))
        return event
    }

    /** [body] masked as [scheduled] masks it, for a writer: null when that changed nothing ([written]). */
    private fun scheduledWritten(context: String, body: JsonNode, revealsDisplay: Boolean): JsonNode? {
        val event = body as? ObjectNode ?: return WHOLE(body)
        val command = event.get(COMMAND) ?: return null
        val schema = commandSchemaOf(event)
        if (schema == null || !command.isObject) {
            if (!masksUnknown) return null
            event.set(COMMAND, WHOLE(command))
            return event
        }
        val reveals = revealsDisplay && schema.ownOf(context)
        val masker = masker(MaskKey(schema.context, schema.ref, reveals, schema.source, writer = true))
        event.set(COMMAND, written(masker ?: return null, command) ?: return null)
        return event
    }

    /** The schema of the command a schedule's [event] holds, by its command type; null when the node holds none. */
    private fun commandSchemaOf(event: ObjectNode): CommandSchema? =
        event.get(COMMAND_TYPE)?.takeIf { it.isString }?.stringValue()?.let(::commandSchema)

    /** [payload] masked whole, as what the node finds no schema for is; as it is for [NONE]. */
    private fun unknown(payload: JsonNode): JsonNode = if (masksUnknown) WHOLE(payload) else payload

    /**
     * The schema of the command type named [name] (`context.aggregate.Command`, or a former name), in the first
     * Manifest that has its aggregate, names the command and holds its schema; null when none does. That first schema
     * decides: null too when the read side cannot compile it ([compiles]), whatever a later Manifest names the type by.
     */
    private fun commandSchema(name: String): CommandSchema? = commandSchemas.computeIfAbsent(name) {
        Optional.ofNullable(
            manifests.withIndex().firstNotNullOfOrNull { (source, candidate) ->
                candidate.contexts.firstNotNullOfOrNull { context ->
                    context.aggregates.firstNotNullOfOrNull { aggregate ->
                        val local = name.removePrefix("${context.name}.${aggregate.name}.")
                        aggregate.commands.firstOrNull { command ->
                            local != name && (command.name == local || local in command.aliases) ||
                                name in command.aliases
                        }?.takeIf { holds(candidate, it.schema) }
                            ?.let { CommandSchema(context.name, it.schema, source) }
                    }
                }
            }?.takeIf { compiles(name, it) },
        )
    }.orElse(null)

    /** Whether [manifest] holds the schema [ref] names: a reference into its `$defs` whose key is there. */
    private fun holds(manifest: Manifest, ref: String): Boolean =
        Manifest.isSchemaRef(ref) && Manifest.schemaKey(ref) in manifest.schemas

    /**
     * The mask of [key]'s schema, its masker compiled now: null when it masks and leaves out nothing. A writer's is a
     * read's: it removes the write-only properties (#7711) and leaves out what the schema does not describe (#7827). It
     * answers null for a payload it changed nothing of ([written]).
     */
    private fun maskOf(key: MaskKey): ((JsonNode) -> JsonNode?)? {
        val masker = masker(key) ?: return null
        return { payload -> written(masker, payload) }
    }

    /**
     * [payload] masked by [masker] in place for a writer: null when that changed nothing, so the writer writes the
     * payload as it was given, its text kept ([StateMasks]); the masked payload, `null` for a root of another kind.
     */
    private fun written(masker: SchemaMasker, payload: JsonNode): JsonNode? {
        val record = JsonNodeFactory.instance.objectNode().set(PAYLOAD.path, payload)
        return if (masker.changes(record)) record.get(PAYLOAD.path) else null
    }

    /**
     * Whether the read side compiles the command schema [schema] as it masks a command by it: a schema with a removal
     * below a union fails (its model refuses it, [DeclaredOnly.requireDecided]), and so does one it refuses for any
     * other reason (a recursive type that holds a write-only value, a name no query path takes, a mask it cannot
     * resolve). A scheduled command of one it does not compile is answered null where it is read and published, as one
     * the node has no schema of, rather than its read failing at its schema (#7711): the schedule keeps it in the log
     * and fires it, and a schedule holds no write-only value but null (#7596). A stored command of a schema it compiles
     * whose mask cannot walk it (a container of another kind than the schema's) still fails the read. One WARN line
     * says so, once for each name [name] the type is asked by (the answer is kept by it: the stored command type, and a
     * former name its own entry), naming it, its schema and why, and no value.
     */
    @Suppress("TooGenericExceptionCaught") // Any failure to compile it is the same answer: the command masked whole.
    private fun compiles(name: String, schema: CommandSchema): Boolean = try {
        schema(SchemaKey(schema.context, schema.ref, schema.source)) != null
    } catch (error: RuntimeException) {
        log.warn {
            "Scheduled commands of $name are answered null where they are read and published: its schema " +
                "${schema.ref} does not compile: ${error.message}"
        }
        false
    }

    private fun eventSchema(type: AggregateType, name: String): EventSchema? =
        eventSchemas.computeIfAbsent(EventKey(type, name)) { key ->
            val local = key.name.removePrefix("${type.context}.${type.name}.")
            val event = aggregate(type)?.events?.firstOrNull { event ->
                event.name == local || key.name in event.aliases || local in event.aliases
            }
            Optional.ofNullable(event?.let { EventSchema(it.schema, it.revision) })
        }.orElse(null)

    private fun aggregate(type: AggregateType): AggregateManifest? =
        manifest.contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }

    private fun masker(key: MaskKey): SchemaMasker? =
        maskers.computeIfAbsent(key) { Optional.ofNullable(compile(it)) }.orElse(null)

    private fun mask(key: MaskKey, payload: JsonNode): JsonNode {
        val masker = masker(key) ?: return payload
        return mask(masker, payload)
    }

    /** [payload] masked by [masker]; `null` when its root is of another JSON kind than its schema admits. */
    private fun mask(masker: SchemaMasker, payload: JsonNode): JsonNode {
        val record = JsonNodeFactory.instance.objectNode().set(PAYLOAD.path, payload)
        return masker.mask(record).get(PAYLOAD.path)
    }

    /**
     * The masker of [key]'s schema ([schema]); null when it masks and leaves out nothing. What it leaves out is told
     * naming the schema ([Drops]).
     */
    private fun compile(key: MaskKey): SchemaMasker? {
        val schema = schema(SchemaKey(key.context, key.schema, key.source)) ?: return null
        val subject = "the payload of ${key.schema} in ${key.context}" + if (key.source > 0) ", a peer's contract" else ""
        return SchemaMasker.create(schema, key.revealsDisplay, Drops(subject, key.writer, within = PAYLOAD.path))
    }

    private fun schema(key: SchemaKey): QueryModelSchema? =
        schemas.computeIfAbsent(key) { Optional.ofNullable(declared(it)) }.orElse(null)

    /**
     * [key]'s schema declared as a snapshot's `state` is, whatever the payload, by the read side's one compile of a
     * payload ([PayloadSchemaCompiler.compile]), which the node's start asks of its own states and events too; null
     * when its Manifest has none.
     */
    private fun declared(key: SchemaKey): QueryModelSchema? {
        val source = manifests[key.source]
        if (!holds(source, key.schema)) return null
        return PayloadSchemaCompiler.compile(source.schemas, key.context, key.schema, strategies)
    }

    /**
     * A schema to mask by: [schema] of [context], in the Manifest [source] of [manifests] (the node's own: 0), for a
     * read or a [writer]: both answer only what it describes, and a writer's tells of the undeclared names it leaves out.
     */
    private data class MaskKey(
        val context: String,
        val schema: String,
        val revealsDisplay: Boolean = false,
        val source: Int = 0,
        val writer: Boolean = false,
    )

    /** A schema to compile: [schema] of [context], in the Manifest [source] of [manifests] (the node's own: 0). */
    private data class SchemaKey(val context: String, val schema: String, val source: Int = 0)

    /** A command type's schema [ref] in [context], declared by the Manifest [source] of [manifests]. */
    private data class CommandSchema(val context: String, val ref: String, val source: Int) {
        /** Whether this command belongs to the revealing [revealingContext] itself (in this node's own Manifest). */
        fun ownOf(revealingContext: String): Boolean = source == 0 && context == revealingContext
    }

    private data class EventKey(val type: AggregateType, val name: String)

    /** An event's schema [ref] and the [revision] the Manifest knows it at. */
    private data class EventSchema(val ref: String, val revision: Int)

    @InternalWowApi
    companion object {
        private val log = KotlinLogging.logger(PayloadMasks::class.java.name)

        /** Masks nothing, not even what it knows no schema for. */
        @JvmField
        val NONE: PayloadMasks = PayloadMasks(Manifest(), masksUnknown = false)

        /** The events of Wow's own aggregates and lifecycle, which every node knows, beside the schedule's. */
        private val FRAMEWORK_EVENTS: Set<String> =
            (Lifecycle.EVENTS.keys + Schedules.EVENTS.keys + ScheduleJobs.EVENTS.keys) - Schedules.SCHEDULE_SET

        /** What the node finds no schema for, masked whole: `null`, whatever it was. */
        private val WHOLE: (JsonNode) -> JsonNode = { JsonNodeFactory.instance.nullNode() }

        private const val COMMAND = "command"
        private const val COMMAND_TYPE = "commandType"
        private val PAYLOAD = PayloadSchemaCompiler.PAYLOAD
    }
}
