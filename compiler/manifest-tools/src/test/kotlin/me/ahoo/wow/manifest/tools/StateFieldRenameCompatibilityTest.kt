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
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CART
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.cart
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.SchemaCompatibility
import org.junit.jupiter.api.Test

/**
 * A state field renamed with its old query path kept by `@QueryAlias` (`x-wow-alias`): the stored and published JSON
 * carries the new name, so the rename breaks whoever reads the state; the alias keeps queries by the old path, no more.
 */
class StateFieldRenameCompatibilityTest {
    private val named = BASELINE.def("shop.CartState", schema("name" to STRING))
    private val titled =
        BASELINE.def("shop.CartState", schema("title" to STRING + ("x-wow-alias" to listOf("state.name"))))
    private val renamed =
        "field renamed to title (its query alias keeps queries by state.name, not the name the JSON carries)"
    private val snapshotsKeepName =
        "stored snapshots keep the old name until their aggregates commit again or are loaded past the cache, and a " +
            "query by either name takes the field as null there: one by its value misses them; write " +
            "@AggregateRoot(stateRevision = 2) to have them written again"

    private fun changes(baseline: Manifest, current: Manifest) =
        ManifestCompatibility.compare(baseline, current).changes.map { it.toString() }

    private fun schemaChanges(old: Any?, new: Any?, queryRoot: Boolean = true): List<String> =
        SchemaCompatibility(mapOf("t" to old), mapOf("t" to new))
            .compare("s", "#/\$defs/t", "#/\$defs/t", queryRoot)
            .map { it.toString() }

    private fun Manifest.withoutQueriesOrStream() = cart { it.copyWith(queries = emptyList()) }
        .context { it.copyWith(published = emptyList()) }

    @Test
    fun `a state field renamed with its old query path as an alias should break`() {
        val old = schema("name" to STRING, required = listOf("name"))
        val new = schema("title" to STRING + ("x-wow-alias" to listOf("state.name")))
        schemaChanges(old, new).assert().containsExactlyInAnyOrder(
            "BREAKING s.name: $renamed",
            "ADDITIVE s.title: field made optional",
            "ADDITIVE s.title: query alias state.name added",
        )
    }

    @Test
    fun `a nested state field renamed should break by its full query path`() {
        val old = schema("address" to schema("city" to STRING))
        val new = schema(
            "address" to schema(
                "town" to STRING + ("x-wow-alias" to listOf("state.address.city")),
                required = listOf("town"),
            ),
        )
        schemaChanges(old, new).assert().containsExactlyInAnyOrder(
            "BREAKING s.address.city: field renamed to town (its query alias keeps queries by state.address.city, " +
                "not the name the JSON carries)",
            "BREAKING s.address.town: field made required",
            "ADDITIVE s.address.town: query alias state.address.city added",
        )
    }

    @Test
    fun `an alias outside a state should not keep a removed field`() {
        val new = schema("title" to STRING + ("x-wow-alias" to listOf("state.name")))
        schemaChanges(schema("name" to STRING), new, queryRoot = false).assert().containsExactlyInAnyOrder(
            "BREAKING s.name: field removed",
            "ADDITIVE s.title: optional field added",
        )
    }

    @Test
    fun `a renamed state field should break the state's readers, whatever its revision`() {
        changes(named, titled).assert().containsExactlyInAnyOrder(
            "BREAKING $CART.state.name: $renamed: $snapshotsKeepName; the change stays breaking, as the state read's " +
                "clients and the snapshot query's clients and the subscribers of its published stream read the state",
            "ADDITIVE $CART.state.title: query alias state.name added",
        )
        changes(named, titled.cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 2)) }).assert()
            .containsExactlyInAnyOrder(
                "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 2",
                "BREAKING $CART.state.name: $renamed: snapshots are rebuilt at state revision 2, but the state read's " +
                    "clients and the snapshot query's clients and the subscribers of its published stream read the state",
                "ADDITIVE $CART.state.title: query alias state.name added",
            )
    }

    @Test
    fun `a renamed state field of an aggregate with no query model or stream should break the state read's clients`() {
        changes(named.withoutQueriesOrStream(), titled.withoutQueriesOrStream()).assert().containsExactlyInAnyOrder(
            "BREAKING $CART.state.name: $renamed: $snapshotsKeepName; the change stays breaking, as the state read's " +
                "clients read the state",
            "ADDITIVE $CART.state.title: query alias state.name added",
        )
        changes(
            named.withoutQueriesOrStream(),
            titled.withoutQueriesOrStream().cart { it.copyWith(snapshot = SnapshotManifest(stateRevision = 2)) },
        ).assert().containsExactlyInAnyOrder(
            "ADDITIVE $CART.snapshot.stateRevision: state revision raised from 1 to 2",
            "BREAKING $CART.state.name: $renamed: snapshots are rebuilt at state revision 2, but the state read's " +
                "clients read the state",
            "ADDITIVE $CART.state.title: query alias state.name added",
        )
    }

    @Test
    fun `a renamed state field of an aggregate with snapshots off should name the readers alone`() {
        val noSnapshots = SnapshotManifest(enabled = false)
        changes(
            named.cart { it.copyWith(snapshot = noSnapshots) },
            titled.cart { it.copyWith(snapshot = noSnapshots) },
        ).assert().containsExactlyInAnyOrder(
            "BREAKING $CART.state.name: $renamed: the state read's clients and the snapshot query's clients and the " +
                "subscribers of its published stream read the state, which a new state revision does not change",
            "ADDITIVE $CART.state.title: query alias state.name added",
        )
    }

    @Test
    fun `an alias added to a field that keeps its name should be additive`() {
        val aliased =
            BASELINE.def("shop.CartState", schema("name" to STRING + ("x-wow-alias" to listOf("state.label"))))
        changes(named, aliased).assert()
            .containsExactly("ADDITIVE $CART.state.name: query alias state.label added")
    }
}
