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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused

/** A contact whose `@Sensitive` email's JSON name holds a dot. */
data class DottedContact(
    val note: String,
    @param:JsonProperty("contact.email")
    @get:JsonProperty("contact.email")
    @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
    val email: String,
)

/** The same name, the value not sensitive. */
data class DottedNote(
    val note: String,
    @param:JsonProperty("contact.email")
    @get:JsonProperty("contact.email")
    val email: String,
)

/** A payment written in an object named by its class (`CLASS` ids, `WRAPPER_OBJECT`), whose name holds dots. */
@JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface ClassIdPayment

data class ClassIdCard(@get:Sensitive(SensitivityLevel.CONFIDENTIAL) val pan: String) : ClassIdPayment

data class ClassIdWallet(val note: String, val payment: ClassIdPayment)

/**
 * The rows of a JSON name that holds a dot (#7624, #7678's one segment rule): a `@Sensitive` value under one is refused
 * by the build, since no query path names it and no mask could reach it; a fragment that holds one is refused by the
 * start (#7725). A plain value under one passes, has no constant and no query path, and every read carries it.
 */
object DottedNameRows {
    private const val EMAIL = "conf-email"
    private const val PAN = "conf-pan"
    private val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))

    private val contactStored = Stored(
        state = """{"note":"${Shapes.PLAIN}","contact.email":"$EMAIL"}""",
        event = """{"note":"${Shapes.PLAIN}","contact.email":"$EMAIL"}""",
        leaves = mapOf("/contact.email" to EMAIL),
    )

    /** D1: a `@Sensitive` value under a dotted name. */
    val SENSITIVE: ShapeCase = DottedContact::class.java.name.let { contact ->
        ShapeCase(
            "dotted-sensitive-name",
            declaration = Declaration(DottedContact::class.java, DottedContact::class.java),
            fragment = fragmentOf(
                contact,
                contact,
                mapOf(
                    contact to mapOf(
                        "type" to "object",
                        "properties" to mapOf("note" to mapOf("type" to "string"), "contact.email" to sensitive),
                    ),
                ),
            ),
            stored = contactStored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(ShapePhrases.NO_QUERY_PATH),
                ShapeColumn.START to Refused(ShapePhrases.ANY),
            ) + ShapeColumn.READS.associateWith { NotStarted },
        )
    }

    /** D2: a plain value under a dotted name: read as stored. */
    val PLAIN = ShapeCase(
        "dotted-plain-name",
        declaration = Declaration(DottedNote::class.java, DottedNote::class.java),
        fragment = null,
        stored = contactStored,
        expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) + reads(contactStored, Leaf.RAW),
    )

    /**
     * D3: a sensitive value in an object named by its class, whose name holds dots: no query path names it either, so
     * the build refuses it.
     */
    val CLASS_ID: ShapeCase = run {
        val id = ClassIdCard::class.java.name
        val stored = Stored(
            state = """{"note":"${Shapes.PLAIN}","payment":{"$id":{"pan":"$PAN"}}}""",
            event = """{"note":"${Shapes.PLAIN}","payment":{"$id":{"pan":"$PAN"}}}""",
            leaves = mapOf("/payment/$id/pan" to PAN),
        )
        val wallet = ClassIdWallet::class.java.name
        val card = mapOf("type" to "object", "properties" to mapOf("pan" to sensitive))
        ShapeCase(
            "dotted-class-id",
            declaration = Declaration(ClassIdWallet::class.java, ClassIdWallet::class.java),
            fragment = fragmentOf(
                wallet,
                wallet,
                mapOf(
                    wallet to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "note" to mapOf("type" to "string"),
                            "payment" to mapOf("type" to "object", "properties" to mapOf(id to card)),
                        ),
                    ),
                ),
            ),
            stored = stored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(ShapePhrases.NO_QUERY_PATH),
                ShapeColumn.START to Refused(ShapePhrases.ANY),
            ) + ShapeColumn.READS.associateWith { NotStarted },
        )
    }

    /** The rows the start passes and every read then refuses (#7725), with what the reads say. */
    val FAILING_CLOSED: Map<ShapeCase, String> = mapOf(
        SENSITIVE to ShapePhrases.NO_QUERY_PATH,
        CLASS_ID to ShapePhrases.NO_QUERY_PATH,
    )

    val ALL: List<ShapeCase> = listOf(SENSITIVE, PLAIN, CLASS_ID)
}
