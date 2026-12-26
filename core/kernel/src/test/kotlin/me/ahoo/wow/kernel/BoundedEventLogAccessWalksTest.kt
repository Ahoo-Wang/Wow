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

package me.ahoo.wow.kernel

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

class BoundedEventLogAccessWalksTest {
    @Test
    fun `BoundedEventLog hides accessWalks while plain delegation forwards InMemoryEventLog accessWalks`() {
        val memory: EventLog = InMemoryEventLog(partitions = 2)
        (memory is AccessWalks).assert().isFalse()
        val walks = checkNotNull(memory.accessWalks)
        (memory.accessWalks === walks).assert().isTrue()

        val delegating: EventLog = object : EventLog by memory {}
        (delegating.accessWalks === walks).assert().isTrue()

        val bounded: EventLog = BoundedEventLog(memory, 1.seconds)
        (bounded is AccessWalks).assert().isFalse()
        bounded.accessWalks.assert().isNull()
    }
}
