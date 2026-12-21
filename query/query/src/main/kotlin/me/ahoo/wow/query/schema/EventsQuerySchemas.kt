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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.index.QueryIndexDeclaration
import me.ahoo.wow.spi.json.query.EventFields
import me.ahoo.wow.spi.json.query.EventStreamFields
import java.util.concurrent.ConcurrentHashMap

/**
 * The query schema of each aggregate's `events` model as the Manifest states it: the source of the
 * `events` array's declaration and the [EventsQueryModelProfile] of each aggregate type.
 *
 * `events[]` is a union discriminated by `name`: one variant per event of the aggregate (its
 * [variant][QueryFieldDeclaration.variant] the event's name, `<context>.<aggregate>.<Name>`), `{name, revision, body}`
 * with `name` that one name and `body` the event's schema in `$defs`, its `x-wow-*` keywords included, plus the system
 * events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled`, whose bodies are objects of no declared property,
 * as is the body of an event whose schema `$defs` lacks. An aggregate the Manifest does not hold has one variant of any
 * name and a body of unknown shape. The stream's system fields come from the
 * profile.
 *
 * **Revision-stable body fields.** A pushed-down condition reads the body as the log stores it, at the revision it was
 * committed at, while a record shows it upgraded to the current revision. A body path is stable when
 * every event that declares it is at revision 1: no upgrader ever ran, so the stored body is the body read. A body path
 * an event past revision 1 declares keeps no capability: [adapter] takes it from every path such an event declares by its
 * names, and [QueryModelSchema.field] from one it reaches another way, through a map or below a free object, as
 * [EventBodyDeclarations.upgraded] says. Filters, presence included (an upgrade adds and
 * drops fields), sorts and aggregations on it are rejected (`UNSUPPORTED_CAPABILITY`). The body itself, which every
 * stored event has at any revision, keeps `PRESENCE` alone, undescribed bodies included.
 *
 * Custom mask strategies (`x-wow-mask.strategy`) are resolved through [strategies].
 */
@InternalWowApi
class EventsQuerySchemas(
    private val manifest: Manifest,
    private val strategies: MaskStrategyResolver = MaskStrategyResolver.NONE,
) : QuerySchemaSource {
    override val priority: Int = QuerySchemaSourcePriority.MANIFEST

    private val declarations = ConcurrentHashMap<AggregateType, List<QuerySchemaDeclaration>>()
    private val profiles = ConcurrentHashMap<AggregateType, EventsQueryModelProfile>()

    override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> {
        if (context.model != QueryModel.EVENTS) return emptyList()
        return declarations.computeIfAbsent(context.aggregateType, ::declare)
    }

    /** The profile of [type]'s events: its events' stored names, its retired names and its events' revisions. */
    fun profile(type: AggregateType): EventsQueryModelProfile = profiles.computeIfAbsent(type) {
        val aggregate = manifest.aggregate(type) ?: return@computeIfAbsent EventsQueryModelProfile.DEFAULT
        EventsQueryModelProfile(
            storedNames = aggregate.events.associate { event ->
                val name = type.eventName(event.name)
                name to (setOf(name) + event.aliases.flatMap { listOf(it, type.eventName(it)) })
            },
            retired = aggregate.retired.flatMapTo(linkedSetOf()) { listOf(it, type.eventName(it)) },
            revisions = aggregate.events.associate { type.eventName(it.name) to it.revision },
        )
    }

    /**
     * [storage] of [type]'s events with the revision rule (see the class): a body path an upgraded event declares
     * keeps no capability.
     */
    fun adapter(type: AggregateType, storage: QueryStorageAdapter): QueryStorageAdapter =
        RevisionStableAdapter(storage, profile(type))

    /**
     * The declaration of [type]'s `events` and of its declared access attributes ([accessDeclaration]), compiled once,
     * with the indexes the host plans on its log: each access attribute's, the built-in owner and space among them.
     */
    fun declare(type: AggregateType): List<QuerySchemaDeclaration> {
        val aggregate = manifest.aggregate(type)
        val reader = ManifestSchemaReader(manifest.defs, type.context, strategies, ManifestQueryFacts.EVENTS)
        val variants = aggregate?.events.orEmpty().map { event ->
            val schema = event.schema.takeIf { Manifest.schemaKey(it) in manifest.defs }?.let { mapOf(REF to it) }
            type.eventName(event.name) to variant(type.eventName(event.name), schema ?: UNDESCRIBED)
        } + SYSTEM_EVENTS.map { it to variant(it, UNDESCRIBED) }
        val field = QueryField(EventStreamFields.EVENTS)
        // Each event's body is masked by its own event's schema: its variants may mask one path by different rules.
        val events = if (aggregate == null) {
            reader.declaration(mapOf("type" to "array", "items" to variant(null, null)), field)
        } else {
            reader.variants(variants.map { it.second }, field)
        }
        val names = variants.map { it.first }
        val structure = events.copy(
            nullable = DeclarationValue.Unset,
            required = DeclarationValue.Unset,
            items = DeclarationValue.Set(events.items.valueOr(null)?.withVariants(names)),
        )
        val indexes = QueryIndexDeclaration.accessOf(manifest, type.context, type.name) +
            QueryIndexDeclaration.BUILT_IN_ACCESS
        return listOfNotNull(
            QuerySchemaDeclaration(mapOf(field to structure), indexes),
            aggregate?.let { accessDeclaration(it.access, EventStreamFields.ACCESS) },
        )
    }

    /** Each alternative of this union marked as the variant of its name, in [names]' order. */
    private fun QueryFieldDeclaration.withVariants(names: List<String>): QueryFieldDeclaration {
        val branches = alternatives.valueOr(emptyList())
        if (branches.isEmpty()) {
            return if (names.size == 1) {
                copy(
                    variant = DeclarationValue.Set(names.single())
                )
            } else {
                this
            }
        }
        return copy(
            alternatives = DeclarationValue.Set(
                branches.mapIndexed { index, branch ->
                    names.getOrNull(index)?.let { branch.copy(variant = DeclarationValue.Set(it)) } ?: branch
                },
            ),
        )
    }

    private fun Manifest.aggregate(type: AggregateType): AggregateManifest? =
        contexts.firstOrNull { it.name == type.context }?.aggregates?.firstOrNull { it.name == type.name }

    /** Strips the capabilities of the body paths of the upgraded events (see the class); a record still shows them. */
    private class RevisionStableAdapter(
        private val storage: QueryStorageAdapter,
        private val profile: EventsQueryModelProfile,
    ) : QueryStorageAdapter {
        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
            stable(storage.facts(logicalSchema), logicalSchema)

        private fun stable(facts: QueryStorageFacts, logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            val unstable = unstableBodyPaths(logicalSchema)
            return QueryStorageFacts(
                bindings = facts.bindings.mapValues { (path, bindings) ->
                    if (!path.isBodyPath() || path.bodyNames() !in unstable) {
                        bindings
                    } else {
                        // The body itself, not a key of one that is a map.
                        val itself = path.segments.size == BODY_DEPTH
                        QueryValueBindings(
                            bindings.bindings.filterKeys { itself && it == QueryCapability.PRESENCE },
                            bindings.projectionPath,
                            bindings.responsePath,
                        )
                    }
                },
                capabilities = facts.capabilities,
                fullProjectionAvailable = facts.fullProjectionAvailable,
                approximateMetrics = facts.approximateMetrics,
                storage = facts.storage,
                provisional = facts.provisional,
            )
        }

        /**
         * The body paths, as their property names below `body`, of every variant whose event is past revision 1, or
         * whose body is not described (a system event's, or any event's of an aggregate the Manifest does not hold).
         */
        private fun unstableBodyPaths(logicalSchema: LogicalQuerySchema): Set<List<String>> {
            val items = logicalSchema.root.properties[EventStreamFields.EVENTS]?.items ?: return emptySet()
            val variants = items.alternativesOrSelf().filter { it.kind == QueryValueKind.OBJECT }
            return buildSet {
                variants.filter { variant ->
                    val revision = variant.variant?.let(profile.revisions::get)
                    revision == null || revision > 1
                }.forEach { variant ->
                    variant.properties[EventFields.BODY]?.let { body -> collect(body, emptyList(), this) }
                }
            }
        }

        private fun collect(value: QueryValueSchema, names: List<String>, into: MutableSet<List<String>>) {
            into += names
            value.properties.forEach { (name, child) -> collect(child, names + name, into) }
            value.items?.let { collect(it, names, into) }
            value.additionalProperties?.let { collect(it, names, into) }
            value.alternatives.forEach { collect(it, names, into) }
        }

        private fun QueryPathTemplate.isBodyPath(): Boolean = segments.size >= BODY_DEPTH &&
            segments[0] == QueryPathSegment.Property(EventStreamFields.EVENTS) &&
            segments[1] == QueryPathSegment.Item &&
            segments[2] == QueryPathSegment.Property(EventFields.BODY)

        private fun QueryPathTemplate.bodyNames(): List<String> =
            segments.drop(BODY_DEPTH).filterIsInstance<QueryPathSegment.Property>().map { it.name }
    }

    private companion object {
        const val REF = "\$ref"
        const val BODY_DEPTH = 3

        /**
         * The body of an event whose schema the Manifest does not carry: an object of no declared property, so a body
         * path of the other events stays theirs alone (an unknown value would take every capability from it).
         */
        val UNDESCRIBED: Map<String, Any?> = mapOf("type" to "object")

        /** The system events a commit may hold besides the aggregate's own. */
        val SYSTEM_EVENTS = listOf(Schedules.SCHEDULE_SET, Schedules.SCHEDULE_CANCELLED)

        /** The log's name of [name], an event of this aggregate type: `<context>.<aggregate>.<Name>`. */
        fun AggregateType.eventName(name: String): String = if ('.' in name) name else "$context.${this.name}.$name"

        /** One variant of `events[]`: [name] (any, when null) and the body [schema] (undescribed, when null). */
        fun variant(name: String?, schema: Map<String, Any?>?): Map<String, Any?> = mapOf(
            "type" to "object",
            "required" to listOf(EventFields.NAME, EventFields.REVISION, EventFields.BODY),
            "properties" to linkedMapOf(
                EventFields.NAME to (
                    mapOf("type" to "string") + (name?.let { mapOf("enum" to listOf(it)) } ?: emptyMap())
                    ),
                EventFields.REVISION to mapOf("type" to "integer"),
                EventFields.BODY to (schema ?: emptyMap()),
            ),
        )
    }
}

/**
 * Which events of one aggregate declare each path of their bodies, as the variants of its `events[]` state them (the
 * variants [EventsQuerySchemas.adapter]'s revision rule reads too) and its profile names and revises them. A body path means that path in the events that declare it, at a revision this node knows:
 * admission reads a condition, a group or a metric on it only on the elements of those events
 * ([me.ahoo.wow.query.resolve.QueryResolver.storedEvents]), never on the stored body of an event the Manifest does not
 * know, of one at a newer revision, or of an older revision of an event that no longer declares the path.
 *
 * Built once per compiled schema ([QueryModelSchema.eventBodies]); each path's events are found on its first use.
 */
internal class EventBodyDeclarations private constructor(
    /** The model's `events` array, the element scope whose body paths these are. */
    val events: QueryField<*>,
    private val variants: List<Variant>,
) {
    /** One event of the aggregate: the names the log stores it under, its current revision and its body's schema. */
    private class Variant(val storedNames: Set<String>, val revision: Int, val body: QueryValueSchema)

    private val declaring = ConcurrentHashMap<QueryPathTemplate, Map<Int, Set<String>>>()

    /**
     * The events that declare [path], a path below `body` (`owner`, `address.city`, a map's key): the names they are
     * stored under, by the revision each is at now, in revision order; empty when none does. An event declares a
     * path its body's schema reaches, or reaches a value of unknown shape or a free object on the way to (a value it
     * declares open, whose reads answer what it holds as stored, #10159): a free object (`{"type": "object"}`, an
     * `ObjectNode`) declares every path below it. A system event's body and one the Manifest does not describe, a free
     * object at the body's root, declare none, nor does an event whose own schema is a free object or a union with a free
     * alternative at its root, nor the variant of any name of an aggregate the Manifest does not hold.
     */
    fun declaring(path: QueryPathTemplate): Map<Int, Set<String>> {
        if (declaring.size >= MAX_CACHED_PATHS) declaring.clear()
        return declaring.computeIfAbsent(path) {
            variants.filter { it.body.lookup(path).isNotEmpty() || it.body.passesFreeObject(path) }
                .groupBy(Variant::revision) { it.storedNames }
                .mapValues { (_, names) -> names.flatMapTo(linkedSetOf()) { it } }
                .toSortedMap()
        }
    }

    /**
     * Whether [field] is a body path that an event past revision 1 declares ([declaring]): a condition on it would read
     * that event's bodies as they were stored, not upgraded.
     */
    fun upgraded(field: QueryField<*>): Boolean = field.path.startsWith("${events.path}.${EventFields.BODY}.") &&
        declaring(QueryPathTemplate(field.toPathTemplate().segments.drop(BODY_SEGMENTS))).keys.any { it > 1 }

    internal companion object {
        /** A map's keys make the paths of a body unbounded: past this many, the found ones are found again. */
        const val MAX_CACHED_PATHS = 1024

        /** The names of `events.body` before a path below it. */
        private const val BODY_SEGMENTS = 2

        /**
         * Whether [path], below this body, passes a free object below the body's root: an object of no property, no
         * dynamic one and no closed names, which may hold any name a read then shows.
         */
        private fun QueryValueSchema.passesFreeObject(path: QueryPathTemplate): Boolean {
            fun visit(value: QueryValueSchema, offset: Int): Boolean {
                if (offset == path.segments.size) return false
                val segment = path.segments[offset]
                return when (value.kind) {
                    QueryValueKind.UNION -> value.alternatives.any { visit(it, offset) }
                    QueryValueKind.ARRAY -> visit(
                        checkNotNull(value.items),
                        if (segment == QueryPathSegment.Item) offset + 1 else offset,
                    )
                    QueryValueKind.OBJECT -> offset > 0 && value.isFreeObject && value.takes(segment) ||
                        value.childAt(segment)?.let { visit(it, offset + 1) } == true
                    else -> false
                }
            }
            return visit(this, 0)
        }

        /** Whether this object may hold [segment]: a name or a key, not an item, and no name it removes. */
        private fun QueryValueSchema.takes(segment: QueryPathSegment): Boolean = segment != QueryPathSegment.Item &&
            (segment as? QueryPathSegment.Property)?.name !in removedNames

        /** The value this object holds at [segment], as [lookup] reads it: its property, or else its dynamic one. */
        private fun QueryValueSchema.childAt(segment: QueryPathSegment): QueryValueSchema? = if (!takes(segment)) {
            null
        } else {
            (segment as? QueryPathSegment.Property)?.let { properties[it.name] } ?: additionalProperties
        }

        private val QueryValueSchema.isFreeObject: Boolean
            get() = properties.isEmpty() && unqueried.isEmpty() && additionalProperties == null && declaredNames == null

        /** The declarations of the events of [root], an `events` model's logical root, as [profile] names them. */
        fun of(root: QueryValueSchema, profile: EventsQueryModelProfile): EventBodyDeclarations = EventBodyDeclarations(
            profile.eventsField,
            // Every variant of an event is an object of a name; the one of any name, and the system events', have no
            // revision of the aggregate's.
            listOfNotNull(root.properties[EventStreamFields.EVENTS]?.items)
                .flatMap { it.alternativesOrSelf() }
                .mapNotNull { variant ->
                    val name = variant.variant ?: return@mapNotNull null
                    val revision = profile.revisions[name] ?: return@mapNotNull null
                    Variant(profile.storedNamesOf(name), revision, variant.properties.getValue(EventFields.BODY))
                },
        )
    }
}
