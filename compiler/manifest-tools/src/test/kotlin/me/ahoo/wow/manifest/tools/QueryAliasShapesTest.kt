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
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.QueryAliasPlaces
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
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
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val previous: AliasedAddress? = null,
    val shipping: AliasedAddress,
)

/** A second place no query path names: a property whose JSON name holds a dot, which the reader leaves out. */
data class AliasedDotted(@JsonProperty("old.box") val box: AliasedAddress, val shipping: AliasedAddress)

/** The aliased class in two lists: two places, each at its list's path. */
data class AliasedListsTwice(val shipping: List<AliasedAddress>, val billing: List<AliasedAddress>)

/** An event property aliased as a system field of the events model. */
data class Stamped(@field:QueryAlias("commitTime") val at: Long)

/** An alias that is the path of an access attribute the aggregate declares, which its state's `@Access` member is. */
data class RegionAliasState(@field:QueryAlias("access.region") val area: String) {
    @Access fun region(): String = area
}

/**
 * The build and the reader agree on the aliases a query model refuses (#7577, as #6555 for the shapes): each shape's
 * `$defs`, as `manifest-tools` writes them, beside the build's verdict, are the snapshot
 * `query-keywords/query-aliases.json`, which `:query` copies (`ManifestFixturesTest`) and reads through its own models
 * (`QueryAliasContractTest`), asserting the reader refuses exactly the shapes the build refuses. A shape's `$defs` are
 * written as a context's command's, which no query model holds and the build does not check, so a shape the build
 * refuses as a state or as events still has the `$defs` the reader would meet. Regenerate the snapshot with
 * `./gradlew :manifest-tools:test --tests "*QueryAliasShapesTest" -Dwow-test.snapshot.update=true`, then copy it to
 * `query/query/src/test/resources/manifest/`. The system fields the build checks beside a model's payload are the
 * snapshot `query-keywords/query-alias-system-fields.json`, which `:query` compares with its profiles.
 */
class QueryAliasShapesTest {
    /**
     * A shape: the [model] that holds it ("state" or "events"), its [roots]' classes, whether the build refuses it, the
     * [access] attributes its aggregate declares, and whether each root is the one event of an aggregate of its own.
     */
    private class Shape(
        val model: String,
        val roots: List<Class<*>>,
        val refused: Boolean,
        val access: List<String> = emptyList(),
        val aggregatePerRoot: Boolean = false,
        val unwritten: Boolean = false,
    )

    private fun state(root: Class<*>, refused: Boolean, access: List<String> = emptyList(), unwritten: Boolean = false) =
        Shape(STATE, listOf(root), refused, access, unwritten = unwritten)

    private fun events(vararg roots: Class<*>, refused: Boolean) = Shape(EVENTS, roots.toList(), refused)

    private val shapes: Map<String, Shape> = linkedMapOf(
        "one place" to state(OneAddressState::class.java, false),
        "two places" to state(TwoAddressesState::class.java, true),
        "a list" to state(AliasedList::class.java, false),
        "a class in two lists" to state(AliasedListsTwice::class.java, true),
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
        "a writeOnly second place" to state(AliasedWriteOnly::class.java, false, unwritten = true),
        "a dotted second place" to state(AliasedDotted::class.java, false),
        "another field's path" to state(TakenNameState::class.java, true),
        "its own path" to state(OwnPathState::class.java, true),
        "a system field's path" to state(SystemNameState::class.java, true),
        "an access attribute's path" to state(RegionAliasState::class.java, true, access = listOf("region")),
        "two events under one name" to events(Shipped::class.java, Reshipped::class.java, refused = false),
        "two events under two names" to events(Shipped::class.java, Billed::class.java, refused = true),
        "one event at two properties" to events(Relocate::class.java, refused = true),
        "an event's map" to events(Booked::class.java, refused = true),
        "an events system field's path" to events(Stamped::class.java, refused = true),
        "another body field's path" to events(Retitled::class.java, refused = true),
        "two aggregates' events under two names" to
            Shape(EVENTS, listOf(Shipped::class.java, Billed::class.java), false, aggregatePerRoot = true),
        "a state alias across two events under two names" to
            events(StateShipped::class.java, StateBilled::class.java, refused = false),
        "a state alias in one event at two properties" to events(StateRelocate::class.java, refused = false),
        "a state alias in an event's map" to events(StateBooked::class.java, refused = false),
        "an events alias in a state at two places and a map" to state(EventAliasedState::class.java, false),
        "both aliases on a class in state" to state(BothAliasedState::class.java, false),
        "both aliases on a class across two events under two names" to
            events(BothShipped::class.java, BothBilled::class.java, refused = true),
    )

    private val mapper = jacksonObjectMapper()

    private fun introspector() = SchemaIntrospector(javaClass.classLoader, OVERRIDES)

    private fun eventsAggregate(name: String, roots: List<Class<*>>, access: List<AccessAttributeManifest>) =
        AggregateManifest(
            name,
            state = StateManifest(schemaRef(OneAddressState::class.java.name)),
            events = roots.map { EventManifest(it.simpleName, schema = schemaRef(it.name)) },
            access = access,
        )

    /** The build's verdict on [shape]: whether generating it as a state, or as aggregates' events, fails. */
    private fun refuses(shape: Shape): Boolean {
        val access = shape.access.map { AccessAttributeManifest(it, AccessAttributeManifest.Type.STRING) }
        val aggregates = when {
            shape.model == STATE -> {
                val state = StateManifest(schemaRef(shape.roots.single().name))
                listOf(AggregateManifest("plan", state = state, access = access))
            }
            shape.aggregatePerRoot -> shape.roots.mapIndexed { index, root ->
                eventsAggregate("plan$index", listOf(root), access)
            }
            else -> listOf(eventsAggregate("plan", shape.roots, access))
        }
        val contexts = listOf(ContextManifest("shop", aggregates = aggregates))
        val failure = runCatching { introspector().complete(Manifest(contexts = contexts)) }.exceptionOrNull()
        if (shape.unwritten) {
            // The build refuses a state class that reads a value Wow's JSON does not write first (#9143); a declared
            // schema that marks a written property write-only still reaches the aliases' check, asked alone.
            failure?.message.assert().contains("States whose classes read a value Wow's JSON leaves out")
            return QueryAliasPlaces.problems(contexts, defsOf(shape)).isNotEmpty()
        }
        failure ?: return false
        failure.message.orEmpty().assert().contains("Query aliases a query model would refuse")
        return true
    }

    private fun defsOf(shape: Shape): Map<String, Any?> = written(shape).defs

    /** The `$defs` of [shape]'s roots as the build writes them, each written as a context's command, which is not checked. */
    private fun written(shape: Shape): Manifest = introspector().complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    commands = shape.roots.map { CommandManifest(it.simpleName, schema = schemaRef(it.name)) },
                ),
            ),
        ),
    )

    @Test
    fun `each shape's defs and the build's verdict are the snapshot the query module reads`() {
        val generated = shapes.mapValues { (_, shape) ->
            refuses(shape).assert().describedAs(shape.roots.joinToString()).isEqualTo(shape.refused)
            val written = written(shape)
            mapOf(
                "model" to shape.model,
                "roots" to written.contexts.single().commands.map { Manifest.schemaKey(it.schema) },
                "refused" to shape.refused,
                "access" to shape.access,
                "aggregatePerRoot" to shape.aggregatePerRoot,
                "defs" to written.defs,
            )
        }
        matchSnapshot(SNAPSHOT, generated)
    }

    @Test
    fun `the system fields the build checks are a snapshot the query module compares with its profiles`() {
        val plan = eventsAggregate(
            "plan",
            listOf(Shipped::class.java),
            listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
        )
        val fields = QueryAliasPlaces.systemFields(listOf(ContextManifest("shop", aggregates = listOf(plan))))
        fields.keys.assert().containsExactly("shop.plan state", "shop.plan events")
        matchSnapshot(SYSTEM_SNAPSHOT, fields.mapValues { (_, names) -> names.sorted() })
    }

    /** Writes [generated] to [snapshot] when asked, and holds it equal to the snapshot. */
    private fun matchSnapshot(snapshot: Path, generated: Any) {
        val text = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(generated) + "\n"
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            snapshot.toFile().writeText(text)
        }
        mapper.readValue(text, Map::class.java).assert().isEqualTo(mapper.readValue(snapshot.toFile(), Map::class.java))
    }

    @Test
    fun `the shapes walk every branch the reader reads`() {
        val defs = mapper.writeValueAsString(shapes.values.map(::defsOf))
        listOf(
            "\"anyOf\"",
            "\"x-wow-type-id\"",
            "\"prefixItems\"",
            "\"additionalProperties\"",
            "\"writeOnly\"",
            "\"old.box\""
        )
            .forEach { keyword -> defs.assert().describedAs(keyword).contains(keyword) }
        defs.assert().doesNotContain("\"allOf\"")
    }

    private companion object {
        const val STATE = "state"
        const val EVENTS = "events"
        val SNAPSHOT: Path = Path.of("src", "test", "resources", "query-keywords", "query-aliases.json")
        val SYSTEM_SNAPSHOT: Path =
            Path.of("src", "test", "resources", "query-keywords", "query-alias-system-fields.json")

        /** The schema of [Town], as `wow { schemaOverrides }` declares a value class's. */
        val OVERRIDES = mapOf(Town::class.java.name to """{"type":"string"}""")
    }
}
