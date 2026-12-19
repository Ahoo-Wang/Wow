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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class StorageBusyExceptionTest {
    @Test
    fun `retryAfter defaults to null and accepts zero or positive hints`() {
        val defaultBusy = StorageBusyException("busy")
        defaultBusy.retryAfter.assert().isNull()

        val zeroBusy = StorageBusyException("busy", retryAfter = Duration.ZERO)
        zeroBusy.retryAfter.assert().isEqualTo(Duration.ZERO)

        val cause = IllegalStateException("overloaded")
        val hintedBusy = StorageBusyException("busy", cause, 50.milliseconds)
        hintedBusy.cause.assert().isSameAs(cause)
        hintedBusy.retryAfter.assert().isEqualTo(50.milliseconds)
    }

    @Test
    fun `negative retryAfter is rejected`() {
        assertThrows<IllegalArgumentException> {
            StorageBusyException("busy", retryAfter = (-1).milliseconds)
        }
    }
}
