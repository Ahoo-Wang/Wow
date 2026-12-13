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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.annotation.OccurredAt
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Read
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused

/** A plain state or event: a note. */
data class WNote(val note: String)

/** W1: a command that reads a constructor parameter no property holds. */
class WKnock(val note: String, @Suppress("unused") pin: String?)

/** W2: an event that reads a value Wow's JSON leaves out, a `private val`. */
class WHidden(val note: String, private val code: String) {
    override fun toString(): String = "WHidden($note, $code)"
}

/** W3: a stored `@OccurredAt` only Wow's JSON writes. */
@JsonIgnoreProperties(value = ["at"], allowGetters = true)
class WStamped(val note: String) {
    @OccurredAt
    val at: Long = 1
}

/** W4: a command's write-only `@Sensitive` value, which travels on the command (#7720), a schedule storing it. */
data class WPin(
    val note: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val pin: String,
)

/**
 * W5: a state that made a written `@Sensitive` value write-only, whose older snapshots and events hold it. The build
 * refuses the class (#9143: the value has a default, and a snapshot resets it); a fragment that declares it write-only,
 * as a declared schema may, still reaches the node.
 */
data class WWriteOnlyState(
    val note: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val pin: String? = null,
)

/** W6: a state that reads a write-only value of no default, which Wow's JSON writes none of: a snapshot loses it. */
data class WUnwrittenState(
    val note: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val pin: String?,
)

/**
 * The rows of a value its class reads and its writer leaves out (#7684, #7702, #7705, #9078, #9143: refused by the build,
 * #7720), and of a write-only value a stored payload holds (#7711): never answered and never published, or masked as its
 * mark says.
 */
object WrittenValueRows {
    private const val PIN = "conf-pin"

    private val plain = Stored(
        state = """{"note":"${Shapes.PLAIN}"}""",
        event = """{"note":"${Shapes.PLAIN}"}""",
        leaves = emptyMap(),
    )

    /** A row of [declaration], which the build refuses: no fragment is written, so no node starts on it. */
    private fun refused(key: String, declaration: Declaration) = ShapeCase(
        key,
        declaration = declaration,
        fragment = null,
        stored = plain,
        expected = mapOf(ShapeColumn.BUILD to Refused(ShapePhrases.UNWRITTEN_READ), ShapeColumn.START to NotStarted) +
            ShapeColumn.READS.associateWith { NotStarted },
    )

    /** W1. */
    val COMMAND_UNWRITTEN =
        refused(
            "unwritten-command-parameter",
            Declaration(WNote::class.java, WNote::class.java, command = WKnock::class.java),
        )

    /** W2. */
    val EVENT_UNWRITTEN = refused("unwritten-event-private-value", Declaration(WNote::class.java, WHidden::class.java))

    /** W6. */
    val STATE_UNWRITTEN =
        refused("unwritten-state-write-only-value", Declaration(WUnwrittenState::class.java, WNote::class.java))

    /** W3. */
    val STORED_OCCURRED_AT =
        refused(
            "unwritten-stored-occurred-at",
            Declaration(WNote::class.java, WNote::class.java, command = WStamped::class.java, occurredAt = "at"),
        )

    /** W4: the schedule's stored command holds the write-only value. */
    val SCHEDULED_WRITE_ONLY: ShapeCase = run {
        val stored = Stored(
            state = """{"note":"${Shapes.PLAIN}"}""",
            event = """{"key":"k","rule":{"type":"after","millis":60000},""" +
                """"target":{"context":"${Shapes.CONTEXT}","aggregate":"${Shapes.AGGREGATE}","tenantId":"${Shapes.TENANT}",""" +
                """"id":"${Shapes.ID}"},"commandType":"${Shapes.CONTEXT}.${Shapes.AGGREGATE}.WPin",""" +
                """"command":{"note":"${Shapes.PLAIN}","pin":"$PIN"}}""",
            leaves = mapOf("/command/pin" to PIN),
            schedule = true,
            eventPlain = "/command/note",
        )
        ShapeCase(
            "scheduled-write-only-value",
            declaration = Declaration(WNote::class.java, WNote::class.java, command = WPin::class.java),
            fragment = null,
            stored = stored,
            expected = mapOf(
                ShapeColumn.BUILD to Accepted,
                ShapeColumn.START to Accepted,
                ShapeColumn.STATE_READ to Read(mapOf("state#/command/pin" to Leaf.ABSENT)),
                ShapeColumn.EVENT_READ to Read(mapOf("event#/command/pin" to Leaf.ABSENT)),
                ShapeColumn.QUERY to Read(mapOf("state#/command/pin" to Leaf.ABSENT)),
                ShapeColumn.PUBLISHED_STREAM to
                    Read(mapOf("state#/command/pin" to Leaf.ABSENT, "event#/command/pin" to Leaf.ABSENT)),
            ),
        )
    }

    /**
     * W5: an older snapshot of a state that made its value write-only holds it. The build refuses the class, whatever
     * the value's default (#9143); the node starts on a fragment that declares the value write-only, and answers it
     * nowhere.
     */
    val STORED_WRITE_ONLY: ShapeCase = run {
        val stored = Stored(
            state = """{"note":"${Shapes.PLAIN}","pin":"$PIN"}""",
            event = """{"note":"${Shapes.PLAIN}"}""",
            leaves = mapOf("/pin" to PIN),
        )
        val state = WWriteOnlyState::class.java.name
        val note = WNote::class.java.name
        val string = mapOf("type" to "string")
        val pin = mapOf(
            "type" to listOf("string", "null"),
            "writeOnly" to true,
            "x-wow-sensitive" to mapOf("level" to "confidential"),
        )
        ShapeCase(
            "stored-write-only-value",
            declaration = Declaration(WWriteOnlyState::class.java, WNote::class.java),
            fragment = fragmentOf(
                state,
                note,
                mapOf(
                    state to mapOf(
                        "type" to "object",
                        "properties" to mapOf("note" to string, "pin" to pin),
                        "required" to listOf("note"),
                    ),
                    note to mapOf("type" to "object", "properties" to mapOf("note" to string)),
                ),
            ),
            stored = stored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(ShapePhrases.UNWRITTEN_READ),
                ShapeColumn.START to Accepted,
            ) + reads(stored, Leaf.ABSENT),
        )
    }

    val ALL: List<ShapeCase> =
        listOf(
            COMMAND_UNWRITTEN,
            EVENT_UNWRITTEN,
            STATE_UNWRITTEN,
            STORED_OCCURRED_AT,
            SCHEDULED_WRITE_ONLY,
            STORED_WRITE_ONLY,
        )
}
