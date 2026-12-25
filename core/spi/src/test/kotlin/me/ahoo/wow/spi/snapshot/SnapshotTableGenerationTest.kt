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

package me.ahoo.wow.spi.snapshot

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** [SnapshotTable] transitions: claims, marks, finish, fill, and generation renewals. */
class SnapshotTableGenerationTest {
    @Test
    fun `a table's generation, epoch, revision and marks are validated`() {
        val initial = SnapshotTable.of(1, fill = SnapshotFill.BACKFILL)
        initial.generation.assert().isEqualTo(1)
        initial.epoch.assert().isEqualTo(1)
        initial.marks.assert().isEqualTo(0L)
        assertThrows<IllegalArgumentException> { SnapshotTable.of(1, fill = SnapshotFill.BACKFILL, generation = 0) }
        assertThrows<IllegalArgumentException> { SnapshotTable.of(1, epoch = 0, fill = SnapshotFill.BACKFILL) }
        assertThrows<IllegalArgumentException> { SnapshotTable.of(1, fill = SnapshotFill.BACKFILL, marks = -1) }
    }

    @Test
    fun `pure transitions advance epoch, marks, rebuilding, backfilled and generation`() {
        val first = SnapshotTable.of(
            revision = 1,
            accessSchema = "a:string",
            epoch = 1,
            rebuilding = true,
            backfilled = false,
            fill = SnapshotFill.SUBSCRIPTION,
        )
        val marked = first.marked()
        marked.rebuilding.assert().isTrue()
        marked.marks.assert().isEqualTo(1L)
        marked.epoch.assert().isEqualTo(1)

        val finished = marked.finished()
        finished.rebuilding.assert().isFalse()
        finished.marks.assert().isEqualTo(1L)

        val filled = finished.filled()
        filled.backfilled.assert().isTrue()
        filled.catchingUp.assert().isFalse()

        val claimed = filled.claimed(2, "a:string,b:integer")
        claimed.revision.assert().isEqualTo(2)
        claimed.accessSchema.assert().isEqualTo("a:string,b:integer")
        claimed.epoch.assert().isEqualTo(2)
        claimed.rebuilding.assert().isTrue()
        claimed.marks.assert().isEqualTo(1L)

        val renewed = claimed.copyWith(removed = true).renewed(2)
        renewed.generation.assert().isEqualTo(2)
        renewed.epoch.assert().isEqualTo(3)
        renewed.rebuilding.assert().isTrue()
        renewed.backfilled.assert().isFalse()
        renewed.fill.assert().isEqualTo(SnapshotFill.BACKFILL)
        renewed.removed.assert().isFalse()
        assertThrows<IllegalArgumentException> { renewed.renewed(2) }
        assertThrows<IllegalArgumentException> { renewed.renewed(1) }
    }
}
