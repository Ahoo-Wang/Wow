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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Build
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.Member
import me.ahoo.wow.manifest.tools.OneSubtypeFixtures.UNREADABLE
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.TombstoneAlternatives
import me.ahoo.wow.manifest.tools.compat.asNullableAgainst
import me.ahoo.wow.manifest.tools.compat.asUnionAgainst
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaShapes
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
 * same type id either way, so a second subtype added is not a change that leaves stored history unreadable. The fields
 * such a type lost are `OneSubtypeTombstonesTest`'s; the types are in `OneSubtypeTypes.kt`.
 */
class OneSubtypeUnionsTest {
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

    @ParameterizedTest(name = "{0}")
    @MethodSource("nullableGrown")
    fun `a nullable one-subtype type that gains a second compares as its non-null form with null beside it`(
        @Suppress("UNUSED_PARAMETER") row: String,
        before: Manifest,
        after: Manifest,
        path: String,
        breaksOnAddedAlternative: Boolean,
        @TempDir directory: File,
    ) {
        val kind = if (breaksOnAddedAlternative) ChangeKind.BREAKING else ChangeKind.ADDITIVE
        val changes = ManifestCompatibility.compare(before, after).changes
        changes.assert().hasSize(1)
        changes.single().kind.assert().isEqualTo(kind)
        changes.single().path.assert().isEqualTo("$path.payment.anyOf[1]")
        changes.single().description.assert().startsWith("alternative added")
        val build = Build(directory)
        build.write(before)
        build.record()
        build.write(after)
        if (breaksOnAddedAlternative) {
            val message = assertThrows<IllegalStateException> {
                ManifestTools.recordBaseline(
                    build.current,
                    build.baseline,
                    allowBreaking = false,
                    build.recordReport,
                    "project ':shop-server'",
                )
            }.message
            message.assert()
                .contains("refuses to record 1 breaking change(s)")
                .contains("- $path.payment.anyOf[1]: alternative added")
                .doesNotContain("payment{}", "no value accepted any more", UNREADABLE)
        } else {
            ManifestTools.recordBaseline(
                build.current,
                build.baseline,
                allowBreaking = false,
                build.recordReport,
                "project ':shop-server'",
            )
            build.recordReport.readText().assert()
                .contains("ADDITIVE $path.payment.anyOf[1]: alternative added")
                .doesNotContain("BREAKING", "UNREADABLE", "payment{}", "no value accepted any more")
            build.check().assert().isZero()
        }
        build.record()
        build.recordReport.readText().assert()
            .doesNotContain("UNREADABLE", "payment{}", "no value accepted any more", "field removed", "type widened")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `the gate should still refuse what a one-subtype type stored and no longer reads`(
        @Suppress("UNUSED_PARAMETER") row: String,
        from: Class<*>,
        to: Class<*>,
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
    @MethodSource("nullable")
    fun `a one-subtype type that becomes nullable passes as it reads`(
        @Suppress("UNUSED_PARAMETER") row: String,
        to: Class<*>,
        @TempDir directory: File,
    ) {
        val before = Member.COMMAND.manifest(GrowPropertyOneHolder::class.java, "10.1.0")
        val after = Member.COMMAND.manifest(to, "10.2.0")
        val changes = ManifestCompatibility.compare(before, after).changes
        changes.map { it.kind }.assert().doesNotContain(ChangeKind.BREAKING, ChangeKind.UNREADABLE)
        changes.map { it.toString() }.joinToString("\n").assert()
            .doesNotContain("payment{}", "values accepted", "field removed", "type widened")
        val build = Build(directory)
        build.write(before)
        build.record()
        build.write(after)
        ManifestTools.recordBaseline(
            build.current,
            build.baseline,
            allowBreaking = false,
            build.recordReport,
            "project ':shop-server'",
        )
        build.recordReport.readText().assert()
            .doesNotContain("BREAKING", "UNREADABLE", "payment{}", "values accepted", "field removed", "type widened")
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
    fun `an allOf of one member beside a rule of its own is not read as a union`() {
        val card = mapOf("type" to "object", "properties" to mapOf("number" to STRING))
        val union = mapOf("anyOf" to listOf(card, mapOf("type" to "object")))
        val ruled = mapOf("allOf" to listOf(card), "minProperties" to 1)
        asUnionAgainst(ruled, union).assert().isSameAs(ruled)
        val annotated = mapOf("allOf" to listOf(card), "title" to "Payment", CLASS_KEYWORD to "shop.Payment")
        asUnionAgainst(annotated, union).assert()
            .isEqualTo(mapOf("anyOf" to listOf(card), "title" to "Payment", CLASS_KEYWORD to "shop.Payment"))
        asUnionAgainst(annotated, card).assert().isSameAs(annotated)

        val defs = mapOf("One" to annotated, "Plain" to card)
        val nullableOne = mapOf(
            "anyOf" to listOf(SchemaShapes.NULL_SCHEMA, mapOf("\$ref" to "#/\$defs/One")),
            "title" to "Pay",
        )
        val oneOfUnion = mapOf("oneOf" to listOf(SchemaShapes.NULL_SCHEMA, card, mapOf("type" to "object")))
        asUnionAgainst(nullableOne, union, defs).assert().isEqualTo(
            mapOf("anyOf" to listOf(SchemaShapes.NULL_SCHEMA, card), "title" to "Pay", CLASS_KEYWORD to "shop.Payment"),
        )
        asUnionAgainst(nullableOne, oneOfUnion, defs).assert().isEqualTo(
            mapOf("oneOf" to listOf(SchemaShapes.NULL_SCHEMA, card), "title" to "Pay", CLASS_KEYWORD to "shop.Payment"),
        )
        asUnionAgainst(nullableOne, annotated, defs).assert().isEqualTo(
            mapOf("anyOf" to listOf(SchemaShapes.NULL_SCHEMA, card), "title" to "Pay", CLASS_KEYWORD to "shop.Payment"),
        )
        val nullableOneOf = mapOf(
            "oneOf" to listOf(SchemaShapes.NULL_SCHEMA, mapOf("\$ref" to "#/\$defs/One")),
            "title" to "Pay",
        )
        asUnionAgainst(nullableOneOf, annotated, defs).assert().isEqualTo(
            mapOf("oneOf" to listOf(SchemaShapes.NULL_SCHEMA, card), "title" to "Pay", CLASS_KEYWORD to "shop.Payment"),
        )
        asUnionAgainst(annotated, nullableOneOf, defs).assert().isEqualTo(
            mapOf("oneOf" to listOf(card), "title" to "Payment", CLASS_KEYWORD to "shop.Payment"),
        )
        asUnionAgainst(nullableOne, card, defs).assert().isSameAs(nullableOne)
        val nullablePlain = mapOf("anyOf" to listOf(SchemaShapes.NULL_SCHEMA, mapOf("\$ref" to "#/\$defs/Plain")))
        asUnionAgainst(nullablePlain, union, defs).assert().isSameAs(nullablePlain)
        val classUnion = union + (CLASS_KEYWORD to "shop.Payment")
        SchemaShapes.additionalPairOf(union, classUnion, defs, defs).assert().isNull()
        SchemaShapes.additionalPairOf(classUnion, union, defs, defs).assert().isNull()
        SchemaShapes.additionalPairOf(oneOfUnion, classUnion, defs, defs).assert().isNull()
        val typedUnion = classUnion + ("type" to "object")
        SchemaShapes.additionalPairOf(mapOf("type" to "object"), typedUnion, defs, defs).assert().isNotNull()
        val propsUnion = union + ("properties" to mapOf("id" to STRING))
        SchemaShapes.additionalPairOf(mapOf("type" to "object"), propsUnion, defs, defs).assert().isNotNull()
        val allOfUnion = classUnion + ("allOf" to listOf(card))
        SchemaShapes.additionalPairOf(mapOf("type" to "object"), allOfUnion, defs, defs).assert().isNotNull()
    }

    @Test
    fun `a nullable one-subtype type made a nullable plain class passes as its non-null form does`(
        @TempDir directory: File,
    ) {
        val build = Build(directory)
        build.write(Member.EVENT.manifest(GrowNullableFieldOneHolder::class.java, "10.1.0"))
        build.record()
        // Same fields, nullable plain class: stored values read (plain class ignores `kind`), so no UNREADABLE (#8982).
        build.write(Member.EVENT.manifest(GrowNullablePlainFieldHolder::class.java, "11.0.0"))
        build.record()
        build.recordReport.readText().assert()
            .contains("BREAKING", "payment.kind: field removed")
            .doesNotContain("UNREADABLE", "type narrowed from any")

        // A nullable one-subtype type made non-null plain is still refused as unreadable (stored `null` cannot read).
        val narrowed = Build(File(directory, "narrowed"))
        narrowed.write(Member.EVENT.manifest(GrowNullableFieldOneHolder::class.java, "10.1.0"))
        narrowed.record()
        narrowed.write(Member.EVENT.manifest(GrowPlainHolderOfHolder::class.java, "11.0.0"))
        assertThrows<IllegalStateException> { narrowed.record() }.message.assert()
            .contains(UNREADABLE, "type narrowed from [null, object] to [object]")

        // A nullable two-subtype type made plain is still refused as unreadable.
        val twoToPlain = Build(File(directory, "two-to-plain"))
        twoToPlain.write(Member.EVENT.manifest(GrowNullableTwoHolder::class.java, "10.1.0"))
        twoToPlain.record()
        twoToPlain.write(Member.EVENT.manifest(GrowNullablePlainLessHolder::class.java, "11.0.0"))
        assertThrows<IllegalStateException> { twoToPlain.record() }.message.assert().contains(UNREADABLE)
    }

    @Test
    fun `asNullableAgainst should only collapse a lone non-null alternative beside null against a non-union`() {
        val card = mapOf("type" to "object", "properties" to mapOf("number" to STRING))
        val poly = mapOf("allOf" to listOf(card), CLASS_KEYWORD to "shop.Payment")
        val defs = mapOf("P" to poly, "U" to mapOf("anyOf" to listOf(card, mapOf("type" to "string"))))
        val nullSchema = SchemaShapes.NULL_SCHEMA
        val plain = mapOf("type" to listOf("null", "object"), "properties" to mapOf("number" to STRING))
        val union = mapOf("anyOf" to listOf(nullSchema, card, mapOf("type" to "object")))
        val nullablePoly = mapOf("anyOf" to listOf(nullSchema, mapOf("\$ref" to "#/\$defs/P")), "title" to "Pay")

        asNullableAgainst(nullablePoly, defs, "b", "p", plain).assert().isEqualTo(
            poly + mapOf("title" to "Pay", "type" to listOf("null", "object")),
        )
        // Against FALSE or another union: unchanged.
        asNullableAgainst(nullablePoly, defs, "b", "p", SchemaShapes.FALSE).assert().isSameAs(nullablePoly)
        asNullableAgainst(nullablePoly, defs, "b", "p", union).assert().isSameAs(nullablePoly)
        // Not a union, both anyOf and oneOf, or ruled beside the union: unchanged.
        asNullableAgainst(plain, defs, "b", "p", plain).assert().isSameAs(plain)
        val both = mapOf("anyOf" to listOf(nullSchema, card), "oneOf" to listOf(nullSchema, card))
        asNullableAgainst(both, defs, "b", "p", plain).assert().isSameAs(both)
        val ruled = mapOf("anyOf" to listOf(nullSchema, mapOf("\$ref" to "#/\$defs/P")), "minProperties" to 1)
        asNullableAgainst(ruled, defs, "b", "p", plain).assert().isSameAs(ruled)
        // Single non-null alternative (not nullable) or two non-null alternatives: unchanged.
        val nonNullOnly = mapOf("anyOf" to listOf(mapOf("\$ref" to "#/\$defs/P")))
        asNullableAgainst(nonNullOnly, defs, "b", "p", plain).assert().isSameAs(nonNullOnly)
        asNullableAgainst(union, defs, "b", "p", plain).assert().isSameAs(union)
        // One alternative that resolves to a union or has no known type: unchanged.
        val nestedUnion = mapOf("oneOf" to listOf(nullSchema, mapOf("\$ref" to "#/\$defs/U")))
        asNullableAgainst(nestedUnion, defs, "b", "p", plain).assert().isSameAs(nestedUnion)
        val untyped = mapOf("anyOf" to listOf(nullSchema, mapOf("const" to "x")))
        asNullableAgainst(untyped, defs, "b", "p", plain).assert().isSameAs(untyped)
    }

    companion object {
        private const val HOLDER = "Holder"
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"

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

        @JvmStatic
        fun nullableGrown(): List<Arguments> = listOf(
            Arguments.of(
                "command (PROPERTY)",
                Member.COMMAND.manifest(GrowNullableOneHolder::class.java, "10.1.0"),
                Member.COMMAND.manifest(GrowNullableTwoHolder::class.java, "10.2.0"),
                "${Member.COMMAND.path}.schema",
                false,
            ),
            Arguments.of(
                "command (WRAPPER_OBJECT)",
                Member.COMMAND.manifest(GrowNullableObjectOneHolder::class.java, "10.1.0"),
                Member.COMMAND.manifest(GrowNullableObjectTwoHolder::class.java, "10.2.0"),
                "${Member.COMMAND.path}.schema",
                false,
            ),
            Arguments.of(
                "command (WRAPPER_ARRAY)",
                Member.COMMAND.manifest(GrowNullableArrayOneHolder::class.java, "10.1.0"),
                Member.COMMAND.manifest(GrowNullableArrayTwoHolder::class.java, "10.2.0"),
                "${Member.COMMAND.path}.schema",
                false,
            ),
            Arguments.of(
                "event",
                Member.EVENT.manifest(GrowNullableOneHolder::class.java, "10.1.0"),
                Member.EVENT.manifest(GrowNullableTwoHolder::class.java, "10.2.0"),
                "${Member.EVENT.path}.schema",
                true,
            ),
            Arguments.of(
                "state",
                stateManifest(GrowNullableOneHolder::class.java, "10.1.0"),
                stateManifest(GrowNullableTwoHolder::class.java, "10.2.0"),
                "$CART.state",
                true,
            ),
        )

        private fun stateManifest(holder: Class<*>, version: String): Manifest {
            val loader = OneSubtypeUnionsTest::class.java.classLoader
            val defs = SchemaIntrospector(loader).complete(stateFragment(holder)).defs
            val state = defs.values.map { it as Map<*, *> }.single { it[CLASS_KEYWORD] == holder.name }
            val payment = (state["properties"] as Map<*, *>)["payment"]
            val body = schema("productId" to STRING, "payment" to payment, required = listOf("productId")) +
                (CLASS_KEYWORD to "shop.CartState")
            @Suppress("UNCHECKED_CAST")
            return defs.filterValues { it !== state }.entries
                .fold(BASELINE.def("shop.CartState", body)) { acc, (key, schema) ->
                    acc.def(key, schema as Map<String, Any?>)
                }.copyWith(service = ServiceInfo("shop-service", version))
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
