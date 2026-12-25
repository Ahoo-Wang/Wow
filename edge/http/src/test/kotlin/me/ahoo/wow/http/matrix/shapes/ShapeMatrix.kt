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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.test.matrix.MatrixKey

/**
 * Who reads a declared shape (#7613), in the order a service meets them: the build, which completes the fragment from
 * the classes and merges the class path's fragments; a node's start, which assembles the fragments on its class path;
 * then each read that masks.
 */
enum class ShapeColumn(override val key: String) : MatrixKey {
    /**
     * The fragment's completion from the classes and the class path's merge, as the Gradle plugin's workers run them:
     * `ManifestTools.completeFragment`, then `ManifestTools.merge`.
     */
    BUILD("build"),

    /**
     * The Manifest compatibility gate (`ManifestCompatibility.compare`): compares against the row's baseline when one
     * is declared (e.g. #7706 Java reference vs primitive additions), or verifies self-compatibility of every accepted
     * shape with zero changes.
     */
    COMPATIBILITY_GATE("compatibility-gate"),

    /** `ManifestLoader.load` over the fragment the node's class path holds. */
    START("start"),

    /** The in-process state read (`InProcessQueryApi`'s `state(ref)`, through the read facade). */
    STATE_READ("state-read"),

    /** The in-process events query, its record's event body. */
    EVENT_READ("event-read"),

    /** The in-process snapshot query: the model compiled, the record masked, and each of the row's paths filtered on. */
    QUERY("query"),

    /**
     * The masks a published stream writes its records by (`PublicationMasks` over `PayloadMasks`), as `RecordMasks`
     * takes them: the state's when the node assembles its sinks, an event's at its first record.
     */
    PUBLISHED_STREAM("published-stream"),

    /**
     * The TypeScript generator's contract (`typescript/wow-generator/test/fixtures/shape-matrix.json`): holds the
     * live started Manifest byte-for-byte to the fixture that `wow-generator`'s `shapeMatrix.test.ts` generates and
     * type-checks.
     */
    TYPESCRIPT_GENERATOR("typescript-generator"),
    ;

    override fun toString(): String = key

    companion object {
        /** The columns of a node that started: each reads what the start assembled. */
        val READS: List<ShapeColumn> = listOf(STATE_READ, EVENT_READ, QUERY, PUBLISHED_STREAM)
    }
}

/** What a stored sensitive value is after a read: masked, as stored, or not there. */
enum class Leaf { MASKED, RAW, ABSENT }

/** What a column answers for a row. A value type, as the matrix's known differences compare by `==`. */
sealed interface ShapeAnswer {
    /** The column takes the shape: the build completes and merges it, the node starts on it. */
    data object Accepted : ShapeAnswer

    /**
     * The column refuses it, [says] being the phrase of [ShapePhrases] its message holds (the whole message when it
     * holds none, so an unforeseen refusal reads in full).
     */
    data class Refused(val says: String) : ShapeAnswer

    /** The node did not start on the fragment, so no read is served. */
    data object NotStarted : ShapeAnswer

    /**
     * What a read gives: each of the row's sensitive leaves by its payload and JSON pointer (`state#/cards/a`,
     * `event#/cards/a`), whether the plain value beside them is as stored ([plainKept]), and whether a raw sensitive
     * value is anywhere in the bytes a leaf the read does not give it raw ([leaked]).
     */
    data class Read(val leaves: Map<String, Leaf>, val plainKept: Boolean = true, val leaked: Boolean = false) :
        ShapeAnswer
}

/**
 * The phrases a refusal is told by, each a slug and the texts that say it (the build's, the start's or the reader's
 * wording of one rule): a [ShapeAnswer.Refused] names its slug, so a row expects a rule's refusal, not a wording.
 */
object ShapePhrases {
    const val UNREAD_KEY = "unread-key"
    const val OUTSIDE_DIALECT = "outside-dialect"
    const val UNFOLLOWED_REFERENCE = "unfollowed-reference"
    const val DANGLING_SCHEMA = "dangling-schema"
    const val NO_SCHEMA_REFERENCE = "no-schema-reference"
    const val NO_QUERY_PATH = "no-query-path"
    const val QUERY_CONSTANT = "query-constant"
    const val UNWRITTEN_READ = "unwritten-read"
    const val UNKNOWN_FIELD = "unknown-field"
    const val BELOW_UNION = "below-union"
    const val ANY_GETTER_VALUES = "any-getter-values"
    const val SCHEMA_PARITY = "schema-parity"
    const val UNHELD_MEMBER = "unheld-member"
    const val COMPATIBILITY_BREAKING = "compatibility-breaking"

    /** Any refusal: what a row expects of a column where the rule refuses and names no wording yet. */
    const val ANY = "any"

    private val TEXTS: List<Pair<String, List<String>>> = listOf(
        OUTSIDE_DIALECT to listOf(
            "outside Wow's schema dialect",
            "no keyword of the Manifest's schema dialect",
            "where a schema object belongs",
            "must be an array of schema objects",
            "must be a #/\$defs/<key> reference",
        ),
        UNREAD_KEY to listOf("holds a @Sensitive value below", "which no read walks"),
        UNFOLLOWED_REFERENCE to listOf("where no walk follows"),
        DANGLING_SCHEMA to listOf("refers to schemas it does not hold", "missing from \$defs"),
        NO_SCHEMA_REFERENCE to listOf("is not a schema reference"),
        NO_QUERY_PATH to listOf("no query path", "not a valid QueryField"),
        QUERY_CONSTANT to listOf("Query fields of states that name paths"),
        UNWRITTEN_READ to listOf("such a value is lost", "A stored @OccurredAt must be one the class reads"),
        UNKNOWN_FIELD to listOf("Unknown logical field"),
        BELOW_UNION to listOf("below a union of alternatives"),
        ANY_GETTER_VALUES to listOf("Sensitive values among the entries of an any-getter"),
        SCHEMA_PARITY to listOf("Generated schemas disagree with what Wow's JSON writes"),
        UNHELD_MEMBER to listOf("that Wow's JSON does not write and read back"),
        COMPATIBILITY_BREAKING to listOf("BREAKING ", "UNREADABLE "),
    )

    /** The slug of the phrase [message] holds, else the whole message. */
    fun of(message: String): String =
        TEXTS.firstOrNull { (_, texts) -> texts.any { it in message } }?.first ?: message
}

/**
 * A row of the shape matrix: a declared shape, its stored payloads and what the rule answers in each column.
 *
 * - [declaration]: what the build reads, the classes and the declared schemas (`schemaOverrides`); null for a row of a
 *   fragment alone, which only a hand-written, edited or older plugin's fragment holds.
 * - [fragment]: the fragment the node's class path holds when the build did not write it, the shape as such a fragment
 *   holds it (#7675's way in); null where the build's own completed fragment is what the node holds.
 * - [stored]: the state and the event body the reads take, as the log and the snapshots hold them.
 * - [expected]: the rule's answer in each column, written by hand from the rule (#7613): refused where first declared,
 *   with a message that says what to write, or read in every later column as the first described it.
 * - [paths]: the query paths the query column filters on, each equal to its stored value: a state's query constants,
 *   and a path that has none, by its text.
 */
class ShapeCase(
    override val key: String,
    val declaration: Declaration?,
    val fragment: Manifest?,
    val stored: Stored,
    expected: Map<ShapeColumn, ShapeAnswer>,
    val paths: Map<String, Any?> = emptyMap(),
    val baseline: Declaration? = null,
) : MatrixKey {
    val expected: Map<ShapeColumn, ShapeAnswer> = withDownstreamDefaults(expected)

    init {
        require(declaration != null || fragment != null) { "$key holds no shape: give a declaration or a fragment." }
        require(this.expected.keys == ShapeColumn.entries.toSet()) {
            "$key answers every column: ${this.expected.keys}."
        }
    }

    override fun toString(): String = key

    private companion object {
        fun withDownstreamDefaults(given: Map<ShapeColumn, ShapeAnswer>): Map<ShapeColumn, ShapeAnswer> {
            val defaultDownstream = if (given[ShapeColumn.START] == ShapeAnswer.Accepted) {
                ShapeAnswer.Accepted
            } else {
                ShapeAnswer.NotStarted
            }
            return buildMap {
                putAll(given)
                putIfAbsent(ShapeColumn.COMPATIBILITY_GATE, defaultDownstream)
                putIfAbsent(ShapeColumn.TYPESCRIPT_GENERATOR, defaultDownstream)
            }
        }
    }
}

/**
 * The classes of one aggregate's fragment, as the compiler names them for the build to complete: its [state], the one
 * event [event] its stream holds, the one [command] it decides, if any, with its optional wire [commandName] and the
 * property its `@OccurredAt` marks ([occurredAt], which the compiler writes into the fragment), and the schemas the
 * module declares ([overrides], `wow { schemaOverrides }`).
 */
class Declaration(
    val state: Class<*>,
    val event: Class<*>,
    val overrides: Map<String, String> = emptyMap(),
    val command: Class<*>? = null,
    val occurredAt: String? = null,
    val commandName: String? = null,
)

/**
 * The stored [state] and [event] body (JSON), each holding the row's sensitive values at [leaves] (a pointer of the
 * payload and its raw value) and the plain value `plain` at `/note` of the state and at [eventPlain] of the event. The
 * event is the aggregate's own [Shapes.EVENT] unless [schedule], a `ScheduleSet` that holds a command.
 */
class Stored(
    val state: String,
    val event: String,
    val leaves: Map<String, String>,
    val schedule: Boolean = false,
    val eventPlain: String = "/note",
)

/** The aggregate of every row: one context, one aggregate, its one event [EVENT]. */
object Shapes {
    const val CONTEXT = "shape"
    const val AGGREGATE = "wallet"
    const val EVENT = "Noted"
    const val TENANT = "t1"
    const val ID = "w-1"
    const val PLAIN = "plain"

    val TYPE = AggregateType(CONTEXT, AGGREGATE)
}

/**
 * What each read gives of [stored]'s leaves when every one is [leaf]: the state read and the query the state's, the
 * event read the event body's, the published stream both.
 */
fun reads(stored: Stored, leaf: Leaf): Map<ShapeColumn, ShapeAnswer> {
    fun of(vararg payloads: String) =
        ShapeAnswer.Read(payloads.flatMap { payload -> stored.leaves.keys.map { "$payload#$it" to leaf } }.toMap())
    return mapOf(
        ShapeColumn.STATE_READ to of("state"),
        ShapeColumn.EVENT_READ to of("event"),
        ShapeColumn.QUERY to of("state"),
        ShapeColumn.PUBLISHED_STREAM to of("state", "event"),
    )
}
