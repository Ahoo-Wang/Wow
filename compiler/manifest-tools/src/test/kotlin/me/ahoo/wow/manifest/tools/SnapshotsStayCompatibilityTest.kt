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
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A state gains a field while its state revision stays: the stored snapshots stay without it, and a query on it leaves
 * out those whose aggregates commit no more. The check says so of a field that is never null; a nullable one that is
 * absent reads as null (#10332).
 */
class SnapshotsStayCompatibilityTest {
    private val nullable = mapOf("type" to listOf("string", "null"))
    private val money = mapOf("\$ref" to "#/\$defs/shop.Money")

    /** A state that holds money in a value, a list, a map and one of two alternatives. */
    private fun service(state: Pair<String, Any?>? = null, held: Pair<String, Any?>? = null): Manifest {
        val fields = listOfNotNull(
            "total" to money,
            "parts" to mapOf("type" to "array", "items" to money),
            "byName" to mapOf("type" to "object", "additionalProperties" to money),
            "paid" to mapOf("anyOf" to listOf(money, STRING)),
            state,
        )
        return BASELINE
            .def("shop.CartState", schema(*fields.toTypedArray()))
            .def("shop.Money", schema(*listOfNotNull("amount" to INTEGER, held).toTypedArray()))
    }

    private fun Manifest.snapshots(enabled: Boolean = true, revision: Int = 1): Manifest =
        cart { it.copyWith(snapshot = SnapshotManifest(enabled, revision)) }

    private fun changesOfState(baseline: Manifest, current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).changes
            .filter { it.path.startsWith("$CART.state") }.map { it.toString() }

    private fun stays(path: String, revision: Int = 2): String =
        "ADDITIVE $CART.state.$path: optional field added: stored snapshots stay without it until their aggregates " +
            "commit again, and a query on it leaves those aggregates out; to have the snapshots written again, raise " +
            "@AggregateRoot(stateRevision = $revision)"

    private fun plain(path: String): String = "ADDITIVE $CART.state.$path: optional field added"

    @TestFactory
    fun `a field added to a state that is never null names the state revision to write`(): List<DynamicTest> {
        val urgent = mapOf("type" to "boolean")
        val computed = mapOf("type" to "integer", "readOnly" to true)
        val before = service()
        return listOf(
            Triple("a field", before to service("urgent" to urgent), listOf(stays("urgent"))),
            Triple("a computed one", before to service("count" to computed), listOf(stays("count"))),
            Triple("a value", before to service("fee" to money), listOf(stays("fee"))),
            Triple(
                "in a value type, wherever the state holds it",
                before to service(held = "currency" to STRING),
                listOf("total", "parts[]", "byName{}", "paid.anyOf[0]").map { stays("$it.currency") },
            ),
            Triple("a nullable field", before to service("note" to nullable), listOf(plain("note"))),
            Triple(
                "a nullable computed one",
                before to service("note" to nullable + ("readOnly" to true)),
                listOf(plain("note")),
            ),
            Triple(
                "at a later state revision",
                before.snapshots(revision = 4) to service("urgent" to urgent).snapshots(revision = 4),
                listOf(stays("urgent", revision = 5)),
            ),
            Triple(
                "with the state revision raised",
                before to service("urgent" to urgent).snapshots(revision = 2),
                listOf(plain("urgent")),
            ),
            Triple(
                "with no snapshots",
                before.snapshots(enabled = false) to service("urgent" to urgent).snapshots(enabled = false),
                listOf(plain("urgent")),
            ),
            Triple(
                "with snapshots from now on",
                before.snapshots(enabled = false) to service("urgent" to urgent),
                listOf(plain("urgent")),
            ),
        ).map { (name, sides, expected) ->
            dynamicTest(name) {
                changesOfState(sides.first, sides.second).assert().containsExactlyInAnyOrderElementsOf(expected)
            }
        }
    }

    @Test
    fun `an event's field that is never null says nothing of snapshots`() {
        val event = schema("productId" to STRING, "quantity" to INTEGER, required = listOf("productId"))
        ManifestCompatibility.compare(BASELINE, BASELINE.def("shop.ItemAdded", event)).changes.map { it.toString() }
            .assert().containsExactly("ADDITIVE $CART.events[ItemAdded].schema.quantity: optional field added")
    }

    @Test
    fun `recording such a field as the baseline warns of it`(@TempDir directory: File) {
        val baseline = File(directory, "manifest/baseline.json")
        val current = File(directory, "build/manifest.json")
        val warnings = mutableListOf<String>()
        fun record(manifest: Manifest) {
            ManifestJson.write(manifest, current)
            val report = File(directory, "build/baseline.txt")
            ManifestTools.recordBaseline(current, baseline, false, report, "shop-server", warn = { warnings += it })
        }
        record(service())
        record(service("note" to nullable))
        warnings.assert().isEmpty()
        val withUrgent = schema(
            "note" to nullable,
            "urgent" to mapOf("type" to "boolean"),
            *listOf("total", "parts", "byName", "paid").map { it to held(it) }.toTypedArray(),
        )
        record(service().def("shop.CartState", withUrgent))
        warnings.assert().containsExactly(stays("urgent").removePrefix("ADDITIVE "))
    }

    private fun held(name: String): Any? =
        ((service().defs.getValue("shop.CartState") as Map<*, *>)["properties"] as Map<*, *>)[name]
}
