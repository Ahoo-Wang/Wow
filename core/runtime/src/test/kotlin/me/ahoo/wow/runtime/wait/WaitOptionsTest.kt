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

package me.ahoo.wow.runtime.wait

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The bounds a wait's options hold, and Wow's own copy of them. */
class WaitOptionsTest {
    @Test
    fun `the maximum timeout is finite and at least a millisecond, a chain has a hop, and a copy keeps the hops it is not given`() {
        listOf(0.seconds, (-1).milliseconds, 500.microseconds, 999.microseconds, Duration.INFINITE).forEach { bad ->
            assertThrows<IllegalArgumentException> { WaitOptions(maxTimeout = bad, defaultTimeout = 1.milliseconds) }
                .message.assert().isEqualTo("The maximum wait timeout is finite and one millisecond or more, not $bad.")
        }
        assertThrows<IllegalArgumentException> { WaitOptions(maxHops = 0) }
        WaitOptions(maxTimeout = 1.milliseconds, defaultTimeout = 1.milliseconds).maxTimeout
            .assert().isEqualTo(1.milliseconds)
        WaitOptions(maxHops = 3).copyWith(maxRegistered = 1).maxHops.assert().isEqualTo(3)
    }

    @Test
    fun `the default timeout is finite, at least a millisecond and at most the maximum, which a default above it is refused for`() {
        listOf(0.seconds, (-1).milliseconds, 500.microseconds, 999.microseconds, Duration.INFINITE).forEach { bad ->
            assertThrows<IllegalArgumentException> { WaitOptions(defaultTimeout = bad) }
                .message.assert().isEqualTo("The default wait timeout is finite and one millisecond or more, not $bad.")
        }
        assertThrows<IllegalArgumentException> { WaitOptions(maxTimeout = 5.seconds) }
            .message.assert().isEqualTo(
                "The default wait timeout 10s is above the maximum 5s: raise the maximum or lower the default.",
            )
        WaitOptions(maxTimeout = 5.seconds, defaultTimeout = 5.seconds).defaultTimeout.assert().isEqualTo(5.seconds)
        assertThrows<IllegalArgumentException> { WaitOptions().copyWith(defaultTimeout = 2.minutes) }
    }
}
