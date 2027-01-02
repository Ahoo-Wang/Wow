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
import me.ahoo.wow.api.problem.RetryAdvice
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * What a reader does with what it would leave out is its caller's to say: a peer's Manifest logs it
 * ([ManifestTree.ReadMode.Lenient]), one never newer than its reader refuses it ([ManifestTree.ReadMode.Strict]); the
 * format gate takes a whole number only; and a name that is an entry's identity, a context's or an aggregate's in its
 * context, is listed once.
 */
class ManifestReaderTest {
    private val manifest = Manifests.fragment()

    /** The tree of [manifest] with every command's `creation` replaced by [creation]. */
    private fun withCreation(creation: String): Map<*, *> = ManifestTree.write(manifest).let { tree ->
        val contexts = (tree["contexts"] as List<*>).map { context ->
            val map = context as Map<*, *>
            map + (
                "aggregates" to (map["aggregates"] as List<*>).map { aggregate ->
                    val fields = aggregate as Map<*, *>
                    fields + ("commands" to (fields["commands"] as List<*>).map { (it as Map<*, *>) + ("creation" to creation) })
                }
                )
        }
        tree + ("contexts" to contexts)
    }

    @Test
    fun `a Manifest never newer than its reader refuses what a lenient read would leave out, naming it`() {
        val refused = assertThrows<IllegalArgumentException> {
            ManifestTree.read(withCreation("sometimes"), ManifestTree.ReadMode.Strict)
        }
        refused.message.assert().contains("creation: sometimes is unknown to this reader").contains("refused")
        // A peer's Manifest, read leniently, leaves the commands out and is told.
        val warnings = mutableListOf<String>()
        ManifestTree.read(withCreation("sometimes"), ManifestTree.ReadMode.Lenient { warnings += it })
            .contexts.single().aggregates.flatMap { it.commands }.assert().isEmpty()
        warnings.assert().anyMatch { it.contains("is left out") }
    }

    @Test
    fun `strict and lenient read modes control forward-compatible x-wow schema extensions explicitly`() {
        val tree = ManifestTree.write(manifest) + (
            "\$defs" to (manifest.defs + ("shop.Extra" to mapOf("type" to "object", "x-wow-future" to true)))
            )
        assertThrows<IllegalArgumentException> { ManifestTree.read(tree) }.message.assert()
            .contains("The Manifest holds schemas outside Wow's schema dialect")
            .contains("x-wow-future")

        val warnings = mutableListOf<String>()
        ManifestTree.read(tree, ManifestTree.ReadMode.Lenient { warnings += it })
            .defs.assert().containsKey("shop.Extra")
        warnings.assert().anyMatch { it.contains("x-wow-future") }
    }

    @Test
    fun `a format that is not a whole number an Int holds is refused, not truncated`() {
        listOf(1.5, 4_294_967_297L).forEach { format ->
            assertThrows<IllegalArgumentException> {
                ManifestTree.read(ManifestTree.write(manifest) + ("format" to format))
            }.message.assert().contains("format is not a whole number an Int holds: $format")
        }
        // A whole number written as a decimal is the format.
        ManifestTree.read(
            ManifestTree.write(manifest) + ("format" to 1.0),
        ).assert().isEqualTo(manifest)
    }

    private val full = ErrorManifest("shop.cart.full", 409)
    private val busy = ErrorManifest("shop.cart.busy", 503, retry = RetryAdvice.SAME_REQUEST, retryAfter = 1)
    private val contended = ErrorManifest("wow.command.contended", 409, retry = RetryAdvice.NEW_REQUEST, retryAfter = 1)
    private val tables = Manifest(
        contexts = listOf(ContextManifest("shop", errors = listOf(full, busy))),
        errors = listOf(contended, ErrorManifest("wow.command.invalid", 400)),
    )

    /** The tree of [tables] with the `retry` of the entries of [codes] replaced by [retry], in both tables. */
    private fun withRetry(retry: String, vararg codes: String): Map<*, *> {
        fun entries(errors: Any?) = (errors as List<*>).map { error ->
            (error as Map<*, *>).let { if (it["code"] in codes) it + ("retry" to retry) else it }
        }
        val tree = ManifestTree.write(tables)
        val contexts = (tree["contexts"] as List<*>).map { context ->
            (context as Map<*, *>).let { it + ("errors" to entries(it["errors"])) }
        }
        return tree + ("contexts" to contexts) + ("errors" to entries(tree["errors"]))
    }

    @Test
    fun `an error entry of a retry the reader does not know is left out and told, in both tables`() {
        // A newer writer's advice, "retry elsewhere" say, is not "never retry": the reader does not guess it (#7260).
        val warnings = mutableListOf<String>()
        val read = ManifestTree.read(
            withRetry("elsewhere", busy.code, contended.code),
            ManifestTree.ReadMode.Lenient { warnings += it },
        )
        read.contexts.single().errors.assert().containsExactly(full)
        read.errors.map { it.code }.assert().containsExactly("wow.command.invalid")
        warnings.assert().containsExactly(
            "manifest.contexts[0].errors[1].retry: elsewhere is unknown to this reader.",
            "manifest.contexts[0].errors[1] (shop.cart.busy) is left out: a value of it is unknown to this reader.",
            "manifest.errors[0].retry: elsewhere is unknown to this reader.",
            "manifest.errors[0] (wow.command.contended) is left out: a value of it is unknown to this reader.",
        )
        // The advice it knows, written or left out for none, is read as before, and nothing is told.
        ManifestTree.read(ManifestTree.write(tables)).assert().isEqualTo(tables)
        ManifestTree.read(withRetry("none", full.code)).assert().isEqualTo(tables)
        // A Retry-After beside no retry is not read, as before.
        val stray = ManifestTree.write(tables).let { tree ->
            tree + ("errors" to (tree["errors"] as List<*>).map { (it as Map<*, *>) - "retry" })
        }
        ManifestTree.read(stray).errors.map { it.retryAfter }.assert().containsOnlyNulls()
    }

    @Test
    fun `a Manifest never newer than its reader is refused for a retry the reader does not know`() {
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(withRetry("elsewhere", busy.code))
        }.message.assert().contains("manifest.contexts[0].errors[1].retry: elsewhere is unknown to this reader")
            .contains("refused")
    }

    /** The tree of a Manifest of [contexts], each a context's name and the names of its aggregates. */
    private fun treeOf(vararg contexts: Pair<String, List<String>>): Map<*, *> = ManifestTree.write(
        Manifest(
            contexts = contexts.map { (name, aggregates) ->
                ContextManifest(name, aggregates = aggregates.map { Manifests.cart(name, it) })
            },
        ),
    )

    @Test
    fun `a context listed twice is refused, naming both places, whoever reads it`() {
        val tree = treeOf("shop" to listOf("cart"), "sales" to listOf("cart"), "shop" to listOf("order"))
        listOf(ManifestTree.ReadMode.Strict, ManifestTree.ReadMode.Lenient {}).forEach { mode ->
            assertThrows<IllegalArgumentException> { ManifestTree.read(tree, mode) }.message.assert().isEqualTo(
                "manifest.contexts[2].name: the context shop is listed twice, first at manifest.contexts[0].",
            )
        }
    }

    @Test
    fun `an aggregate listed twice in a context is refused, though a reader would leave one of the two out`() {
        // The merge refused it only for a fragment it merged; a peer's contract, a baseline or a served Manifest it never
        // saw. It is refused before anything is left out, so a lenient read refuses it too (#7295).
        val tree = treeOf("shop" to listOf("cart", "order", "cart")).let { tree ->
            val context = (tree["contexts"] as List<*>).single() as Map<*, *>
            val aggregates = (context["aggregates"] as List<*>).mapIndexed { index, aggregate ->
                if (index == 2) (aggregate as Map<*, *>) + ("ownership" to "nobody") else aggregate
            }
            tree + ("contexts" to listOf(context + ("aggregates" to aggregates)))
        }
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(tree, ManifestTree.ReadMode.Lenient {})
        }.message.assert().isEqualTo(
            "manifest.contexts[0].aggregates[2].name: the aggregate shop.cart is listed twice (sample.CartState), " +
                "first at manifest.contexts[0].aggregates[0] (sample.CartState).",
        )
    }

    @Test
    fun `an aggregate listed twice names both conflicting state classes when x-wow-class is in defs`() {
        val tree = mapOf(
            "format" to Manifest.FORMAT,
            "contexts" to listOf(
                mapOf(
                    "name" to "shop",
                    "aggregates" to listOf(
                        mapOf("name" to "cart", "state" to mapOf("schema" to "#/\$defs/shop.cart.First")),
                        mapOf("name" to "cart", "state" to mapOf("schema" to "#/\$defs/shop.cart.Second")),
                    ),
                ),
            ),
            "\$defs" to mapOf(
                "shop.cart.First" to mapOf("type" to "object", "x-wow-class" to "com.example.shop.FirstCartState"),
                "shop.cart.Second" to mapOf("type" to "object", "x-wow-class" to "com.example.shop.SecondCartState"),
            ),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(tree) }.message.assert()
            .isEqualTo(
                "manifest.contexts[0].aggregates[1].name: the aggregate shop.cart is listed twice " +
                    "(com.example.shop.SecondCartState), first at manifest.contexts[0].aggregates[0] " +
                    "(com.example.shop.FirstCartState).",
            )
    }

    @Test
    fun `an aggregate listed twice falls back cleanly when state schema is absent or not a defs ref`() {
        val noState = mapOf(
            "format" to Manifest.FORMAT,
            "contexts" to listOf(
                mapOf(
                    "name" to "shop",
                    "aggregates" to listOf(
                        mapOf("name" to "cart"),
                        mapOf("name" to "cart", "state" to mapOf("schema" to "raw.Cart")),
                    ),
                ),
            ),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(noState) }.message.assert()
            .isEqualTo(
                "manifest.contexts[0].aggregates[1].name: the aggregate shop.cart is listed twice (raw.Cart), " +
                    "first at manifest.contexts[0].aggregates[0].",
            )

        val missingSchema = mapOf(
            "format" to Manifest.FORMAT,
            "contexts" to listOf(
                mapOf(
                    "name" to "shop",
                    "aggregates" to listOf(
                        mapOf("name" to "cart", "state" to emptyMap<String, Any>()),
                        mapOf("name" to "cart", "state" to emptyMap<String, Any>()),
                    ),
                ),
            ),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(missingSchema) }
            .message.assert()
            .isEqualTo(
                "manifest.contexts[0].aggregates[1].name: the aggregate shop.cart is listed twice, " +
                    "first at manifest.contexts[0].aggregates[0].",
            )
    }

    @Test
    fun `one aggregate name in two contexts is two aggregates`() {
        val tree = treeOf("shop" to listOf("cart"), "sales" to listOf("cart"))
        ManifestTree.read(tree).contexts
            .flatMap { context -> context.aggregates.map { "${context.name}.${it.name}" } }
            .assert().containsExactly("shop.cart", "sales.cart")
    }

    @Test
    fun `aggregate access and snapshot refusals during ManifestTree read include JSON paths (#9824)`() {
        val badAccess = ManifestTree.write(manifest).withAggregateField(
            "access",
            listOf(mapOf("name" to "owner", "type" to "string")),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(badAccess) }
            .message.assert().startsWith("manifest.contexts[0].aggregates[0].access[0].name: ")

        val duplicateAccess = ManifestTree.write(manifest).withAggregateField(
            "access",
            listOf(
                mapOf("name" to "region", "type" to "string"),
                mapOf("name" to "Region", "type" to "string"),
            ),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(duplicateAccess) }
            .message.assert().startsWith("manifest.contexts[0].aggregates[0].access[1].name: ")

        val badSnapshot = ManifestTree.write(manifest).withAggregateField(
            "snapshot",
            mapOf("enabled" to true, "stateRevision" to 0),
        )
        assertThrows<IllegalArgumentException> { ManifestTree.read(badSnapshot) }
            .message.assert().startsWith("manifest.contexts[0].aggregates[0].snapshot.stateRevision: ")
    }

    @Test
    fun `error retryAfter and route parameter refusals during ManifestTree read include JSON paths (#9824)`() {
        val badRetryAfterZero = ManifestTree.write(tables).let { tree ->
            val errors = (tree["errors"] as List<*>).mapIndexed { i, entry ->
                if (i == 0) (entry as Map<*, *>) + ("retryAfter" to 0) else entry
            }
            tree + ("errors" to errors)
        }
        assertThrows<IllegalArgumentException> { ManifestTree.read(badRetryAfterZero) }
            .message.assert().startsWith("manifest.errors[0].retryAfter: ")

        val badRetryAfterOnNone = ManifestTree.write(tables).let { tree ->
            val errors = (tree["errors"] as List<*>).mapIndexed { i, entry ->
                if (i == 0) (entry as Map<*, *>) + ("retry" to "none") + ("retryAfter" to 5) else entry
            }
            tree + ("errors" to errors)
        }
        assertThrows<IllegalArgumentException> { ManifestTree.read(badRetryAfterOnNone) }
            .message.assert().startsWith("manifest.errors[0].retryAfter: ")

        val badPathParam = ManifestTree.write(manifest).let { tree ->
            val context = (tree["contexts"] as List<*>).single() as Map<*, *>
            val route = mapOf(
                "name" to "getCart",
                "route" to mapOf("method" to "GET", "path" to "/carts/{id}"),
                "parameters" to listOf(
                    mapOf(
                        "name" to "id",
                        "in" to "path",
                        "schema" to mapOf("type" to "string"),
                        "required" to false,
                    ),
                ),
            )
            tree + ("contexts" to listOf(context + ("routes" to listOf(route))))
        }
        assertThrows<IllegalArgumentException> { ManifestTree.read(badPathParam) }
            .message.assert().startsWith("manifest.contexts[0].routes[0].parameters[0].required: ")
    }

    private fun Map<String, Any?>.withAggregateField(field: String, value: Any?): Map<String, Any?> {
        val context = (this["contexts"] as List<*>).single() as Map<*, *>
        val aggregate = (context["aggregates"] as List<*>).single() as Map<*, *>
        return this + ("contexts" to listOf(context + ("aggregates" to listOf(aggregate + (field to value)))))
    }
}
