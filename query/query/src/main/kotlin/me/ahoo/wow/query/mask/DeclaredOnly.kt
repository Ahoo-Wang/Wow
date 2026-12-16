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

import com.fasterxml.jackson.annotation.JsonFormat
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import tools.jackson.core.JacksonException
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeType
import tools.jackson.databind.node.NullNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.PropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.ser.std.StdContainerSerializer
import java.lang.reflect.Modifier
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap

/**
 * The walk of a masked value that answers only what its schema describes, a read's and a writer's alike (#7827): it
 * removes, in place, each property of a closed object ([QueryValueSchema.declaredNames]) that its schema does not
 * declare, such as one a newer node's state holds and this node's schema does not know, or one Wow's JSON writes where
 * the generated schema says otherwise; either could be sensitive. An open object, a typed map's or a free one, keeps
 * every property, its values walked by their schema. A property is walked by its schema whatever its name, one no query
 * path takes (`名字`, `a.b`, [QueryValueSchema.unqueried]) as any other: the walk goes by the payload's schema, not by
 * what a query can name. A value of a union is walked by its alternatives together: an
 * object keeps every name one of them declares, and every property when one of them is open.
 *
 * **A value of another JSON kind than its schema admits is not answered** ([Shape.kinds]), below the model's payload
 * ([of]'s `payload`: a snapshot's `state`, which a state, an event's body and a scheduled command are compiled as): a
 * string where an object is declared, an object where a string is. Its kinds are those of its `type` (a list of them;
 * `integer` and `number` are one kind, a JSON number, which also admits the strings `NaN`, `Infinity` and `-Infinity`
 * Wow's JSON writes a `Double` that is no finite number as), of its `enum` or `const` values, of whatever a `$ref`
 * names, of any alternative of `anyOf` or `oneOf`; an array's elements and an object's values are each held to their own
 * schema.
 * A JSON `null` is admitted everywhere: it carries no value. A schema of no structure (no keywords, `x-wow-class` alone,
 * `additionalProperties: true`'s values, a recursive reference) admits any value, as JSON Schema reads it: the
 * generator writes one exactly where a type admits any value (`Any`, `JsonNode`), and a reader has nothing else to
 * hold it to. Such a value is left out where it stands: a property of an object (a map's entry too) is removed, as an
 * undeclared name is; an array's element is replaced by `null`, so that the array keeps its count and every other
 * element its position (a tuple's positions say what each holds); the payload's root is `null` in its record, a
 * snapshot's `state` as a payload [PayloadMasks] answers (as it answers what it knows no schema for). A walk says
 * whether it changed anything ([Walk.prune]), so a writer writes a payload it left nothing out of as its text. Where a mask the masker that follows
 * applies lies at or below the value, that masker checks its kind instead, against the same schema, and fails as it
 * always did ([SchemaMasker]): so a walk is compiled for the masker of a read that does or does not reveal `DISPLAY`
 * values (`revealsDisplay`), which applies the `CONFIDENTIAL` masks alone or every mask. A container the schema
 * removes a write-only name below, not empty and of another kind, fails as it always did too.
 *
 * Whether it prunes or not ([prunes]), it removes each property its schema marks write-only
 * ([QueryValueSchema.removedNames]) by its name, in a closed object or an open one, never an entry of a map beside it
 * (#7711): never answered nor published, whatever a stored payload holds. The events model's walk removes those alone:
 * each event's body in it is masked by its own event's schema ([PayloadMasks.event]).
 *
 * What it leaves out is told once per schema and path ([Told], [Drops]): a value of another kind, read or written,
 * and a writer's undeclared names. A read's undeclared names are what a rolling upgrade leaves, and are told of by no
 * line.
 *
 * **A removal below a union is undecided** ([requireDecided]): where the reader reads two or more alternatives that
 * are not null, a stored value does not say which it is, so no removal of a name below them is decided. The model of
 * such a schema is refused where it is compiled, before any value of it is answered: a node's own state or event at
 * its start, which asks the payload's compile of each ([PayloadSchemaCompiler], #7725), any other where the payload is
 * first read; a scheduled command of one is answered null. The
 * one union this walk takes with a removal below it is the events model's, whose variants are its aggregate's events
 * ([QueryValueSchema.variant]): each event's body is masked by its own event's schema
 * ([me.ahoo.wow.query.mask.PayloadMasks.event]), and this walk removes a name any variant removes, failing closed.
 *
 * Compiled once per schema ([of]): it descends only into what the schema describes, a value of no known structure left
 * alone, so a value with nothing to leave out is answered as the same nodes, nothing copied for it: one comparison of
 * its JSON kind for each value below the payload, and of the names of each closed object.
 */
internal class DeclaredOnly private constructor(
    private val root: Shape,
    private val prunes: Boolean,
    private val told: Told,
) {
    /** The walk of a masker, telling [drops] what it leaves out. */
    fun walk(drops: Drops): Walk = Walk(drops)

    /**
     * Whether every JSON value [mapper] can serialize from an instance of [payloadType] is guaranteed to pass this walk
     * unchanged (no write-only removal, no undeclared closed-object property, no rejected JSON kind). Fails closed on
     * any non-final type, custom/converting/value serializer, `@JsonAnyGetter`, `@JsonUnwrapped`, polymorphic type, or
     * recursive class.
     */
    @Suppress("ReturnCount")
    fun conforms(payloadType: Class<*>, mapper: JsonMapper): Boolean {
        if (root.removes || mapper.isEnabled(SerializationFeature.WRAP_ROOT_VALUE)) return false
        val payloadShape = root.members?.properties?.get(PayloadSchemaCompiler.PAYLOAD.path) ?: return false
        return try {
            val context = mapper._serializationContext()
            if (context.defaultNullValueSerializer.javaClass.name != NULL_SERIALIZER) return false
            CodecConformance(mapper, context).conforms(mapper.constructType(payloadType), payloadShape)
        } catch (_: JacksonException) {
            false
        }
    }

    /**
     * The paths of one schema a walk told of leaving something out at, each told once whichever walk of the schema
     * meets it first: a value of another kind ([kinds]), a writer's undeclared names ([names]).
     */
    internal class Told {
        val kinds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val names: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    /** [DeclaredOnly]'s walk, telling [drops] what it leaves out (see the class). */
    inner class Walk internal constructor(private val drops: Drops) {
        /** Whether [payloadType] serialized by [mapper] is guaranteed to pass this walk unchanged. */
        fun conforms(payloadType: Class<*>, mapper: JsonMapper): Boolean =
            this@DeclaredOnly.conforms(payloadType, mapper)

        /**
         * [node] with every property its schema marks write-only removed and, when it [prunes], every one its schema
         * does not declare and every value of another kind than its schema admits left out, in place: whether that
         * changed it.
         */
        fun prune(node: JsonNode): Boolean = visit(root, node) == CHANGED

        /**
         * Walks [node], a value of [shape]: [DROPPED] when its kind is one [shape] does not admit, for its holder to
         * leave it out; else [CHANGED] or [KEPT], whether the walk changed something below it.
         */
        private fun visit(shape: Shape, node: JsonNode): Int {
            if (!shape.admits(node)) {
                if (shape.removes && node.isContainer && !node.isEmpty) undeclaredContainer()
                if (told.kinds.add(shape.path)) drops.kind(shape.path)
                return DROPPED
            }
            val changed = when (node) {
                is ObjectNode -> shape.members?.let { members(it, node) } ?: undeclared(node, shape.items)
                is ArrayNode -> shape.items?.let { elements(it, node) } ?: undeclared(node, shape.members)
                else -> false
            }
            return if (changed) CHANGED else KEPT
        }

        /** [node]'s elements walked by [items], one of another kind answered `null` in its place: whether any changed. */
        private fun elements(items: Shape, node: ArrayNode): Boolean {
            var changed = false
            for (index in 0 until node.size()) {
                val visited = visit(items, node[index])
                if (visited == DROPPED) node.set(index, NullNode.instance)
                changed = changed || visited != KEPT
            }
            return changed
        }

        /** [node] walked by [members]: whether a name was removed or left out, or a value below changed. */
        private fun members(members: Members, node: ObjectNode): Boolean {
            var changed = false
            for (name in members.removed) changed = node.remove(name) != null || changed
            if (prunes) changed = declaredOnly(members, node) || changed
            val named = named(members, node)
            val others = members.values?.let { others(members, it, node) }
            return named || others == true || changed
        }

        /**
         * [node]'s properties [members] name, walked by their shapes, by [members]' names or, when it holds fewer, by its
         * own: whether any changed or was left out.
         */
        private fun named(members: Members, node: ObjectNode): Boolean {
            if (members.properties.size > node.size()) return held(members, node)
            var changed = false
            for ((name, shape) in members.properties) {
                val child = node.get(name) ?: continue
                changed = settle(node, name, shape, visit(shape, child)) || changed
            }
            return changed
        }

        /** [node]'s properties [members] name, walked by its own entries: whether any changed or was left out. */
        private fun held(members: Members, node: ObjectNode): Boolean {
            var changed = false
            var dropped: MutableList<String>? = null
            for ((name, child) in node.properties()) {
                val shape = members.properties[name] ?: continue
                val visited = visit(shape, child)
                if (visited == DROPPED) dropped = (dropped ?: mutableListOf()).apply { add(name) }
                changed = changed || visited == CHANGED
            }
            dropped?.forEach { settle(node, it, members.properties.getValue(it), DROPPED) }
            return changed || dropped != null
        }

        /** [node]'s properties [members] do not name, walked by [shape], the values': whether any changed or was left out. */
        private fun others(members: Members, shape: Shape, node: ObjectNode): Boolean {
            var changed = false
            var dropped: MutableList<String>? = null
            for ((name, child) in node.properties()) {
                if (name in members.named) continue
                val visited = visit(shape, child)
                if (visited == DROPPED) dropped = (dropped ?: mutableListOf()).apply { add(name) }
                changed = changed || visited == CHANGED
            }
            dropped?.forEach(node::remove)
            return changed || dropped != null
        }

        /**
         * [node]'s property [name] of [shape] as its walk [visited] it: left out when of another kind, removed or, the
         * payload's own, `null`; whether it changed.
         */
        private fun settle(node: ObjectNode, name: String, shape: Shape, visited: Int): Boolean {
            if (visited == DROPPED) {
                if (shape.nulled) node.set(name, NullNode.instance) else node.remove(name)
            }
            return visited != KEPT
        }

        /**
         * [node] without the properties [members] do not declare when they close it, a writer's told once: whether it
         * held one.
         */
        private fun declaredOnly(members: Members, node: ObjectNode): Boolean {
            val names = members.declared ?: return false
            if (node.propertyNames().none { it !in names }) return false
            node.retain(names)
            if (drops.writer && told.names.add(members.path)) drops.undeclared(members.path)
            return true
        }

        /**
         * A stored container, not empty, of another kind than an object or an array position's, where the schema
         * removes a name at or below [other]: the read fails, as a masked path's does ([SchemaMasker]), since a
         * write-only value may be in it (#7711). No removal lies below a union, so a position is one kind. Changes
         * nothing.
         */
        private fun undeclared(node: JsonNode, other: Any?): Boolean {
            val removes = (other as? Shape)?.removes ?: (other as? Members)?.removes
            if (removes == true && !node.isEmpty) undeclaredContainer()
            return false
        }

        private fun undeclaredContainer(): Nothing =
            throw QueryExecutionException("Masked response has an undeclared container shape.")
    }

    /**
     * What a value's schema at [path] says: the JSON [kinds] it admits, checked here (null: any, or one the masker
     * checks, a mask it applies lying at or below: [masked]), and the closed objects and write-only names it may hold,
     * as an object ([members]) and as an array ([items]).
     */
    private class Shape(
        val path: String,
        kinds: Set<JsonNodeType>?,
        val masked: Boolean,
        val members: Members?,
        val items: Shape?,
        /** Whether a value of another kind is answered `null` where it stands, the payload's own, not removed. */
        val nulled: Boolean = false,
    ) {
        /** The kinds checked here: none where the masker checks them. */
        val kinds: Set<JsonNodeType>? = kinds.takeUnless { masked }

        /** Whether a value of this shape is walked when the walk prunes: its kind checked, or a value below it. */
        val walks: Boolean = this.kinds != null || members?.walks == true || items != null

        /** Whether a value of this shape may hold a write-only property, so a walk that only removes descends. */
        val removes: Boolean = members?.removes == true || items?.removes == true

        /**
         * Whether [node] is of a kind this shape admits: any kind, `null`, one of [kinds], or, where a number is, one of
         * the strings Wow's JSON writes a `Double` or a `Float` that is no finite number as ([NOT_FINITE]).
         */
        fun admits(node: JsonNode): Boolean = kinds == null || node.nodeType in kinds || node.isNull ||
            node.isString && JsonNodeType.NUMBER in kinds && node.stringValue() in NOT_FINITE

        fun admitsKind(kind: JsonNodeType): Boolean = kinds == null || kind in kinds

        /** This shape as the payload's own: one of another kind is `null`, as [PayloadMasks] answers it. */
        fun asPayload(): Shape = Shape(path, kinds, masked, members, items, nulled = true)

        /** This shape and [other]'s together, the shape of a value of either: a union's. */
        fun merge(other: Shape): Shape = Shape(
            path = path,
            kinds = if (kinds == null || other.kinds == null) null else EnumSet.copyOf(kinds + other.kinds),
            masked = masked || other.masked,
            members = merge(members, other.members, Members::merge),
            items = merge(items, other.items, Shape::merge),
        )
    }

    /**
     * What an object at [path] holds: [declared], every name it may hold when it is closed (null when it is open); the
     * shapes of its named [properties] that walk; and of its other properties' values ([values]), named or not in
     * [named]; the write-only names it [removed].
     */
    private class Members(
        val path: String,
        val declared: Set<String>?,
        val properties: Map<String, Shape>,
        val named: Set<String>,
        val values: Shape?,
        val removed: Set<String>,
    ) {
        val walks: Boolean = declared != null || properties.isNotEmpty() || values != null || removed.isNotEmpty()

        val removes: Boolean =
            removed.isNotEmpty() || properties.values.any { it.removes } || values?.removes == true

        /**
         * This object's members and [other]'s together, an object of either: a property is walked by what each says
         * of it, its kind admitted when either admits it.
         */
        fun merge(other: Members): Members = Members(
            path = path,
            declared = if (declared != null && other.declared != null) declared + other.declared else null,
            properties = (properties.keys + other.properties.keys).associateWith { name ->
                checkNotNull(merge(shapeAt(name), other.shapeAt(name), Shape::merge))
            }.filterValues { it.walks || it.removes },
            named = named + other.named,
            values = merge(othersShape(), other.othersShape(), Shape::merge)?.takeIf { it.walks || it.removes },
            // Only the events model's variants meet with a removal ([shapeOf] refuses any other union above one): a name
            // any of them removes is removed, failing closed.
            removed = removed + other.removed,
        )

        /**
         * What this object says of its property [name]: its shape; any value when it names it and walks nothing there,
         * or when it is open and has no values' shape; null when it is closed and does not name it, admitting none.
         */
        private fun shapeAt(name: String): Shape? = properties[name] ?: when {
            name in named -> Shape("$path.$name", null, false, null, null)
            declared == null -> values ?: Shape("$path.$name", null, false, null, null)
            else -> null
        }

        /** What this object says of a property it does not name: its values' shape, any value when open, else null. */
        private fun othersShape(): Shape? = values ?: Shape("$path{}", null, false, null, null).takeIf { declared == null }
    }

    companion object {
        /**
         * The walk of values of [schema] that [prunes], or only removes their write-only properties, or `null` when no
         * value of it can hold what it leaves out: for the masker of a read that does or does not reveal `DISPLAY`
         * values ([revealsDisplay]), telling once of each path by [told], which every walk of the schema shares. When
         * it prunes, the kind of each value is checked at and below the root's property [payload] (a snapshot's
         * `state`): what a Manifest schema describes, not the record's own fields beside it, nor a dataset's columns,
         * which none of the generator's schemas describe.
         */
        fun of(
            schema: QueryValueSchema,
            prunes: Boolean,
            payload: String?,
            revealsDisplay: Boolean,
            told: Told,
        ): DeclaredOnly? = Compile(
            prunes,
            payload.takeIf { prunes },
            revealsDisplay
        ).shapeOf(schema, "", checks = false)
            .takeIf { if (prunes) it.walks else it.removes }
            ?.let { DeclaredOnly(it, prunes, told) }

        /** Fails, naming the path and the name, where a removal of [schema] lies below a union (see the class). */
        fun requireDecided(schema: QueryValueSchema) {
            Compile(prunes = false, payload = null, revealsDisplay = false).shapeOf(schema, "", checks = false)
        }

        private val OBJECT: Set<JsonNodeType> = EnumSet.of(JsonNodeType.OBJECT)
        private val ARRAY: Set<JsonNodeType> = EnumSet.of(JsonNodeType.ARRAY)
        private val NONE: Set<JsonNodeType> = EnumSet.noneOf(JsonNodeType::class.java)

        /** What a walk of a value answers: it changed nothing, it changed something below, or the value is to drop. */
        private const val KEPT = 0
        private const val CHANGED = 1
        private const val DROPPED = 2

        /** The strings Wow's JSON writes a `Double` or a `Float` that is no finite number as, under `type: number`. */
        private val NOT_FINITE: Set<String> = setOf("NaN", "Infinity", "-Infinity")

        private const val NULL_SERIALIZER = "tools.jackson.databind.ser.std.NullSerializer"
        private const val BOOLEAN_SERIALIZER = "tools.jackson.databind.ser.jdk.BooleanSerializer"
        private const val ENUM_SERIALIZER = "tools.jackson.databind.ser.jdk.EnumSerializer"
        private const val DURATION_SERIALIZER = "tools.jackson.databind.ext.javatime.ser.DurationSerializer"
        private const val OBJECT_ARRAY_SERIALIZER = "tools.jackson.databind.ser.jdk.ObjectArraySerializer"
        private const val STRING_ARRAY_SERIALIZER = "tools.jackson.databind.ser.jdk.StringArraySerializer"

        private val BEAN_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ser.BeanSerializer",
            "tools.jackson.databind.ser.UnrolledBeanSerializer",
        )

        private val STRING_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ser.jdk.StringSerializer",
            "tools.jackson.databind.ser.jdk.UUIDSerializer",
            "tools.jackson.databind.ser.std.ToStringSerializer",
            "tools.jackson.databind.ser.jdk.JDKStringLikeSerializer",
            "tools.jackson.databind.ser.jdk.ByteArraySerializer",
        )

        private val INTEGER_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ser.jdk.NumberSerializers\$IntegerSerializer",
            "tools.jackson.databind.ser.jdk.NumberSerializers\$IntLikeSerializer",
            "tools.jackson.databind.ser.jdk.NumberSerializers\$ShortSerializer",
            "tools.jackson.databind.ser.jdk.NumberSerializers\$LongSerializer",
        )

        private val FLOAT_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ser.jdk.NumberSerializers\$FloatSerializer",
            "tools.jackson.databind.ser.jdk.NumberSerializers\$DoubleSerializer",
        )

        private val DATE_TIME_STRING_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ext.javatime.ser.InstantSerializer",
            "tools.jackson.databind.ext.javatime.ser.LocalDateSerializer",
            "tools.jackson.databind.ext.javatime.ser.LocalDateTimeSerializer",
            "tools.jackson.databind.ext.javatime.ser.LocalTimeSerializer",
            "tools.jackson.databind.ext.javatime.ser.OffsetDateTimeSerializer",
            "tools.jackson.databind.ext.javatime.ser.OffsetTimeSerializer",
            "tools.jackson.databind.ext.javatime.ser.ZonedDateTimeSerializer",
            "tools.jackson.databind.ext.javatime.ser.MonthDaySerializer",
            "tools.jackson.databind.ext.javatime.ser.YearMonthSerializer",
        )

        private val PRIMITIVE_ARRAY_SERIALIZERS: Set<String> = setOf(
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$BooleanArraySerializer",
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$ShortArraySerializer",
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$IntArraySerializer",
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$LongArraySerializer",
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$FloatArraySerializer",
            "tools.jackson.databind.ser.jdk.JDKArraySerializers\$DoubleArraySerializer",
        )

        /**
         * The JSON kinds a scalar of [types] is written as; null, any, for a type the read side does not know. A string
         * read as bytes is one too.
         */
        private fun kindsOf(types: Set<QueryValueType>): Set<JsonNodeType>? {
            val kinds = EnumSet.noneOf(JsonNodeType::class.java)
            types.forEach { type ->
                when (type) {
                    QueryValueType.STRING -> kinds += listOf(JsonNodeType.STRING, JsonNodeType.BINARY)
                    QueryValueType.INTEGER, QueryValueType.DECIMAL -> kinds += JsonNodeType.NUMBER
                    QueryValueType.BOOLEAN -> kinds += JsonNodeType.BOOLEAN
                    else -> return null
                }
            }
            return kinds
        }

        private fun <T> merge(left: T?, right: T?, both: (T, T) -> T): T? =
            if (left == null || right == null) left ?: right else both(left, right)
    }

    /**
     * One compile of a schema's shapes: one that [prunes] keeps what walks, else what removes; the kind of each value
     * is checked at and below the root's property [payload], unless the masker of [revealsDisplay] checks it.
     */
    private class Compile(
        private val prunes: Boolean,
        private val payload: String?,
        private val revealsDisplay: Boolean
    ) {
        /** The shape of [schema], at [path] of its model (`state.card`), refusing a removal below a union there. */
        fun shapeOf(schema: QueryValueSchema, path: String, checks: Boolean): Shape = when (schema.kind) {
            QueryValueKind.OBJECT -> objectOf(schema, path, checks)
            QueryValueKind.ARRAY -> {
                val items = shapeOf(checkNotNull(schema.items), "$path[]", checks)
                Shape(path, ARRAY.takeIf { checks }, items.masked || applied(schema), null, items.takeIf(::kept))
            }
            QueryValueKind.UNION -> {
                requireNoRemovalBelow(schema, path)
                schema.alternatives.map { shapeOf(it, path, checks) }.reduce(Shape::merge)
            }
            QueryValueKind.UNKNOWN ->
                Shape(path, null, false, Members(path, null, emptyMap(), emptySet(), null, emptySet()), null)
            QueryValueKind.SCALAR -> Shape(
                path,
                kindsOf(schema.valueTypes).takeIf { checks },
                applied(schema),
                null,
                null
            )
            QueryValueKind.NULL -> Shape(path, NONE.takeIf { checks }, false, null, null)
        }

        /** Whether the masker applies a mask of [schema]'s own: every one, or with [revealsDisplay] a `CONFIDENTIAL` one. */
        private fun applied(schema: QueryValueSchema): Boolean = when (schema.maskRule?.level) {
            null -> false
            SensitivityLevel.DISPLAY -> !revealsDisplay
            else -> true
        }

        private fun objectOf(schema: QueryValueSchema, path: String, checks: Boolean): Shape {
            var masked = false
            val properties = (schema.properties + schema.unqueried).mapNotNull { (name, value) ->
                val child = if (path.isEmpty()) name else "$path.$name"
                val own = path.isEmpty() && name == payload
                val shape = shapeOf(value, child, checks || own).let { if (own) it.asPayload() else it }
                masked = masked || shape.masked
                shape.takeIf(::kept)?.let { name to it }
            }.toMap()
            val values = schema.additionalProperties?.let { shapeOf(it, "$path{}", checks) }
            masked = masked || values?.masked == true
            val members = Members(
                path = path,
                declared = schema.declaredNames,
                properties = properties,
                named = schema.properties.keys + schema.unqueried.keys,
                values = values?.takeIf(::kept),
                removed = schema.removedNames,
            )
            return Shape(path, OBJECT.takeIf { checks }, masked, members, null)
        }

        /** Whether a walk keeps [shape] below its holder: one that prunes when it walks, one that removes when it removes. */
        private fun kept(shape: Shape): Boolean = if (prunes) shape.walks else shape.removes

        /**
         * Fails where the union [schema], at [path], has two or more alternatives that are not null and one removes a
         * name at or below it; the events model's variants are no such union (see the class).
         */
        private fun requireNoRemovalBelow(schema: QueryValueSchema, path: String) {
            val values = schema.alternatives.filter { it.kind != QueryValueKind.NULL }
            if (values.size < 2 || values.all { it.variant != null }) return
            values.firstNotNullOfOrNull(::removalIn)?.let { found ->
                throw QuerySchemaConflictException(
                    "Masked query schema holds a write-only property no read can leave out: " +
                        "${SensitiveSchemas.belowUnion(path, found)}.",
                )
            }
        }

        /** The first name [schema] removes, at or below it, by its path within it (`card.number`); null for none. */
        private fun removalIn(schema: QueryValueSchema): String? = schema.removedNames.firstOrNull()
            ?: (schema.properties + schema.unqueried).entries
                .firstNotNullOfOrNull { (name, value) -> removalIn(value)?.let { "$name.$it" } }
            ?: listOfNotNull(schema.items, schema.additionalProperties).firstNotNullOfOrNull(::removalIn)
            ?: schema.alternatives.firstNotNullOfOrNull(::removalIn)
    }

    /**
     * Proves statically that Jackson's [mapper] can only emit JSON values admitted by a [DeclaredOnly] [Shape] tree for
     * a JVM [JavaType], failing closed on anything dynamic, polymorphic, custom-serialized or recursive.
     */
    private class CodecConformance(
        private val mapper: JsonMapper,
        private val context: SerializationContext,
    ) {
        private val config = mapper.serializationConfig()
        private val introspector = config.classIntrospectorInstance().forOperation(config)
        private val numbersAsStrings = mapper.isEnabled(JsonWriteFeature.WRITE_NUMBERS_AS_STRINGS)
        private val nanAsStrings = mapper.isEnabled(JsonWriteFeature.WRITE_NAN_AS_STRINGS)
        private val enumsAsIndex = mapper.isEnabled(EnumFeature.WRITE_ENUMS_USING_INDEX)
        private val datesAsTimestamps = mapper.isEnabled(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
        private val durationsAsTimestamps = mapper.isEnabled(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
        private val unwrapSingleElemArrays = mapper.isEnabled(SerializationFeature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED)
        private val seen = HashSet<JavaType>()

        @Suppress("ReturnCount")
        fun conforms(
            type: JavaType,
            shape: Shape,
            propSerializer: ValueSerializer<*>? = null,
            propTypeSerializer: TypeSerializer? = null,
            propFormat: JsonFormat.Value? = null,
        ): Boolean {
            if (propTypeSerializer != null || context.findTypeSerializer(type) != null) return false
            val raw = type.rawClass
            if (!isStrictlyFinal(raw)) return false
            val serializer = propSerializer ?: context.findValueSerializer(type)
            val serializerName = serializer.javaClass.name
            scalarKind(serializerName, type, propFormat)?.let { return shape.admitsKind(it) }
            if (raw.isArray) return arrayConforms(serializerName, serializer, type, shape, propFormat)
            if (serializerName in BEAN_SERIALIZERS) return beanConforms(type, serializer as BeanSerializerBase, shape)
            return false
        }

        private fun isStrictlyFinal(raw: Class<*>): Boolean = raw.isPrimitive || raw.isArray ||
            (Modifier.isFinal(raw.modifiers) && (!raw.isEnum || raw.enumConstants.all { it.javaClass == raw }))

        private fun scalarKind(serializerName: String, type: JavaType, propFormat: JsonFormat.Value?): JsonNodeType? =
            when {
                serializerName in STRING_SERIALIZERS -> JsonNodeType.STRING
                serializerName == BOOLEAN_SERIALIZER -> JsonNodeType.BOOLEAN
                serializerName in INTEGER_SERIALIZERS -> JsonNodeType.NUMBER.takeUnless { numbersAsStrings }
                serializerName in FLOAT_SERIALIZERS -> JsonNodeType.NUMBER.takeIf { !numbersAsStrings && nanAsStrings }
                serializerName == ENUM_SERIALIZER ->
                    JsonNodeType.STRING.takeIf { !enumsAsIndex && isStringFormat(type, propFormat) }
                serializerName in DATE_TIME_STRING_SERIALIZERS ->
                    JsonNodeType.STRING.takeIf { !datesAsTimestamps && isStringFormat(type, propFormat) }
                serializerName == DURATION_SERIALIZER ->
                    JsonNodeType.STRING.takeIf { !durationsAsTimestamps && isStringFormat(type, propFormat) }
                else -> null
            }

        private fun isStringFormat(type: JavaType, propFormat: JsonFormat.Value?): Boolean {
            val defaultShape = config.getDefaultPropertyFormat(type.rawClass).shape
            val classShape = config.annotationIntrospector
                .findFormat(config, introspector.introspectClassAnnotations(type))?.shape ?: JsonFormat.Shape.ANY
            val propShape = propFormat?.shape ?: JsonFormat.Shape.ANY
            return isStringShape(defaultShape) && isStringShape(classShape) && isStringShape(propShape)
        }

        private fun isStringShape(shape: JsonFormat.Shape): Boolean =
            shape == JsonFormat.Shape.ANY || shape == JsonFormat.Shape.STRING || shape == JsonFormat.Shape.SCALAR

        private fun arrayConforms(
            serializerName: String,
            serializer: ValueSerializer<*>,
            type: JavaType,
            shape: Shape,
            propFormat: JsonFormat.Value?,
        ): Boolean {
            if (!shape.admitsKind(JsonNodeType.ARRAY) || unwrapsSingleArray(type.rawClass, propFormat)) return false
            val items = shape.items
            if (serializerName in PRIMITIVE_ARRAY_SERIALIZERS) {
                return items == null || conforms(type.contentType, items)
            }
            if (serializerName == OBJECT_ARRAY_SERIALIZER || serializerName == STRING_ARRAY_SERIALIZER) {
                val contentSerializer = (serializer as StdContainerSerializer<*>).contentSerializer
                return items == null || conforms(
                    type = type.contentType,
                    shape = items,
                    propSerializer = contentSerializer,
                )
            }
            return false
        }

        private fun unwrapsSingleArray(raw: Class<*>, propFormat: JsonFormat.Value?): Boolean =
            unwrapSingleElemArrays ||
                propFormat?.getFeature(JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED) == true ||
                config.getDefaultPropertyFormat(raw)
                    .getFeature(JsonFormat.Feature.WRITE_SINGLE_ELEM_ARRAYS_UNWRAPPED) == true

        @Suppress("ReturnCount")
        private fun beanConforms(type: JavaType, serializer: BeanSerializerBase, shape: Shape): Boolean {
            if (!shape.admitsKind(JsonNodeType.OBJECT)) return false
            if (!seen.add(type)) return false
            try {
                val beanDesc = context.introspectBeanDescription(type, introspector.introspectClassAnnotations(type))
                if (beanDesc.findAnyGetter() != null || beanDesc.objectIdInfo != null) return false
                if (config.annotationIntrospector.findFilterId(config, beanDesc.classInfo) != null) return false
                val members = shape.members ?: return true
                val properties = serializer.properties()
                while (properties.hasNext()) {
                    if (!propertyConforms(properties.next(), members)) return false
                }
                return true
            } finally {
                seen.remove(type)
            }
        }

        @Suppress("ReturnCount")
        private fun propertyConforms(prop: PropertyWriter, members: Members): Boolean {
            if (prop.javaClass != BeanPropertyWriter::class.java) return false
            val writer = prop as BeanPropertyWriter
            if (writer.views?.isNotEmpty() == true) return false
            if (writer.member != null && hasCustomMemberAnnotation(writer.member)) return false
            val name = writer.name
            if (members.declared != null && name !in members.declared) return false
            val childShape = members.properties[name] ?: if (name !in members.named) members.values else null
            return childShape == null || conformsProperty(writer, childShape)
        }

        private fun hasCustomMemberAnnotation(member: AnnotatedMember): Boolean =
            config.annotationIntrospector.findNullSerializer(config, member) != null ||
                config.annotationIntrospector.findPolymorphicTypeInfo(config, member) != null

        private fun conformsProperty(writer: BeanPropertyWriter, childShape: Shape): Boolean = conforms(
            type = writer.type,
            shape = childShape,
            propSerializer = if (writer.hasSerializer()) writer.serializer else null,
            propTypeSerializer = writer.typeSerializer,
            propFormat = writer.findPropertyFormat(config, writer.type.rawClass),
        )
    }
}
