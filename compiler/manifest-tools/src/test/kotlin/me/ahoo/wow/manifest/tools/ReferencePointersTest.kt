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
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test

/**
 * A command or an event a Manifest refers to is named by its wire name where the writer can name it, else by the
 * schema reference of its class, whose schema the document keeps (#7294): no reference of a completed fragment, a
 * context's contract or a service's Manifest dangles, `schedules` and the events a subscription takes by type
 * included.
 */
class ReferencePointersTest {
    data class OrderState(val id: String)
    data class PlaceOrder(val id: String)
    data class OrderPlaced(val id: String)

    /** A peer's event the saga takes by type. */
    data class StockReserved(val id: String)

    /** A peer's command the saga derives and calls, and whose receipts it takes. */
    data class ReserveStock(val id: String)

    /** A peer's command only the saga schedules. */
    data class ExpireReservation(val id: String)

    /** A peer's command only the aggregate schedules. */
    data class RecountStock(val id: String)

    private fun ref(type: Class<*>) = Manifest.schemaRef(type.name)

    private val fragment = Manifest(
        contexts = listOf(
            ContextManifest(
                "ordering",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(ref(OrderState::class.java)),
                        commands = listOf(CommandManifest("PlaceOrder", schema = ref(PlaceOrder::class.java))),
                        events = listOf(EventManifest("OrderPlaced", schema = ref(OrderPlaced::class.java))),
                        schedules = listOf(ref(RecountStock::class.java)),
                    ),
                ),
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "StockSaga.onReserved",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(
                            events = listOf("StockReserved"),
                            eventSchemas = listOf(ref(StockReserved::class.java)),
                        ),
                        function = FunctionManifest(FunctionKind.SAGA, "ordering", "StockSaga", "onReserved"),
                        derives = listOf(ref(ReserveStock::class.java)),
                        calls = listOf(ref(ReserveStock::class.java)),
                        committed = listOf(ref(ReserveStock::class.java)),
                        schedules = listOf(ref(ExpireReservation::class.java)),
                    ),
                ),
            ),
        ),
    )

    private val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    /** The inventory's contract, which decides [ReserveStock] and lists [StockReserved], and [more] commands. */
    private fun inventory(vararg more: Class<*>): Manifest {
        val commands = listOf(ReserveStock::class.java) + more
        return Manifest(
            contexts = listOf(
                ContextManifest(
                    "inventory",
                    aggregates = listOf(
                        AggregateManifest(
                            "stock",
                            state = StateManifest(Manifest.schemaRef("inventory.stock")),
                            commands = commands.map {
                                CommandManifest(
                                    it.simpleName,
                                    schema = Manifest.schemaRef("inventory.stock.${it.simpleName}")
                                )
                            },
                            events = listOf(
                                EventManifest(
                                    "StockReserved",
                                    schema = Manifest.schemaRef("inventory.stock.StockReserved")
                                )
                            ),
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                put("inventory.stock", mapOf("type" to "object", CLASS_KEYWORD to "inventory.StockState"))
                commands.forEach {
                    put(
                        "inventory.stock.${it.simpleName}",
                        mapOf("type" to "object", CLASS_KEYWORD to it.name)
                    )
                }
                put(
                    "inventory.stock.StockReserved",
                    mapOf("type" to "object", CLASS_KEYWORD to StockReserved::class.java.name)
                )
            },
        )
    }

    private fun assembled(contract: Manifest): Manifest = ManifestAssembly.assemble(
        listOf(ManifestFragment("ordering.json", completed)),
        ServiceInfo("ordering-service"),
        listOf(contract),
        emptyMap(),
    ) { null }

    /** The schema references [manifest] holds, anywhere, whose schema its `$defs` does not keep. */
    private fun dangling(manifest: Manifest): List<String> {
        val references = mutableListOf<String>()
        fun visit(node: Any?) {
            when (node) {
                is Map<*, *> -> node.values.forEach(::visit)
                is List<*> -> node.forEach(::visit)
                is String -> if (Manifest.isSchemaRef(node)) references += node
            }
        }
        visit(ManifestTree.write(manifest))
        return references.distinct().filterNot { Manifest.schemaKey(it) in manifest.defs }
    }

    @Test
    fun `a completed fragment and the context's contract should keep the schema of every class they refer to`() {
        dangling(completed).assert().isEmpty()
        completed.defs.keys.assert().contains(
            "$KEY.StockReserved",
            "$KEY.ReserveStock",
            "$KEY.ExpireReservation",
            "$KEY.RecountStock",
        )
        // Without peer contracts at hand, undecided peer references stay by class with their schemas so none dangle.
        val contractWithoutPeers = PeerContracts.contractOf(listOf(completed))
        dangling(contractWithoutPeers).assert().isEmpty()
        val sagaWithoutPeers = contractWithoutPeers.contexts.single().subscriptions.single()
        sagaWithoutPeers.derives.assert().containsExactly(Manifest.schemaRef("$KEY.ReserveStock"))
        sagaWithoutPeers.source.eventSchemas.assert().containsExactly(Manifest.schemaRef("$KEY.StockReserved"))

        // With peer contracts available, peer command references resolve to wire names and drop their redundant schemas (#9260).
        val contractWithPeers = PeerContracts.contractOf(listOf(completed), peers = listOf(inventory()))
        dangling(contractWithPeers).assert().isEmpty()
        val sagaWithPeers = contractWithPeers.contexts.single().subscriptions.single()
        sagaWithPeers.derives.assert().containsExactly("inventory.stock.ReserveStock")
        sagaWithPeers.calls.assert().containsExactly("inventory.stock.ReserveStock")
        sagaWithPeers.committed.assert().containsExactly("inventory.stock.ReserveStock")
        sagaWithPeers.source.eventSchemas.assert().containsExactly(Manifest.schemaRef("$KEY.StockReserved"))
        contractWithPeers.defs.keys.assert()
            .contains("$KEY.StockReserved")
            .doesNotContain("$KEY.ReserveStock")
    }

    @Test
    fun `a service's Manifest should name what a contract decides and keep the schema of every class it cannot name`() {
        val service = assembled(inventory())
        dangling(service).assert().isEmpty()
        val saga = service.contexts.single().subscriptions.single()
        saga.derives.assert().containsExactly("inventory.stock.ReserveStock")
        saga.source.context.assert().isEqualTo("inventory")
        saga.source.eventSchemas.assert().isEmpty()
        // No contract decides them: they stay the references of their classes, with their schemas.
        saga.schedules.assert().containsExactly(Manifest.schemaRef("$KEY.ExpireReservation"))
        service.contexts.single().aggregates.single().schedules.assert()
            .containsExactly(Manifest.schemaRef("$KEY.RecountStock"))
        service.defs.keys.assert()
            .contains("$KEY.ExpireReservation", "$KEY.RecountStock")
            // The peer's own schemas are its contract's to publish.
            .doesNotContain("$KEY.ReserveStock", "$KEY.StockReserved")
    }

    @Test
    fun `a scheduled command a contract decides should be named, a subscription's and an aggregate's alike`() {
        val service = assembled(inventory(ExpireReservation::class.java, RecountStock::class.java))
        dangling(service).assert().isEmpty()
        service.contexts.single().subscriptions.single().schedules.assert()
            .containsExactly("inventory.stock.ExpireReservation")
        service.contexts.single().aggregates.single().schedules.assert().containsExactly("inventory.stock.RecountStock")
        service.defs.keys.assert().doesNotContain("$KEY.ExpireReservation", "$KEY.RecountStock")
    }

    private companion object {
        /** What precedes a class of this file in its key. */
        const val KEY = "ordering.ReferencePointersTest"
    }
}
