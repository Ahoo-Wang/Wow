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
import me.ahoo.wow.manifest.tools.compat.StoredCommand
import me.ahoo.wow.manifest.tools.compat.TombstoneAlternatives
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.File

/**
 * A field removed from an alternative of a polymorphic value in a stored body keeps its name taken (#8942), for an
 * event and for the body of a command timers store alike: the walk enters each alternative the generator writes with
 * its type id, names it by that id and not by its index, and refuses the field back at a shape its stored values do
 * not read, in place of the additive change the comparison reports at the alternative's index. Each row is a sequence
 * of releases, each recorded but the last, which the gate refuses or passes.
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

    /** The gate's refusal: the path it reports at, and the field's key in the baseline. */
    class Refusal(val at: String, val field: String)

    private fun Member.manifest(release: Release): Manifest {
        val body = schema("productId" to STRING, "payment" to release.payment, required = listOf("productId"))
        val manifest = when (this) {
            Member.EVENT -> BASELINE.def("shop.ItemAdded", body)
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

        /** The removed fields the baseline keeps for [member]'s body. */
        fun fields(member: Member): Set<String> = Baseline.read(baseline).let { baseline ->
            when (member) {
                Member.EVENT -> baseline.eventTombstones[KEY_EVENT]?.fields
                Member.COMMAND -> baseline.storedCommands[KEY]?.fields
            }.orEmpty().keys
        }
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
    fun `the gate should refuse a field an alternative lost back at a shape its stored values do not read`(
        @Suppress("UNUSED_PARAMETER") row: String,
        member: Member,
        releases: List<Release>,
        refused: Refusal?,
        @TempDir directory: File,
    ) {
        val build = member.releases(directory, releases)
        if (refused == null) {
            build.record()
            build.check().assert().isZero()
            return
        }
        val at = "$CART.${member.place}.schema.${refused.at}"
        val words = "field '${refused.field}' was previously removed from ${member.body}"
        build.fields(member).assert().contains(refused.field)
        assertThrows<IllegalStateException> { build.check() }.message.assert().contains(UNREADABLE, at, words)
        // The field back is unreadable, and not also an optional field added at the alternative's index.
        build.report.readText().assert().contains(at).doesNotContain("ADDITIVE $at")
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(at)
    }

    /** Which alternative a stored value was of cannot be told, so no field is kept, and the whole one is what is refused. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("unnamed")
    fun `an alternative no type id names should keep no field it lost, and be refused whole when it reads it again`(
        @Suppress("UNUSED_PARAMETER") row: String,
        releases: List<Release>,
        @TempDir directory: File,
    ) {
        val build = Member.COMMAND.releases(directory, releases)
        build.fields(Member.COMMAND).assert().isEmpty()
        val refused = "$CART.commands[AddItem].schema.payment.anyOf[0]: alternative no longer accepted: pending timers"
        assertThrows<IllegalStateException> { build.check() }.message.assert().contains(UNREADABLE, refused)
        assertThrows<IllegalStateException> { build.record() }.message.assert().contains(refused)
    }

    @Test
    fun `a field back at its former type in its alternative clears the alternative's key`(@TempDir directory: File) {
        // As a Wow of before #10338 recorded it: no class gives the field up, which would never read it again.
        val lost = Member.COMMAND.manifest(Release("11.0.0", anyOf(card(), BANK)))
        val stored = mapOf(KEY to StoredCommand(mapOf(CARD_NUMBER to STRING)))
        val build = Member.COMMAND.releases(
            directory,
            listOf(Release("11.1.0", anyOf(card("number" to STRING), BANK))),
        )
        Baseline.of(lost, 11, storedCommands = stored).write(build.baseline)
        build.fields(Member.COMMAND).assert().containsExactly(CARD_NUMBER)
        build.record()
        build.fields(Member.COMMAND).assert().isEmpty()
        build.check().assert().isZero()
    }

    @Test
    fun `an alternative removed whole keeps its fields under its type id, its type id itself aside`(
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
        build.fields(Member.COMMAND).assert().containsExactlyInAnyOrder(
            CARD_NUMBER,
            "payment.anyOf[kind=\"card\"].holder",
        )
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
                            "array" to anyOf(wrapperArray("card", "number" to STRING), wrapperArray("bank"), OPEN_ARRAY),
                            "object" to anyOf(wrapperObject("card", "number" to STRING), wrapperObject("bank"), OPEN),
                        ),
                    ),
                ),
                Release(
                    "11.0.0",
                    mapOf(
                        "properties" to mapOf(
                            "array" to anyOf(wrapperArray("bank"), OPEN_ARRAY),
                            "object" to anyOf(wrapperObject("bank"), OPEN),
                        ),
                    ),
                ),
            ),
        )
        build.record(discardHistory = true)
        build.fields(Member.COMMAND).assert().containsExactlyInAnyOrder(
            "payment.array.anyOf[[0]=\"card\"][1].number",
            "payment.object.anyOf[\"card\"].card.number",
        )
    }

    @Test
    fun `a property that refers to itself through allOf ends the search for a type id and enters nothing`() {
        val loop = mapOf("\$ref" to "#/\$defs/shop.Loop")
        val union = anyOf(mapOf("type" to "object", "properties" to mapOf("kind" to loop)), BANK)
        TombstoneAlternatives.of(union, mapOf("shop.Loop" to mapOf("allOf" to listOf(loop)))).map { it.key }
            .assert().containsExactly("anyOf[kind=\"bank\"]")
    }

    @Test
    fun `generator type-id allOf part handles defaultImpl without required, cyclic refs, and ignores non-discriminator parts (#8981)`() {
        // A property of one value, its type beside the `const` or in an `allOf` with it, is no type id's part.
        listOf<(String) -> Map<String, Any?>>(
            { mapOf("type" to "string", "const" to it) },
            { mapOf("allOf" to listOf(mapOf("const" to it), STRING)) },
        ).forEach(::onlyKindNamesASubtype)
    }

    private fun onlyKindNamesASubtype(scheme: (String) -> Map<String, Any?>) {
        val defaultCard = mapOf(
            "allOf" to listOf(
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("scheme" to scheme("VISA")),
                ),
                // defaultImpl discriminator has no `required`
                mapOf("type" to "object", "properties" to mapOf("kind" to mapOf("const" to "card"))),
                // non-discriminator parts that must be ignored: wrong required, non-const prop, non-map
                mapOf(
                    "type" to "object",
                    "properties" to mapOf("extra" to mapOf("const" to "x")),
                    "required" to listOf("other"),
                ),
                mapOf("type" to "object", "properties" to mapOf("tag" to mapOf("type" to "string"))),
                true,
            ),
        )
        val cyclicBank = mapOf("\$ref" to "#/\$defs/shop.CyclicBank")
        val defs = mapOf(
            "shop.CyclicBank" to mapOf(
                "allOf" to listOf(
                    cyclicBank,
                    mapOf(
                        "type" to "object",
                        "properties" to mapOf("scheme" to scheme("SWIFT")),
                    ),
                    mapOf(
                        "type" to "object",
                        "properties" to mapOf("kind" to mapOf("const" to "bank")),
                        "required" to listOf("kind"),
                    ),
                ),
            ),
        )
        TombstoneAlternatives.of(anyOf(defaultCard, cyclicBank), defs).map { it.key }
            .assert().containsExactly("anyOf[kind=\"card\"]", "anyOf[kind=\"bank\"]")
    }

    companion object {
        private const val OWNER = "project ':shop-server'"
        private const val KEY = "shop.cart.AddItem"
        private const val KEY_EVENT = "shop.cart.ItemAdded"
        private const val UNREADABLE = "leave the service's own stored history unreadable, which no version allows"
        private const val CARD_NUMBER = "payment.anyOf[kind=\"card\"].number"

        private val Member.place get() = if (this == Member.EVENT) "events[ItemAdded]" else "commands[AddItem]"
        private val Member.body get() = if (this == Member.EVENT) "ItemAdded" else "AddItem"

        private val NULLABLE_OBJECT = mapOf("type" to listOf("object", "null"), "properties" to mapOf("text" to STRING))

        private fun body(vararg properties: Pair<String, Any?>): Map<String, Any?> = givingUp(*properties) - "required"

        /** A subtype as the generator writes `include = PROPERTY`: its class's schema and its type id beside it. */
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

        /** A subtype as the generator writes `include = EXISTING_PROPERTY`: its class holds the type id's property too. */
        private fun existing(id: String, vararg properties: Pair<String, Any?>) =
            alternative(id, "kind" to STRING, *properties)

        private val BANK = alternative("bank", "iban" to STRING)
        private val CASH = alternative("cash", "currency" to STRING)

        /** An alternative with no type id, which reads any object: one a hand-written schema may hold. */
        private val OPEN = mapOf("type" to "object")

        /** The same, which reads any array. */
        private val OPEN_ARRAY = mapOf("type" to "array")

        private fun anyOf(vararg alternatives: Any?) = mapOf("anyOf" to alternatives.toList())

        private fun oneOf(vararg alternatives: Any?) = mapOf("oneOf" to alternatives.toList())

        /** The three releases of a field [removed] from `card` then back as an object, at [last]. */
        private fun lostAndBack(
            last: String = "11.1.0",
            union: (Map<String, Any?>) -> Any? = { anyOf(it, BANK) },
        ) = listOf(
            Release("10.1.0", union(card("number" to STRING))),
            Release("11.0.0", union(card("number" to null))),
            Release(last, union(card("number" to NULLABLE_OBJECT))),
        )

        private fun row(name: String, member: Member, releases: List<Release>, refused: Refusal?) =
            Arguments.of(name, member, releases, refused)

        @JvmStatic
        fun table(): List<Arguments> = members() + includes() + positions() + typeIds() + generatedTypeIds() + controls()

        /** Unions whose alternatives are not told apart by a type id. */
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
            row("B: an event", Member.EVENT, lostAndBack(), Refusal("payment.anyOf[0].number", CARD_NUMBER)),
            row(
                "B: an event's oneOf",
                Member.EVENT,
                lostAndBack { oneOf(it, BANK) },
                Refusal("payment.oneOf[0].number", "payment.oneOf[kind=\"card\"].number"),
            ),
            row(
                "C: a scheduled command",
                Member.COMMAND,
                lostAndBack(),
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "C': a subtype added before it, a command at a minor",
                Member.COMMAND,
                lostAndBack().dropLast(1) + Release("11.1.0", anyOf(CASH, card("number" to NULLABLE_OBJECT), BANK)),
                Refusal("payment.anyOf[1].number", CARD_NUMBER),
            ),
            row(
                "C': a subtype added before it, an event at a major",
                Member.EVENT,
                lostAndBack().dropLast(1) + Release("12.0.0", anyOf(CASH, card("number" to NULLABLE_OBJECT), BANK)),
                Refusal("payment.anyOf[1].number", CARD_NUMBER),
            ),
            row(
                "an EXISTING_PROPERTY type id, which the class holds",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(version, anyOf(existing("card", "number" to number), existing("bank")))
                },
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "a nullable polymorphic value by \$ref, as the generator writes one",
                Member.COMMAND,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(
                        version,
                        anyOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/shop.Payment")),
                        mapOf("shop.Payment" to anyOf(card("number" to number), BANK)),
                    )
                },
                Refusal("payment.anyOf[1].number", CARD_NUMBER),
            ),
            row(
                "a nullable polymorphic value",
                Member.EVENT,
                lostAndBack { anyOf(mapOf("type" to "null"), anyOf(it, BANK)) },
                Refusal("payment.anyOf[1].number", CARD_NUMBER),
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
                Refusal("payment.anyOf[0][1].number", "payment.anyOf[[0]=\"card\"][1].number"),
            ),
            row(
                "a WRAPPER_OBJECT type id",
                Member.COMMAND,
                listOf(
                    Release("10.1.0", anyOf(wrapperObject("card", "number" to STRING), wrapperObject("bank"))),
                    Release("11.0.0", anyOf(wrapperObject("card", "number" to null), wrapperObject("bank"))),
                    Release("11.1.0", anyOf(wrapperObject("card", "number" to NULLABLE_OBJECT), wrapperObject("bank"))),
                ),
                Refusal("payment.anyOf[0].card.number", "payment.anyOf[\"card\"].card.number"),
            ),
        )

        private fun issuer(bic: Any?) = anyOf(
            alternative("visa", "bic" to bic),
            alternative("amex"),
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
                Refusal(
                    "payment.anyOf[0].issuer.anyOf[0].bic",
                    "payment.anyOf[kind=\"card\"].issuer.anyOf[kind=\"visa\"].bic",
                ),
            ),
            row(
                "alternatives by \$ref",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                    Release(
                        version,
                        anyOf(mapOf("\$ref" to "#/\$defs/shop.Card"), mapOf("\$ref" to "#/\$defs/shop.Bank")),
                        mapOf(
                            "shop.Card" to card("number" to number),
                            "shop.Bank" to BANK,
                        ),
                    )
                },
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "a recursive polymorphic value",
                Member.EVENT,
                listOf(STRING, null, NULLABLE_OBJECT).zip(listOf("10.1.0", "11.0.0", "11.1.0")) { value, version ->
                    val tree = mapOf("\$ref" to "#/\$defs/shop.Tree")
                    val leaf = alternative("leaf", "value" to value)
                    val node = alternative("node", "children" to mapOf("type" to "array", "items" to tree))
                    Release(version, tree, mapOf("shop.Tree" to anyOf(leaf, node)))
                },
                Refusal("payment.anyOf[0].value", "payment.anyOf[kind=\"leaf\"].value"),
            ),
            row(
                "an alternative removed whole, which another reads, then back",
                Member.COMMAND,
                listOf(
                    Release("10.1.0", anyOf(card("number" to STRING), BANK, OPEN)),
                    Release("11.0.0", anyOf(BANK, OPEN), discards = true),
                    Release("12.0.0", anyOf(card("number" to NULLABLE_OBJECT), BANK, OPEN)),
                ),
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
        )

        /** A field [removed] from the alternative whose type id is [id] beside `card`, then back as an object. */
        private fun lostAndBackBeside(id: String) = listOf(STRING, null, NULLABLE_OBJECT)
            .zip(listOf("10.1.0", "11.0.0", "11.1.0")) { number, version ->
                Release(version, anyOf(card("number" to STRING), alternative(id, "number" to number)))
            }

        /** [alternative] beside a `const` every subtype holds with the same value: a one-value enum, not a type id. */
        private fun versioned(alternative: Any?) = mapOf(
            "allOf" to listOf(alternative, mapOf("type" to "object", "properties" to mapOf("version" to mapOf("const" to 1)))),
        )

        private fun typeIds() = listOf(
            row(
                "a const every subtype holds alike beside the type id",
                Member.EVENT,
                lostAndBack { anyOf(versioned(it), versioned(BANK)) },
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "a type id by Id.CLASS, a class name",
                Member.EVENT,
                lostAndBackBeside("com.acme.Card"),
                Refusal("payment.anyOf[1].number", "payment.anyOf[kind=\"com.acme.Card\"].number"),
            ),
            row(
                "a type id holding ], = and \"",
                Member.COMMAND,
                lostAndBackBeside("card\"].number=x"),
                Refusal("payment.anyOf[1].number", "payment.anyOf[kind=\"card\\\"].number=x\"].number"),
            ),
        )

        private fun generatedTypeIds() = listOf(
            row(
                "a const every subtype holds with its own value (one-value enum) beside the generator's type id part (#8981)",
                Member.EVENT,
                enumBesideTypeId(existing = false),
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "EXISTING_PROPERTY with one-value enums on each subtype reads type id from generator allOf part (#8981)",
                Member.COMMAND,
                enumBesideTypeId(existing = true),
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
            ),
            row(
                "hand-written union with no allOf type-id part keeps today's single-const reading (#8981)",
                Member.EVENT,
                handWrittenConstUnion(withSecondConst = false),
                Refusal("payment.anyOf[0].number", CARD_NUMBER),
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
