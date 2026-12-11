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

package me.ahoo.wow.ops.server.topology

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.time.Duration

class TopologyPropertiesTest {
    @Test
    fun `by default no context is drawn and a read takes at most 5 seconds`() {
        val properties = TopologyProperties()
        properties.contexts.assert().isEmpty()
        properties.readTimeout.assert().isEqualTo(Duration.ofSeconds(5))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `a configuration that names no context, or one twice, is refused saying what to change`(
        @Suppress("UNUSED_PARAMETER") case: String,
        contexts: List<String>,
        readTimeout: Duration,
        message: String,
    ) {
        assertThrownBy<IllegalArgumentException> { TopologyProperties(contexts, readTimeout) }
            .hasMessage(message)
    }

    companion object {
        private val FIVE: Duration = Duration.ofSeconds(5)

        @JvmStatic
        fun refused(): List<Arguments> = listOf(
            Arguments.of(
                "blank",
                listOf("shop", " "),
                FIVE,
                "wow.ops.topology.contexts[1] is blank: name a context, or remove the entry.",
            ),
            Arguments.of(
                "dotted",
                listOf("shop.order"),
                FIVE,
                "wow.ops.topology.contexts[0] 'shop.order' holds a dot: name the context alone (a context name has " +
                    "none), not one of its aggregates.",
            ),
            Arguments.of(
                "duplicate",
                listOf("shop", "pay", "shop"),
                FIVE,
                "wow.ops.topology.contexts lists 'shop' more than once: list each context once.",
            ),
            Arguments.of(
                "negative timeout",
                listOf("shop"),
                Duration.ofSeconds(-1),
                "wow.ops.topology.read-timeout 'PT-1S' is not positive: give a positive duration, such as 5s.",
            ),
            Arguments.of(
                "zero timeout",
                listOf("shop"),
                Duration.ZERO,
                "wow.ops.topology.read-timeout 'PT0S' is not positive: give a positive duration, such as 5s.",
            ),
        )
    }
}
