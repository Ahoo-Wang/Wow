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

package me.ahoo.wow.tck.sink

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/** The [SinkSpec]'s check of an aggregate's identity, on sinks that key a record by less than its tenant, type and id. */
class SinkIdentityCheckTest {
    /** The spec over a sink whose destination finds the records of a ref by [key] alone. */
    private fun specKeyedBy(key: (AggregateRef) -> Any) = object : SinkSpec() {
        private val records = CopyOnWriteArrayList<StateEventRecord>()

        override fun createSink(): Sink = Sink { records.addAll(it) }

        override suspend fun written(ref: AggregateRef): List<Int> =
            records.filter { key(it.ref) == key(ref) }.map { it.version }
    }

    @Test
    fun `a sink that keys by tenant, type and id should pass`() {
        specKeyedBy { it }.`two tenants and two aggregate types may use the same id`()
    }

    @Test
    fun `a sink that leaves the tenant or the type out of its key should fail`() {
        listOf<(AggregateRef) -> Any>({ it.type to it.id }, { it.tenantId to it.id }).forEach { key ->
            assertThrows<AssertionError> {
                specKeyedBy(key).`two tenants and two aggregate types may use the same id`()
            }
        }
    }
}
