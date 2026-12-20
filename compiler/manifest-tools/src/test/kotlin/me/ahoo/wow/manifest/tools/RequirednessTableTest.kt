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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.JsonReadFailures
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.DatabindException
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.concurrent.atomic.AtomicReference

/** What the rows' references refer to. */
class AbsentCard(val holder: String)

class AbsentOptional(val card: Optional<AbsentCard>)

class AbsentNullableOptional(val card: Optional<AbsentCard>?)

class AbsentDefaultOptional(val card: Optional<AbsentCard> = Optional.empty())

class AbsentMarkedOptional(@param:JsonProperty(required = true) val card: Optional<AbsentCard>)

class AbsentMarkedNullableOptional(@param:JsonProperty(required = true) val card: Optional<AbsentCard>?)

class AbsentAtomic(val card: AtomicReference<AbsentCard>)

class AbsentNullableAtomic(val card: AtomicReference<AbsentCard>?)

class AbsentDefaultAtomic(val card: AtomicReference<AbsentCard> = AtomicReference())

class AbsentOptionalInt(val count: OptionalInt)

class AbsentNullableOptionalInt(val count: OptionalInt?)

class AbsentDefaultOptionalInt(val count: OptionalInt = OptionalInt.empty())

class AbsentOptionalLong(val count: OptionalLong)

class AbsentOptionalDouble(val amount: OptionalDouble)

class AbsentClass(val card: AbsentCard)

class AbsentNullableClass(val card: AbsentCard?)

class AbsentPrimitive(val count: Int)

class AbsentCollection(val tags: List<String>)

class AbsentMap(val labels: Map<String, String>)

class AbsentValueClass(val sku: Sku)

/** Properties of a class body, set after the class is built when a body has them. */
class AbsentBodyVar {
    var card: Optional<AbsentCard> = Optional.empty()
}

class AbsentNullableBodyVar {
    var card: Optional<AbsentCard>? = null
}

/**
 * A property is required in the schema exactly when Wow's readers refuse a body without it (#7813): the state reader
 * ([StateJson.mapper]) and the strict reader of a request's body ([JsonReadFailures.requestReader]). One row a kind of
 * property; each reads a body that leaves the property out through both readers, and sets what they do (refused, or
 * read as what) against what the schema says. The one kind required though a body may leave it out is a non-null
 * property of a Kotlin class body, which Wow's JSON always writes (#7706): the schema describes it as a writer holds it.
 */
class RequirednessTableTest {
    /** A kind of property: [property] of [type], and [body], a body that leaves it out and holds the rest. */
    private class Row(val kind: String, val type: Class<*>, val property: String, val body: String = "{}")

    /** What the readers do with a row's body, and what the schema says of its property. */
    private data class Outcome(val kind: String, val state: String, val request: String, val required: Boolean)

    private val requests = JsonReadFailures(WowJson.mapper).requestReader

    private fun schemaOf(type: Class<*>): Map<*, *> =
        SchemaIntrospectorFixtures.defOf(
            SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type)),
            type,
        )

    private fun Map<*, *>.requires(name: String): Boolean = (this["required"] as? List<*>).orEmpty().contains(name)

    /** What [read] gave for [row]'s property: its value as text, or [REFUSED]. */
    private fun valueOf(row: Row, read: () -> Any): String {
        val value = try {
            read()
        } catch (refused: DatabindException) {
            return REFUSED
        }
        val field = row.type.getDeclaredField(row.property).apply { isAccessible = true }
        return when (val held = field.get(value)) {
            is AtomicReference<*> -> "AtomicReference(${held.get()})"
            else -> "$held"
        }
    }

    private fun observe(row: Row): Outcome = Outcome(
        row.kind,
        valueOf(row) { StateJson.mapper.readValue(row.body, row.type) },
        valueOf(row) { requests.forType(row.type).readValue<Any>(row.body) },
        schemaOf(row.type).requires(row.property),
    )

    private val rows = listOf(
        Row("Optional<X>", AbsentOptional::class.java, "card"),
        Row("Optional<X>?", AbsentNullableOptional::class.java, "card"),
        Row("Optional<X> = default", AbsentDefaultOptional::class.java, "card"),
        Row("@JsonProperty(required = true) Optional<X>", AbsentMarkedOptional::class.java, "card"),
        Row("@JsonProperty(required = true) Optional<X>?", AbsentMarkedNullableOptional::class.java, "card"),
        Row("AtomicReference<X>", AbsentAtomic::class.java, "card"),
        Row("AtomicReference<X>?", AbsentNullableAtomic::class.java, "card"),
        Row("AtomicReference<X> = default", AbsentDefaultAtomic::class.java, "card"),
        Row("OptionalInt", AbsentOptionalInt::class.java, "count"),
        Row("OptionalInt?", AbsentNullableOptionalInt::class.java, "count"),
        Row("OptionalInt = default", AbsentDefaultOptionalInt::class.java, "count"),
        Row("OptionalLong", AbsentOptionalLong::class.java, "count"),
        Row("OptionalDouble", AbsentOptionalDouble::class.java, "amount"),
        Row("X", AbsentClass::class.java, "card"),
        Row("X?", AbsentNullableClass::class.java, "card"),
        Row("Int", AbsentPrimitive::class.java, "count"),
        Row("List<String>", AbsentCollection::class.java, "tags"),
        Row("Map<String, String>", AbsentMap::class.java, "labels"),
        Row("value class", AbsentValueClass::class.java, "sku"),
        Row("Java creator: Optional<String>", JavaNullsRecord::class.java, "maybe", """{"count":1}"""),
        Row("Java creator: String", JavaNullsRecord::class.java, "plain", """{"count":1}"""),
        Row("Java creator: int", JavaNullsRecord::class.java, "count"),
        Row("var of a class body: Optional<X>", AbsentBodyVar::class.java, "card"),
        Row("var of a class body: Optional<X>?", AbsentNullableBodyVar::class.java, "card"),
    )

    @Test
    fun `each kind of property is required exactly when Wow's readers refuse a body without it`() {
        rows.map(::observe).assert().containsExactly(
            Outcome("Optional<X>", "Optional.empty", "Optional.empty", false),
            Outcome("Optional<X>?", "null", "null", false),
            Outcome("Optional<X> = default", "Optional.empty", "Optional.empty", false),
            // The Kotlin module gives a reference's empty value before it holds `required`.
            Outcome("@JsonProperty(required = true) Optional<X>", "Optional.empty", "Optional.empty", false),
            // A nullable one is given `null`, which `required` refuses.
            Outcome("@JsonProperty(required = true) Optional<X>?", REFUSED, REFUSED, true),
            Outcome("AtomicReference<X>", "AtomicReference(null)", "AtomicReference(null)", false),
            Outcome("AtomicReference<X>?", "null", "null", false),
            Outcome("AtomicReference<X> = default", "AtomicReference(null)", "AtomicReference(null)", false),
            Outcome("OptionalInt", "OptionalInt.empty", "OptionalInt.empty", false),
            Outcome("OptionalInt?", "null", "null", false),
            Outcome("OptionalInt = default", "OptionalInt.empty", "OptionalInt.empty", false),
            Outcome("OptionalLong", "OptionalLong.empty", "OptionalLong.empty", false),
            Outcome("OptionalDouble", "OptionalDouble.empty", "OptionalDouble.empty", false),
            Outcome("X", REFUSED, REFUSED, true),
            Outcome("X?", "null", "null", false),
            Outcome("Int", REFUSED, REFUSED, true),
            Outcome("List<String>", REFUSED, REFUSED, true),
            Outcome("Map<String, String>", REFUSED, REFUSED, true),
            Outcome("value class", REFUSED, REFUSED, true),
            Outcome("Java creator: Optional<String>", "Optional.empty", "Optional.empty", false),
            Outcome("Java creator: String", "null", "null", false),
            Outcome("Java creator: int", REFUSED, REFUSED, true),
            // Always written, so described as a writer holds it (#7706), though a body may leave it out.
            Outcome("var of a class body: Optional<X>", "Optional.empty", "Optional.empty", true),
            Outcome("var of a class body: Optional<X>?", "null", "null", false),
        )
    }

    private companion object {
        const val REFUSED = "refused"
    }
}
