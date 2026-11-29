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

package me.ahoo.wow.runtime

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.concurrent.thread

/** The log a test reads while its subject still logs on its own threads ([LoggedEvents], #7328). */
class LoggedEventsTest {
    @Test
    fun `a read while another thread logs is a copy, and the line logged meanwhile is in the next read`() {
        val logger = LoggerFactory.getLogger(NAME)
        val logged = LoggedEvents.of(NAME)
        logged.use {
            logger.warn("first")
            logger.warn("second")

            // Another thread logs while the test walks what it read, and has logged before the walk goes on.
            val walked = logged.events.map { event ->
                if (event.formattedMessage == "first") {
                    thread { logger.warn("meanwhile") }.join()
                }
                event.formattedMessage
            }

            walked.assert().containsExactly("first", "second")
            logged.messages.assert().containsExactly("first", "second", "meanwhile")
        }
        // Closed: it listens no more.
        logger.warn("later")
        logged.messages.assert().containsExactly("first", "second", "meanwhile")
    }

    private companion object {
        const val NAME = "me.ahoo.wow.runtime.LoggedEventsTest.subject"
    }
}
