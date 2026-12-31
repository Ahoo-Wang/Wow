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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test

internal class MappingCheckExclusionsTest : MappingCheckFixtures() {
    @Test
    fun `instances of an aggregate whose id is its owner's that record another owner, or none, fail it (#6560)`() {
        val source = InMemoryNineXEventSource(NineXExample.streams())
        val id = NineXExample.CART_STREAMS.map(NineXExample::stream).first().aggregateId.id
        // The example's cart streams record the owner customer-1; one more instance records none.
        NineXExample.CART_STREAMS.map(NineXExample::stream).forEach {
            source.add(it.copy(id = "${it.id}-n", aggregateId = it.aggregateId.copy(id = "cart-n"), ownerId = ""))
        }
        // One whose owner is its id is taken.
        NineXExample.CART_STREAMS.map(NineXExample::stream).forEach {
            source.add(it.copy(id = "${it.id}-o", aggregateId = it.aggregateId.copy(id = "cart-o"), ownerId = "cart-o"))
        }
        fun checked(map: MigrationMap = NineXExample.map, manifest: Manifest = NineXExample.ownedCartManifest) =
            MappingCheck(MigrationPlan(map, manifest)).check(source.inventory(), ownersOf = source::ownersOtherThanIds)
        checked().problems.assert().containsExactly(
            "example-service.cart: the id of the V10 aggregate example.cart is its owner's, but the streams of these " +
                "2 9.x instances record another owner than their id, or none, so their owners could not reach them; " +
                "set each stream's ownerId to its aggregate id in the 9.x store before the import,$MISSING_OWNER_WAY or " +
                "exclude each with {\"aggregate\": \"example-service.cart\", \"stream\": <the id as listed>, " +
                "\"reason\": \"…\"}: \"$id\" (the owner \"customer-1\": 4 streams of the tenants [(0)]), " +
                "\"cart-n\" (no owner: 4 streams of the tenants [(0)])",
        )
        // Excluded, or of an aggregate whose id is not its owner's, they pass.
        val excluding = NineXExample.map.copy(
            excluded = listOf(id, "cart-n").map {
                Exclusion(aggregate = "example-service.cart", reason = "A 9.x defect", stream = it)
            },
        )
        checked(excluding).problems.assert().isEmpty()
        checked(manifest = NineXExample.manifest).problems.assert().isEmpty()
        // The source gives candidates; the kernel's rule decides: one whose owner is its id is taken.
        val owned = NineXInstanceOwner(NineXAggregateId("cart-o", "(0)"), "cart-o")
        MappingCheck(MigrationPlan(excluding, NineXExample.ownedCartManifest))
            .check(source.inventory(), ownersOf = { source.ownersOtherThanIds(it) + (owned to 4L) })
            .problems.assert().isEmpty()
    }

    @Test
    fun `an excluded 9x aggregate or PrepareKey should warn with its reason instead of failing`() {
        val payment = NineXInventory(NineXAggregate("example-service", "payment"), 3, emptyMap(), emptyMap())
        val map = NineXExample.map.copy(
            excluded = listOf(
                Exclusion(aggregate = "example-service.payment", reason = "Another V10 store takes it"),
                Exclusion(prepareKey = "payment_no", reason = "The payment's, with it"),
            ),
        )
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(example + payment, mapOf("payment_no" to 2L))
        report.passed.assert().isTrue()
        report.warnings.assert().contains(
            "the 9.x aggregate example-service.payment (3 streams) is excluded: Another V10 store takes it",
            "the 9.x PrepareKey payment_no (2 keys) is excluded: The payment's, with it",
        )
    }

    @Test
    fun `an excluded entry the store lacks should warn`() {
        val mapping = ReservationMapping("order_no", "order.no", ownerId = "orderId")
        val map = NineXExample.map.order { copy(reservations = listOf(mapping)) }.copy(
            excluded = listOf(
                Exclusion(aggregate = "example-service.archive", reason = "Gone"),
                Exclusion(prepareKey = "archive_no", reason = "Gone"),
            ),
        )
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest)).check(example, mapOf("order_no" to 3L))
        report.problems.assert().isEmpty()
        report.warnings.assert().contains(
            "the 9.x store holds no aggregate example-service.archive, which the map excludes",
            "the 9.x store holds no PrepareKey archive_no, which the map excludes",
        )
    }

    @Test
    fun `an instance whose id V10 refuses should fail it, each listed by the name the map excludes it by`() {
        val refused = mapOf(
            NineXAggregateId("", "t2") to 1L,
            NineXAggregateId("", "t1") to 2L,
            NineXAggregateId(" ", "t1") to 1L,
            NineXAggregateId(AggregateRef.UNASSIGNED, "t1") to 1L,
        )
        val inventories = example.map { if (it.aggregate == order) it.copy(refusedIds = refused) else it }
        check(inventories = inventories).problems.assert().containsExactly(
            "example-service.order: V10 refuses the aggregate ids of these 4 9.x instances, so no command could " +
                "reach them and their streams cannot be imported; " +
                "exclude each with {\"aggregate\": \"example-service.order\", \"stream\": <the id as listed>, " +
                "\"reason\": \"…\"}: \"(empty)\" (empty: 3 streams of the tenants [t1, t2]), \" \" (blank: 1 streams " +
                "of the tenants [t1]), \"(none)\" (the id V10 gives a ref admission has not given one yet: 1 streams of " +
                "the tenants [t1])",
        )
        // Each excluded, by the name the problem lists it by, warns with its reason instead.
        val map = NineXExample.map.copy(
            excluded = listOf(RefusedIds.EMPTY, " ", AggregateRef.UNASSIGNED).map {
                Exclusion(aggregate = "example-service.order", reason = "A 9.x defect", stream = it)
            },
        )
        val report = check(map, inventories)
        report.passed.assert().isTrue()
        report.warnings.assert().contains(
            "the 9.x stream example-service.order \"(empty)\" of the tenants [t1, t2] is excluded: A 9.x defect",
            "the 9.x stream example-service.order \" \" of the tenants [t1] is excluded: A 9.x defect",
            "the 9.x stream example-service.order \"(none)\" of the tenants [t1] is excluded: A 9.x defect",
        )
    }

    @Test
    fun `an instance whose streams record no tenant should fail it, and warn once excluded`() {
        val inventories = example.map {
            if (it.aggregate == order) it.copy(tenantless = mapOf("o-2" to 1L, "o-1" to 2L)) else it
        }
        check(inventories = inventories).problems.assert().containsExactly(
            "example-service.order: streams of these 9.x aggregate ids record no tenant, which V10 refuses, so they " +
                "cannot be imported; exclude each with {\"aggregate\": \"example-service.order\", \"stream\": <the id " +
                "as listed>, \"reason\": \"…\"}: \"o-1\" (2 streams), \"o-2\" (1 streams)",
        )
        val map = NineXExample.map.copy(
            excluded = listOf("o-1", "o-2").map {
                Exclusion(aggregate = "example-service.order", reason = "A 9.x defect", stream = it)
            },
        )
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(inventories, tenantsOf = { _, _ -> listOf("") })
        report.passed.assert().isTrue()
        report.warnings.assert().contains(
            "the 9.x stream example-service.order \"o-1\" of the tenants [(blank)] is excluded: A 9.x defect",
        )
    }

    @Test
    fun `an instance whose id is the empty one's name should be listed, and excluded, by that name escaped`() {
        val inventories = example.map {
            if (it.aggregate == order) it.copy(tenantless = mapOf("" to 1L, RefusedIds.EMPTY to 2L)) else it
        }
        fun problems(vararg excluded: String) = check(
            NineXExample.map.copy(
                excluded = excluded.map {
                    Exclusion(aggregate = "example-service.order", reason = "A 9.x defect", stream = it)
                },
            ),
            inventories,
        ).problems.map { it.substringAfter("\"reason\": \"…\"}: ") }

        problems().assert().containsExactly("\"(empty)\" (1 streams), \"\\\\(empty)\" (2 streams)")
        // Each entry leaves out the one it names, and the other is still a problem.
        problems("\\(empty)").assert().containsExactly("\"(empty)\" (1 streams)")
        problems(RefusedIds.EMPTY).assert().containsExactly("\"\\\\(empty)\" (2 streams)")
        problems(RefusedIds.EMPTY, "\\(empty)").assert().isEmpty()
    }

    @Test
    fun `an excluded stream should warn, whether the store holds it or not`() {
        val map = NineXExample.map.copy(
            excluded = listOf(
                Exclusion(aggregate = "example-service.order", reason = "Corrupt", stream = "o-1"),
                Exclusion(aggregate = "example-service.order", reason = "Gone", stream = "o-9"),
                Exclusion(aggregate = "example-service.order", reason = "No id", stream = RefusedIds.EMPTY),
                Exclusion(aggregate = "example-service.payment", reason = "Not imported", stream = "p-1"),
            ),
        )
        val held = mapOf((order to "o-1") to listOf("t2", "t1", "t2"))
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(example, tenantsOf = { aggregate, id -> held[aggregate to id].orEmpty() })
        report.problems.assert().isEmpty()
        report.warnings.assert().contains(
            "the 9.x stream example-service.order \"o-1\" of the tenants [t1, t2] is excluded: Corrupt",
            "the 9.x store holds no stream example-service.order \"o-9\", which the map excludes",
            "the 9.x store holds no stream example-service.order \"(empty)\", which the map excludes",
            "the 9.x stream example-service.payment \"p-1\" is excluded, but the map does not import " +
                "example-service.payment",
        )
    }
}
