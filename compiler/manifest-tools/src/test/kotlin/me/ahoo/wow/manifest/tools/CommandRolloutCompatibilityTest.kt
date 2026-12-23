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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.snapshotsStay
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.Instant

/**
 * A property added to a command's body, or to a value type the body reaches, during a rollout (#7534): a node of the
 * earlier release refuses a command a newer node admitted when the newer node writes the property, which it does for
 * any value but `null` (a forward's or a topic's reader takes an unknown `null` as absent, #7596). The gate reports
 * what the generated schema tells: a property neither required nor `readOnly` whose schema admits no `null`. Each form
 * is a class as an application writes it, described by the generator, the release before against the release after.
 */
class CommandRolloutCompatibilityTest {
    enum class Level { LOW, HIGH }

    data class Payee(val name: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(Payment.Card::class, name = "card"),
        JsonSubTypes.Type(Payment.Wallet::class, name = "wallet"),
    )
    sealed interface Payment {
        data class Card(val number: String) : Payment

        data class Wallet(val id: String) : Payment
    }

    data class Deposit(val amount: Long)

    data class Transfer(val payee: Payee, val backup: Payee?, val payees: List<Payee>, val payment: Payment)

    data class Transferred(val payee: Payee, val payees: List<Payee>)

    class Account {
        var id: String = ""
        var payee: Payee? = null
    }

    data class Defaulted(val amount: Long, val priority: Int = 0)

    data class Flagged(val amount: Long, val urgent: Boolean = false)

    data class Tagged(val amount: Long, val tags: List<String> = emptyList())

    data class Dated(val amount: Long, val at: Instant = Instant.EPOCH)

    data class Levelled(val amount: Long, val level: Level = Level.LOW)

    data class Addressed(val amount: Long, val payee: Payee = Payee("bank"))

    data class Nullable(val amount: Long, val priority: Int? = null)

    data class NullableUnset(val amount: Long, val priority: Int?)

    data class NullableLevel(val amount: Long, val level: Level? = null)

    data class NullableDefaulted(val amount: Long, val priority: Int? = 0)

    data class Required(val amount: Long, val priority: Int)

    data class Computed(val amount: Long) {
        val doubled: Long get() = amount * 2
    }

    /**
     * The release after: [Payee] and [Payment.Card] gain a defaulted property and [Payment.Wallet] a nullable one, every
     * class that reaches them kept.
     */
    object After {
        data class Payee(val name: String, val priority: Int = 0)

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @JsonSubTypes(
            JsonSubTypes.Type(Payment.Card::class, name = "card"),
            JsonSubTypes.Type(Payment.Wallet::class, name = "wallet"),
        )
        sealed interface Payment {
            data class Card(val number: String, val priority: Int = 0) : Payment

            data class Wallet(val id: String, val note: String? = null) : Payment
        }

        data class Transfer(val payee: Payee, val backup: Payee?, val payees: List<Payee>, val payment: Payment)

        data class Transferred(val payee: Payee, val payees: List<Payee>)

        class Account {
            var id: String = ""
            var payee: Payee? = null
        }
    }

    companion object {
        private const val ACCOUNT = "contexts[bank].aggregates[account]"
        private const val DEPOSIT = "$ACCOUNT.commands[Deposit].schema"
        private const val TRANSFER = "$ACCOUNT.commands[Transfer].schema"
        private const val ADD_ITEM = "$CART.commands[AddItem].schema"

        const val DEFAULTED = "field added with a default that is not null: a node of the earlier release refuses " +
            "a command a newer node admitted, which carries the default, as an unknown property " +
            "(wow.command.malformed) until every node runs this release; declare it nullable with no default but " +
            "null (Int? = null), and a later release, once every node reads it, may give it a default (Int? = 0)"

        const val REQUIRED = "required field added: a node of the earlier release also refuses a command a newer " +
            "node admitted, which carries it, as an unknown property (wow.command.malformed) until every node runs " +
            "this release"

        private fun form(name: String, type: Class<*>, expected: String) = Arguments.of(name, type, expected)

        @JvmStatic
        fun forms(): List<Arguments> = listOf(
            form("Int = 0", Defaulted::class.java, "BREAKING $DEPOSIT.priority: $DEFAULTED"),
            form("Boolean = false", Flagged::class.java, "BREAKING $DEPOSIT.urgent: $DEFAULTED"),
            form("List<String> = emptyList()", Tagged::class.java, "BREAKING $DEPOSIT.tags: $DEFAULTED"),
            form("Instant = Instant.EPOCH", Dated::class.java, "BREAKING $DEPOSIT.at: $DEFAULTED"),
            form("an enumeration's value", Levelled::class.java, "BREAKING $DEPOSIT.level: $DEFAULTED"),
            form("a value type's value", Addressed::class.java, "BREAKING $DEPOSIT.payee: $DEFAULTED"),
            form("Int? = null", Nullable::class.java, "ADDITIVE $DEPOSIT.priority: optional field added"),
            form("Int?, no default", NullableUnset::class.java, "ADDITIVE $DEPOSIT.priority: optional field added"),
            form("Level? = null", NullableLevel::class.java, "ADDITIVE $DEPOSIT.level: optional field added"),
            form("Int", Required::class.java, "BREAKING $DEPOSIT.priority: $REQUIRED"),
            // A computed property: written, never read back, so no node of either release reads it.
            form("a computed property", Computed::class.java, "ADDITIVE $DEPOSIT.doubled: optional field added"),
        )

        private fun javaForm(name: String, before: Class<*>, after: Class<*>, expected: String) =
            Arguments.of(name, before, after, expected)

        /**
         * A Java command's body: a reference added is taken, as nullable whatever marks it; a primitive added is
         * refused, required when a record's creator takes it, a rollout break when a bean's setter does.
         */
        @JvmStatic
        fun javaForms(): List<Arguments> = listOf(
            javaForm(
                "a record's reference",
                JavaDeposits.Deposit::class.java,
                JavaDeposits.Noted::class.java,
                "ADDITIVE $DEPOSIT.note: optional field added",
            ),
            javaForm(
                "a record's primitive",
                JavaDeposits.Deposit::class.java,
                JavaDeposits.Prioritized::class.java,
                "BREAKING $DEPOSIT.priority: $REQUIRED",
            ),
            javaForm(
                "a bean's reference",
                JavaDeposits.Bean::class.java,
                JavaDeposits.NotedBean::class.java,
                "ADDITIVE $DEPOSIT.note: optional field added",
            ),
            javaForm(
                "a bean's primitive",
                JavaDeposits.Bean::class.java,
                JavaDeposits.PrioritizedBean::class.java,
                "BREAKING $DEPOSIT.priority: $DEFAULTED",
            ),
        )

        private fun shape(name: String, property: Any?, expected: String) = Arguments.of(name, property, expected)

        /** Schemas of a property added to a command, as the generator writes them and as a hand-written one may. */
        @JvmStatic
        @Suppress("LongMethod") // The table.
        fun shapes(): List<Arguments> = listOf(
            shape("a type", STRING, "BREAKING $ADD_ITEM.note: $DEFAULTED"),
            shape(
                "a type with null",
                mapOf("type" to listOf("string", "null")),
                "ADDITIVE $ADD_ITEM.note: optional field added"
            ),
            shape("null alone", mapOf("type" to "null"), "ADDITIVE $ADD_ITEM.note: optional field added"),
            shape("any value", emptyMap<String, Any?>(), "ADDITIVE $ADD_ITEM.note: optional field added"),
            shape("an enum", mapOf("enum" to listOf("a")), "BREAKING $ADD_ITEM.note: $DEFAULTED"),
            shape(
                "an enum with null",
                mapOf("enum" to listOf("a", null)),
                "ADDITIVE $ADD_ITEM.note: optional field added"
            ),
            shape("a constant", mapOf("const" to "a"), "BREAKING $ADD_ITEM.note: $DEFAULTED"),
            shape("a constant null", mapOf("const" to null), "ADDITIVE $ADD_ITEM.note: optional field added"),
            shape(
                "alternatives without null",
                mapOf("oneOf" to listOf(STRING, mapOf("type" to "integer"))),
                "BREAKING $ADD_ITEM.note: $DEFAULTED",
            ),
            shape(
                "alternatives with null",
                mapOf("oneOf" to listOf(STRING, mapOf("type" to "null"))),
                "ADDITIVE $ADD_ITEM.note: optional field added",
            ),
            shape(
                "members that each admit null",
                mapOf("allOf" to listOf(mapOf("type" to listOf("string", "null")), mapOf("maxLength" to 8))),
                "ADDITIVE $ADD_ITEM.note: optional field added",
            ),
            shape(
                "a member that admits no null",
                mapOf("allOf" to listOf(mapOf("maxLength" to 8), STRING)),
                "BREAKING $ADD_ITEM.note: $DEFAULTED",
            ),
            shape("a reference", mapOf("\$ref" to "#/\$defs/shop.Note"), "BREAKING $ADD_ITEM.note: $DEFAULTED"),
            shape(
                "a nullable reference",
                mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/shop.Note"))),
                "ADDITIVE $ADD_ITEM.note: optional field added",
            ),
            shape(
                "a reference to a nullable definition",
                mapOf("\$ref" to "#/\$defs/shop.NullableNote"),
                "ADDITIVE $ADD_ITEM.note: optional field added",
            ),
            shape(
                "a readOnly one",
                mapOf("type" to "string", "readOnly" to true),
                "ADDITIVE $ADD_ITEM.note: optional field added",
            ),
            shape("any value, as true", true, "ADDITIVE $ADD_ITEM.note: optional field added"),
            shape("no value, as false", false, "BREAKING $ADD_ITEM.note: $DEFAULTED"),
            shape(
                "types without null",
                mapOf("type" to listOf("string", "integer")),
                "BREAKING $ADD_ITEM.note: $DEFAULTED",
            ),
            // Its alternatives are itself and a string: the walk ends where it meets itself again.
            shape(
                "a definition that refers to itself",
                mapOf("\$ref" to "#/\$defs/shop.Loop"),
                "BREAKING $ADD_ITEM.note: $DEFAULTED",
            ),
        )
    }

    private fun manifest(
        commands: Map<String, Class<*>>,
        events: Map<String, Class<*>> = emptyMap(),
        state: Class<*> = Account::class.java,
    ): Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "bank",
                    aggregates = listOf(
                        AggregateManifest(
                            "account",
                            state = StateManifest(Manifest.schemaRef(state.name)),
                            commands = commands.map { (name, type) ->
                                CommandManifest(name, schema = Manifest.schemaRef(type.name))
                            },
                            events = events.map { (name, type) ->
                                EventManifest(name, schema = Manifest.schemaRef(type.name))
                            },
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun changes(baseline: Manifest, current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    @ParameterizedTest(name = "{0}")
    @MethodSource("forms")
    fun `a property added to a command's body should be reported as it travels during a rollout`(
        name: String,
        type: Class<*>,
        expected: String,
    ) {
        changes(manifest(mapOf("Deposit" to Deposit::class.java)), manifest(mapOf("Deposit" to type)))
            .assert().describedAs(name).containsExactly(expected)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("javaForms")
    fun `a property added to a Java command's body should be taken when a reference, refused when a primitive`(
        name: String,
        before: Class<*>,
        after: Class<*>,
        expected: String,
    ) {
        changes(manifest(mapOf("Deposit" to before)), manifest(mapOf("Deposit" to after)))
            .assert().describedAs(name).containsExactly(expected)
    }

    @Test
    fun `a nullable property with a default that is not null should be no rollout break, its schema the remedy's`() {
        // A node writes its 0 as it writes any default, refused alike by a node of the earlier release; but its schema
        // is the one of `Int? = null`, the remedy itself (the generator writes no default), and the Kotlin metadata
        // says that a parameter has a default, not which. Reporting it would report the remedy: the pages name it.
        changes(
            manifest(mapOf("Deposit" to Deposit::class.java)),
            manifest(mapOf("Deposit" to NullableDefaulted::class.java))
        )
            .assert().containsExactly("ADDITIVE $DEPOSIT.priority: optional field added")
    }

    @Test
    fun `a property added to a value type a command reaches should be reported there, not where an event does`() {
        val before = manifest(
            mapOf("Transfer" to Transfer::class.java),
            mapOf("Transferred" to Transferred::class.java),
        )
        val after = manifest(
            mapOf("Transfer" to After.Transfer::class.java),
            mapOf("Transferred" to After.Transferred::class.java),
            After.Account::class.java,
        )
        changes(before, after).assert().containsExactlyInAnyOrder(
            "BREAKING $TRANSFER.payee.priority: $DEFAULTED",
            "BREAKING $TRANSFER.backup.priority: $DEFAULTED",
            "BREAKING $TRANSFER.payees[].priority: $DEFAULTED",
            "BREAKING $TRANSFER.payment.anyOf[0].priority: $DEFAULTED",
            "ADDITIVE $TRANSFER.payment.anyOf[1].note: optional field added",
            "ADDITIVE $ACCOUNT.events[Transferred].schema.payee.priority: optional field added",
            "ADDITIVE $ACCOUNT.events[Transferred].schema.payees[].priority: optional field added",
            "ADDITIVE $ACCOUNT.state.payee.priority: optional field added: ${snapshotsStay(2)}",
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("shapes")
    fun `a property added to a command should be a rollout break when its schema admits no null`(
        name: String,
        property: Any?,
        expected: String,
    ) {
        val defs = BASELINE
            .def("shop.Note", schema("text" to STRING))
            .def("shop.NullableNote", mapOf("type" to listOf("object", "null")))
            .def("shop.Loop", mapOf("anyOf" to listOf(mapOf("\$ref" to "#/\$defs/shop.Loop"), STRING)))
        val current = defs.def(
            "shop.AddItem",
            schema("productId" to STRING, "note" to property, required = listOf("productId")),
        )
        changes(defs, current).assert().describedAs(name).containsExactly(expected)
    }
}
