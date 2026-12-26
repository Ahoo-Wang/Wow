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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Semantic schema equivalence and `$defs` merging across Manifest fragments and peer contracts (#8433).
 */
class SchemaEquivalenceTest {
    private val money = mapOf(
        "type" to "object",
        "properties" to mapOf("amount" to mapOf("type" to "integer")),
        "required" to listOf("amount"),
        CLASS_KEYWORD to "sample.Money",
    )

    private val moneyWithWords = money + ("title" to "Money") + ("description" to "Monetary value")

    private val addressInlined = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "city" to mapOf("type" to "string"),
            "price" to money,
        ),
        "required" to listOf("city", "price"),
        CLASS_KEYWORD to "sample.Address",
    )

    private val addressRef = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "city" to mapOf("type" to "string"),
            "price" to Manifest.refSchema("sample.Money"),
        ),
        "required" to listOf("city", "price"),
        CLASS_KEYWORD to "sample.Address",
    )

    private fun minimalFragment(context: String, stateKey: String, defs: Map<String, Any?>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = context,
                aggregates = listOf(AggregateManifest("cart", state = StateManifest(Manifest.schemaRef(stateKey)))),
            ),
        ),
        defs = defs,
    )

    @Test
    fun `merging fragments where one inlines a shared value type and another refs it should succeed deterministically`() {
        val fragmentA = ManifestFragment(
            ":a",
            minimalFragment("shop", "sample.Address", mapOf("sample.Address" to addressInlined)),
        )
        val fragmentB = ManifestFragment(
            ":b",
            minimalFragment(
                "billing",
                "sample.Address",
                mapOf("sample.Address" to addressRef, "sample.Money" to money),
            ),
        )
        val mergedAB = ManifestMerger.merge(listOf(fragmentA, fragmentB))
        val mergedBA = ManifestMerger.merge(listOf(fragmentB, fragmentA))
        mergedAB.assert().isEqualTo(mergedBA)
        mergedAB.defs["sample.Address"].assert().isEqualTo(addressRef)
        mergedAB.defs["sample.Money"].assert().isEqualTo(money)
        mergedAB.danglingSchemaRefs.assert().isEmpty()
    }

    @Test
    fun `merging fragments with different ref keys or partial inlining should prefer more refs then smaller source`() {
        val addressRefA = mapOf(
            "type" to "object",
            "properties" to mapOf("price" to Manifest.refSchema("a.Money"), "tax" to Manifest.refSchema("a.Money")),
        )
        val addressRefB = mapOf(
            "type" to "object",
            "properties" to mapOf("price" to Manifest.refSchema("b.Money"), "tax" to Manifest.refSchema("b.Money")),
        )
        val addressPartial = mapOf(
            "type" to "object",
            "properties" to mapOf("price" to Manifest.refSchema("c.Money"), "tax" to money),
        )
        val a = ManifestFragment(
            ":a",
            minimalFragment("shop", "shared.Address", mapOf("shared.Address" to addressRefA, "a.Money" to money)),
        )
        val b = ManifestFragment(
            ":b",
            minimalFragment("billing", "shared.Address", mapOf("shared.Address" to addressRefB, "b.Money" to money)),
        )
        val c = ManifestFragment(
            ":c",
            minimalFragment("orders", "shared.Address", mapOf("shared.Address" to addressPartial, "c.Money" to money)),
        )
        val mergedABC = ManifestMerger.merge(listOf(a, b, c))
        val mergedCBA = ManifestMerger.merge(listOf(c, b, a))
        mergedABC.assert().isEqualTo(mergedCBA)
        // Both :a and :b have 2 refs (> :c's 1 ref), and :a < :b wins deterministically.
        mergedABC.defs["shared.Address"].assert().isEqualTo(addressRefA)
        mergedABC.danglingSchemaRefs.assert().isEmpty()

        // Same source name and ref count keeps the first entry deterministically.
        val dup1 = ManifestFragment(
            ":same",
            Manifest(defs = mapOf("shared.Address" to addressRefA, "a.Money" to money)),
        )
        val dup2 = ManifestFragment(
            ":same",
            Manifest(defs = mapOf("shared.Address" to addressRefB, "b.Money" to money)),
        )
        SchemaEquivalence.mergeDefs(listOf(dup1, dup2)) { _, _, _ -> error("unexpected conflict") }["shared.Address"]
            .assert().isEqualTo(addressRefA)
    }

    @Test
    fun `merging fragments should still report a real difference between an inlined type and a reffed type`() {
        val otherMoney = mapOf(
            "type" to "object",
            "properties" to mapOf("amount" to mapOf("type" to "string")),
            "required" to listOf("amount"),
            CLASS_KEYWORD to "sample.Money",
        )
        val fragmentA = ManifestFragment(
            ":a",
            Manifests.fragment("shop", defs = mapOf("sample.Address" to addressInlined)),
        )
        val fragmentB = ManifestFragment(
            ":b",
            Manifests.fragment(
                "billing",
                defs = mapOf("sample.Address" to addressRef, "sample.Money" to otherMoney),
            ),
        )
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(listOf(fragmentA, fragmentB))
        }.conflicts.assert().containsExactly("schema sample.Address differs between :a and :b")
    }

    @Test
    fun `a key two modules give two classes should name both classes and what to do`() {
        val route = ServiceRouteManifest(
            name = "quote",
            route = RouteManifest("GET", "/shop/quote"),
            response = Manifest.refSchema("shop.Money"),
        )
        fun money(type: String) = mapOf("shop.Money" to mapOf("type" to "object", CLASS_KEYWORD to type))
        val domain = ManifestFragment(":domain", Manifests.fragment("shop", defs = money("a.Money")))
        val server = ManifestFragment(
            ":server",
            Manifest(contexts = listOf(ContextManifest("shop", routes = listOf(route))), defs = money("b.Money")),
        )
        assertThrows<ManifestConflictException> { ManifestMerger.merge(listOf(domain, server)) }
            .conflicts.assert().containsExactly(
                "schema shop.Money is a.Money in :domain and b.Money in :server, two classes of one name in a " +
                    "context: $SAME_NAME_ADVICE",
            )
        SAME_NAME_ADVICE.assert().contains("@Name")
    }

    private fun peerContract(
        context: String,
        aggregate: String,
        command: String,
        stateSchema: Map<String, Any?>,
        extraDefs: Map<String, Any?> = emptyMap(),
    ): Manifest = PeerContracts.contractOf(
        listOf(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        context,
                        aggregates = listOf(
                            AggregateManifest(
                                aggregate,
                                state = StateManifest(Manifest.schemaRef("sample.CartState")),
                                commands = listOf(
                                    CommandManifest(command, schema = Manifest.schemaRef("sample.$command")),
                                ),
                            ),
                        ),
                    ),
                ),
                defs = extraDefs + mapOf(
                    "sample.CartState" to stateSchema + (CLASS_KEYWORD to "sample.CartState"),
                    "sample.$command" to mapOf("type" to "object", CLASS_KEYWORD to "sample.$command"),
                ),
            ),
        ),
    )

    @Test
    fun `assembling peer contracts should accept inlined vs ref shared types and reject real differences`() {
        val shop = peerContract("shop", "cart", "CreateCart", addressInlined)
        val sales = peerContract("sales", "order", "CreateOrder", addressRef, mapOf("sample.Money" to money))
        val assembledAB = PeerContracts.assemble(
            ":api",
            listOf(ManifestFragment("a", shop), ManifestFragment("b", sales)),
            emptyMap(),
        ) { it.startsWith("sample.") }!!
        val assembledBA = PeerContracts.assemble(
            ":api",
            listOf(ManifestFragment("b", sales), ManifestFragment("a", shop)),
            emptyMap(),
        ) { it.startsWith("sample.") }!!
        assembledAB.assert().isEqualTo(assembledBA)
        assembledAB.defs["sample.CartState"].assert().isEqualTo(addressRef + (CLASS_KEYWORD to "sample.CartState"))
        assembledAB.defs["sample.Money"].assert().isEqualTo(money)
        assembledAB.danglingSchemaRefs.assert().isEmpty()

        val differentSales = sales.copyWith(
            defs = sales.defs + ("sample.Money" to mapOf("type" to "string")),
        )
        assertThrows<IllegalStateException> {
            PeerContracts.assemble(
                ":api",
                listOf(ManifestFragment("a", shop), ManifestFragment("b", differentSales)),
                emptyMap(),
            ) { it.startsWith("sample.") }
        }.message.assert().contains("schema sample.CartState of b differs from that of another contract of :api")
    }

    @Test
    fun `a description one module alone gives should merge, kept whichever module defines more`() {
        val described = addressInlined + ("description" to "Where it goes.")
        val described2 = addressRef + ("description" to "Where it goes.")
        val nested = mapOf("sample.Money" to money)
        fun merged(left: Map<String, Any?>, right: Map<String, Any?>): Any? {
            val a = ManifestFragment("a", minimalFragment("shop", "sample.Address", left))
            val b = ManifestFragment("b", minimalFragment("billing", "sample.Address", right))
            return ManifestMerger.merge(listOf(a, b)).defs["sample.Address"].also {
                ManifestMerger.merge(listOf(b, a)).defs["sample.Address"].assert().isEqualTo(it)
            }
        }
        merged(mapOf("sample.Address" to described), nested + ("sample.Address" to addressRef)).assert()
            .isEqualTo(described2)
        merged(mapOf("sample.Address" to addressInlined), nested + ("sample.Address" to described2)).assert()
            .isEqualTo(described2)
        merged(mapOf("sample.Address" to described), mapOf("sample.Address" to addressInlined)).assert()
            .isEqualTo(described)
        // Two that differ still do, and so does a title, which a class alone gives.
        assertThrows<ManifestConflictException> {
            merged(
                mapOf("sample.Address" to described),
                mapOf("sample.Address" to addressInlined + ("description" to "Where it comes from.")),
            )
        }.message.assert().contains("schema sample.Address differs between")
        SchemaEquivalence.equivalent(money, emptyMap(), money + ("title" to "Money"), emptyMap()).assert().isFalse()
    }

    @Test
    fun `nullable inlined objects should match nullable schema refs with or without sibling descriptions`() {
        val inlinedNullable = moneyWithWords + ("type" to listOf("object", "null")) + ("description" to "Fee")
        val refNullableFirst = mapOf(
            "anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("sample.Money")),
            "description" to "Fee",
        )
        val refNullableSecond = mapOf(
            "anyOf" to listOf(Manifest.refSchema("sample.Money"), mapOf("type" to "null")),
            "description" to "Fee",
        )
        val defs = mapOf("sample.Money" to moneyWithWords)
        SchemaEquivalence.equivalent(inlinedNullable, emptyMap(), refNullableFirst, defs).assert().isTrue()
        SchemaEquivalence.equivalent(inlinedNullable, emptyMap(), refNullableSecond, defs).assert().isTrue()
        // Plain nullable ref without siblings.
        val bareInlined = money + ("type" to listOf("object", "null"))
        val bareRef = mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("sample.Money")))
        SchemaEquivalence.equivalent(bareInlined, emptyMap(), bareRef, mapOf("sample.Money" to money)).assert().isTrue()
        // Non-null vs nullable must not match.
        SchemaEquivalence.equivalent(money, emptyMap(), bareRef, mapOf("sample.Money" to money)).assert().isFalse()
    }

    @Test
    fun `nullable enums, consts, unions, and non-foldable siblings should preserve exact semantics`() {
        val statusEnum = mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED"))
        val nullableEnumInlined = mapOf("anyOf" to listOf(mapOf("type" to "null"), statusEnum))
        val nullableEnumRef = mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("Status")))
        SchemaEquivalence.equivalent(
            nullableEnumInlined,
            emptyMap(),
            nullableEnumRef,
            mapOf("Status" to statusEnum),
        ).assert().isTrue()

        // Nullable const, anyOf, oneOf, untyped, non-map, 3-branch anyOf, non-null 2-branch anyOf.
        val constSchema = mapOf("type" to "string", "const" to "OK")
        val nullableConstRef = mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("Ok")))
        val nullableConstInline = mapOf("anyOf" to listOf(mapOf("type" to "null"), constSchema))
        SchemaEquivalence.equivalent(nullableConstInline, emptyMap(), nullableConstRef, mapOf("Ok" to constSchema))
            .assert().isTrue()

        val innerAnyOf = mapOf("type" to "object", "anyOf" to listOf(mapOf("required" to listOf("a"))))
        val innerOneOf = mapOf("type" to "object", "oneOf" to listOf(mapOf("required" to listOf("a"))))
        val untyped = mapOf("properties" to mapOf("a" to mapOf("type" to "string")))
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), innerAnyOf)),
            emptyMap(),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("A"))),
            mapOf("A" to innerAnyOf),
        ).assert().isTrue()
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), innerOneOf)),
            emptyMap(),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("O"))),
            mapOf("O" to innerOneOf),
        ).assert().isTrue()
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), untyped)),
            emptyMap(),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("U"))),
            mapOf("U" to untyped),
        ).assert().isTrue()
    }

    @Test
    fun `non-nullable anyOf forms and conflicting sibling bounds on nullable refs should stay wrapped`() {
        // Boolean alternative, 3-branch anyOf, and non-null 2-branch anyOf do not unwrap as nullable.
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), true)),
            emptyMap(),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), false)),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("type" to "string"), mapOf("type" to "integer"))),
            emptyMap(),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("S"), mapOf("type" to "integer"))),
            mapOf("S" to mapOf("type" to "string")),
        ).assert().isTrue()
        SchemaEquivalence.equivalent(
            mapOf("anyOf" to listOf(mapOf("type" to "string"), mapOf("type" to "integer"))),
            emptyMap(),
            mapOf("anyOf" to listOf(Manifest.refSchema("S"), mapOf("type" to "integer"))),
            mapOf("S" to mapOf("type" to "string")),
        ).assert().isTrue()
        // Conflicting sibling bound on a nullable ref produces allOf, so it stays wrapped instead of overwriting.
        val positiveInt = mapOf("type" to "integer", "minimum" to 0)
        val nullableBoundedRef = mapOf(
            "anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("Pos")),
            "minimum" to 10,
        )
        val nullableBoundedInline = mapOf(
            "anyOf" to listOf(mapOf("type" to "null"), positiveInt),
            "minimum" to 10,
        )
        SchemaEquivalence.equivalent(
            nullableBoundedInline,
            emptyMap(),
            nullableBoundedRef,
            mapOf("Pos" to positiveInt),
        ).assert().isTrue()
    }

    @Test
    fun `ref siblings should fold words, added or identical keywords and keep allOf for conflicting constraints`() {
        val defs = mapOf(
            "Money" to moneyWithWords,
            "Pos" to mapOf("type" to "integer", "minimum" to 0),
            "Alias" to Manifest.refSchema("Money"),
        )
        // Word overrides (title, description), new keyword (readOnly), and matching keyword (type).
        val refWithSiblings = mapOf(
            "\$ref" to Manifest.schemaRef("Alias"),
            "title" to "Fee",
            "description" to "Shipping fee",
            "readOnly" to true,
            "type" to "object",
        )
        val inlinedSiblings = moneyWithWords + mapOf(
            "title" to "Fee",
            "description" to "Shipping fee",
            "readOnly" to true,
        )
        SchemaEquivalence.equivalent(inlinedSiblings, emptyMap(), refWithSiblings, defs).assert().isTrue()

        // Conflicting constraint keyword stays as allOf.
        val refConflicting = mapOf("\$ref" to Manifest.schemaRef("Pos"), "minimum" to 10)
        val inlinedAllOf = mapOf("allOf" to listOf(mapOf("type" to "integer", "minimum" to 0), mapOf("minimum" to 10)))
        SchemaEquivalence.equivalent(inlinedAllOf, emptyMap(), refConflicting, defs).assert().isTrue()
        val wrongBound = mapOf("allOf" to listOf(mapOf("type" to "integer", "minimum" to 0), mapOf("minimum" to 20)))
        SchemaEquivalence.equivalent(wrongBound, emptyMap(), refConflicting, defs).assert().isFalse()
    }

    @Test
    fun `recursive schemas should compare coinductively without stack overflow`() {
        val nodeA = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "label" to mapOf("type" to "string"),
                "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("a.Node"))),
            ),
        )
        val nodeB = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "label" to mapOf("type" to "string"),
                "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("b.Node"))),
            ),
        )
        val unrolledB = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "label" to mapOf("type" to "string"),
                "next" to mapOf(
                    "type" to listOf("object", "null"),
                    "properties" to mapOf(
                        "label" to mapOf("type" to "string"),
                        "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("b.Node"))),
                    ),
                ),
            ),
        )
        val defsA = mapOf("a.Node" to nodeA)
        val defsB = mapOf("b.Node" to nodeB)
        SchemaEquivalence.equivalent(nodeA, defsA, nodeB, defsB).assert().isTrue()
        SchemaEquivalence.equivalent(nodeA, defsA, unrolledB, defsB).assert().isTrue()

        // Recursive schema with a real difference must still fail.
        val differentNodeB = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "label" to mapOf("type" to "integer"),
                "next" to mapOf("anyOf" to listOf(mapOf("type" to "null"), Manifest.refSchema("b.Node"))),
            ),
        )
        SchemaEquivalence.equivalent(nodeA, defsA, differentNodeB, mapOf("b.Node" to differentNodeB)).assert().isFalse()

        // Direct unguarded $ref cycle terminates cleanly.
        val directA = mapOf("a.Loop" to Manifest.refSchema("a.Loop"))
        val directB = mapOf("b.Loop" to Manifest.refSchema("b.Loop"))
        SchemaEquivalence.equivalent(directA["a.Loop"], directA, directB["b.Loop"], directB).assert().isFalse()
    }

    @Test
    fun `value-holding keywords, named maps, dangling refs, and structural mismatches should be handled safely`() {
        val defs = mapOf("Money" to money)
        // Value-holding keywords (default, const, x-wow-*) never dereference literal {"$ref": ...}.
        val literalDefault = mapOf("type" to "object", "default" to Manifest.refSchema("Money"))
        val expandedDefault = mapOf("type" to "object", "default" to money)
        SchemaEquivalence.equivalent(literalDefault, defs, expandedDefault, emptyMap()).assert().isFalse()
        SchemaEquivalence.equivalent(literalDefault, defs, literalDefault, emptyMap()).assert().isTrue()

        // Named schema maps dereference properties even when named "$ref" or "default".
        val namedRef = mapOf(
            "type" to "object",
            "properties" to mapOf("\$ref" to Manifest.refSchema("Money"), "default" to Manifest.refSchema("Money")),
        )
        val namedInlined = mapOf(
            "type" to "object",
            "properties" to mapOf("\$ref" to money, "default" to money),
        )
        SchemaEquivalence.equivalent(namedRef, defs, namedInlined, emptyMap()).assert().isTrue()

        // Single-subschema keywords (items, additionalProperties) and boolean schemas.
        val arrayRef = mapOf("type" to "array", "items" to Manifest.refSchema("Money"))
        val arrayInlined = mapOf("type" to "array", "items" to money)
        SchemaEquivalence.equivalent(arrayRef, defs, arrayInlined, emptyMap()).assert().isTrue()
        SchemaEquivalence.equivalent(
            mapOf("type" to "object", "additionalProperties" to false),
            emptyMap(),
            mapOf("type" to "object", "additionalProperties" to true),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("type" to "object", "additionalProperties" to false),
            emptyMap(),
            mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
            emptyMap(),
            mapOf("type" to "object", "additionalProperties" to false),
            emptyMap(),
        ).assert().isFalse()

        // Dangling $ref never matches an inline schema or a different dangling $ref.
        SchemaEquivalence.equivalent(Manifest.refSchema("Missing"), emptyMap(), money, emptyMap()).assert().isFalse()
        SchemaEquivalence.equivalent(
            Manifest.refSchema("Missing1"),
            emptyMap(),
            Manifest.refSchema("Missing2"),
            emptyMap(),
        ).assert().isFalse()
    }

    @Test
    fun `structural mismatches across maps, named maps, lists, and type values should return false`() {
        SchemaEquivalence.equivalent(true, emptyMap(), false, emptyMap()).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("type" to "string"),
            emptyMap(),
            mapOf("type" to "string", "minLength" to 1),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(mapOf("minLength" to 1), emptyMap(), mapOf("maxLength" to 1), emptyMap())
            .assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("properties" to mapOf("a" to mapOf("type" to "string"))),
            emptyMap(),
            mapOf("properties" to mapOf("a" to mapOf("type" to "string"), "b" to mapOf("type" to "string"))),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("properties" to mapOf("a" to mapOf("type" to "string"))),
            emptyMap(),
            mapOf("properties" to mapOf("b" to mapOf("type" to "string"))),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("properties" to "not-a-map"),
            emptyMap(),
            mapOf("properties" to mapOf("a" to mapOf("type" to "string"))),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("properties" to mapOf("a" to mapOf("type" to "string"))),
            emptyMap(),
            mapOf("properties" to "not-a-map"),
            emptyMap(),
        ).assert().isFalse()
    }

    @Test
    fun `list and type-value mismatches should return false`() {
        SchemaEquivalence.equivalent(
            mapOf("allOf" to listOf(mapOf("type" to "string"))),
            emptyMap(),
            mapOf("allOf" to listOf(mapOf("type" to "string"), mapOf("minLength" to 1))),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("allOf" to "not-a-list"),
            emptyMap(),
            mapOf("allOf" to listOf(mapOf("type" to "string"))),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("allOf" to listOf(mapOf("type" to "string"))),
            emptyMap(),
            mapOf("allOf" to "not-a-list"),
            emptyMap(),
        ).assert().isFalse()
        // Non-string/empty type arrays fall back to raw equality.
        SchemaEquivalence.equivalent(
            mapOf("type" to listOf("string")),
            emptyMap(),
            mapOf("type" to emptyList<String>()),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("type" to listOf(123)),
            emptyMap(),
            mapOf("type" to "string"),
            emptyMap(),
        ).assert().isFalse()
        SchemaEquivalence.equivalent(
            mapOf("type" to "string"),
            emptyMap(),
            mapOf("type" to 123),
            emptyMap(),
        ).assert().isFalse()
    }
}
