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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** A 9.x aggregate as its streams name it: `contextName.aggregateName`. */
internal data class NineXAggregate(val context: String, val name: String) {
    init {
        require(context.isNotBlank()) { "A 9.x aggregate needs a context name." }
        require(name.isNotBlank()) { "A 9.x aggregate needs an aggregate name." }
    }

    override fun toString(): String = "$context.$name"
}

/**
 * One 9.x aggregate instance: its id within its tenant. 9.x took any id, so it may be one V10 refuses ([RefusedIds]):
 * the mapping check reports such an instance, and the map excludes it ([Exclusion.stream]).
 */
internal data class NineXAggregateId(val id: String, val tenantId: String) : Comparable<NineXAggregateId> {
    override fun compareTo(other: NineXAggregateId): Int = compareValuesBy(this, other, { it.id }, { it.tenantId })

    override fun toString(): String = "$tenantId/$id"
}

/** The owner a 9.x [instance]'s streams record, [ownerId], blank when they record none. */
internal data class NineXInstanceOwner(val instance: NineXAggregateId, val ownerId: String)

/** How a report names the owner [ownerId] a stream records: quoted and shown safely, or none. */
internal fun ownerText(ownerId: String?): String =
    ownerId?.takeIf { it.isNotBlank() }?.let { "the owner ${RefusedIds.quoted(it)}" } ?: "no owner"

/**
 * The 9.x aggregate ids V10 refuses: an empty one (or none at all), a blank one, [AggregateRef.UNASSIGNED], the id of
 * a ref admission has not given one yet, and every id admission refuses ([AggregateIds.refused]): one longer than it
 * takes, one holding a control character, one with white space at either end, `.` and `..`, and one no route by its
 * id reaches behind a gateway's path check: holding `/`, `;` or `\`, or more than 512 bytes in UTF-8. A
 * 9.x data defect, an instance of such an id cannot be imported: no command could reach it in V10.
 */
internal object RefusedIds {
    /** How the map's `stream` names the empty 9.x aggregate id, which a JSON string shows as nothing. */
    const val EMPTY: String = "(empty)"

    /** Why V10 refuses [id] as an aggregate id, shown safely ([shown]); null when it takes it. */
    fun reasonOf(id: String): String? = when {
        id.isEmpty() -> "empty"
        id.isBlank() -> "blank"
        id == AggregateRef.UNASSIGNED -> "the id V10 gives a ref admission has not given one yet"
        else -> AggregateIds.refused(id)?.let(::shown)?.removeSuffix(".")
    }

    /**
     * [text] with each control character and each white space but the plain one (U+0020) written as its `\uXXXX`
     * escape, so a report shows what an id holds: a no-break or ideographic space would look like a plain one or
     * nothing, and a line or paragraph separator would break the line.
     */
    fun shown(text: String): String = buildString(text.length) {
        text.forEach { char ->
            if (char.isISOControl() || char.isWhitespace() && char != ' ') {
                append("\\u%04x".format(char.code))
            } else {
                append(char)
            }
        }
    }

    /** Whether [text] is [EMPTY], or that text escaped with one or more leading backslashes. */
    private fun readsAsEmpty(text: String): Boolean = text.trimStart('\\') == EMPTY

    /**
     * [id] as the map's `stream` names it: the empty id as [EMPTY], any id reading as [EMPTY] escaped with `\`, any other
     * as it is. V10 takes the id `(empty)`, so it has a name of its own: [idOf] reads each name back as its one id.
     */
    fun nameOf(id: String): String = when {
        id.isEmpty() -> EMPTY
        readsAsEmpty(id) -> "\\$id"
        else -> id
    }

    /** The 9.x aggregate id the map's `stream` [name] names: [EMPTY] the empty one, an escaped one less a `\`, any other itself. */
    fun idOf(name: String): String = when {
        name == EMPTY -> ""
        readsAsEmpty(name) -> name.drop(1)
        else -> name
    }

    /**
     * [name], a map's `stream`, as the JSON string a person copies into the map: every control character and every
     * white space but the plain one escaped ([shown]), those JSON leaves as they are too, which it still reads as the
     * same id.
     */
    fun quoted(name: String): String = shown(WowJson.mapper.writeValueAsString(name))

    /** [tenants] as a message lists them: a blank tenant, which V10 refuses too, as `(blank)`. */
    fun tenantsText(tenants: Collection<String>): String =
        tenants.map { it.ifBlank { BLANK_TENANT } }.distinct().sorted().toString().let(::shown)

    private const val BLANK_TENANT = "(blank)"
}

/** One event of a 9.x stream: its [name] and 9.x [revision] (`0.0.1` unless `@Event` said otherwise), and [body]. */
internal data class NineXEvent(val id: String, val name: String, val revision: String, val body: JsonNode) {
    // Its id, name and revision alone: the body holds the domain's data.
    override fun toString(): String = "NineXEvent(id=$id, name=$name, revision=$revision)"
}

/**
 * One 9.x event stream, as the 9.x `EventStreamJsonSerializer` writes it and its event stores keep it: a MongoDB
 * document of `<aggregate>_event_stream` (its `id` stored as `_id`), or a Redis sorted-set member.
 *
 * Read by its storage format only, never through 9.x classes. [ownerId] and [spaceId] are blank when
 * 9.x recorded none.
 */
internal data class NineXStream(
    val id: String,
    val aggregate: NineXAggregate,
    val aggregateId: NineXAggregateId,
    val ownerId: String,
    val spaceId: String,
    val commandId: String,
    val requestId: String,
    val version: Int,
    val header: Map<String, String>,
    val events: List<NineXEvent>,
    val createTime: Long,
) {
    /**
     * The 9.x name of the command that produced it, the `upstream_name` header (an older 9.x's `upstream.name` or
     * `command.name`, [NineXHeaders.canonical]); null when it recorded none.
     */
    val commandName: String?
        get() = header[NineXHeaders.UPSTREAM_NAME]?.takeIf { it.isNotBlank() }

    companion object {
        /** Reads the JSON [text] of a stream. */
        fun parse(text: String): NineXStream = parse(WowJson.mapper.readTree(text))

        /**
         * Reads a stream from its JSON [node]; its id is `id`, or `_id` in a MongoDB document. A field the stream
         * needs and lacks fails with a [MigrationException] naming it; an aggregate id or a tenant it lacks reads as the
         * empty one, which V10 refuses ([RefusedIds]), so the import can pass over an instance the map excludes. A field
         * it may lack fails when it holds what is no text: read as lacking, it would be lost without a word.
         */
        fun parse(node: JsonNode): NineXStream {
            require(node is ObjectNode) { "A 9.x event stream is a JSON object." }
            val id = node.textOf("_id") ?: node.requiredText("id")
            val subject = "9.x stream $id"
            return NineXStream(
                id = id,
                aggregate = NineXAggregate(node.requiredText("contextName"), node.requiredText("aggregateName")),
                aggregateId = NineXAggregateId(
                    node.optionalText("aggregateId", subject).orEmpty(),
                    node.optionalText("tenantId", subject).orEmpty(),
                ),
                ownerId = node.optionalText("ownerId", subject).orEmpty(),
                spaceId = node.optionalText("spaceId", subject).orEmpty(),
                commandId = node.requiredText("commandId"),
                requestId = node.optionalText("requestId", subject).orEmpty(),
                version = node.requiredInt("version", subject),
                header = NineXHeaders.canonical(headerOf(node, subject)),
                events = eventsOf(node, id),
                createTime = node.requiredLong("createTime", subject),
            )
        }

        private fun eventsOf(node: JsonNode, id: String): List<NineXEvent> {
            val events = node.get("body")?.takeIf { it.isArray && it.size() > 0 }
                ?: throw MigrationException("9.x stream $id has no events.")
            return events.toList().map { event ->
                NineXEvent(
                    id = event.textOf("id").orEmpty(),
                    name = event.textOf("name") ?: throw MigrationException("An event of 9.x stream $id has no name."),
                    revision = event.optionalText("revision", "An event of 9.x stream $id") ?: DEFAULT_REVISION,
                    body = event.get("body") ?: WowJson.mapper.createObjectNode(),
                )
            }
        }

        /** The revision of a 9.x event declared without one (9.x `DEFAULT_REVISION`). */
        const val DEFAULT_REVISION: String = "0.0.1"

        /** The headers, a number or a boolean as its text; a non-object header or non-scalar value is refused. */
        private fun headerOf(node: JsonNode, subject: String): Map<String, String> {
            val header = node.get("header")?.takeUnless { it.isNull } ?: return emptyMap()
            if (!header.isObject) {
                throw noText(subject, "header", "(${header.nodeType})", kind = "object")
            }
            return header.properties().associate { (key, value) ->
                if (value.isContainer) throw noText(subject, "header $key", "(${value.nodeType})")
                key to value.asString()
            }
        }

        private fun JsonNode.textOf(field: String): String? = get(field)?.takeIf { it.isString }?.asString()

        private fun JsonNode.requiredText(field: String): String = textOf(field)?.takeIf { it.isNotBlank() }
            ?: throw MigrationException("9.x stream ${textOf("_id") ?: textOf("id")} has no $field.")
    }
}

/**
 * 9.x event revisions in their order, as versions: part by part between the dots, a number by its value (`0.0.10` after
 * `0.0.9`, `10.0.0` after `9.0.0`) and before any part that is no number, which goes by its text (`1.0.1` before
 * `1.0.1-rc`, before `1.0.x`); a revision that ends where the other goes on is the earlier (`1.0` before `1.0.1`), and
 * two that are still equal go by their text (`1.0` before `1.00`), so that the order is total.
 */
internal object NineXRevisions : Comparator<String> {
    override fun compare(left: String, right: String): Int {
        val lefts = left.split('.')
        val rights = right.split('.')
        return lefts.zip(rights).firstNotNullOfOrNull { (one, other) -> partOrder(one, other).takeIf { it != 0 } }
            ?: lefts.size.compareTo(rights.size).takeIf { it != 0 }
            ?: left.compareTo(right)
    }

    private fun partOrder(left: String, right: String): Int {
        val number = left.isNumber()
        return when {
            number != right.isNumber() -> if (number) -1 else 1
            // Digits of any length, without an overflow: the longer number, its leading zeros left out, is the larger.
            number -> compareValuesBy(left.trimStart('0'), right.trimStart('0'), { it.length }, { it })
            else -> left.compareTo(right)
        }
    }

    private fun String.isNumber(): Boolean = isNotEmpty() && all { it in '0'..'9' }
}

/** The 9.x framework headers of a stream: none is a request fact. */
internal object NineXHeaders {
    /** The id of the root command of the chain (9.x `TraceMessagePropagator`): the V10 correlation id. */
    const val TRACE_ID: String = "trace_id"

    /** The id of the message the stream came from; on a stream, its command's id. */
    const val UPSTREAM_ID: String = "upstream_id"

    /** The name of the command the stream came from. */
    const val UPSTREAM_NAME: String = "upstream_name"

    /** The wait plan of the command (9.x `command_wait_*`): transport, dropped. */
    const val WAIT_PREFIX: String = "command_wait_"

    /** A 9.x local-first delivery mark: transport, dropped. */
    const val LOCAL_FIRST: String = "local_first"

    /** The framework headers besides the wait plan's. */
    val FRAMEWORK: Set<String> = setOf(TRACE_ID, UPSTREAM_ID, UPSTREAM_NAME, LOCAL_FIRST, NineXOperators.HEADER)

    /** The name of the command in a stream of an older 9.x that wrote it alone, without `upstream.name`. */
    const val COMMAND_NAME: String = "command.name"

    /** [UPSTREAM_NAME] as an older 9.x wrote it. */
    const val DOTTED_UPSTREAM_NAME: String = "upstream.name"

    /** The framework headers an older 9.x wrote with dots, by the name they have now. */
    private val DOTTED: Map<String, String> = mapOf(
        "trace.id" to TRACE_ID,
        "upstream.id" to UPSTREAM_ID,
        DOTTED_UPSTREAM_NAME to UPSTREAM_NAME,
        "command.operator" to NineXOperators.HEADER,
    )
    private const val DOTTED_WAIT_PREFIX = "command.wait."

    /** The name [key] has now: an older 9.x's dotted framework header by its underscore name, any other as it is. */
    fun nameOf(key: String): String = DOTTED[key]
        ?: if (key.startsWith(DOTTED_WAIT_PREFIX)) WAIT_PREFIX + key.removePrefix(DOTTED_WAIT_PREFIX) else key

    /** Whether [key] is a 9.x framework header, in either form. */
    fun isFramework(key: String): Boolean =
        key == COMMAND_NAME || nameOf(key).let { it in FRAMEWORK || it.startsWith(WAIT_PREFIX) }

    /**
     * [header] with its framework headers by the names they have now ([nameOf]); a header written in both forms keeps
     * the underscore one, and [COMMAND_NAME] names the command only where neither `upstream` form does.
     */
    fun canonical(header: Map<String, String>): Map<String, String> {
        val (current, older) = header.entries.filterNot { it.key == COMMAND_NAME }
            .partition { nameOf(it.key) == it.key }
        val canonical = current.associateTo(LinkedHashMap()) { it.key to it.value }
        older.forEach { canonical.putIfAbsent(nameOf(it.key), it.value) }
        header[COMMAND_NAME]?.let { canonical.putIfAbsent(UPSTREAM_NAME, it) }
        return canonical
    }
}

/** The text at [field] of what [subject] names; null for none, or a null. */
internal fun JsonNode.optionalText(field: String, subject: String): String? =
    get(field)?.takeIf { it.isString }?.asString()
        ?: get(field)?.takeUnless { it.isNull }?.let { throw noText(subject, field, "$it") }

/** The boolean at [field] of what [subject] names; false for none, or a null. */
internal fun JsonNode.optionalBoolean(field: String, subject: String): Boolean {
    val value = get(field)?.takeUnless { it.isNull } ?: return false
    return if (value.isBoolean) value.booleanValue() else throw noText(subject, field, "$value", kind = "boolean")
}

/** The refusal of [field], [shown] as its value, which 9.x writes as a [kind], in what [subject] names. */
internal fun noText(subject: String, field: String, shown: String, kind: String = "text"): MigrationException =
    MigrationException(
        "$subject has $field $shown, which is no $kind, as 9.x writes it; correct it in the 9.x store, or exclude " +
            "the instance.",
    )

/** The migration cannot go on: a mapping, a stream or the target is not what the import needs. */
internal open class MigrationException(message: String) : IllegalStateException(message)

/** One that running the command again does not end, whatever [cause] looks like ([retryable]): a local file's. */
internal class NonRetryableMigrationException(message: String, cause: Throwable) : MigrationException(message) {
    init {
        initCause(cause)
    }
}
