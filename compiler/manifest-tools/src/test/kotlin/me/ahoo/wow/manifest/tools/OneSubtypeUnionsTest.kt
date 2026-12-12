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
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.json.JsonMapper
import java.io.File

/**
 * A polymorphic type reads the same to the gate whether it has one subtype or several (#8960): the generator writes
 * one subtype as an `allOf` of it and several as their `anyOf`, and Wow's JSON writes a value of a subtype with the
 * same type id either way, so a second subtype added is not a change that leaves stored history unreadable; and a
 * field a subtype lost keeps one key in the baseline as the type grows. The types are in `OneSubtypeTypes.kt`.
 */
class OneSubtypeUnionsTest {
    /** The stored body that holds `payment`: an event's, or a command's that the cart schedules. */
    enum class Member { EVENT, COMMAND }

    /** One form of type id: the holder of a value of its type with one subtype, and with two. */
    class Form(val name: String, val one: Class<*>, val two: Class<*>, val value: Any, val added: Int = 0) {
        /**
         * [text] with the type before named as the type after: an `Id.CLASS` type id names the subtype's class, which
         * a second subtype leaves as it is, so one class stands for both.
         */
        fun same(text: String): String =
            text.replace(one.simpleName.removeSuffix(HOLDER), two.simpleName.removeSuffix(HOLDER))

        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0} by {1}")
    @MethodSource("written")
    fun `a value a one-subtype type stored reads once the type has a second subtype`(
        form: Form,
        @Suppress("UNUSED_PARAMETER") mapper: String,
        json: JsonMapper,
    ) {
        val stored = form.same(json.writeValueAsString(form.value))
        json.writeValueAsString(json.readValue(stored, form.two)).assert().isEqualTo(stored)
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("grown")
    fun `the gate should pass a one-subtype type that gains a second as an added alternative`(
        form: Form,
        member: Member,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(form.one, "10.1.0"))
        build.current.writeText(form.same(build.current.readText()))
        build.record()
        build.write(member.manifest(form.two, "11.0.0"))
        build.record()
        // The generator orders a sealed type's subtypes by name, `bank` before `card`, and listed ones as listed.
        build.recordReport.readText().assert()
            .contains("${member.path}.schema.payment.anyOf[${form.added}]: alternative added")
            .doesNotContain("UNREADABLE", "field removed", "type widened")
        build.fields(member).assert().isEmpty()
    }

    @Test
    fun `a nullable one-subtype type that gains a second passes, as it did`(@TempDir directory: File) {
        val build = Build(directory)
        build.write(Member.COMMAND.manifest(GrowNullableOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(Member.COMMAND.manifest(GrowNullableTwoHolder::class.java, "11.0.0"))
        build.record()
        build.recordReport.readText().assert().doesNotContain("UNREADABLE", "field removed", "type widened")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `the gate should still refuse what a one-subtype type stored and no longer reads`(
        @Suppress("UNUSED_PARAMETER") row: String,
        from: Any,
        to: Any,
        refusal: String,
        unsaid: List<String>,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.EVENT.manifest(from, "10.1.0"))
        build.record()
        build.write(Member.EVENT.manifest(to, "11.0.0"))
        val message = assertThrows<IllegalStateException> { build.record() }.message
        message.assert().contains(UNREADABLE, refusal)
        unsaid.forEach { message.assert().doesNotContain(it) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("kept")
    fun `a field a one-subtype type lost keeps its key once the type has a second subtype`(
        member: Member,
        holders: List<Class<*>>,
        at: String,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(holders[0], "10.1.0"))
        build.record()
        build.write(member.manifest(holders[1], "11.0.0"))
        build.record()
        build.fields(member).assert().containsExactly(CARD_NUMBER)
        build.write(member.manifest(holders[2], "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${member.path}.schema.$at", "field '$CARD_NUMBER'")
        build.report.readText().assert().doesNotContain("ADDITIVE ${member.path}.schema.$at")
    }

    @Test
    fun `a field a one-subtype type lost is refused back at another shape while the type keeps one subtype`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.COMMAND.manifest(GrowFieldOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(Member.COMMAND.manifest(GrowFieldLessHolder::class.java, "11.0.0"))
        build.record()
        build.write(Member.COMMAND.manifest(GrowFieldBackHolder::class.java, "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${Member.COMMAND.path}.schema.payment.number", "field '$CARD_NUMBER'")
        // A baseline that recorded the field at the type's own path, as one did before #8960, still holds it.
        build.baseline.writeText(build.baseline.readText().replace(CARD_NUMBER.replace("\"", "\\\""), "payment.number"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${Member.COMMAND.path}.schema.payment.number", "field 'payment.number'")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stays")
    fun `a field a polymorphic type lost keeps its name taken where it was stored, whatever the type becomes`(
        @Suppress("UNUSED_PARAMETER") row: String,
        member: Member,
        holders: List<Class<*>>,
        rekey: Boolean,
        at: String,
        field: String,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(holders[0], "10.1.0"))
        build.record()
        build.write(member.manifest(holders[1], "11.0.0"))
        build.record()
        if (rekey) {
            // Recorded at the type's own path, as a baseline did before #8960.
            build.baseline.writeText(build.baseline.readText().replace(CARD_NUMBER.replace("\"", "\\\""), field))
        }
        build.fields(member).assert().containsExactly(field)
        build.write(member.manifest(holders[2], "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${member.path}.schema.$at", "field '$field'")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("deeper")
    fun `a field a polymorphic type lost keeps its name taken at every depth and form`(
        @Suppress("UNUSED_PARAMETER") row: String,
        member: Member,
        holders: List<Class<*>>,
        at: String,
        fields: List<String>,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(holders[0], "10.1.0"))
        build.record()
        build.write(member.manifest(holders[1], "11.0.0"))
        build.record()
        build.fields(member).assert().containsExactlyInAnyOrderElementsOf(fields)
        build.write(member.manifest(holders[2], "12.0.0"))
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains(UNREADABLE, "${member.path}.schema.$at", "field '${fields.first()}'")
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("otherSubtype")
    fun `the same name in another subtype is another field`(
        member: Member,
        holders: List<Class<*>>,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(member.manifest(holders[0], "10.1.0"))
        build.record()
        build.write(member.manifest(holders[1], "11.0.0"))
        build.record()
        build.fields(member).assert().containsExactly(CARD_NUMBER)
        build.write(member.manifest(holders[2], "12.0.0"))
        build.record()
        build.recordReport.readText().assert().doesNotContain("UNREADABLE")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nullable")
    fun `a one-subtype type that becomes nullable passes as it reads`(
        @Suppress("UNUSED_PARAMETER") row: String,
        to: Class<*>,
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.COMMAND.manifest(GrowPropertyOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(Member.COMMAND.manifest(to, "11.0.0"))
        build.record()
        build.recordReport.readText().assert().doesNotContain("UNREADABLE", "field removed", "type widened")
    }

    @Test
    fun `a key's place in the stored JSON leaves out each alternative's segment`() {
        mapOf(
            "payment.number" to "payment.number",
            CARD_NUMBER to "payment.number",
            "anyOf[kind=\"card\"].number" to "number",
            "payment.anyOf[[0]=\"card\"][1].number" to "payment[1].number",
            "payment.anyOf[\"card\"].card.number" to "payment.card.number",
            "payment.anyOf[kind=\"card\\\"].x=1\"].issuer.oneOf[version=2].bic" to "payment.issuer.bic",
            "lines[].anyOf[kind=\"a\\\\\"].qty" to "lines[].qty",
            "payment.anyOf[kind=\"card].number" to "payment.anyOf[kind=\"card].number",
            "payment.anyOf[kind].number" to "payment.anyOf[kind].number",
            "payment.byAnyOf[kind=1].number" to "payment.byAnyOf[kind=1].number",
            // A segment at the end, and keys this grammar never writes, which it leaves as they are.
            "payment.anyOf[kind=\"card\"]" to "payment",
            "payment.anyOf[" to "payment.anyOf[",
            "payment.anyOf[kind=" to "payment.anyOf[kind=",
            "payment.anyOf[kind=\"card\"" to "payment.anyOf[kind=\"card\"",
            "payment.anyOf[kind=\"card\"x].number" to "payment.anyOf[kind=\"card\"x].number",
            "anyOf[[0]=\"card\"][1].number" to "[1].number",
            "anyOf[kind=\"card\"]" to "",
        ).forEach { (key, stored) ->
            TombstoneAlternatives.placed(key).stored.assert().describedAs(key).isEqualTo(stored)
        }
        val nested = TombstoneAlternatives.placed("payment.anyOf[kind=\"a\"].q.anyOf[kind=\"i\"].x")
        nested.alternatives.assert().isEqualTo(mapOf(7 to "kind=\"a\"", 9 to "kind=\"i\""))
        nested.agrees(TombstoneAlternatives.placed("payment.anyOf[kind=\"a\"].q.x")).assert().isTrue()
        nested.agrees(TombstoneAlternatives.placed("payment.q.x")).assert().isTrue()
        nested.agrees(TombstoneAlternatives.placed("payment.anyOf[kind=\"b\"].q.x")).assert().isFalse()
        nested.agrees(TombstoneAlternatives.placed("payment.anyOf[kind=\"a\"].q.y")).assert().isFalse()
    }

    @Test
    fun `a one-subtype type that is no longer polymorphic keeps the fields it lost under its own path`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.COMMAND.manifest(GrowFieldOneHolder::class.java, "10.1.0"))
        build.record()
        build.write(Member.COMMAND.manifest(GrowPlainHolderOfHolder::class.java, "11.0.0"))
        build.record()
        build.fields(Member.COMMAND).assert().contains("payment.number")
    }

    @Test
    fun `a lone subtype whose type id cannot be told is not read as a union`() {
        val const = { value: Any -> mapOf("const" to value) }
        val card = mapOf("type" to "object", "properties" to mapOf("kind" to const("card"), "number" to STRING))
        TombstoneAlternatives.sole(mapOf("allOf" to listOf(card)), emptyMap()).map { it.key }.assert()
            .containsExactly("anyOf[kind=\"card\"]")
        val versioned = card + ("properties" to mapOf("kind" to const("card"), "version" to const(1)))
        TombstoneAlternatives.sole(mapOf("allOf" to listOf(versioned)), emptyMap()).assert().isEmpty()
        // A type id in a part of its own wins over a `const` of the class's; a part that refers to itself ends.
        val loop = mapOf("\$ref" to "#/\$defs/shop.Loop")
        val own = mapOf("properties" to mapOf("number" to STRING, "version" to const(1)))
        val parted = mapOf("allOf" to listOf(loop, true, own, mapOf("properties" to mapOf("kind" to const("card")))))
        val defs = mapOf("shop.Loop" to mapOf("allOf" to listOf(loop)))
        TombstoneAlternatives.sole(mapOf("allOf" to listOf(parted)), defs).map { it.key }.assert()
            .containsExactly("anyOf[kind=\"card\"]")
    }

    @Test
    fun `an allOf of one member beside a rule of its own is not read as a union`() {
        val card = mapOf("type" to "object", "properties" to mapOf("number" to STRING))
        val union = mapOf("anyOf" to listOf(card, mapOf("type" to "object")))
        val ruled = mapOf("allOf" to listOf(card), "minProperties" to 1)
        asUnionAgainst(ruled, union).assert().isSameAs(ruled)
        val annotated = mapOf("allOf" to listOf(card), "title" to "Payment", CLASS_KEYWORD to "shop.Payment")
        asUnionAgainst(annotated, union).assert()
            .isEqualTo(mapOf("anyOf" to listOf(card), "title" to "Payment", CLASS_KEYWORD to "shop.Payment"))
        asUnionAgainst(annotated, card).assert().isSameAs(annotated)
    }

    /** The files of one build. */
    private class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        fun write(manifest: Manifest) = ManifestJson.write(manifest, current)

        fun record() = ManifestTools.recordBaseline(current, baseline, allowBreaking = true, recordReport, OWNER)

        fun check() = ManifestTools.checkCompatibility(baseline, current, report, OWNER)

        fun fields(member: Member): Set<String> = Baseline.read(baseline).let { baseline ->
            when (member) {
                Member.EVENT -> baseline.eventTombstones["shop.cart.ItemAdded"]?.fields
                Member.COMMAND -> baseline.storedCommands["shop.cart.AddItem"]?.fields
            }.orEmpty().keys
        }
    }

    companion object {
        private const val OWNER = "project ':shop-server'"
        private const val HOLDER = "Holder"
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"

        private val Member.path
            get() = "${CompatibilityFixtures.CART}." + if (this == Member.EVENT) "events[ItemAdded]" else "commands[AddItem]"

        /** `payment` as the generator writes the holder's, the definitions it refers to beside it. */
        private fun payment(holder: Class<*>): Pair<Any?, Map<String, Any?>> {
            val loader = OneSubtypeUnionsTest::class.java.classLoader
            val defs = SchemaIntrospector(loader).complete(stateFragment(holder)).defs
            val state = defs.values.map { it as Map<*, *> }.single { it[CLASS_KEYWORD] == holder.name }
            return (state["properties"] as Map<*, *>)["payment"] to defs.filterValues { it !== state }
        }

        /** A release whose stored body holds [holder]'s `payment`, at [version]. */
        private fun Member.manifest(holder: Any, version: String): Manifest {
            val (payment, defs) = payment(holder as Class<*>)
            val body = schema("productId" to STRING, "payment" to payment, required = listOf("productId"))
            val manifest = when (this) {
                Member.EVENT -> BASELINE.def("shop.ItemAdded", body)
                Member.COMMAND -> BASELINE.cart { it.copyWith(schedules = listOf("shop.cart.AddItem")) }
                    .def("shop.AddItem", body + (CLASS_KEYWORD to "shop.AddItem"))
            }
            @Suppress("UNCHECKED_CAST")
            return defs.entries.fold(manifest) { result, (key, schema) -> result.def(key, schema as Map<String, Any?>) }
                .copyWith(service = ServiceInfo("shop-service", version))
        }

        private val FORMS = listOf(
            Form(
                "PROPERTY",
                GrowPropertyOneHolder::class.java,
                GrowPropertyTwoHolder::class.java,
                GrowPropertyOneHolder(GrowPropertyOne.Card("1234"))
            ),
            Form(
                "PROPERTY with defaultImpl",
                GrowPropertyDefaultOneHolder::class.java,
                GrowPropertyDefaultTwoHolder::class.java,
                GrowPropertyDefaultOneHolder(GrowPropertyDefaultOne.Card("1234"))
            ),
            Form(
                "EXISTING_PROPERTY",
                GrowExistingOneHolder::class.java,
                GrowExistingTwoHolder::class.java,
                GrowExistingOneHolder(GrowExistingOne.Card("1234"))
            ),
            Form(
                "EXISTING_PROPERTY with defaultImpl",
                GrowExistingDefaultOneHolder::class.java,
                GrowExistingDefaultTwoHolder::class.java,
                GrowExistingDefaultOneHolder(GrowExistingDefaultOne.Card("1234"))
            ),
            Form(
                "WRAPPER_ARRAY",
                GrowArrayOneHolder::class.java,
                GrowArrayTwoHolder::class.java,
                GrowArrayOneHolder(GrowArrayOne.Card("1234"))
            ),
            Form(
                "WRAPPER_ARRAY with defaultImpl",
                GrowArrayDefaultOneHolder::class.java,
                GrowArrayDefaultTwoHolder::class.java,
                GrowArrayDefaultOneHolder(GrowArrayDefaultOne.Card("1234"))
            ),
            Form(
                "WRAPPER_OBJECT",
                GrowObjectOneHolder::class.java,
                GrowObjectTwoHolder::class.java,
                GrowObjectOneHolder(GrowObjectOne.Card("1234"))
            ),
            Form(
                "WRAPPER_OBJECT with defaultImpl",
                GrowObjectDefaultOneHolder::class.java,
                GrowObjectDefaultTwoHolder::class.java,
                GrowObjectDefaultOneHolder(GrowObjectDefaultOne.Card("1234"))
            ),
            Form(
                "@JsonSubTypes",
                GrowListedOneHolder::class.java,
                GrowListedTwoHolder::class.java,
                GrowListedOneHolder(GrowListedOneCard("1234")),
                added = 1,
            ),
            Form(
                "Id.CLASS",
                GrowClassOneHolder::class.java,
                GrowClassTwoHolder::class.java,
                GrowClassOneHolder(GrowClassOne.Card("1234"))
            ),
        )

        @JvmStatic
        fun written(): List<Arguments> = FORMS.flatMap { form ->
            listOf(Arguments.of(form, "StateJson", StateJson.mapper), Arguments.of(form, "WowJson", WowJson.mapper))
        }

        @JvmStatic
        fun grown(): List<Arguments> = FORMS.flatMap { form -> Member.entries.map { Arguments.of(form, it) } }

        private val PLAIN_HOLDERS = listOf(
            GrowFieldOneHolder::class.java,
            GrowFieldLessHolder::class.java,
            GrowFieldTwoHolder::class.java,
        )
        private val NULLABLE_HOLDERS = listOf(
            GrowNullableFieldOneHolder::class.java,
            GrowNullableFieldLessHolder::class.java,
            GrowNullableFieldTwoHolder::class.java,
        )

        // The generator orders the subtypes by name, `bank` before `card`, after a nullable value's `null`.
        @JvmStatic
        fun kept(): List<Arguments> = Member.entries.flatMap { member ->
            listOf(
                Arguments.of(member, PLAIN_HOLDERS, "payment.anyOf[1].number"),
                Arguments.of(member, NULLABLE_HOLDERS, "payment.anyOf[2].number"),
            )
        }

        @JvmStatic
        fun stays(): List<Arguments> = Member.entries.flatMap { member ->
            listOf(
                Arguments.of(
                    "$member: a one-subtype type no longer polymorphic, the field back at another shape",
                    member,
                    listOf(
                        GrowFieldOneHolder::class.java,
                        GrowFieldLessHolder::class.java,
                        GrowPlainBackHolder::class.java,
                    ),
                    false,
                    "payment.number",
                    CARD_NUMBER,
                ),
                Arguments.of(
                    "$member: a key at the one-subtype type's own path, the type grown",
                    member,
                    PLAIN_HOLDERS,
                    true,
                    "payment.anyOf[1].number",
                    "payment.number",
                ),
                Arguments.of(
                    "$member: a lone subtype beside a one-value enum, keyed by its type id, the type grown",
                    member,
                    listOf(
                        GrowSchemeOneHolder::class.java,
                        GrowSchemeLessHolder::class.java,
                        GrowSchemeTwoHolder::class.java,
                    ),
                    false,
                    "payment.anyOf[1].number",
                    CARD_NUMBER,
                ),
            )
        }

        private const val INNER_X = "payment.anyOf[kind=\"card\"].inner.anyOf[kind=\"i\"].x"
        private const val INNERS_X = "payment.anyOf[kind=\"card\"].inners[].anyOf[kind=\"i\"].x"

        @JvmStatic
        fun deeper(): List<Arguments> = Member.entries.flatMap { member ->
            listOf(
                Arguments.of(
                    "$member: a lone subtype beside a one-value enum, nullable, the field back at another shape",
                    member,
                    listOf(
                        GrowSchemeOneHolder::class.java,
                        GrowSchemeLessHolder::class.java,
                        GrowNullableSchemeBackHolder::class.java,
                    ),
                    "payment.anyOf[1].number",
                    listOf(CARD_NUMBER),
                ),
                Arguments.of(
                    "$member: a one-subtype type in an alternative, no longer polymorphic, the field back",
                    member,
                    listOf(
                        GrowOuterOneHolder::class.java,
                        GrowOuterLessHolder::class.java,
                        GrowOuterPlainHolder::class.java
                    ),
                    "payment.anyOf[1].inner.x",
                    listOf(INNER_X, INNERS_X),
                ),
            )
        }

        @JvmStatic
        fun otherSubtype(): List<Arguments> = Member.entries.flatMap { member ->
            listOf(
                Arguments.of(
                    member,
                    listOf(
                        GrowFieldOneHolder::class.java,
                        GrowFieldLessHolder::class.java,
                        GrowFieldBankTwoHolder::class.java
                    ),
                ),
                Arguments.of(
                    member,
                    listOf(
                        GrowSchemeOneHolder::class.java,
                        GrowSchemeLessHolder::class.java,
                        GrowSchemeBankTwoHolder::class.java
                    ),
                ),
            )
        }

        @JvmStatic
        fun nullable(): List<Arguments> = listOf(
            Arguments.of("one subtype, nullable", GrowNullableOneHolder::class.java),
            Arguments.of("two subtypes, nullable", GrowNullableTwoHolder::class.java),
        )

        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            Arguments.of(
                "a second subtype added while the first one's type id changes",
                GrowPropertyOneHolder::class.java,
                GrowRenamedTwoHolder::class.java,
                "payment.anyOf[0]: alternative no longer accepted",
                emptyList<String>(),
            ),
            Arguments.of(
                "a class with no type id that becomes polymorphic",
                GrowPlainHolder::class.java,
                GrowPropertyTwoHolder::class.java,
                "payment.anyOf[0]: alternative no longer accepted",
                emptyList<String>(),
            ),
            Arguments.of(
                "a type with two subtypes down to one",
                GrowPropertyTwoHolder::class.java,
                GrowPropertyOneHolder::class.java,
                "schema.payment",
                // Refused as it was, without the lines of a type the stored values never had.
                listOf("type narrowed from any", "required field added"),
            ),
        )
    }
}
