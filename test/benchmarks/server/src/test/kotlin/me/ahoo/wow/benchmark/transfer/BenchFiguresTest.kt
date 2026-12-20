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
package me.ahoo.wow.benchmark.transfer

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** What the in-process benchmarks' figures say: no store and no node (#9871). */
class BenchFiguresTest {
    @Test
    fun `a component run with a failed command exits with a failure`() {
        exitStatus(mapOf("ops" to 4, "failed" to mapOf("IllegalStateException" to 3L))).assert().isEqualTo(1)
        exitStatus(mapOf("ops" to 4, "failed" to emptyMap<String, Long>())).assert().isEqualTo(0)
    }
}
