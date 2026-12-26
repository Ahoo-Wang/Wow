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
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.givingUp
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.Baseline
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * A field removed from an alternative of a polymorphic value in a stored body keeps its name taken (#8942, #10491),
 * for an event and for the body of a command timers store alike: given-up names live on the subtype in `$defs`
 * (`x-wow-given-up`), and fields of a subtype removed whole live in `lostNames.subtypes`. Each row is a sequence of
 * releases, each recorded but the last, which the gate refuses or passes.
 */
class AlternativeTombstonesTest {
    /** The stored body that holds `payment`: an event's, or a command's that the cart schedules. */
    enum class Member { EVENT, COMMAND }

    /**
     * One release: its version, `payment`'s schema, any definitions it refers to, and whether it is recorded with
     * `-PdiscardHistory`, as one that removes an alternative its stored values were read as has to be.
     */
    class Release(
        val version: String,
        val payment: Any?,
        val defs: Map<String, Map<String, Any?>> = emptyMap(),
        val discards: Boolean = false,
    )

    private fun Member.manifest(release: Release): Manifest {
        val body = schema("productId" to STRING, "payment" to release.payment, required = listOf("productId"))
        val manifest = when (this) {
            Member.EVENT -> BASELINE.def("shop.ItemAdded", body + (CLASS_KEYWORD to "shop.ItemAdded"))
            Member.COMMAND -> BASELINE.cart { it.copyWith(schedules = listOf(KEY)) }
                .def("shop.AddItem", body + (CLASS_KEYWORD to "shop.AddItem"))
        }
        return release.defs.entries.fold(manifest) { result, (key, schema) -> result.def(key, schema) }
            .copyWith(service = ServiceInfo("shop-service", release.version))
    }

    /** The files of one build. */
    private class Build(directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val report = File(directory, "build/report/compatibility.txt")
        val recordReport = File(directory, "build/report/baseline.txt")

        fun record(discardHistory: Boolean = false) = ManifestTools.recordBaseline(
            current,
            baseline,
            allowBreaking = true,
            recordReport,
            OWNER,
            discardHistory = discardHistory,
        )

        fun check() = ManifestTools.checkCompatibility(baseline, current, report, OWNER)

        fun lostSubtypes(baseClass: String = PAY_CLASS): Map<String, Set<String>> =
            Baseline.read(baseline).lostNames.subtypesOf(baseClass)
    }

    /** Records each of [releases] but the last, which it writes as the build's Manifest. */
    private fun Member.releases(directory: File, releases: List<Release>): Build {
        val build = Build(directory)
        releases.forEachIndexed { index, release ->
            ManifestJson.write(manifest(release), build.current)
            if (index < releases.lastIndex) build.record(release.discards)
        }
        return build
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("table")
    fun `the gate should refuse a field an alternative lost back at any shape`(
        @Suppress("UNUSED_PARAMETER") row: String,
        member: Member,
        releases: List<Release>,
        refusedAt: String?,
        @TempDir directory: File,
    ) {
        val build = member.releases(directory, releases)
        if (refusedAt == null) {
            build.record()
            build.check().assert().isZero()
            return
        }
        val at = "$CART.${member.place}.schema.$refusedAt"
        assertThrows<IllegalStateException> { build.check() }.message.assert().contains(at)
        // The field back is unreadable, and not also an optional field added at the alternative's index.
        build.report.readText().assert().contains(at).doesNotContain("ADDITIVE $at")
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(at)
    }

    /** Which alternative a stored value was of cannot be told, so the whole alternative is refused when it reads again. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("unnamed")
    fun `an alternative no type id names should be refused whole when it reads a given-up field again`(
        @Suppress("UNUSED_PARAMETER") row: String,
        releases: List<Release>,
        @TempDir directory: File,
    ) {
        val build = Member.COMMAND.releases(directory, releases)
        build.lostSubtypes().assert().isEmpty()
        val refused = "$CART.commands[AddItem].schema.payment.anyOf[0]: alternative no longer accepted: pending timers"
        assertThrows<IllegalStateException> { build.check() }.message.assert().contains(UNREADABLE, refused)
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(refused)
    }

    @Test
    fun `a field given up in an alternative is refused back even at its former type`(@TempDir directory: File) {
        val build = Member.COMMAND.releases(
            directory,
            listOf(
                Release("10.1.0", anyOf(card("number" to STRING), BANK)),
                Release("11.0.0", anyOf(card("number" to null), BANK)),
                Release("11.1.0", anyOf(card("number" to STRING), BANK)),
            ),
        )
        assertThrows<IllegalStateException> { build.check() }.message.assert()
            .contains("$CART.commands[AddItem].schema.payment.anyOf[0].number")
        assertThrows<IllegalStateException> { build.record(discardHistory = true) }.message.assert()
            .contains("no version and no flag allows")
    }

    @Test
    fun `an alternative removed whole keeps its fields under its union class and type id, its type id aside`(
        @TempDir directory: File,
    ) {
        val build = Member.COMMAND.releases(
            directory,
            listOf(
                Release("10.1.0", anyOf(card("number" to STRING, "holder" to STRING), BANK, OPEN)),
                Release("11.0.0", anyOf(BANK, OPEN)),
            ),
        )
        build.record(discardHistory = true)
        build.lostSubtypes().assert().isEqualTo(mapOf("card" to setOf("holder", "number")))
        build.check().assert().isZero()
    }

    @Test
    fun `a wrapped alternative removed whole keeps the fields of the value it wraps`(@TempDir directory: File) {
        val build = Member.COMMAND.releases(
            directory,
            listOf(
                Release(
                    "10.1.0",
                    mapOf(
                        "properties" to mapOf(
                            "array" to anyOf(
                                wrapperArray("card", "number" to STRING),
                                wrapperArray("bank"),
                                OPEN_ARRAY,
                                baseClass = "shop.ArrayPay",
                            ),
                            "object" to anyOf(
                                wrapperObject("card", "number" to STRING),
                                wrapperObject("bank"),
                                OPEN,
                                baseClass = "shop.ObjectPay",
                            ),
                        ),
                    ),
                ),
                Release(
                    "11.0.0",
                    mapOf(
                        "properties" to mapOf(
                            "array" to anyOf(wrapperArray("bank"), OPEN_ARRAY, baseClass = "shop.ArrayPay"),
                            "object" to anyOf(wrapperObject("bank"), OPEN, baseClass = "shop.ObjectPay"),
                        ),
                    ),
                ),
            ),
        )
        build.record(discardHistory = true)
        build.lostSubtypes("shop.ArrayPay").assert().isEqualTo(mapOf("card" to setOf("number")))
        build.lostSubtypes("shop.ObjectPay").assert().isEqualTo(mapOf("card" to setOf("number")))
        build.check().assert().isZero()
    }

    companion object {
        private const val OWNER = "project ':shop-server'"
        private const val KEY = "shop.cart.AddItem"
        private const val PAY_CLASS = "shop.Payment"
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"

        private val Member.place get() = if (this == Member.EVENT) "events[ItemAdded]" else "commands[AddItem]"

        private val NULLABLE_OBJECT = mapOf("type" to listOf("object", "null"), "properties" to mapOf("text" to STRING))

        private fun body(vararg properties: Pair<String, Any?>): Map<String, Any?> = givingUp(*properties) - "required"

        private fun alternative(id: String, vararg properties: Pair<String, Any?>, discriminator: String = "kind") =
            mapOf(
                "allOf" to listOf(
                    body(*properties),
                    mapOf(
                        "type" to "object",
                        "properties" to mapOf(discriminator to mapOf("const" to id)),
                        "required" to listOf(discriminator),
                    ),
                ),
            )

        private fun card(vararg properties: Pair<String, Any?>) = alternative("card", *properties)

        private fun existing(id: String, vararg properties: Pair<String, Any?>) =
            alternative(id, "kind" to STRING, *properties)

        private val BANK = alternative("bank", "iban" to STRING)
        private val CASH = alternative("cash", "currency" to STRING)
        private val OPEN = mapOf("type" to "object")
        private val OPEN_ARRAY = mapOf("type" to "array")

        private fun anyOf(vararg alternatives: Any?, baseClass: String = PAY_CLASS) =
            mapOf("anyOf" to alternatives.toList(), CLASS_KEYWORD to baseClass)

        private fun oneOf(vararg alternatives: Any?, baseClass: String = PAY_CLASS) =
            mapOf("oneOf" to alternatives.toList(), CLASS_KEYWORD to baseClass)

        private fun lostAndBack(
            last: String = "11.1.0",
            union: (Map<String, Any?>) -> Any? = { anyOf(it, BANK) },
        ) = listOf(
            Release("10.1.0", union(card("number" to STRING))),
            Release("11.0.0", union(card("number" to null))),
            Release(last, union(card("number" to NULLABLE_OBJECT))),
        )

        private fun row(name: String, member: Member, releases: List<Release>, refusedAt: String?) =
            Arguments.of(name, member, releases, refusedAt)

        @JvmStatic
        fun table(): List<Arguments> = members() + includes() + positions() + typeIds() + generatedTypeIds() + controls()

        @JvmStatic
        fun unnamed(): List<Arguments> = listOf(
            Arguments.of(
                "alternatives with no type id",
                lostAndBack { anyOf((it["allOf"] as List<*>).first(), mapOf("type" to "string")) },
            ),
            Arguments.of(
                "a union whose type id property cannot be told",
                lostAndBack {
                    anyOf(
                        mapOf("allOf" to listOf(it, alternative("v1", discriminator = "version"))),
                        mapOf("allOf" to listOf(BANK, alternative("v2", discriminator = "version"))),
                    )
                },
            ),
            Arguments.of(
                "a hand-written union with two distinct consts and no allOf type-id part (#8981)",
                handWrittenConstUnion(withSecondConst = true),
            ),
        )

        private fun members() = listOf(
            row("B: an event", Member.EVENT, lostAndBack(), "payment.anyOf[0].number"),
            row("B: an event's oneOf", Member.EVENT, lostAndBack { oneOf(it, BANK) }, "payment.oneOf[0].number"),
            row("C: a scheduled command", Member.COMMAND, lostAndBack(), "payment.anyOf[0].number"),
            row(
                "C': a subtype added before it, a command at a minor",
                Member.COMMAND,
                lostAndBack().dropLast(1) + Release("11.1.0", anyOf(CASH, card("number" to NULLABLE_OBJECT), BANK)),
                "payment.anyOf[1].number",
            ),
            row(
                "C': a subtype added before it, an event at a major",
                Member.EVENT,
                lostAndBack().dropLast(1) + Release("12.0.0", anyOf(CASH, card("number" to NULLABLE_OBJECT), BANK)),
                "payment.anyOf[1].number",
            ),
            row(
                "an EXISTING_PROPERTY type id, which the class holds",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(version, anyOf(existing("card", "number" to number), existing("bank")))
                },
                "payment.anyOf[0].number",
            ),
            row(
                "a nullable polymorphic value by \$ref, as the generator writes one",
                Member.COMMAND,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(
                        version,
                        mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/shop.Payment"))),
                        mapOf("shop.Payment" to anyOf(card("number" to number), BANK)),
                    )
                },
                "payment.anyOf[1].number",
            ),
            row(
                "a nullable polymorphic value",
                Member.EVENT,
                lostAndBack { mapOf("anyOf" to listOf(mapOf("type" to "null"), anyOf(it, BANK))) },
                "payment.anyOf[1].number",
            ),
        )

        private fun wrapperArray(id: String, vararg properties: Pair<String, Any?>) = mapOf(
            "type" to "array",
            "prefixItems" to listOf(
                mapOf("type" to "string", "const" to id),
                body(*properties),
            ),
        )

        private fun wrapperObject(id: String, vararg properties: Pair<String, Any?>) = mapOf(
            "type" to "object",
            "properties" to mapOf(id to body(*properties)),
            "required" to listOf(id),
        )

        private fun includes() = listOf(
            row(
                "a WRAPPER_ARRAY type id",
                Member.EVENT,
                listOf(
                    Release("10.1.0", anyOf(wrapperArray("card", "number" to STRING), wrapperArray("bank"))),
                    Release("11.0.0", anyOf(wrapperArray("card", "number" to null), wrapperArray("bank"))),
                    Release("11.1.0", anyOf(wrapperArray("card", "number" to NULLABLE_OBJECT), wrapperArray("bank"))),
                ),
                "payment.anyOf[0][1].number",
            ),
            row(
                "a WRAPPER_OBJECT type id",
                Member.COMMAND,
                listOf(
                    Release("10.1.0", anyOf(wrapperObject("card", "number" to STRING), wrapperObject("bank"))),
                    Release("11.0.0", anyOf(wrapperObject("card", "number" to null), wrapperObject("bank"))),
                    Release("11.1.0", anyOf(wrapperObject("card", "number" to NULLABLE_OBJECT), wrapperObject("bank"))),
                ),
                "payment.anyOf[0].card.number",
            ),
        )

        private fun issuer(bic: Any?) = anyOf(
            alternative("visa", "bic" to bic),
            alternative("amex"),
            baseClass = "shop.Issuer",
        )

        private fun positions() = listOf(
            row(
                "a polymorphic value in an alternative",
                Member.COMMAND,
                listOf(
                    Release("10.1.0", anyOf(card("issuer" to issuer(STRING)), BANK)),
                    Release("11.0.0", anyOf(card("issuer" to issuer(null)), BANK)),
                    Release("11.1.0", anyOf(card("issuer" to issuer(NULLABLE_OBJECT)), BANK)),
                ),
                "payment.anyOf[0].issuer.anyOf[0].bic",
            ),
            row(
                "alternatives by \$ref",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(
                        version,
                        anyOf(mapOf("\$ref" to "#/\$defs/shop.Card"), mapOf("\$ref" to "#/\$defs/shop.Bank")),
                        mapOf("shop.Card" to card("number" to number), "shop.Bank" to BANK),
                    )
                },
                "payment.anyOf[0].number",
            ),
            row(
                "a recursive polymorphic value",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { value, version ->
                    val tree = mapOf("\$ref" to "#/\$defs/shop.Tree")
                    val leaf = alternative("leaf", "value" to value)
                    val node = alternative("node", "children" to mapOf("type" to "array", "items" to tree))
                    Release(version, tree, mapOf("shop.Tree" to anyOf(leaf, node, baseClass = "shop.Tree")))
                },
                "payment.anyOf[0].value",
            ),
            row(
                "an alternative removed whole, which another reads, then back",
                Member.COMMAND,
                listOf(
                    Release("10.1.0", anyOf(card("number" to STRING), BANK, OPEN)),
                    Release("11.0.0", anyOf(BANK, OPEN), discards = true),
                    Release("12.0.0", anyOf(card("number" to NULLABLE_OBJECT), BANK, OPEN)),
                ),
                "payment.anyOf[0].number",
            ),
            row(
                "an alternative removed whole, then back without its lost field, then sibling adds that field",
                Member.EVENT,
                listOf(
                    Release("10.1.0", anyOf(card("number" to STRING), BANK, OPEN)),
                    Release("11.0.0", anyOf(BANK, OPEN), discards = true),
                    Release(
                        "12.0.0",
                        anyOf(card(), alternative("bank", "iban" to STRING, "number" to NULLABLE_OBJECT), OPEN)
                    ),
                ),
                null,
            ),
        )

        private fun lostAndBackBeside(id: String) = listOf(STRING, null, NULLABLE_OBJECT)
            .zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                Release(version, anyOf(card("number" to STRING), alternative(id, "number" to number)))
            }

        private fun versioned(alternative: Any?) = mapOf(
            "allOf" to listOf(alternative, mapOf("type" to "object", "properties" to mapOf("version" to mapOf("const" to 1)))),
        )

        private fun typeIds() = listOf(
            row(
                "a const every subtype holds alike beside the type id",
                Member.EVENT,
                lostAndBack { anyOf(versioned(it), versioned(BANK)) },
                "payment.anyOf[0].number",
            ),
            row(
                "a type id by Id.CLASS, a class name",
                Member.EVENT,
                lostAndBackBeside("com.acme.Card"),
                "payment.anyOf[1].number",
            ),
            row(
                "a type id holding ], = and \"",
                Member.COMMAND,
                lostAndBackBeside("card\"].number=x"),
                "payment.anyOf[1].number",
            ),
        )

        private fun generatedTypeIds() = listOf(
            row(
                "a const every subtype holds with its own value (one-value enum) beside the generator's type id part (#8981)",
                Member.EVENT,
                enumBesideTypeId(existing = false),
                "payment.anyOf[0].number",
            ),
            row(
                "EXISTING_PROPERTY with one-value enums on each subtype reads type id from generator allOf part (#8981)",
                Member.COMMAND,
                enumBesideTypeId(existing = true),
                "payment.anyOf[0].number",
            ),
            row(
                "hand-written union with no allOf type-id part keeps today's single-const reading (#8981)",
                Member.EVENT,
                handWrittenConstUnion(withSecondConst = false),
                "payment.anyOf[0].number",
            ),
        )

        private fun enumBesideTypeId(existing: Boolean): List<Release> =
            listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                val cardProps = arrayOf(
                    "scheme" to mapOf("type" to "string", "const" to "VISA"),
                    "number" to number,
                )
                val bankProps = arrayOf(
                    "iban" to STRING,
                    "scheme" to mapOf("type" to "string", "const" to "SWIFT"),
                )
                val first = if (existing) existing("card", *cardProps) else card(*cardProps)
                val second = if (existing) existing("bank", *bankProps) else alternative("bank", *bankProps)
                Release(version, anyOf(first, second))
            }

        private fun handWrittenConstUnion(withSecondConst: Boolean): List<Release> =
            listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                val cardProps = buildMap<String, Any?> {
                    put("kind", mapOf("const" to "card"))
                    if (withSecondConst) put("scheme", mapOf("const" to "VISA"))
                    put("number", number)
                }
                val bankProps = buildMap<String, Any?> {
                    put("kind", mapOf("const" to "bank"))
                    if (withSecondConst) put("scheme", mapOf("const" to "SWIFT"))
                }
                Release(
                    version,
                    anyOf(
                        body(*cardProps.toList().toTypedArray()),
                        body(*bankProps.toList().toTypedArray()),
                    ),
                )
            }

        private fun controls() = listOf(
            row(
                "control: the field moves to another alternative",
                Member.EVENT,
                lostAndBack().dropLast(1) + Release(
                    "11.1.0",
                    anyOf(card("number" to null), alternative("bank", "iban" to STRING, "number" to NULLABLE_OBJECT)),
                ),
                null,
            ),
            row(
                "control: a new field name in the alternative",
                Member.COMMAND,
                lostAndBack().dropLast(1) +
                    Release("11.1.0", anyOf(card("number" to null, "memo" to NULLABLE_OBJECT), BANK)),
                null,
            ),
        )
    }
}
