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

package me.ahoo.wow.query.memory

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/** Unit coverage for [InMemoryQueryStorage.retract] (lower-version replacement and deletion). */
class InMemoryQueryStorageRetractTest {
    private val type = AggregateType("shop", "order")

    private fun snapshot(id: String, version: Int) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"id":"$id","v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = 1_000L + version,
    )

    @Test
    fun `retract lowers stored version or removes row from records and allows re-inserting later`() {
        val storage = InMemoryQueryStorage()
        val a5 = snapshot("a", 5)
        val b3 = snapshot("b", 3)
        storage.save(a5).assert().isTrue()
        storage.save(b3).assert().isTrue()

        // Lower-version retract replaces the stored snapshot in query records.
        storage.retract(a5.ref, snapshot("a", 2))
        storage.records(type).map { it.path("aggregateId").stringValue() to it.path("version").intValue() }
            .assert().containsExactly("a" to 2, "b" to 3)

        // Null retract removes the row completely.
        storage.retract(a5.ref, null)
        storage.records(type).map { it.path("aggregateId").stringValue() to it.path("version").intValue() }
            .assert().containsExactly("b" to 3)

        // Removing an absent ref is a no-op; re-saving restores the row in query records.
        storage.retract(type.ref("t1", "missing"), null)
        storage.save(snapshot("a", 1)).assert().isTrue()
        storage.records(type).map { it.path("aggregateId").stringValue() to it.path("version").intValue() }
            .assert().containsExactly("b" to 3, "a" to 1)
    }

    @Test
    fun `retract rejects mismatched ref between parameter and snapshot`() {
        val storage = InMemoryQueryStorage()
        assertThrownBy<IllegalArgumentException> {
            storage.retract(type.ref("t1", "a"), snapshot("b", 1))
        }
    }
}
