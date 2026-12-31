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
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MigrationMapTest {
    @Test
    fun `the example's map reads`() {
        val map = NineXExample.map
        map.aggregates.map { it.from }.assert().containsExactly("example-service.order", "example-service.cart")
        val order = map.aggregates.first()
        order.source().assert().isEqualTo(NineXAggregate("example-service", "order"))
        order.events.first().assert().isEqualTo(
            EventMapping("order_created", "0.0.1", "OrderCreated", 1, upgrade = "upgradeOrderCreatedFrom1"),
        )
        map.headers.assert().isEmpty()
        order.state.assert().isEqualTo(StateMapping())
    }

    @Test
    fun `format 1 maps the state fields of an aggregate when told`() {
        val map = MigrationMap.read(
            """{"format":1,"aggregates":[{"from":"s.order","to":"c.order",
               "state":{"fields":{"orderStatus":"status"},"ignore":["items.totalPrice"]}}]}""",
        )
        map.aggregates.single().state.assert()
            .isEqualTo(StateMapping(mapOf("orderStatus" to "status"), listOf("items.totalPrice")))
        assertThrows<Exception> {
            MigrationMap.read("""{"format":1,"aggregates":[{"from":"s.order","to":"c.order","state":{"rename":{}}}]}""")
        }
    }

    @Test
    fun `another format, or a property format 1 does not define, is refused`() {
        assertThrows<Exception> { MigrationMap.read("""{"format":2,"aggregates":[]}""") }
            .message!!.assert().contains("format 2")
        assertThrows<Exception> { MigrationMap.read("""{"format":1,"aggregates":[],"extra":true}""") }
    }

    @Test
    fun `headers keep request facts only, under a name`() {
        MigrationMap(1, emptyList(), mapOf("app_id" to "app")).headers.assert().containsEntry("app_id", "app")
        assertThrows<IllegalArgumentException> { MigrationMap(1, emptyList(), mapOf("trace_id" to "trace")) }
        assertThrows<IllegalArgumentException> { MigrationMap(1, emptyList(), mapOf("command_wait_stage" to "x")) }
        assertThrows<IllegalArgumentException> { MigrationMap(1, emptyList(), mapOf("trace.id" to "trace")) }
        assertThrows<IllegalArgumentException> { MigrationMap(1, emptyList(), mapOf("app_id" to " ")) }
    }

    @Test
    fun `aggregate names have both parts`() {
        AggregateMapping("a.b.order", "ctx.order").source().assert().isEqualTo(NineXAggregate("a.b", "order"))
        assertThrows<IllegalArgumentException> { AggregateMapping("order", "ctx.order") }
        assertThrows<IllegalArgumentException> { AggregateMapping("ctx.", "ctx.order") }
        assertThrows<IllegalArgumentException> { AggregateMapping("ctx.order", "order") }
        assertThrows<IllegalArgumentException> { AggregateMapping("ctx.order", ".order") }
        assertThrows<IllegalArgumentException> { AggregateMapping("ctx.order", "ctx.order", defaultCommand = " ") }
    }

    @Test
    fun `an event mapping names its target or drops it`() {
        EventMapping("retired", drop = true).to.assert().isNull()
        assertThrows<IllegalArgumentException> { EventMapping(" ", to = "A") }
        assertThrows<IllegalArgumentException> { EventMapping("a") }
        assertThrows<IllegalArgumentException> { EventMapping("a", to = "A", drop = true) }
        assertThrows<IllegalArgumentException> { EventMapping("a", to = " ") }
        assertThrows<IllegalArgumentException> { EventMapping("a", to = "A", toRevision = 0) }
        assertThrows<IllegalArgumentException> { EventMapping("a", drop = true, fields = mapOf("x" to "y")) }
    }

    @Test
    fun `an event mapping's lifecycle event is a lifecycle event with its fields, not beside a dropped one`() {
        val transfer = LifecycleMapping(Lifecycle.OWNER_TRANSFERRED, mapOf("toOwnerId" to "ownerId"))
        EventMapping("order_handed_over", to = "OrderHandedOver", lifecycle = transfer).lifecycle.assert()
            .isEqualTo(transfer)
        LifecycleMapping.REQUIRED.keys.assert().containsExactlyInAnyOrder(
            Lifecycle.AGGREGATE_DELETED,
            Lifecycle.AGGREGATE_RESTORED,
            Lifecycle.OWNER_TRANSFERRED,
            Lifecycle.SPACE_TRANSFERRED,
        )
        assertThrows<IllegalArgumentException> { LifecycleMapping("example.order.OrderCancelled") }
        assertThrows<IllegalArgumentException> { LifecycleMapping(Lifecycle.DELETE_AGGREGATE) }
        assertThrows<IllegalArgumentException> { LifecycleMapping(Lifecycle.OWNER_TRANSFERRED) }
        assertThrows<IllegalArgumentException> {
            LifecycleMapping(Lifecycle.OWNER_TRANSFERRED, mapOf(" " to "ownerId"))
        }
        assertThrows<IllegalArgumentException> {
            LifecycleMapping(Lifecycle.OWNER_TRANSFERRED, mapOf("toOwnerId" to "ownerId", "note" to " "))
        }
        EventMapping("e", to = "E", lifecycle = null).lifecycle.assert().isNull()
        assertThrows<IllegalArgumentException> { EventMapping("e", drop = true, lifecycle = transfer) }
        assertThrows<IllegalArgumentException> { EventMapping("e", to = "E", retire = true, lifecycle = transfer) }
    }

    @Test
    fun `an event mapped straight to a lifecycle event names the fields it reads (#10033)`() {
        // The body the lifecycle event reads: the 9.x field each needed field comes from, the field itself when the
        // payload holds it under that name.
        EventMapping("owner_transferred", to = Lifecycle.OWNER_TRANSFERRED, fields = mapOf("toOwnerId" to "ownerId"))
        EventMapping("owner_set", to = Lifecycle.OWNER_TRANSFERRED, fields = mapOf("ownerId" to "ownerId"))
        EventMapping("space_moved", to = Lifecycle.SPACE_TRANSFERRED, fields = mapOf("toSpaceId" to "spaceId"))
        EventMapping("deleted", to = Lifecycle.AGGREGATE_DELETED)
        assertThrows<IllegalArgumentException> { EventMapping("owner_transferred", to = Lifecycle.OWNER_TRANSFERRED) }
            .message.assert().contains("ownerId").contains("\"ownerId\": \"ownerId\"")
        assertThrows<IllegalArgumentException> {
            EventMapping("space_moved", to = Lifecycle.SPACE_TRANSFERRED, fields = mapOf("toOwnerId" to "ownerId"))
        }.message.assert().contains("spaceId")
        // As the map file is read: refused with the mapping's message.
        val read = assertThrows<Exception> {
            MigrationMap.read(
                """{"format":1,"aggregates":[{"from":"s.order","to":"c.order",
                "events":[{"from":"owner_transferred","to":"wow.lifecycle.OwnerTransferred"}]}]}""",
            )
        }
        read.message.assert().contains("owner_transferred").contains("ownerId")
        // A retired name is the check's to refuse, not this rule's: it asks for no renames there.
        EventMapping("owner_transferred", to = Lifecycle.OWNER_TRANSFERRED, retire = true)
    }

    @Test
    fun `a lifecycle event reads from the map's JSON`() {
        val map = MigrationMap.read(
            """{"format":1,"aggregates":[{"from":"s.order","to":"example.order","events":[
                {"from":"order_cancelled","to":"OrderCancelled","lifecycle":{"to":"wow.lifecycle.AggregateDeleted"}}]}]}""",
        )
        map.aggregates.single().events.single().lifecycle.assert()
            .isEqualTo(LifecycleMapping(Lifecycle.AGGREGATE_DELETED))
    }

    @Test
    fun `a retiring event mapping names the retired name and renames no field`() {
        val text = NineXExample.archivingMapText(""""to": "OrderArchived", "retire": true""")
        MigrationMap.read(text).aggregates.first().events.single { it.from == "order_archived" }.also {
            it.retire.assert().isTrue()
            it.to.assert().isEqualTo("OrderArchived")
        }
        assertThrows<IllegalArgumentException> { EventMapping("a", retire = true) }
        assertThrows<IllegalArgumentException> { EventMapping("a", drop = true, retire = true) }
        assertThrows<IllegalArgumentException> {
            EventMapping("a", to = "A", retire = true, fields = mapOf("x" to "y"))
        }
    }

    @Test
    fun `a reservation mapping names its PrepareKey, namespace and tenancy`() {
        val map = MigrationMap.read(
            NineXExample.MAP_TEXT.replace(
                "\"to\": \"example.order\",",
                "\"to\": \"example.order\", \"reservations\": [ { \"from\": \"order_no\", \"namespace\": \"order.no\" }, " +
                    "{ \"from\": \"order_code\", \"namespace\": \"order.code\", \"tenancy\": \"SYSTEM\", " +
                    "\"ownerId\": \"owner.id\" } ],",
            ),
        )
        map.aggregates.first().reservations.assert().containsExactly(
            ReservationMapping("order_no", "order.no"),
            ReservationMapping("order_code", "order.code", ReservationTenancy.SYSTEM, "owner.id"),
        )
        ReservationMapping("a", "n").tenancy.assert().isEqualTo(ReservationTenancy.TENANT)
        assertThrows<IllegalArgumentException> { ReservationMapping(" ", "n") }
        assertThrows<IllegalArgumentException> { ReservationMapping("a", " ") }
        assertThrows<IllegalArgumentException> { ReservationMapping("a", "n", ownerId = "owner..id") }
    }

    @Test
    fun `a command mapping names both commands`() {
        assertThrows<IllegalArgumentException> { CommandMapping(" ", "A") }
        assertThrows<IllegalArgumentException> { CommandMapping("a", " ") }
    }

    @Test
    fun `format 1 maps the 9x processors to V10 subscriptions when told`() {
        val map = MigrationMap.read(
            """{"format":1,"aggregates":[],"subscriptions":[{"from":"s.CartSaga"},
               {"from":"s.OrderSaga","to":"Orders","functions":{"onEvent":"onCreated","onPaid":"Payments.onPaid"}}]}""",
        )
        val (cart, order) = map.subscriptions
        cart.source().assert().isEqualTo(NineXProcessor("s", "CartSaga"))
        cart.subscriptionOf("onOrderCreated").assert().isEqualTo("CartSaga.onOrderCreated")
        order.subscriptionOf("onEvent").assert().isEqualTo("Orders.onCreated")
        order.subscriptionOf("onPaid").assert().isEqualTo("Payments.onPaid")
        order.subscriptionOf("onShipped").assert().isEqualTo("Orders.onShipped")
        NineXExample.map.subscriptions.assert().isEmpty()
    }

    @Test
    fun `format 1 excludes 9x aggregates and PrepareKeys when told, each with its reason`() {
        val map = MigrationMap.read(
            """{"format":1,"aggregates":[],"excluded":[{"aggregate":"s.audit","reason":"Another store"},
               {"prepareKey":"audit_no","reason":"With the audit"}]}""",
        )
        val (audit, key) = map.excluded
        audit.source().assert().isEqualTo(NineXAggregate("s", "audit"))
        audit.subject().assert().isEqualTo("9.x aggregate s.audit")
        key.source().assert().isNull()
        key.subject().assert().isEqualTo("9.x PrepareKey audit_no")
        NineXExample.map.excluded.assert().isEmpty()
    }

    @Test
    fun `format 1 excludes the streams of one 9x instance, the empty id by its name`() {
        val map = MigrationMap.read(
            """{"format":1,"aggregates":[],"excluded":[{"aggregate":"s.order","stream":"(empty)","reason":"No id"},
               {"aggregate":"s.order","stream":" ","reason":"A blank id"}]}""",
        )
        val (empty, blank) = map.excluded
        empty.source().assert().isEqualTo(NineXAggregate("s", "order"))
        empty.excludedStream().assert().isEqualTo(NineXAggregate("s", "order") to RefusedIds.EMPTY)
        empty.subject().assert().isEqualTo("9.x stream s.order \"(empty)\"")
        blank.subject().assert().isEqualTo("9.x stream s.order \" \"")
        Exclusion(aggregate = "s.order", reason = "All of it").excludedStream().assert().isNull()
        val plan = MigrationPlan(map, NineXExample.manifest)
        plan.excludes(NineXAggregate("s", "order"), "").assert().isTrue()
        plan.excludes(NineXAggregate("s", "order"), RefusedIds.EMPTY).assert().isFalse()
        plan.exclusionOf(NineXAggregate("s", "order"), RefusedIds.EMPTY).assert().isNull()
        plan.excludedIds(NineXAggregate("s", "order")).assert().containsExactly("", " ")
        plan.excludes(NineXAggregate("s", "order"), " ").assert().isTrue()
        plan.excludes(NineXAggregate("s", "order"), "o-1").assert().isFalse()
        plan.excludes(NineXAggregate("s", "cart"), "").assert().isFalse()
    }

    @Test
    fun `format 1 excludes the instance whose id is the empty one's name by that name escaped`() {
        val order = NineXAggregate("s", "order")
        val literal = """{"aggregate":"s.order","stream":"\\(empty)","reason":"No tenant"}"""
        fun plan(excluded: String) =
            MigrationPlan(
                MigrationMap.read("""{"format":1,"aggregates":[],"excluded":[$excluded]}"""),
                NineXExample.manifest
            )
        plan(literal).also {
            it.excludes(order, RefusedIds.EMPTY).assert().isTrue()
            it.excludes(order, "").assert().isFalse()
            it.excludes(order, "\\(empty)").assert().isFalse()
            it.excludedIds(order).assert().containsExactly(RefusedIds.EMPTY)
        }
        // Beside the empty id, neither is the other twice.
        plan("""$literal,{"aggregate":"s.order","stream":"(empty)","reason":"No id"}""").also {
            it.exclusionOf(order, RefusedIds.EMPTY)!!.reason.assert().isEqualTo("No tenant")
            it.exclusionOf(order, "")!!.reason.assert().isEqualTo("No id")
            it.excludedIds(order).assert().containsExactly("", RefusedIds.EMPTY)
        }
    }

    @Test
    fun `an excluded stream names its aggregate and a 9x aggregate id, the empty one by its name`() {
        assertThrows<IllegalArgumentException> { Exclusion(prepareKey = "order_no", reason = "Key", stream = "o-1") }
            .message.assert().startsWith("An excluded stream names its aggregate")
        assertThrows<IllegalArgumentException> { Exclusion(aggregate = "s.order", reason = "Empty", stream = "") }
            .message.assert().isEqualTo(
                "An excluded stream of s.order names its 9.x aggregate id; the empty one is (empty)."
            )
        assertThrows<IllegalArgumentException> { Exclusion(aggregate = "s.order", stream = "o-1") }.message.assert()
            .isEqualTo("The excluded 9.x stream s.order \"o-1\" needs a reason.")
    }

    @Test
    fun `an excluded entry names an aggregate or a PrepareKey, and why`() {
        assertThrows<IllegalArgumentException> { Exclusion(reason = "Nothing named") }
        assertThrows<IllegalArgumentException> { Exclusion("s.audit", "audit_no", "Both named") }
        assertThrows<IllegalArgumentException> { Exclusion(aggregate = "audit", reason = "No context") }
        assertThrows<IllegalArgumentException> { Exclusion(prepareKey = " ", reason = "No name") }
        assertThrows<IllegalArgumentException> { Exclusion(aggregate = "s.audit") }.message.assert()
            .isEqualTo("The excluded 9.x aggregate s.audit needs a reason.")
    }

    @Test
    fun `a subscription mapping names a 9x processor and V10 names`() {
        assertThrows<IllegalArgumentException> { SubscriptionMapping("CartSaga") }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", to = "a.b") }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", to = " ") }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", functions = mapOf("on" to "")) }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", functions = mapOf(" " to "on")) }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", functions = mapOf("on" to "a.b.c")) }
        assertThrows<IllegalArgumentException> { SubscriptionMapping("s.CartSaga", functions = mapOf("on" to "a.")) }
    }

    @Test
    fun `two 9x fields renamed to one field are refused, in an event, a lifecycle event and the state, and a swap is not`() {
        assertThrows<IllegalArgumentException> {
            EventMapping("order_paid", to = "OrderPaid", fields = mapOf("oldAmount" to "amount", "amount" to "amount"))
        }.message!!.assert().contains("amount, oldAmount")
        assertThrows<IllegalArgumentException> {
            LifecycleMapping(Lifecycle.OWNER_TRANSFERRED, mapOf("toOwnerId" to "ownerId", "owner" to "ownerId"))
        }.message!!.assert().contains("owner, toOwnerId")
        assertThrows<IllegalArgumentException> {
            StateMapping(mapOf("oldAmount" to "amount", "total" to "amount"))
        }.message!!.assert().contains("oldAmount, total")
        val swapped = mapOf("a" to "b", "b" to "a")
        EventMapping("order_paid", to = "OrderPaid", fields = swapped).fields.size.assert().isEqualTo(2)
        StateMapping(mapOf("a" to "b", "b" to "a")).fields.size.assert().isEqualTo(2)
    }
}
