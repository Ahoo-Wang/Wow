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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder

/**
 * Compatibility checks for `@JsonUnwrapped` (`allOf`) object composition and command-body rollout (#7793), and for a
 * field an older node does not hear that it leaves out of an event or a command (#10399).
 */
class UnwrappedCompatibilityTest {
    data class Home(val street: String, val zip: String, val note: String? = null)

    data class HomeWithExtra(val street: String, val zip: String, val note: String? = null, val extra: String? = null)

    data class Work(val desk: String)

    data class OptionalMeta(val tag: String? = null)

    data class DefaultedMeta(val count: Int = 0)

    data class Payee(val name: String)

    data class PayeeWithNote(val name: String, val note: String? = null)

    data class MoveHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home)

    data class MoveBare(val sku: String)

    @Suppress("ConstructorParameterNaming")
    data class MoveInlined(
        val sku: String,
        val home_street: String,
        val home_zip: String,
        val home_note: String? = null,
    )

    data class MoveTwo(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        @get:JsonUnwrapped(prefix = "work_") val work: Work,
    )

    data class MoveTwoReordered(
        val sku: String,
        @get:JsonUnwrapped(prefix = "work_") val work: Work,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
    )

    data class MoveHomeWithNullable(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val note: String? = null,
    )

    data class MoveHomeWithCount(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val count: Int = 0,
    )

    data class MoveHomeWithExtra(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: HomeWithExtra,
    )

    data class MoveHomeWithComputed(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home) {
        val summary: String get() = "$sku:${home.street}"
    }

    data class MoveWithPayee(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val payee: Payee,
    )

    data class MoveWithPayeeNote(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val payee: PayeeWithNote,
    )

    data class MoveBareWithOptionalUnwrapped(
        val sku: String,
        @get:JsonUnwrapped(prefix = "meta_") val meta: OptionalMeta,
    )

    data class MoveBareWithDefaultedUnwrapped(
        val sku: String,
        @get:JsonUnwrapped(prefix = "meta_") val meta: DefaultedMeta,
    )

    data class MoveWrapper(val target: MoveHome?)

    data class MoveWrapperWithNullable(val target: MoveHomeWithNullable?)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(PolyBefore.Card::class, name = "card"),
        JsonSubTypes.Type(PolyBefore.Wallet::class, name = "wallet"),
    )
    sealed interface PolyBefore {
        data class Card(val id: String, @get:JsonUnwrapped(prefix = "home_") val home: Home) : PolyBefore

        data class Wallet(val id: String) : PolyBefore
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(PolyAfter.Card::class, name = "card"),
        JsonSubTypes.Type(PolyAfter.Wallet::class, name = "wallet"),
    )
    sealed interface PolyAfter {
        data class Card(
            val id: String,
            @get:JsonUnwrapped(prefix = "home_") val home: Home,
            val note: String? = null,
        ) : PolyAfter

        data class Wallet(val id: String, val note: String? = null) : PolyAfter
    }

    data class MoveAll(val moves: List<MoveHome>, val byName: Map<String, MoveHome> = emptyMap())

    data class MoveAllWithNullable(
        val moves: List<MoveHomeWithNullable>,
        val byName: Map<String, MoveHomeWithNullable> = emptyMap(),
    )

    @JsonIncludeProperties("sku")
    data class Listed(val sku: String)

    @JsonIncludeProperties("sku", "note")
    data class ListedWithNote(val sku: String, val note: String? = null)

    @JsonIncludeProperties("sku", "summary")
    data class ListedWithComputed(val sku: String) {
        val summary: String get() = "$sku!"
    }

    @JsonIncludeProperties("sku", "count")
    data class ListedWithCount(val sku: String, val count: Int = 0)

    data class ListedAll(val lines: List<Listed>)

    data class ListedAllWithNote(val lines: List<ListedWithNote>)

    @JsonIncludeProperties("sku", "payee")
    data class ListedWithPayee(val sku: String, val payee: Payee)

    @JsonIncludeProperties("sku", "payee")
    data class ListedWithPayeeNote(val sku: String, val payee: PayeeWithNote)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(ListedPolyBefore.Card::class, name = "card"))
    sealed interface ListedPolyBefore {
        @JsonIncludeProperties("id")
        data class Card(val id: String) : ListedPolyBefore
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(ListedPolyAfter.Card::class, name = "card"))
    sealed interface ListedPolyAfter {
        @JsonIncludeProperties("id", "note")
        data class Card(val id: String, val note: String? = null) : ListedPolyAfter
    }

    data class ListedPaidBefore(val payment: ListedPolyBefore)

    data class ListedPaidAfter(val payment: ListedPolyAfter)

    @JsonIncludeProperties("sku", "home", "home_street", "home_zip", "home_note")
    data class ListedHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home)

    @JsonIncludeProperties("sku", "home", "home_street", "home_zip", "home_note", "note")
    data class ListedHomeWithNote(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val note: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Lenient(val sku: String)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LenientWithNote(val sku: String, val note: String? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LenientWithCount(val sku: String, val count: Int = 0)

    data class LenientAll(val lines: List<Lenient>)

    data class LenientAllWithNote(val lines: List<LenientWithNote>)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LenientHome(val sku: String, @get:JsonUnwrapped(prefix = "home_") val home: Home)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LenientHomeWithNote(
        val sku: String,
        @get:JsonUnwrapped(prefix = "home_") val home: Home,
        val note: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(LenientPolyBefore.Card::class, name = "card"))
    sealed interface LenientPolyBefore {
        data class Card(val id: String) : LenientPolyBefore
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(LenientPolyAfter.Card::class, name = "card"))
    sealed interface LenientPolyAfter {
        data class Card(val id: String, val note: String? = null) : LenientPolyAfter
    }

    data class LenientPaidBefore(val payment: LenientPolyBefore?)

    data class LenientPaidAfter(val payment: LenientPolyAfter?)

    /** Read by a builder, whose marks Jackson takes, not the class's. */
    @JsonDeserialize(builder = Built.Builder::class)
    data class Built(val sku: String) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonPOJOBuilder(withPrefix = "")
        class Builder(private val sku: String) {
            fun build() = Built(sku)
        }
    }

    @JsonDeserialize(builder = BuiltWithNote.Builder::class)
    data class BuiltWithNote(val sku: String, val note: String?) {
        @JsonIgnoreProperties(ignoreUnknown = true)
        @JsonPOJOBuilder(withPrefix = "")
        class Builder(private val sku: String, private val note: String? = null) {
            fun build() = BuiltWithNote(sku, note)
        }
    }

    data class MoveListed(val name: String, @get:JsonUnwrapped(prefix = "line_") val line: Listed)

    data class MoveListedWithNote(
        val name: String,
        @get:JsonUnwrapped(prefix = "line_") val line: Listed,
        val note: String? = null,
    )

    data class Computing(val sku: String) {
        val line: Listed get() = Listed(sku)
    }

    data class ComputingWithNote(val sku: String) {
        val line: ListedWithNote get() = ListedWithNote(sku)
    }

    data class Computes(val held: Computing, val last: Listed) {
        val first: Listed get() = last
        val priced: Priced get() = Priced(1)
        val payments: List<PolyBefore> get() = emptyList()
    }

    data class ComputesWithNote(val held: ComputingWithNote, val last: ListedWithNote) {
        val first: ListedWithNote get() = last
        val priced: PricedWithMemo get() = PricedWithMemo(1)
        val payments: List<PolyAfter> get() = emptyList()
    }

    data class ComputesPrice(val sku: String) {
        val price: Priced get() = Priced(1)
    }

    data class ComputesPriceWithCount(val sku: String) {
        val price: PricedWithCount get() = PricedWithCount(1)
    }

    /** Takes any field, beside those of the class that extends it. */
    abstract class TakesAny {
        private val others = linkedMapOf<String, String>()

        @JsonAnyGetter
        fun others(): Map<String, String> = others

        @JsonAnySetter
        fun other(name: String, value: String) {
            others[name] = value
        }
    }

    class Open(val sku: String) : TakesAny()

    class OpenWithNote(val sku: String, val note: String? = null) : TakesAny()

    class OpenWithCount(val sku: String, val count: Int = 0) : TakesAny()

    data class OpenByName(val lines: Map<String, Open>)

    data class OpenByNameWithNote(val lines: Map<String, OpenWithNote>)

    data class Priced(val price: Int) {
        val memo: String? get() = null
        val total: Int get() = price
    }

    data class PricedWithMemo(val price: Int, val memo: String? = null) {
        val total: Int get() = price
    }

    data class PricedWithCount(val price: Int, val count: Int = 0) {
        val memo: String? get() = null
        val total: Int get() = price
    }

    data class PricedWithTotal(val price: Int, val total: Int = price) {
        val memo: String? get() = null
    }

    data class PolyCommandBefore(val payment: PolyBefore)

    data class PolyCommandAfter(val payment: PolyAfter)

    private fun manifestOf(
        command: Class<*> = MoveBare::class.java,
        event: Class<*> = MoveBare::class.java,
        state: Class<*> = MoveBare::class.java,
        request: Class<*>? = null,
        response: Class<*>? = null,
        revision: Int = 1,
    ): Manifest {
        val routes = if (request == null && response == null) {
            emptyList()
        } else {
            listOf(
                ServiceRouteManifest(
                    name = "move",
                    route = RouteManifest("POST", "/shop/move"),
                    request = request?.let { Manifest.refSchema(it.name) },
                    response = response?.let { Manifest.refSchema(it.name) },
                ),
            )
        }
        val fragment = BASELINE.copyWith(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(Manifest.schemaRef(state.name)),
                            commands = listOf(
                                CommandManifest(name = "Move", schema = Manifest.schemaRef(command.name)),
                            ),
                            events = listOf(
                                EventManifest("Moved", revision = revision, schema = Manifest.schemaRef(event.name)),
                            ),
                        ),
                    ),
                    routes = routes,
                ),
            ),
            defs = emptyMap(),
        )
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    companion object {
        private const val LISTED = "@JsonIncludeProperties"

        private const val OPEN = "@JsonAnySetter"

        private const val IGNORES = "@JsonIgnoreProperties(ignoreUnknown = true)"

        private const val UNWRAPPED = "field added beside a @JsonUnwrapped member: a node of the earlier release " +
            "whose class is read through its constructor refuses even an unknown null there " +
            "(wow.command.malformed) until every node runs this release; wait for the next major, drop " +
            "@JsonUnwrapped in an earlier release, or record the break with -Pwow.manifest.allowBreaking if the " +
            "class is not read through its constructor"
    }

    @Test
    fun `removing an unwrapped member breaks commands, route requests, events, and states`() {
        val withHome = manifestOf(command = MoveHome::class.java)
        val bare = manifestOf(command = MoveBare::class.java)
        ManifestCompatibility.compare(withHome, bare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING $CART.commands[Move].schema.home_street: field removed",
                "BREAKING $CART.commands[Move].schema.home_zip: field removed",
                "BREAKING $CART.commands[Move].schema.home_note: field removed",
            )

        val reqWithHome = manifestOf(request = MoveHome::class.java)
        val reqBare = manifestOf(request = MoveBare::class.java)
        ManifestCompatibility.compare(reqWithHome, reqBare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING contexts[shop].routes[move].request.home_street: field removed",
                "BREAKING contexts[shop].routes[move].request.home_zip: field removed",
                "BREAKING contexts[shop].routes[move].request.home_note: field removed",
            )

        val respWithHome = manifestOf(response = MoveHome::class.java)
        val respBare = manifestOf(response = MoveBare::class.java)
        ManifestCompatibility.compare(respWithHome, respBare).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING contexts[shop].routes[move].response.home_street: field removed",
                "BREAKING contexts[shop].routes[move].response.home_zip: field removed",
                "ADDITIVE contexts[shop].routes[move].response.home_note: optional field removed",
            )

        val eventWithHome = manifestOf(event = MoveHome::class.java)
        val eventBare = manifestOf(event = MoveBare::class.java)
        ManifestCompatibility.compare(eventWithHome, eventBare).breaking.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "$CART.events[Moved].schema.home_street",
                "$CART.events[Moved].schema.home_zip",
                "$CART.events[Moved].schema.home_note",
            )

        val stateWithHome = manifestOf(state = MoveHome::class.java)
        val stateBare = manifestOf(state = MoveBare::class.java)
        ManifestCompatibility.compare(stateWithHome, stateBare).breaking.map { it.path }.assert()
            .containsExactlyInAnyOrder(
                "$CART.state.home_street",
                "$CART.state.home_zip",
                "$CART.state.home_note",
            )
    }

    @Test
    fun `inlining or reordering unwrapped members keeps the wire contract unchanged`() {
        val unwrapped = manifestOf(command = MoveHome::class.java)
        val inlined = manifestOf(command = MoveInlined::class.java)
        ManifestCompatibility.compare(unwrapped, inlined).changes.assert().isEmpty()
        ManifestCompatibility.compare(inlined, unwrapped).changes.assert().isEmpty()

        val two = manifestOf(command = MoveTwo::class.java)
        val reordered = manifestOf(command = MoveTwoReordered::class.java)
        ManifestCompatibility.compare(two, reordered).changes.assert().isEmpty()
    }

    @Test
    fun `adding a nullable property beside an unwrapped member breaks a command rollout`() {
        val before = manifestOf(command = MoveHome::class.java)
        val directNullable = manifestOf(command = MoveHomeWithNullable::class.java)
        ManifestCompatibility.compare(before, directNullable).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.note: $UNWRAPPED",
            )

        val nestedInUnwrapped = manifestOf(command = MoveHomeWithExtra::class.java)
        ManifestCompatibility.compare(before, nestedInUnwrapped).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.home_extra: $UNWRAPPED",
            )

        val wrappedBefore = manifestOf(command = MoveWrapper::class.java)
        val wrappedAfter = manifestOf(command = MoveWrapperWithNullable::class.java)
        ManifestCompatibility.compare(wrappedBefore, wrappedAfter).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.target.note: $UNWRAPPED",
            )

        val polyBefore = manifestOf(command = PolyCommandBefore::class.java)
        val polyAfter = manifestOf(command = PolyCommandAfter::class.java)
        ManifestCompatibility.compare(polyBefore, polyAfter).changes.map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING $CART.commands[Move].schema.payment.anyOf[0].note: $UNWRAPPED",
                "ADDITIVE $CART.commands[Move].schema.payment.anyOf[1].note: optional field added",
            )
    }

    /**
     * An event's field added at the same revision ([before] to [after]): [unheard] at each path where a node of the
     * earlier release leaves it out and cannot tell, for the class [says] so; [heard] at every other.
     */
    private class AddedField(
        val name: String,
        val before: Class<*>,
        val after: Class<*>,
        val unheard: List<String> = emptyList(),
        val heard: List<String> = emptyList(),
        val says: String = "@JsonUnwrapped",
    )

    private val besideAnUnwrappedMember = listOf(
        AddedField("beside it", MoveHome::class.java, MoveHomeWithNullable::class.java, listOf(".note")),
        AddedField("in it", MoveHome::class.java, MoveHomeWithExtra::class.java, listOf(".home_extra")),
        AddedField(
            "in an object the event holds",
            MoveWrapper::class.java,
            MoveWrapperWithNullable::class.java,
            listOf(".target.note"),
        ),
        AddedField(
            "beside it, in a class that ignores what it does not know",
            LenientHome::class.java,
            LenientHomeWithNote::class.java,
            listOf(".note"),
        ),
        AddedField(
            "beside one whose class lists the properties read",
            MoveListed::class.java,
            MoveListedWithNote::class.java,
            listOf(".note"),
        ),
        AddedField(
            "in a list's and a map's objects",
            MoveAll::class.java,
            MoveAllWithNullable::class.java,
            listOf(".moves[].note", ".byName{}.note"),
        ),
        AddedField(
            "in one subtype, and in one without such a member",
            PolyCommandBefore::class.java,
            PolyCommandAfter::class.java,
            listOf(".payment.anyOf[0].note"),
            listOf(".payment.anyOf[1].note"),
        ),
        AddedField(
            "a computed property, which no node reads",
            MoveHome::class.java,
            MoveHomeWithComputed::class.java,
            heard = listOf(".summary"),
        ),
        AddedField(
            "in an object beside it",
            MoveWithPayee::class.java,
            MoveWithPayeeNote::class.java,
            heard = listOf(".payee.note"),
        ),
        AddedField(
            "with the first such member",
            MoveBare::class.java,
            MoveBareWithOptionalUnwrapped::class.java,
            heard = listOf(".meta_tag"),
        ),
    )

    /** Where an older node takes a command with the field as well, and decides it without the field's value. */
    private val passedOver = listOf(
        AddedField(
            "to a list of the properties read",
            Listed::class.java,
            ListedWithNote::class.java,
            listOf(".note"),
            says = LISTED,
        ),
        AddedField(
            "with a default to a list of the properties read",
            Listed::class.java,
            ListedWithCount::class.java,
            listOf(".count"),
            says = LISTED,
        ),
        AddedField(
            "to such a list, beside an unwrapped member",
            ListedHome::class.java,
            ListedHomeWithNote::class.java,
            listOf(".note"),
            says = LISTED,
        ),
        AddedField(
            "to a class that takes any",
            Open::class.java,
            OpenWithNote::class.java,
            listOf(".note"),
            says = OPEN,
        ),
        AddedField(
            "with a default to a class that takes any",
            Open::class.java,
            OpenWithCount::class.java,
            listOf(".count"),
            says = OPEN,
        ),
        AddedField(
            "to such a class in a map's objects",
            OpenByName::class.java,
            OpenByNameWithNote::class.java,
            listOf(".lines{}.note"),
            says = OPEN,
        ),
        AddedField(
            "a computed property the class reads now",
            Priced::class.java,
            PricedWithMemo::class.java,
            listOf(".memo"),
            says = "read-only property",
        ),
        AddedField(
            "to such a list in a list's objects",
            ListedAll::class.java,
            ListedAllWithNote::class.java,
            listOf(".lines[].note"),
            says = LISTED,
        ),
        AddedField(
            "to such a list in the only subtype",
            ListedPaidBefore::class.java,
            ListedPaidAfter::class.java,
            listOf(".payment.note"),
            says = LISTED,
        ),
        AddedField(
            "in an object such a list names",
            ListedWithPayee::class.java,
            ListedWithPayeeNote::class.java,
            heard = listOf(".payee.note"),
        ),
        AddedField(
            "a computed property to such a list",
            Listed::class.java,
            ListedWithComputed::class.java,
            heard = listOf(".summary"),
        ),
        AddedField(
            "with the first such list",
            MoveBare::class.java,
            ListedWithNote::class.java,
            heard = listOf(".note"),
        ),
        AddedField(
            "in a class it reads, and in those below a computed property, which it does not",
            Computes::class.java,
            ComputesWithNote::class.java,
            listOf(".last.note"),
            listOf(".held.line.note", ".first.note", ".payments[].anyOf[0].note", ".payments[].anyOf[1].note"),
            says = LISTED,
        ),
        AddedField(
            "with a default in a class below a computed property",
            ComputesPrice::class.java,
            ComputesPriceWithCount::class.java,
            heard = listOf(".price.count"),
        ),
    )

    /** Only a command's reader takes the mark: an event's tells its node of the field (`LeftOutFieldTest`). */
    private val ignoredUnknown = listOf(
        AddedField(
            "to a class that ignores what it does not know",
            Lenient::class.java,
            LenientWithNote::class.java,
            listOf(".note"),
            says = IGNORES,
        ),
        AddedField(
            "with a default to a class that ignores what it does not know",
            Lenient::class.java,
            LenientWithCount::class.java,
            listOf(".count"),
            says = IGNORES,
        ),
        AddedField(
            "to such a class in a list's objects",
            LenientAll::class.java,
            LenientAllWithNote::class.java,
            listOf(".lines[].note"),
            says = IGNORES,
        ),
        AddedField(
            "to a subtype whose interface ignores what it does not know",
            LenientPaidBefore::class.java,
            LenientPaidAfter::class.java,
            listOf(".payment.anyOf[1].note"),
            says = IGNORES,
        ),
        AddedField(
            "to a class whose builder ignores what it does not know",
            Built::class.java,
            BuiltWithNote::class.java,
            listOf(".note"),
            says = IGNORES,
        ),
    )

    /** Beside an unwrapped member too, a command's reader takes the mark of the class around it. */
    private val ignoredUnknownBesideIt = AddedField(
        "to a class that ignores what it does not know, beside an unwrapped member",
        LenientHome::class.java,
        LenientHomeWithNote::class.java,
        listOf(".note"),
        says = IGNORES,
    )

    @TestFactory
    fun `a field an older node does not hear that it leaves out of an event asks for a new revision`() =
        (
            besideAnUnwrappedMember + passedOver +
                ignoredUnknown.map { AddedField(it.name, it.before, it.after, heard = it.unheard) }
            ).map { row -> dynamicTest(row.name) { row.checkEvent() } }

    private fun AddedField.checkEvent() {
        val schema = "$CART.events[Moved].schema"
        val baseline = manifestOf(event = before)
        val report = ManifestCompatibility.compare(baseline, manifestOf(event = after))
        report.changes.map { "${it.kind} ${it.path}" }.assert().containsExactlyInAnyOrderElementsOf(
            unheard.map { "BREAKING $schema$it" } + heard.map { "ADDITIVE $schema$it" },
        )
        report.breaking.forEach {
            it.description.assert().contains(says, "Raise the event's @Revision", "from revision 1")
        }
        // An older node stops at a revision it does not know, so the way out is no break.
        val raised = manifestOf(event = after, revision = 2)
        ManifestCompatibility.compare(baseline, raised).breaking.assert().isEmpty()
    }

    /** `UnknownNullBodiesTest` holds that an older node reads such a command, value and all. */
    @TestFactory
    fun `a field an older node does not hear that it leaves out of a command breaks its rollout`() =
        (passedOver + ignoredUnknown + ignoredUnknownBesideIt)
            .map { row -> dynamicTest(row.name) { row.checkCommand() } }

    private fun AddedField.checkCommand() {
        val schema = "$CART.commands[Move].schema"
        val report = ManifestCompatibility.compare(manifestOf(command = before), manifestOf(command = after))
        report.changes.map { "${it.kind} ${it.path}" }.assert().containsExactlyInAnyOrderElementsOf(
            unheard.map { "BREAKING $schema$it" } + heard.map { "ADDITIVE $schema$it" },
        )
        // Not the default's reason: the older node does not refuse the command.
        report.breaking.forEach {
            it.description.assert().contains(says, "decides it without the value, refusing nothing", "next major")
                .doesNotContain("refuses")
        }
    }

    /** Its readers lose a computed value that was always there, which no revision mends: both are said. */
    @Test
    fun `a computed property never null that an event reads now asks for a new revision and breaks its readers`() {
        val before = manifestOf(event = Priced::class.java)
        val report = ManifestCompatibility.compare(before, manifestOf(event = PricedWithTotal::class.java))
        report.breaking.assert().hasSize(2).allMatch { it.path == "$CART.events[Moved].schema.total" }
        report.breaking.joinToString { it.description }.assert()
            .contains("Raise the event's @Revision", "field made optional: the state trace's clients read it")
    }

    /** The state's fingerprint is of what it writes, unwrapped members included: such a snapshot is not gone on from. */
    @Test
    fun `a field added to a state beside an unwrapped member is additive`() {
        val before = manifestOf(state = MoveHome::class.java)
        val after = manifestOf(state = MoveHomeWithNullable::class.java)
        ManifestCompatibility.compare(before, after).changes.map { "${it.kind} ${it.path}" }.assert()
            .containsExactly("ADDITIVE $CART.state.note")
        // Its stored snapshots stay without a value that is never null, which it says there too (#10332).
        val counted = manifestOf(state = MoveHomeWithCount::class.java)
        ManifestCompatibility.compare(before, counted).changes.single().toString().assert()
            .startsWith("ADDITIVE $CART.state.count: optional field added: ").contains("stateRevision = 2")
        listOf(MoveHomeWithNullable::class.java, MoveHomeWithExtra::class.java).forEach {
            StateJson.fingerprint(it).assert().isNotEqualTo(StateJson.fingerprint(MoveHome::class.java))
        }
    }

    /** `UnknownNullBodiesTest` holds that the older node refuses it, whatever the member's class lists. */
    @Test
    fun `a field added to a command beside an unwrapped member whose class lists its properties is refused, not passed over`() {
        val before = manifestOf(command = MoveListed::class.java)
        val after = manifestOf(command = MoveListedWithNote::class.java)
        ManifestCompatibility.compare(before, after).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING $CART.commands[Move].schema.note: $UNWRAPPED")
    }

    @Test
    fun `computed properties, non-unwrapped children, route requests, and newly unwrapped commands follow their rules`() {
        val before = manifestOf(command = MoveHome::class.java)
        val computed = manifestOf(command = MoveHomeWithComputed::class.java)
        ManifestCompatibility.compare(before, computed).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.summary: optional field added")

        val withPayee = manifestOf(command = MoveWithPayee::class.java)
        val withPayeeNote = manifestOf(command = MoveWithPayeeNote::class.java)
        ManifestCompatibility.compare(withPayee, withPayeeNote).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.payee.note: optional field added")

        val routeBefore = manifestOf(request = MoveHome::class.java)
        val routeAfter = manifestOf(request = MoveHomeWithNullable::class.java)
        ManifestCompatibility.compare(routeBefore, routeAfter).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[move].request.note: optional field added")

        val bare = manifestOf(command = MoveBare::class.java)
        val bareOptional = manifestOf(command = MoveBareWithOptionalUnwrapped::class.java)
        ManifestCompatibility.compare(bare, bareOptional).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $CART.commands[Move].schema.meta_tag: optional field added")

        val bareDefaulted = manifestOf(command = MoveBareWithDefaultedUnwrapped::class.java)
        ManifestCompatibility.compare(bare, bareDefaulted).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $CART.commands[Move].schema.meta_count: ${SchemaCompatibility.DEFAULTED_ROLLOUT}",
            )
    }

    @Test
    fun `open unwrapped member closing, non-property allOf constraints, and cyclic allOf refs are handled cleanly`() {
        val openPart = schema("sku" to STRING) + (
            "allOf" to listOf(schema("home_street" to STRING) + ("additionalProperties" to true))
            )
        val closedPart = schema("sku" to STRING) + ("allOf" to listOf(schema("home_street" to STRING)))
        SchemaCompatibility(mapOf("t" to openPart), mapOf("t" to closedPart))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        SchemaCompatibility(mapOf("t" to closedPart), mapOf("t" to openPart))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("ADDITIVE s{}: values accepted")

        // Nested residual object constraints inside allOf parts are still compared.
        val nestedBefore = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + mapOf(
                    "minProperties" to 1,
                    "allOf" to listOf(mapOf("maxProperties" to 5)),
                ),
            )
            )
        val nestedAfter = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + mapOf(
                    "minProperties" to 2,
                    "allOf" to listOf(mapOf("maxProperties" to 4)),
                ),
            )
            )
        SchemaCompatibility(mapOf("t" to nestedBefore), mapOf("t" to nestedAfter))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactlyInAnyOrder(
                "BREAKING s.allOf[0]: minProperties raised from 1 to 2",
                "BREAKING s.allOf[0].allOf[0]: maxProperties lowered from 5 to 4",
            )

        // A readOnly property reached through $ref on an unwrapped command remains additive.
        val readOnlyRef = mapOf("\$ref" to "#/\$defs/Computed")
        val withRefComputed = closedPart + ("properties" to mapOf("sku" to STRING, "label" to readOnlyRef))
        SchemaCompatibility(
            mapOf("t" to closedPart),
            mapOf("t" to withRefComputed, "Computed" to STRING + ("readOnly" to true)),
        ).compare("s", "#/\$defs/t", "#/\$defs/t", commandBody = true).map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.label: optional field added")

        val twoConstraints = mapOf("allOf" to listOf(STRING + ("minLength" to 1), mapOf("maxLength" to 8)))
        val oneConstraint = mapOf("allOf" to listOf(STRING + ("minLength" to 1)))
        SchemaCompatibility(mapOf("t" to twoConstraints), mapOf("t" to oneConstraint))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.allOf[1]: member removed")
        SchemaCompatibility(mapOf("t" to oneConstraint), mapOf("t" to twoConstraints))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s.allOf[1]: member added")

        val cyclic = mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Node")))
        val cyclicObj = mapOf(
            "type" to "object",
            "properties" to mapOf("sku" to STRING),
            "allOf" to listOf(mapOf("\$ref" to "#/\$defs/Obj")),
        )
        SchemaCompatibility(mapOf("Node" to cyclic), mapOf("Node" to cyclic))
            .compare("s", "#/\$defs/Node", "#/\$defs/Node", commandBody = true).assert().isEmpty()
        SchemaCompatibility(mapOf("Obj" to cyclicObj), mapOf("Obj" to cyclicObj))
            .compare("s", "#/\$defs/Obj", "#/\$defs/Obj", commandBody = true).assert().isEmpty()
    }

    @Test
    fun `allOf-only wrappers, multiple additionalProperties parts, and non-object allOf wrappers are judged accurately`() {
        // Finding 1: an allOf-only polymorphic subtype wrapper (no top-level properties/x-wow-class) detects open <-> closed.
        val discriminator = schema("kind" to mapOf("const" to "card"), required = listOf("kind"))
        val wrapper = mapOf("allOf" to listOf(mapOf("\$ref" to "#/\$defs/Card"), discriminator))
        val openCard = schema("number" to STRING) + ("additionalProperties" to true)
        val closedCard = schema("number" to STRING)
        SchemaCompatibility(mapOf("t" to wrapper, "Card" to openCard), mapOf("t" to wrapper, "Card" to closedCard))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: no value accepted any more")
        SchemaCompatibility(mapOf("t" to wrapper, "Card" to closedCard), mapOf("t" to wrapper, "Card" to openCard))
            .compare("s", "#/\$defs/t", "#/\$defs/t", direction = SchemaDirection.OUTPUT).map { it.toString() }.assert()
            .containsExactly("BREAKING s{}: values accepted")

        // Finding 2: when two allOf object parts both declare additionalProperties, neither is silently dropped.
        val twoAdditionalBefore = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + ("additionalProperties" to STRING),
                schema("b" to STRING) + ("additionalProperties" to mapOf("type" to "number")),
            )
            )
        val twoAdditionalAfter = schema("sku" to STRING) + (
            "allOf" to listOf(
                schema("a" to STRING) + ("additionalProperties" to STRING),
                schema("b" to STRING) + ("additionalProperties" to mapOf("type" to "integer")),
            )
            )
        SchemaCompatibility(mapOf("t" to twoAdditionalBefore), mapOf("t" to twoAdditionalAfter))
            .compare("s", "#/\$defs/t", "#/\$defs/t").map { it.toString() }.assert()
            .contains("BREAKING s.allOf[1]{}: type narrowed from [number] to [integer]")

        // Finding 3: a nested non-object constraint wrapper inside allOf is not treated as an unwrapped member.
        val constraintWrapper = schema("sku" to STRING) + (
            "allOf" to listOf(mapOf("allOf" to listOf(mapOf("minProperties" to 1))))
            )
        val constraintWrapperWithNullable = constraintWrapper + (
            "properties" to mapOf("sku" to STRING, "note" to mapOf("type" to listOf("string", "null")))
            )
        SchemaCompatibility(mapOf("t" to constraintWrapper), mapOf("t" to constraintWrapperWithNullable))
            .compare("s", "#/\$defs/t", "#/\$defs/t", commandBody = true).map { it.toString() }.assert()
            .containsExactly("ADDITIVE s.note: optional field added")
    }
}
