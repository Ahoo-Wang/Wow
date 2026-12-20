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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.QueryAliasPlaces
import me.ahoo.wow.manifest.tools.schema.QueryKeywords
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** An address whose `town` was renamed `city`, the old query path kept: an absolute path, written on the class. */
data class AliasedAddress(@field:QueryAlias("state.shipping.town") val city: String)

/** An address carrying an events-model alias, for shapes that test events-model alias rules. */
data class EventAliasedAddress(@field:QueryAlias("events.body.shipping.town") val city: String)

/** A shared class carrying one alias for the snapshot model and one for the events model. */
data class BothAliasedAddress(@field:QueryAlias("state.shipping.town", "events.body.shipping.town") val city: String)

/** The class at two places: the alias names `state.shipping.city` and `state.billing.city`. */
data class TwoAddressesState(val shipping: AliasedAddress, val billing: AliasedAddress)

/** A state holding an events-aliased class at two places and under a map: the snapshot model ignores `events.` aliases. */
data class EventAliasedState(
    val shipping: EventAliasedAddress,
    val billing: EventAliasedAddress,
    val addresses: Map<String, EventAliasedAddress>,
)

/** A state holding the dual-aliased class at one place. */
data class BothAliasedState(val shipping: BothAliasedAddress)

/** The class at one place: the alias names one field. */
data class OneAddressState(val shipping: AliasedAddress, val note: String)

/** The class at one place through a list, whose items are at the list's path: the alias names one field. */
data class AddressListState(val shipping: List<AliasedAddress>, val note: String)

/** The class under a map's values, whose keys no alias can name. */
data class AddressBookState(val addresses: Map<String, AliasedAddress>)

/** A recursive type whose alias is read at its first level only, as the reader reads a recursion: one field. */
data class AliasedBranch(@field:QueryAlias("state.title") val label: String, val children: List<AliasedBranch>)

data class Shipped(val shipping: EventAliasedAddress)

data class Reshipped(val shipping: EventAliasedAddress)

data class Billed(val billing: EventAliasedAddress)

data class Relocate(val from: EventAliasedAddress, val to: EventAliasedAddress)

data class StateShipped(val shipping: AliasedAddress)

data class StateBilled(val billing: AliasedAddress)

data class StateRelocate(val from: AliasedAddress, val to: AliasedAddress)

data class StateBooked(val addresses: Map<String, AliasedAddress>)

data class BothShipped(val shipping: BothAliasedAddress)

data class BothBilled(val billing: BothAliasedAddress)

/** An alias that is the path of another field of the state: it would name that field and its own. */
data class TakenNameState(@field:QueryAlias("state.name") val title: String, val name: String)

/** An alias that is the field's own path. */
data class OwnPathState(@field:QueryAlias("state.code") val code: String)

/** An alias that is a system field of the snapshot model, and one of the operator's. */
data class SystemNameState(
    @field:QueryAlias("tenantId") val owner: String,
    @field:QueryAlias("operator.id") val by: String,
)

/** An event whose alias names another of its fields only where a mask would read it, at `state`, which no model does. */
data class Renamed(@field:QueryAlias("state.customer") val buyer: String, val customer: String)

/** An alias that is no query path: a space in a segment. */
data class SpacedAliasState(@field:QueryAlias("state.old name") val name: String)

/** An alias that is no query path: a trailing dot. */
data class TrailingDotAliasState(@field:QueryAlias("state.old.") val code: String)

/** An event holding the events-aliased class under a map's values. */
data class Booked(val addresses: Map<String, EventAliasedAddress>)

/** An event whose alias is the path of another of its fields in the events model. */
data class Retitled(@field:QueryAlias("events.body.label") val title: String, val label: String)

/**
 * A `@QueryAlias` value is the full query path of one field, written on the property's schema in its class's
 * definition. On a class held at two places of one payload, or under a map's values, it names several fields or a
 * key no path names, which the reader refuses for the state's snapshots, an aggregate's events and each masked
 * payload alike, so every query and every masked read of the payload failed (#7577). The generation refuses it
 * instead, naming the payload and the places.
 */
class QueryAliasPlacesTest {
    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun refusal(fragment: Manifest): String =
        assertThrows<IllegalStateException> { complete(fragment) }.message.orEmpty()

    private fun aggregate(
        state: Class<*>,
        events: List<Class<*>> = emptyList(),
        commands: List<Class<*>> = emptyList(),
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(state.name)),
                        events = events.map { EventManifest(it.simpleName, schema = schemaRef(it.name)) },
                        commands = commands.map { CommandManifest(it.simpleName, schema = schemaRef(it.name)) },
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `an alias on a class a state holds at two places fails the generation, naming both`() {
        refusal(stateFragment(TwoAddressesState::class.java)).assert().contains(
            "Query aliases a query model would refuse",
            "shop.plan state: the alias [state.shipping.town] names state.billing.city and state.shipping.city",
            "Put the alias on a property held at one place",
        )
    }

    @Test
    fun `an alias under a map's values fails the generation`() {
        refusal(stateFragment(AddressBookState::class.java)).assert().contains(
            "shop.plan state: the alias [state.shipping.town] of state.addresses.{key}.city is under a map's values",
        )
    }

    @Test
    fun `an alias two events hold under different names fails the generation, naming both events`() {
        refusal(aggregate(OneAddressState::class.java, events = listOf(Shipped::class.java, Billed::class.java)))
            .assert().contains(
                "shop.plan events: the alias [events.body.shipping.town] names events.body.shipping.city (event Shipped) " +
                    "and events.body.billing.city (event Billed)",
            )
            .doesNotContain("shop.plan state")
    }

    @Test
    fun `a state alias on a class shared with events at two places or under a map is generated`() {
        complete(
            aggregate(
                OneAddressState::class.java,
                events = listOf(
                    StateShipped::class.java,
                    StateBilled::class.java,
                    StateRelocate::class.java,
                    StateBooked::class.java,
                ),
            ),
        ).defs.keys.assert().contains(
            "shop.plan",
            "shop.plan.StateShipped",
            "shop.plan.StateBilled",
            "shop.plan.StateRelocate",
            "shop.plan.StateBooked",
        )
    }

    @Test
    fun `an events alias on a class a state holds at two places or under a map is generated`() {
        complete(aggregate(EventAliasedState::class.java, events = listOf(Shipped::class.java)))
            .defs.keys.assert().contains("shop.plan", "shop.plan.Shipped")
    }

    @Test
    fun `a class with both a state alias and an events alias is checked in each model for its own alias only`() {
        complete(aggregate(BothAliasedState::class.java, events = listOf(BothShipped::class.java)))
            .defs.keys.assert().contains("shop.plan", "shop.plan.BothShipped")
        refusal(
            aggregate(BothAliasedState::class.java, events = listOf(BothShipped::class.java, BothBilled::class.java)),
        ).assert().contains(
            "shop.plan events: the alias [events.body.shipping.town] names events.body.shipping.city " +
                "(event BothShipped) and events.body.billing.city (event BothBilled)",
        ).doesNotContain("state.shipping.town")
    }

    @Test
    fun `an alias a command holds at two places is generated, as no query model holds a command`() {
        complete(aggregate(OneAddressState::class.java, commands = listOf(Relocate::class.java)))
            .defs.keys.assert().contains("shop.plan.Relocate")
    }

    @Test
    fun `an alias that is the path of a field, its own or another's, fails the generation`() {
        refusal(stateFragment(TakenNameState::class.java)).assert().contains(
            "shop.plan state: the alias [state.name] of state.title names the field state.name",
        )
        refusal(stateFragment(OwnPathState::class.java)).assert().contains(
            "shop.plan state: the alias [state.code] of state.code names the field state.code",
        )
    }

    @Test
    fun `an alias that is a system field's path fails the generation`() {
        refusal(stateFragment(SystemNameState::class.java)).assert().contains(
            "shop.plan state: the alias [tenantId] of state.owner names the system field tenantId",
            "shop.plan state: the alias [operator.id] of state.by names the system field operator.id",
        )
    }

    @Test
    fun `an alias that is the path of another field of the events model fails the generation`() {
        refusal(aggregate(OneAddressState::class.java, events = listOf(Retitled::class.java))).assert().contains(
            "shop.plan events: the alias [events.body.label] of events.body.title (event Retitled) names the field " +
                "events.body.label",
        )
        // A mask reads no alias, so another field of the event at `state`, where only a mask would read it, is none.
        complete(aggregate(OneAddressState::class.java, events = listOf(Renamed::class.java)))
    }

    @Test
    fun `an alias that is no query path fails the generation, naming the property`() {
        refusal(stateFragment(SpacedAliasState::class.java)).assert().contains(
            "${SpacedAliasState::class.java.name}.name declares the alias [state.old name], which is no query path",
        )
        refusal(stateFragment(TrailingDotAliasState::class.java)).assert().contains(
            "${TrailingDotAliasState::class.java.name}.code declares the alias [state.old.], which is no query path",
        )
    }

    /** The contexts of one aggregate `shop.plan` whose state is the definition [state]. */
    private fun plan(state: String): List<ContextManifest> {
        val plan = AggregateManifest("plan", state = StateManifest(schemaRef(state)))
        return listOf(ContextManifest("shop", aggregates = listOf(plan)))
    }

    @Test
    fun `an alias under a map's values of an event names the event`() {
        refusal(aggregate(OneAddressState::class.java, events = listOf(Booked::class.java))).assert().contains(
            "shop.plan events: the alias [events.body.shipping.town] of events.body.addresses.{key}.city (event Booked) " +
                "is under a map's values",
        )
    }

    @Test
    fun `an alias a hand-written definition carries that is no query path is refused by the walk`() {
        val name = mapOf("type" to "string", QueryKeywords.ALIAS_KEYWORD to listOf("state.old name"))
        val defs = mapOf("Plan" to mapOf("type" to "object", "properties" to mapOf("name" to name)))
        QueryAliasPlaces.problems(plan("Plan"), defs).assert().containsExactly(
            "shop.plan state: the alias [state.old name] of state.name is no query path",
        )
        // A malformed alias of the other model's root is still refused by syntax validation before root filtering.
        val eventsPlan = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef("Empty")),
            events = listOf(EventManifest("Changed", schema = schemaRef("Plan"))),
        )
        val eventsDefs = defs + ("Empty" to mapOf("type" to "object", "properties" to emptyMap<String, Any?>()))
        QueryAliasPlaces.problems(listOf(ContextManifest("shop", aggregates = listOf(eventsPlan))), eventsDefs)
            .assert().containsExactly(
                "shop.plan events: the alias [state.old name] of events.body.name (event Changed) is no query path",
            )
    }

    @Test
    fun `a property of any value, as a schema override may write it, holds no alias the walk follows`() {
        val city = mapOf("type" to "string", QueryKeywords.ALIAS_KEYWORD to listOf("state.shipping.town"))
        // `{}`, any value: a boolean schema `true` is refused by the reader and in a schema override by the build.
        val note = emptyMap<String, Any?>()
        val defs = mapOf("Plan" to mapOf("type" to "object", "properties" to mapOf("note" to note, "city" to city)))
        QueryAliasPlaces.problems(plan("Plan"), defs).assert().isEmpty()
    }

    @Test
    fun `an alias the oneOf alternatives of a schema hold under two names is refused, as the reader reads oneOf`() {
        // The generator writes no oneOf; a schema override can, and the reader reads its alternatives at their path.
        val city = mapOf("type" to "string", QueryKeywords.ALIAS_KEYWORD to listOf("state.shipping.town"))
        val address = mapOf("type" to "object", "properties" to mapOf("city" to city))
        val defs = mapOf(
            "Plan" to mapOf(
                "oneOf" to listOf(
                    mapOf("type" to "object", "properties" to mapOf("home" to address)),
                    mapOf("type" to "object", "properties" to mapOf("office" to address)),
                ),
            ),
        )
        QueryAliasPlaces.problems(plan("Plan"), defs).assert().containsExactly(
            "shop.plan state: the alias [state.shipping.town] names state.home.city and state.office.city",
        )
    }

    @Test
    fun `an alias at one place, through a list, in events under one name or below a recursion, is generated`() {
        complete(stateFragment(OneAddressState::class.java))
        complete(stateFragment(AddressListState::class.java))
        complete(stateFragment(AliasedBranch::class.java))
        val sameName = listOf(Shipped::class.java, Reshipped::class.java)
        val events = complete(aggregate(OneAddressState::class.java, events = sameName))
        events.defs.keys.assert().contains("shop.plan", "shop.plan.Shipped")
    }

    @Test
    fun `an alias below a property write-only through a reference or a part holds no place, as the reader reads none`() {
        val city = mapOf("type" to "string", QueryKeywords.ALIAS_KEYWORD to listOf("state.shipping.town"))
        val address = mapOf("type" to "object", "properties" to mapOf("city" to city))
        val defs = mapOf(
            "Plan" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "home" to address,
                    "office" to mapOf("\$ref" to "#/\$defs/Secret"),
                    "spare" to mapOf("allOf" to listOf(address, mapOf("writeOnly" to true))),
                ),
            ),
            "Secret" to address + ("writeOnly" to true),
        )
        QueryAliasPlaces.problems(plan("Plan"), defs).assert().isEmpty()
    }

    class DeprecatedOverrideValue(val oldCode: String)
    class DeprecatedOverrideMapState(val id: String, val entries: Map<String, DeprecatedOverrideValue>)

    @Test
    fun `a deprecated field under a map's values is refused in state and events models (#8092)`() {
        val entry = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "oldCode" to mapOf("type" to "string", "deprecated" to true),
                "currentCode" to mapOf("type" to "string", "deprecated" to false),
            ),
        )
        val defs = mapOf(
            "Plan" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "legacy" to mapOf("type" to "string", "deprecated" to true),
                    "entries" to mapOf("type" to "object", "additionalProperties" to entry),
                ),
            ),
            "Empty" to mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
        )
        QueryAliasPlaces.problems(plan("Plan"), defs).assert().containsExactly(
            "shop.plan state: the deprecated field state.entries.{key}.oldCode is under a map's values",
        )

        val eventsPlan = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef("Empty")),
            events = listOf(EventManifest("Changed", schema = schemaRef("Plan"))),
        )
        QueryAliasPlaces.problems(listOf(ContextManifest("shop", aggregates = listOf(eventsPlan))), defs)
            .assert().containsExactly(
                "shop.plan events: the deprecated field events.body.entries.{key}.oldCode (event Changed) " +
                    "is under a map's values",
            )

        // End-to-end through SchemaIntrospector with a schema override declaring deprecated: true.
        val override = """{"type":"object","properties":{"oldCode":{"type":"string","deprecated":true}}}"""
        val introspector = SchemaIntrospector(
            javaClass.classLoader,
            schemaOverrides = mapOf(DeprecatedOverrideValue::class.java.name to override),
        )
        val error = org.junit.jupiter.api.assertThrows<IllegalStateException> {
            introspector.complete(stateFragment(DeprecatedOverrideMapState::class.java))
        }
        error.message.assert().contains(
            "the deprecated field state.entries.{key}.oldCode is under a map's values",
        )
    }
}
