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

import me.ahoo.wow.spi.access.AccessValues
import org.bson.Document

/**
 * How the MongoDB sources count 9.x tags ([MongoNineXEventSource.tags], [MongoNineXSnapshotSource.tags]) in the store,
 * the same way [TagValueStats.of] counts one record's: a key's values are its array without nulls (a lone value as
 * one, null as none); an integer is ASCII digits, signed or not, within a 64-bit integer's range, as
 * [TagValues.integerOf] reads it; a boolean is `true` or `false` in any case; a text too long is one past
 * [AccessValues.MAX_VALUE_BYTES] in UTF-8, as [TagValues.isTooLong] measures it.
 */
internal object MongoTags {
    /**
     * An integer's sign and its digits without leading zeros, as captures; the whole value, to its very end (`\z`, where
     * `$` would also match before a last line break, as the walk's whole-string match does not).
     */
    private const val INTEGER = "^([+-]?)0*([0-9]+)\\z"
    private const val BOOLEAN = "^(true|false)\\z"
    private const val INTEGRAL_DOUBLE = "^-?[0-9]+\\z"
    private const val VALUES = "\$values"

    /** The digits of a 64-bit integer's largest magnitude, and of its smallest, negative one. */
    private const val LONG_DIGITS = 19
    private const val MAX = "9223372036854775807"
    private const val MIN_MAGNITUDE = "9223372036854775808"

    /**
     * The aggregation stages that count the tags object [tags] (a field expression, `$tags`) of each document: one
     * document per key, its `_id`, with `count`, `multiple`, `notInteger`, `notBoolean` and `tooLong` ([stats] reads
     * them).
     */
    fun counts(tags: String): List<Document> = listOf(
        Document("\$project", Document("kv", Document("\$objectToArray", tags))),
        Document("\$unwind", "\$kv"),
        Document("\$project", Document("key", "\$kv.k").append("values", values("\$kv.v"))),
        group("\$key"),
    )

    /**
     * The aggregation stages that count the tags object [tags] of each event document (which also holds `name` and
     * `revision`): one document per `(name, revision, key)`, with `count`, `multiple`, `notInteger`, `notBoolean` and
     * `tooLong` ([statsByEvent] reads them).
     */
    fun countsByEvent(tags: String): List<Document> = listOf(
        Document(
            "\$project",
            Document("name", "\$name")
                .append("revision", "\$revision")
                .append("kv", Document("\$objectToArray", tags)),
        ),
        Document("\$unwind", "\$kv"),
        Document(
            "\$project",
            Document("name", "\$name")
                .append("revision", "\$revision")
                .append("key", "\$kv.k")
                .append("values", values("\$kv.v")),
        ),
        group(
            Document("name", "\$name")
                .append("revision", "\$revision")
                .append("key", "\$key"),
        ),
    )

    private fun group(id: Any): Document = Document(
        "\$group",
        Document("_id", id)
            .append("count", Document("\$sum", 1))
            .append("multiple", counted(TagValueProblem.MULTIPLE))
            .append("notInteger", counted(TagValueProblem.NOT_INTEGER))
            .append("notBoolean", counted(TagValueProblem.NOT_BOOLEAN))
            .append("tooLong", counted(TagValueProblem.TOO_LONG)),
    )

    /** The counts [counts] wrote, by tag key. */
    fun stats(documents: List<Document>): Map<String, TagValueStats> = documents.associate { document ->
        document.getString("_id") to statsOf(document)
    }

    /** The counts [countsByEvent] wrote, by event type and tag key. */
    fun statsByEvent(documents: List<Document>): Map<NineXEventType, Map<String, TagValueStats>> {
        val byEvent = LinkedHashMap<NineXEventType, MutableMap<String, TagValueStats>>()
        documents.forEach { document ->
            val id = document.get("_id", Document::class.java)
            byEvent.getOrPut(id.eventType()) { LinkedHashMap() }[id.getString("key")] = statsOf(document)
        }
        return byEvent
    }

    private fun statsOf(document: Document): TagValueStats = TagValueStats(
        count = document.long("count"),
        multiple = document.long("multiple"),
        notInteger = document.long("notInteger"),
        notBoolean = document.long("notBoolean"),
        tooLong = document.long("tooLong"),
    )

    /**
     * The aggregation stages that keep the documents whose tags object at [tags] (a field path, `tags`, or an
     * unwound stream event's `body.body.tags`) holds, for [key], the values [problem] names, read as [counts] reads
     * them; null for a key a field path cannot name (with a dot, or starting with `$`), whose samples the check then
     * leaves out.
     */
    fun holding(tags: String, key: String, problem: TagValueProblem): List<Document>? {
        if ('.' in key || key.startsWith('$')) {
            return null
        }
        return listOf(
            Document("\$match", Document(tags, Document("\$type", "object"))),
            Document("\$project", Document("values", values("\$$tags.$key"))),
            Document("\$match", Document("\$expr", condition(problem))),
        )
    }

    /** A key's values: the array [value] without nulls, a lone value as one, null as none. */
    private fun values(value: String): Document = Document(
        "\$filter",
        Document(
            "input",
            Document(
                "\$cond",
                listOf(
                    Document("\$isArray", value),
                    value,
                    Document(
                        "\$cond",
                        listOf(
                            Document("\$eq", listOf(Document("\$ifNull", listOf(value, null)), null)),
                            emptyList<Any>(),
                            listOf(value)
                        )
                    ),
                ),
            ),
        ).append("cond", Document("\$ne", listOf("\$\$this", null))),
    )

    /** Whether a key's values, `$values`, hold [problem], as [TagValues.holds] decides it. */
    private fun condition(problem: TagValueProblem): Document = when (problem) {
        TagValueProblem.MULTIPLE ->
            Document(
                "\$gt",
                listOf(Document("\$size", Document("\$setUnion", listOf(comparableValues(), emptyList<Any>()))), 1),
            )

        TagValueProblem.NOT_INTEGER -> anyNot(integer())
        TagValueProblem.NOT_BOOLEAN ->
            anyNot(Document("\$regexMatch", Document("input", text()).append("regex", BOOLEAN).append("options", "i")))

        TagValueProblem.TOO_LONG -> anyTooLong()
    }

    /**
     * Whether any of a key's values is a text past [AccessValues.MAX_VALUE_BYTES]. BSON's `undefined`, which the filter
     * of nulls keeps ([values]), converts to null, on which `$strLenBytes` would fail the whole aggregation: it counts
     * as empty. A non-scalar (an object, a nested array) is empty too ([text]), where the walk counts its JSON text, so
     * a long one is not counted here; the conversion still refuses it, and [DecodeCheck] lists its stream before the
     * import.
     */
    private fun anyTooLong(): Document = Document(
        "\$anyElementTrue",
        listOf(
            Document(
                "\$map",
                Document("input", VALUES).append(
                    "in",
                    Document(
                        "\$gt",
                        listOf(
                            Document("\$strLenBytes", Document("\$ifNull", listOf(text(), ""))),
                            AccessValues.MAX_VALUE_BYTES,
                        ),
                    ),
                ),
            ),
        ),
    )

    /**
     * `$values` normalized to the strings the walk compares (`3` and `"3"` as one; dates as milliseconds; integral
     * doubles with `.0`), falling back to the raw BSON value for non-scalars (objects, nested arrays) that `$convert`
     * cannot stringify.
     */
    private fun comparableValues(): Document = Document(
        "\$map",
        Document("input", VALUES).append("in", text(onError = "\$\$this")),
    )

    /** Whether any of a key's values, `$$this` each, is not [what]. */
    private fun anyNot(what: Document): Document = Document(
        "\$anyElementTrue",
        listOf(Document("\$map", Document("input", VALUES).append("in", Document("\$not", listOf(what))))),
    )

    /**
     * A value, `$$this`, as a string, as the walk reads it ([NineXBson.toNode]): a date as its milliseconds, an
     * integral double with `.0`, and any other convertible scalar via `$convert`; non-scalars fall back to [onError].
     */
    private fun text(onError: Any = ""): Document = Document(
        "\$switch",
        Document(
            "branches",
            listOf(
                Document(
                    "case",
                    Document("\$eq", listOf(Document("\$type", "\$\$this"), "date")),
                ).append("then", Document("\$toString", Document("\$toLong", "\$\$this"))),
                Document(
                    "case",
                    Document("\$eq", listOf(Document("\$type", "\$\$this"), "double")),
                ).append(
                    "then",
                    Document(
                        "\$let",
                        Document("vars", Document("s", Document("\$toString", "\$\$this")))
                            .append(
                                "in",
                                Document(
                                    "\$cond",
                                    listOf(
                                        Document(
                                            "\$regexMatch",
                                            Document("input", "\$\$s").append("regex", INTEGRAL_DOUBLE),
                                        ),
                                        Document("\$concat", listOf("\$\$s", ".0")),
                                        "\$\$s",
                                    ),
                                ),
                            ),
                    ),
                ),
            ),
        ).append(
            "default",
            Document("\$convert", Document("input", "\$\$this").append("to", "string").append("onError", onError)),
        ),
    )

    /**
     * Whether a value, `$$this` as a string, is an integer as [TagValues.integerOf] reads it. A double is none, even an
     * integral one: the walk reads it with its decimal point (`3.0`).
     */
    private fun integer(): Document = Document(
        "\$let",
        Document("vars", Document("found", Document("\$regexFind", Document("input", text()).append("regex", INTEGER))))
            .append(
                "in",
                and(
                    Document("\$ne", listOf(Document("\$type", "\$\$this"), "double")),
                    Document("\$ne", listOf("\$\$found", null)),
                    withDigits(inRange()),
                ),
            ),
    )

    /** [expression] given `$$sign` and `$$digits`, the captures of `$$found`, each empty when there is none. */
    private fun withDigits(expression: Document): Document = Document(
        "\$let",
        Document("vars", Document("sign", captured(0)).append("digits", captured(1))).append("in", expression),
    )

    private fun captured(index: Int): Document =
        Document("\$ifNull", listOf(Document("\$arrayElemAt", listOf("\$\$found.captures", index)), ""))

    /**
     * Whether `$$digits` of the sign `$$sign` are within a 64-bit integer's range: fewer than 19, or 19 not beyond its
     * largest magnitude of that sign. Strings of digits as long compare as strings in the order of their numbers.
     */
    private fun inRange(): Document {
        val length = Document("\$strLenBytes", "\$\$digits")
        val largest = Document("\$cond", listOf(Document("\$eq", listOf("\$\$sign", "-")), MIN_MAGNITUDE, MAX))
        return Document(
            "\$or",
            listOf(
                Document("\$lt", listOf(length, LONG_DIGITS)),
                and(Document("\$eq", listOf(length, LONG_DIGITS)), Document("\$lte", listOf("\$\$digits", largest))),
            ),
        )
    }

    private fun and(vararg conditions: Document): Document = Document("\$and", conditions.toList())

    private fun counted(problem: TagValueProblem): Document =
        Document("\$sum", Document("\$cond", listOf(condition(problem), 1, 0)))

    private fun Document.long(field: String): Long = (get(field) as Number).toLong()
}
