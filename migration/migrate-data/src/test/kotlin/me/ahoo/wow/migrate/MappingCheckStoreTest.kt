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
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test

internal class MappingCheckStoreTest : MappingCheckFixtures() {
    @Test
    fun `every 9x PrepareKey the store holds is mapped once`() {
        val mapping = ReservationMapping("order_no", "order.no", ownerId = "orderId")
        val map = NineXExample.map.order { copy(reservations = listOf(mapping, mapping.copy(from = "order_code"))) }
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(example, mapOf("order_no" to 3L, "user_name" to 2L))
        report.problems.assert().containsExactly(
            "the 9.x PrepareKey user_name (2 keys) has no reservation mapping: its keys would be free in V10",
        )
        report.warnings.assert().contains("the 9.x store holds no PrepareKey order_code")
        report.render().assert().contains("  PrepareKey order_no: 3 keys")
    }

    @Test
    fun `a mapped PrepareKey's keys whose ttlAt is no date fail, counted, the first by name`() {
        val mapped = listOf("order_no", "order_code").map { ReservationMapping(it, "order.$it") }
        val plan = MigrationPlan(NineXExample.map.order { copy(reservations = mapped) }, NineXExample.manifest)
        val asked = mutableListOf<String>()
        val undated = { name: String ->
            asked += name
            if (name == "order_no") (1..22).associate { "NO\n$it" to "Long" } else emptyMap()
        }
        val held = mapOf("order_no" to 30L, "order_code" to 2L, "user_name" to 2L)
        val report = MappingCheck(plan).check(example, held, undated = undated)
        report.problems.filterNot { "user_name" in it }.assert().containsExactly(
            "the 9.x PrepareKey order_no holds 22 keys whose ttlAt is no date, so the import would stop at them: " +
                "${NineXPreparedKey.MEND_TTL}: " +
                (1..20).joinToString(", ") { "order_no/NO\\u000a$it (Long)" } + " and 2 more",
        )
        // One the map does not import is not read.
        asked.assert().containsExactly("order_no", "order_code")
    }

    @Test
    fun `deleted 9x instances of an aggregate whose map deletes none should warn, and not when it does`() {
        val counted = mutableListOf<NineXAggregate>()
        val deleted = { aggregate: NineXAggregate ->
            counted += aggregate
            if (aggregate == order) 2L else 0L
        }
        val report = MappingCheck(NineXExample.plan).check(example, deleted = deleted)
        report.passed.assert().isTrue()
        report.warnings.filter { "mark their instance deleted" in it }.assert().containsExactly(
            "example-service.order: 2 9.x snapshots mark their instance deleted, but no event of the map deletes in " +
                "V10, so V10 holds them alive: map the 9.x event that deleted them with \"lifecycle\": " +
                "{ \"to\": \"wow.lifecycle.AggregateDeleted\" }, or directly to wow.lifecycle.AggregateDeleted " +
                "when its class is gone and its payload is empty",
        )
        counted.assert().containsExactlyInAnyOrder(order, NineXAggregate("example-service", "cart"))
        // A map that deletes the order does not count its deleted snapshots.
        counted.clear()
        listOf(
            EventMapping("order_deleted", to = Lifecycle.AGGREGATE_DELETED),
            EventMapping(
                "order_removed",
                to = "OrderRemoved",
                lifecycle = LifecycleMapping(Lifecycle.AGGREGATE_DELETED),
            ),
        ).forEach { deletion ->
            val deleting = NineXExample.map.order { copy(events = events + deletion) }
            MappingCheck(MigrationPlan(deleting, NineXExample.manifest)).check(example, deleted = deleted).warnings
                .filter { "mark their instance deleted" in it }.assert().isEmpty()
        }
        counted.assert().doesNotContain(order)
    }

    @Test
    fun `a collection the tail has no index on should warn with the command that creates it, not fail`() {
        val report = MappingCheck(NineXExample.plan).check(
            example,
            commitTimeIndexes = mapOf("cart_event_stream" to "db.getCollection(\"cart_event_stream\").createIndex(…)"),
        )
        report.passed.assert().isTrue()
        report.warnings.filter { "(createTime, _id)" in it }.assert().containsExactly(
            "the 9.x collection cart_event_stream has no (createTime, _id) index, which the tail reads it by and " +
                "refuses to start without: create it on the 9.x side before the cut-over, " +
                "db.getCollection(\"cart_event_stream\").createIndex(…), or set \"source\": { \"createCommitTimeIndex\": " +
                "true } to let the tail create it, a write to the 9.x store",
        )
    }

    @Test
    fun `a collection without the index the import walks it in should fail with the command that creates it`() {
        val report = MappingCheck(NineXExample.plan).check(
            example,
            walkIndexes = mapOf("cart_event_stream" to "db.getCollection(\"cart_event_stream\").createIndex(…)"),
        )
        report.passed.assert().isFalse()
        report.problems.assert().containsExactly(
            "the 9.x collection cart_event_stream has no (aggregateId, version) index that holds every stream in the " +
                "collection's own collation and is not hidden, which 9.x creates and the import walks it in: on the " +
                "9.x side, run " +
                "db.getCollection(\"cart_event_stream\").createIndex(…)",
        )
    }

    @Test
    fun `an aggregate with an id that is no text is read no further by its instances`() {
        val (orders, others) = example.partition { it.aggregate == order }
        val inventories = others + orders.map { it.copy(unseenIds = mapOf("7 (Integer)" to 3L)) }
        val read = mutableListOf<NineXAggregate>()
        val deleted = { aggregate: NineXAggregate ->
            read += aggregate
            0L
        }
        val report = MappingCheck(NineXExample.plan).check(inventories, deleted = deleted)
        report.problems.single().assert().startsWith("example-service.order: these 9.x aggregate ids are no text")
        read.assert().containsExactly(NineXAggregate("example-service", "cart"))
    }

    @Test
    fun `an excluded aggregate in another's collection is held, and a problem where the import walks it`() {
        val gone = NineXAggregate("example-service", "gone")
        val map = NineXExample.map.copy(excluded = listOf(Exclusion(aggregate = "$gone", reason = "Left")))
        fun reportOf(collection: String) = MappingCheck(MigrationPlan(map, NineXExample.manifest)).check(
            example + example.first().copy(aggregate = gone, strayIn = collection),
        )
        val apart = reportOf("other_event_stream")
        apart.passed.assert().describedAs(apart.render()).isTrue()
        apart.warnings.filter { "$gone" in it }.assert().singleElement().asString().contains("is excluded: Left")
        reportOf("order_event_stream").problems.single().assert().contains("order_event_stream holds")
        // The import reads the streams of its own context alone, in a collection two contexts share.
        val other = example.first().copy(
            aggregate = NineXAggregate("other-service", "cart"),
            strayIn = "order_event_stream"
        )
        val left = NineXExample.map.copy(
            excluded = listOf(Exclusion(aggregate = "other-service.cart", reason = "Its own"))
        )
        MappingCheck(MigrationPlan(left, NineXExample.manifest)).check(example + other).passed.assert().isTrue()
    }

    @Test
    fun `the headers the import drops should warn, each with its streams, as the conversion drops them`() {
        val headers = """"header":{"app_id":"web","App_Id":"w","app.id":"w","trace.id":"t","command.wait.stage":"s","""
        val created = NineXStream.parse(
            NineXExample.resource("order-stream-v1.json").replace("\"header\":{", "$headers\"local_first\":\"true\","),
        )
        val others = NineXExample.streams().filterNot { it.id == created.id }
            .map { if (it.aggregate == order) it.copy(header = it.header + ("app_id" to "web")) else it }
        val inventories = InMemoryNineXEventSource(others + created).inventory()
        fun dropped(map: MigrationMap): List<String> = check(map, inventories).run {
            passed.assert().describedAs(render()).isTrue()
            warnings.filter { "drops these headers" in it }
        }
        dropped(NineXExample.map).assert().containsExactly(
            "example-service.order: the import drops these headers of the 9.x streams, which the map does not keep: " +
                "\"App_Id\" (1 streams), \"app.id\" (1 streams), \"app_id\" (4 streams); to keep one, list it under " +
                "the map's headers before the import, since a stream the log holds is not written again",
        )
        // A key is kept as the map writes it, its case and its dots included.
        val keeping = NineXExample.map.copy(headers = mapOf("app_id" to "app"))
        dropped(keeping).single().assert().contains("keep: \"App_Id\" (1 streams), \"app.id\" (1 streams); to keep")
        StreamConverter(MigrationPlan(keeping, NineXExample.manifest)) { created.createTime }.convert(created)
            .headers.assert().isEqualTo(mapOf("app" to "web"))
        dropped(keeping.copy(headers = listOf("app_id", "App_Id", "app.id").associateWith { it })).assert().isEmpty()
    }
}
