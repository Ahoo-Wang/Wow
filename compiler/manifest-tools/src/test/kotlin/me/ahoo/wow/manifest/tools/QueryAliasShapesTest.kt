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
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

data class AliasedList(val shipping: List<AliasedAddress>)

data class AliasedNullable(val shipping: AliasedAddress?)

data class AliasedNullableTwice(val shipping: AliasedAddress?, val billing: AliasedAddress?)

/** A sealed type whose subtypes hold the aliased class under one name: one place, as union alternatives are. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface OneNameDelivery {
    @JsonTypeName("home")
    data class Home(val address: AliasedAddress) : OneNameDelivery

    @JsonTypeName("office")
    data class Office(val address: AliasedAddress) : OneNameDelivery
}

data class AliasedSealedOneName(val delivery: OneNameDelivery)

/** A sealed type whose subtypes hold the aliased class under two names: two places. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface TwoNameDelivery {
    @JsonTypeName("home")
    data class Home(val home: AliasedAddress) : TwoNameDelivery

    @JsonTypeName("office")
    data class Office(val office: AliasedAddress) : TwoNameDelivery
}

data class AliasedSealedTwoNames(val delivery: TwoNameDelivery)

/** A value class, written as its string; the alias on a property of its type. */
@JvmInline
value class Town(val value: String)

data class TownAddress(@field:QueryAlias("state.shipping.town") val town: Town)

data class AliasedValueClassTwice(val shipping: TownAddress, val billing: TownAddress)

data class AliasedUnwrapped(@JsonUnwrapped val shipping: AliasedAddress)

data class AliasedUnwrappedTwice(
    @JsonUnwrapped(prefix = "home_") val home: AliasedAddress,
    @JsonUnwrapped(prefix = "work_") val work: AliasedAddress,
)

/** A type id in a wrapper array: its value at the array's tuple position. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface ArrayDelivery {
    @JsonTypeName("home")
    data class Home(val address: AliasedAddress) : ArrayDelivery
}

data class AliasedWrapperArray(val delivery: ArrayDelivery)

/** Wrapper-array subtypes holding the aliased class under two names: two places, each at a tuple position. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
sealed interface TwoNameArrayDelivery {
    @JsonTypeName("home")
    data class Home(val home: AliasedAddress) : TwoNameArrayDelivery

    @JsonTypeName("office")
    data class Office(val office: AliasedAddress) : TwoNameArrayDelivery
}

data class AliasedWrapperArrayTwoNames(val delivery: TwoNameArrayDelivery)

/** A type id in a wrapper object: its value under the type id's property. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
sealed interface ObjectDelivery {
    @JsonTypeName("home")
    data class Home(val address: AliasedAddress) : ObjectDelivery
}

data class AliasedWrapperObject(val delivery: ObjectDelivery)

/** A second place the reader never reads: a property Jackson reads and never writes. */
data class AliasedWriteOnly(
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val previous: AliasedAddress?,
    val shipping: AliasedAddress,
)

/** A second place no query path names: a property whose JSON name holds a dot, which the reader leaves out. */
data class AliasedDotted(@JsonProperty("old.box") val box: AliasedAddress, val shipping: AliasedAddress)

/**
 * The build and the reader agree on the aliases a query model refuses (#7577, as #6555 for the shapes): each shape's
 * `$defs`, as `manifest-tools` writes them, beside the build's verdict, are the snapshot
 * `query-keywords/query-aliases.json`, which `:query` copies (`ManifestFixturesTest`) and reads through its own models
 * (`QueryAliasContractTest`), asserting the reader refuses exactly the shapes the build refuses. A shape's `$defs` are
 * written as a context's command's, which no query model holds and the build does not check, so a shape the build
 * refuses as a state or as events still has the `$defs` the reader would meet. Regenerate the snapshot with
 * `./gradlew :manifest-tools:test --tests "*QueryAliasShapesTest" -Dwow-test.snapshot.update=true`, then copy it to
 * `query/query/src/test/resources/manifest/`.
 */
class QueryAliasShapesTest {
    /** A shape: the [model] that holds it ("state" or "events"), its [roots] by class, and whether the build refuses it. */
    private class Shape(val model: String, val roots: List<Class<*>>, val refused: Boolean)

    private fun state(root: Class<*>, refused: Boolean) = Shape(STATE, listOf(root), refused)

    private val shapes: Map<String, Shape> = linkedMapOf(
        "one place" to state(OneAddressState::class.java, false),
        "two places" to state(TwoAddressesState::class.java, true),
        "a list" to state(AliasedList::class.java, false),
        "a nullable" to state(AliasedNullable::class.java, false),
        "a nullable at two places" to state(AliasedNullableTwice::class.java, true),
        "a sealed type's subtypes under one name" to state(AliasedSealedOneName::class.java, false),
        "a sealed type's subtypes under two names" to state(AliasedSealedTwoNames::class.java, true),
        "a value class at two places" to state(AliasedValueClassTwice::class.java, true),
        "an unwrapped member" to state(AliasedUnwrapped::class.java, false),
        "two unwrapped members" to state(AliasedUnwrappedTwice::class.java, true),
        "a wrapper-array type id" to state(AliasedWrapperArray::class.java, false),
        "a wrapper-array type id under two names" to state(AliasedWrapperArrayTwoNames::class.java, true),
        "a wrapper-object type id" to state(AliasedWrapperObject::class.java, false),
        "a recursive class" to state(AliasedBranch::class.java, false),
        "a map" to state(AddressBookState::class.java, true),
        "a writeOnly second place" to state(AliasedWriteOnly::class.java, false),
        "a dotted second place" to state(AliasedDotted::class.java, false),
        "another field's path" to state(TakenNameState::class.java, true),
        "its own path" to state(OwnPathState::class.java, true),
        "a system field's path" to state(SystemNameState::class.java, true),
        "two events under one name" to Shape(EVENTS, listOf(Shipped::class.java, Reshipped::class.java), false),
        "two events under two names" to Shape(EVENTS, listOf(Shipped::class.java, Billed::class.java), true),
    )

    private val mapper = jacksonObjectMapper()

    private fun introspector() = SchemaIntrospector(javaClass.classLoader, OVERRIDES)

    /** The build's verdict on [shape]: whether generating it as a state, or as an aggregate's events, fails. */
    private fun refuses(shape: Shape): Boolean {
        val aggregate = if (shape.model == STATE) {
            AggregateManifest("plan", state = StateManifest(schemaRef(shape.roots.single().name)))
        } else {
            AggregateManifest(
                "plan",
                state = StateManifest(schemaRef(OneAddressState::class.java.name)),
                events = shape.roots.map { EventManifest(it.simpleName, schema = schemaRef(it.name)) },
            )
        }
        val failure = runCatching {
            introspector().complete(Manifest(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate)))))
        }.exceptionOrNull() ?: return false
        failure.message.orEmpty().assert().contains("Query aliases a query model would refuse")
        return true
    }

    /** The `$defs` of [shape]'s roots as the build writes them, each written as a context's command, which is not checked. */
    private fun defsOf(shape: Shape): Map<String, Any?> = introspector().complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    commands = shape.roots.map { CommandManifest(it.simpleName, schema = schemaRef(it.name)) },
                ),
            ),
        ),
    ).defs

    @Test
    fun `each shape's defs and the build's verdict are the snapshot the query module reads`() {
        val generated = shapes.mapValues { (_, shape) ->
            refuses(shape).assert().describedAs(shape.roots.joinToString()).isEqualTo(shape.refused)
            mapOf(
                "model" to shape.model,
                "roots" to shape.roots.map { it.name },
                "refused" to shape.refused,
                "defs" to defsOf(shape),
            )
        }
        val text = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(generated) + "\n"
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            SNAPSHOT.toFile().writeText(text)
        }
        mapper.readValue(text, Map::class.java).assert().isEqualTo(mapper.readValue(SNAPSHOT.toFile(), Map::class.java))
    }

    @Test
    fun `the shapes walk every branch the reader reads`() {
        val defs = mapper.writeValueAsString(shapes.values.map(::defsOf))
        listOf("\"anyOf\"", "\"allOf\"", "\"prefixItems\"", "\"additionalProperties\"", "\"writeOnly\"", "\"old.box\"")
            .forEach { keyword -> defs.assert().describedAs(keyword).contains(keyword) }
    }

    private companion object {
        const val STATE = "state"
        const val EVENTS = "events"
        val SNAPSHOT: Path = Path.of("src", "test", "resources", "query-keywords", "query-aliases.json")

        /** The schema of [Town], as `wow { schemaOverrides }` declares a value class's. */
        val OVERRIDES = mapOf(Town::class.java.name to """{"type":"string"}""")
    }
}
