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

package me.ahoo.wow.spi.sink

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class PreparableSinkDefaultsTest {
    @Test
    fun `default PreparableSink methods refuse no start and report prepared with no preparation or health issues`(): Unit = runTest {
        var preparedCount = 0
        val sink = object : PreparableSink {
            override suspend fun prepare() {
                preparedCount++
            }
        }
        sink.startupRefusal().assert().isNull()
        preparedCount.assert().isZero()
        sink.prepared.assert().isTrue()
        sink.preparationIssues().assert().isEmpty()
        sink.healthIssues().assert().isEmpty()
        sink.retryPreparation()
        preparedCount.assert().isEqualTo(1)
    }
}
