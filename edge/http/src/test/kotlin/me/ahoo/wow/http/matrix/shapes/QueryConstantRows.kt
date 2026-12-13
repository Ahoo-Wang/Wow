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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SnapshotProperties
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Accepted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused
import me.ahoo.wow.spi.json.WowJson

// The states of the query constants' shapes (#7704, #7716): the compiler's reading of Jackson's marks, each beside the
// constants the compiler writes for it (`<State>Properties`), which `:compiler`'s QueryPropertiesJacksonTest holds the
// generation to.

class QSetterState(val id: String, val note: String) {
    @set:JsonIgnore
    var secret: String = "q-setter-secret"
}

object QSetterStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
}

@Target(AnnotationTarget.PROPERTY_GETTER, AnnotationTarget.FIELD, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@JacksonAnnotationsInside
@JsonIgnore
annotation class QHidden

class QBundleState(val id: String, val note: String) {
    @get:QHidden
    val code: String = "q-bundle-code"
}

object QBundleStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
}

interface QCoded {
    @get:JsonIgnore
    val code: String
}

class QInheritedState(val id: String, val note: String) : QCoded {
    override val code: String = "q-inherited-code"
}

object QInheritedStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
}

class QSetBackState(val id: String, val note: String) : QCoded {
    @get:JsonIgnore(false)
    override val code: String = "q-set-back-code"
}

object QSetBackStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
    val STATE__CODE: QueryField<String> = QueryField.of("state.code")
}

open class QMemoed(@JsonIgnore open val memo: String)

class QAnewState(val id: String, val note: String) : QMemoed("q-anew-memo") {
    override val memo: String = "q-anew-memo"
}

object QAnewStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
    val STATE__MEMO: QueryField<String> = QueryField.of("state.memo")
}

@JsonIgnoreProperties("draft")
open class QDrafted {
    val draft: String = "q-drafted-draft"
}

class QDraftedState(val id: String, val note: String) : QDrafted()

object QDraftedStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
}

@JsonIgnoreProperties(value = ["draft"], allowGetters = true)
class QAllowGettersState(val id: String, val note: String) {
    val draft: String = "q-allow-getters-draft"
}

object QAllowGettersStateProperties : SnapshotProperties() {
    val STATE__ID: QueryField<String> = QueryField.of("state.id")
    val STATE__NOTE: QueryField<String> = QueryField.of("state.note")
    val STATE__DRAFT: QueryField<String> = QueryField.of("state.draft")
}

/**
 * The rows of a state's query constants (#7704, #7716): each state stored as Wow's JSON writes it, its constants as
 * the compiler writes them. The build holds the constants to the state's schema, the query takes each constant's
 * path, and every read gives a property Jackson writes as written and none it does not.
 */
object QueryConstantRows {
    private const val ID = "q-1"

    /**
     * A row of [state] (an instance, written by Wow's JSON into the snapshot and the event), whose [property] Jackson
     * writes or not, as [written] says; the query filters on each of [constants]' paths and on [byText].
     */
    private fun row(
        key: String,
        state: Any,
        property: String,
        value: String,
        written: Boolean,
        constants: SnapshotProperties,
        byText: Map<String, Any?> = emptyMap(),
    ): ShapeCase {
        val json = WowJson.mapper.writeValueAsString(state)
        val stored = Stored(json, json, mapOf("/$property" to value))
        val paths = constants.javaClass.declaredFields
            .filter { QueryField::class.java.isAssignableFrom(it.type) }
            .associate { field ->
                field.isAccessible = true
                val path = (field.get(constants) as QueryField<*>).path
                path to WowJson.mapper.readTree(json).at("/" + path.removePrefix("state.").replace('.', '/')).asString()
            } + byText
        return ShapeCase(
            key,
            declaration = Declaration(state.javaClass, state.javaClass),
            fragment = null,
            stored = stored,
            expected = mapOf(ShapeColumn.BUILD to Accepted, ShapeColumn.START to Accepted) +
                reads(stored, if (written) Leaf.RAW else Leaf.ABSENT),
            paths = paths,
        )
    }

    /**
     * Q1: a setter's `@JsonIgnore` drops the property: no constant, not written. Its `var` a sourcing function can
     * assign is then in no snapshot, so the build refuses the state (#9181); the compiler's constants for the mark are
     * `:compiler`'s QueryPropertiesJacksonTest's.
     */
    val SETTER_IGNORED = row(
        "constants-setter-ignored",
        QSetterState(ID, Shapes.PLAIN),
        "secret",
        "q-setter-secret",
        written = false,
        QSetterStateProperties,
    ).let { case ->
        ShapeCase(
            case.key,
            declaration = case.declaration,
            fragment = null,
            stored = case.stored,
            expected = mapOf(
                ShapeColumn.BUILD to Refused(ShapePhrases.UNHELD_MEMBER),
                ShapeColumn.START to NotStarted,
            ) + ShapeColumn.READS.associateWith { NotStarted },
            paths = case.paths,
        )
    }

    /** Q2: a `@JsonIgnore` an annotation bundles. */
    val BUNDLED = row(
        "constants-bundled-ignore",
        QBundleState(ID, Shapes.PLAIN),
        "code",
        "q-bundle-code",
        written = false,
        QBundleStateProperties,
    )

    /** Q3: an interface getter's `@JsonIgnore`, inherited. */
    val INHERITED = row(
        "constants-inherited-ignore",
        QInheritedState(ID, Shapes.PLAIN),
        "code",
        "q-inherited-code",
        written = false,
        QInheritedStateProperties,
    )

    /** Q4: the same set back with `@JsonIgnore(false)`: a constant, written. */
    val SET_BACK = row(
        "constants-set-back",
        QSetBackState(ID, Shapes.PLAIN),
        "code",
        "q-set-back-code",
        written = true,
        QSetBackStateProperties,
    )

    /** Q5: a property declared anew over a superclass's ignored one: a constant, written. */
    val DECLARED_ANEW = row(
        "constants-declared-anew",
        QAnewState(ID, Shapes.PLAIN),
        "memo",
        "q-anew-memo",
        written = true,
        QAnewStateProperties,
    )

    /** Q6: a superclass's `@JsonIgnoreProperties`. */
    val SUPERCLASS_IGNORED = row(
        "constants-superclass-ignore-properties",
        QDraftedState(ID, Shapes.PLAIN),
        "draft",
        "q-drafted-draft",
        written = false,
        QDraftedStateProperties,
    )

    /**
     * Q7: `@JsonIgnoreProperties(allowGetters = true)`: Wow's JSON writes the property, so it is described as
     * `readOnly`, read, and queried by its constant (#7717).
     */
    val ALLOW_GETTERS = row(
        "constants-allow-getters",
        QAllowGettersState(ID, Shapes.PLAIN),
        "draft",
        "q-allow-getters-draft",
        written = true,
        QAllowGettersStateProperties,
    )

    val ALL: List<ShapeCase> =
        listOf(SETTER_IGNORED, BUNDLED, INHERITED, SET_BACK, DECLARED_ANEW, SUPERCLASS_IGNORED, ALLOW_GETTERS)
}
