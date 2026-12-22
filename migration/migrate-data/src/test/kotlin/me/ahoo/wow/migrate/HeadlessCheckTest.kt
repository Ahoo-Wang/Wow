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
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test

/**
 * #7319: a 9.x instance with streams but none at version 1, where a V10 log starts every aggregate, fails the mapping
 * check, by the name the map excludes it by ([StoreCheck]); excluded, it warns.
 */
class HeadlessCheckTest {
    private val order = NineXAggregate("example-service", "order")

    /** The id of the example's version-2 stream of the order. */
    private val second = NineXExample.stream(NineXExample.ORDER_STREAMS[1]).id

    /** The example's streams, and those of the order `headless` of [tenants] from version 2 on. */
    private fun inventories(vararg tenants: String): List<NineXInventory> {
        val source = InMemoryNineXEventSource(NineXExample.streams())
        NineXExample.ORDER_STREAMS.drop(1).map(NineXExample::stream).forEach { stream ->
            tenants.forEach { tenant ->
                source.add(
                    stream.copy(id = "${stream.id}-$tenant", aggregateId = NineXAggregateId("headless", tenant)),
                )
            }
        }
        return source.inventory()
    }

    @Test
    fun `an instance with no version-1 stream should fail the check, by name, with its streams and tenants`() {
        inventories("t1", "t2").single { it.aggregate == order }.broken.assert().isEqualTo(
            listOf("t1", "t2").associate { NineXAggregateId("headless", it) to NineXBreak(3, "$second-$it", "2", 1) },
        )
        val report = MappingCheck(NineXExample.plan).check(inventories("t1", "t2"))
        report.passed.assert().isFalse()
        report.problems.assert().containsExactly(
            "example-service.order: the streams of these 2 9.x instances are not every version from 1 to their last, " +
                "each a whole number and held once, as a V10 log holds them, so the import would stop at them; mend " +
                "the 9.x store (restore a missing stream, correct a wrong version, remove a stream that is there " +
                "twice), or exclude each with {\"aggregate\": \"example-service.order\", \"stream\": <the id as " +
                "listed>, \"reason\": \"…\"}: \"headless\" (3 streams of the tenant [t1]: \"$second-t1\" is at " +
                "version 2, and none at 1; 3 streams of the tenant [t2]: \"$second-t2\" is at version 2, and none at 1)",
        )
    }

    @Test
    fun `an exclusion of an aggregate the store holds nothing of should say so`() {
        val map = NineXExample.map.copy(
            excluded = listOf(Exclusion(aggregate = "example-service.cart", reason = "Gone", stream = "c-9")),
        )
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(inventories("t1").filter { it.aggregate == order })
        report.warnings.assert().contains(
            "the 9.x store holds no stream example-service.cart \"c-9\", which the map excludes",
        )
    }

    @Test
    fun `an excluded instance with no version-1 stream should warn instead`() {
        val map = NineXExample.map.copy(
            excluded = listOf(
                Exclusion(aggregate = "example-service.order", reason = "First stream lost", stream = "headless"),
            ),
        )
        val report = MappingCheck(MigrationPlan(map, NineXExample.manifest))
            .check(inventories("t1"), tenantsOf = { _, _ -> emptyList() })
        report.passed.assert().describedAs(report.render()).isTrue()
        report.warnings.assert().contains(
            "the 9.x stream example-service.order \"headless\" of the tenants [t1] is excluded: First stream lost",
        )
    }
}
