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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.CartItem
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/** What a snapshot run says of the snapshots it computed without a field of their events. */
internal class IncompleteSnapshotsTest : MigrateDataFixtures() {
    private val cart = NineXAggregate("example-service", "cart")
    private val cartType = NineXExample.cartModel.type
    private val incomplete = IncompleteSnapshots()

    private fun without(vararg fields: String) =
        SnapshotWriter.Written(saved = true, pending = true, stamp = null, leftOut = fields.toSet())

    private fun warning(): String? = incomplete.warning(cart, cartType)

    @Test
    fun `complete snapshots and failed instances are not warned of`() {
        incomplete.add(listOf(null, SnapshotWriter.Written(saved = true, pending = false, stamp = null)))

        incomplete.count.assert().isEqualTo(0)
        warning().assert().isNull()
    }

    @Test
    fun `the warning counts the incomplete snapshots of every page and names each field once, sorted`() {
        incomplete.add(listOf(without("E:C.b", "E:C.a"), null, without()))
        incomplete.add(listOf(without("E:C.b")))

        incomplete.count.assert().isEqualTo(2)
        warning().assert().isEqualTo(
            "WARNING example-service.cart: 2 V10 snapshots of example.cart are incomplete, as no class of the V10 " +
                "model reads these fields of their events: E:C.a, E:C.b. The snapshot table stays rebuilding: true " +
                "(Wow-Freshness: rebuilding) until each field is read by a property or named in " +
                "@JsonIgnoreProperties on its class.",
        )
        incomplete.warning(cart, cartType, hasAccess = true).assert().isEqualTo(
            "WARNING example-service.cart: 2 V10 snapshots of example.cart are incomplete, as no class of the V10 " +
                "model reads these fields of their events: E:C.a, E:C.b. The snapshot table stays rebuilding: true " +
                "(Wow-Freshness: rebuilding), and @Access attributes are withheld, until each field is read by a " +
                "property or named in @JsonIgnoreProperties on its class.",
        )
    }

    @Test
    fun `more fields than a person reads are cut to the first by name, whatever was added first`() {
        (130 downTo 1).forEach { incomplete.add(listOf(without("E:C.k%03d".format(it)))) }

        incomplete.count.assert().isEqualTo(130)
        warning()!!.assert().contains("E:C.k001, ", ", E:C.k128 and more. ").doesNotContain("k129", "k130")
    }

    /** The kernel gives a state that lacks more fields than it names `*` in their place. */
    @Test
    fun `a state that lacks too many fields to name says there are more`() {
        incomplete.add(listOf(without("*")))
        warning()!!.assert().contains("their events: too many to name. ").doesNotContain("*")

        incomplete.add(listOf(without("E:C.a")))
        incomplete.count.assert().isEqualTo(2)
        warning()!!.assert().contains("their events: E:C.a and more. ").doesNotContain("*")
    }

    @Test
    fun `a run writes incomplete snapshots, leaves their table rebuilding, warns and is done`(): Unit = runBlocking {
        val noted = WowJson.mapper.readTree("""{"changed":{"productId":"p","quantity":2,"note":"secret"}}""")
        NineXExample.cartAs("cart-noted").map { stream ->
            stream.copy(
                events = stream.events.map {
                    if (it.name == "cart_quantity_changed") it.copy(body = noted) else it
                },
            )
        }.forEach(source::add)

        run("import", "--config", config().toString(), "--snapshots").assert().describedAs(printed)
            .isEqualTo(MigrateData.OK)

        printed.lines().single { it.startsWith("WARNING example-service.cart: 1 V10 snapshots of example.cart ") }
            .assert().contains("${CartItem::class.java.name}.note").doesNotContain("secret")
        printed.assert().contains("Snapshots done.")
        val id = NineXExample.cartAs("cart-noted").first().aggregateId
        store.load(cartType.ref(id.tenantId, id.id))!!.incomplete.assert().isTrue()
        store.rebuilds.table(cartType)!!.rebuilding.assert().isTrue()
    }

    private fun regionPlan(): MigrationPlan = MigrationPlan(
        NineXExample.map,
        NineXExample.manifest.copyWith(
            contexts = NineXExample.manifest.contexts.map { ctx ->
                ctx.copyWith(
                    aggregates = ctx.aggregates.map { agg ->
                        if (agg.name != "cart") {
                            agg
                        } else {
                            agg.copyWith(
                                access = listOf(AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)),
                            )
                        }
                    },
                )
            },
        ),
    )

    @Test
    fun `a catch-up with unread fields on an already-completed access walk warns that unstamped streams go to wow_access`(): Unit =
        runBlocking {
            val order = NineXAggregate("example-service", "order")
            val streams = NineXExample.streams()
            val cartRef = streams.first { it.aggregate == cart }.aggregateId.let { cartType.ref(it.tenantId, it.id) }
            val regionPlan = regionPlan()
            val checkpoints = InMemoryCheckpointRepository()
            val initial = InMemoryNineXEventSource(streams)
            EventStreamImporter(initial, regionPlan, { log }, checkpoints).also {
                it.importAll(order)
                it.importAll(cart)
            }
            val regionModel = NineXExample.cartModelWithRegion { "east" }
            val regionModels = MigrationModels(listOf(NineXExample.orderModel, regionModel))
            val reported = mutableListOf<String>()
            fun regionWriter(src: NineXEventSource) = SnapshotWriter(
                src,
                regionPlan,
                regionModels,
                { log },
                { store },
                checkpoints,
                report = reported::add,
            )

            // Clean dual run completes the access walk for cart.
            regionWriter(initial).also { first ->
                first.recordWalks(listOf(first.writeAll(order), first.writeAll(cart)))
            }
            log.accessWalks.walk(cartType)!!.also {
                it.completed.assert().isTrue()
                it.schema.assert().isEqualTo(AccessSchema.of(regionModel))
            }

            // Tail imports v5 with an unread field; final snapshot catch-up leaves v5 unstamped and warns.
            val added = streams.first { it.aggregate == cart }
            val late = added.copy(
                id = "late-coupon",
                version = streams.last { it.aggregate == cart }.version + 1,
                commandId = "late-coupon",
                requestId = "late-coupon",
                createTime = System.currentTimeMillis(),
                events = listOf(
                    added.events.single().copy(
                        body = (added.events.single().body as ObjectNode).deepCopy().put("coupon", "C-2"),
                    ),
                ),
            )
            val tailed = InMemoryNineXEventSource(streams + late)
            EventStreamImporter(tailed, regionPlan, { log }, checkpoints).tailOnce(cart)
            reported.clear()

            regionWriter(tailed).also { catchUp ->
                catchUp.recordWalks(listOf(catchUp.writeAll(order), catchUp.writeAll(cart)))
            }

            log.read(cartRef).toList().last().access.assert().isNull()
            log.accessWalks.walk(cartType)!!.completed.assert().isTrue()
            val warnings = reported.filter { it.startsWith("WARNING ") }
            warnings.assert().hasSize(2)
            warnings.first().assert().contains("example-service.cart", "@Access", "coupon")
            warnings.last().assert().contains(cartType.toString(), "already recorded as completed", "wow.access")
        }
}
