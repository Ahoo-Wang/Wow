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

package me.ahoo.wow.spi.store

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/** A stored value of a later version is warned of once, by its column and its value. */
class UnknownStoredValuesTest {
    @Test
    fun `a value should be warned of the first time it is read, by its column`() {
        val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val unknown = UnknownStoredValues("the timers", logger::warn)
            unknown.warn("status", "FUTURE").assert().isTrue()
            unknown.warn("status", "FUTURE").assert().isFalse()
            unknown.warn("status", "OTHER").assert().isTrue()
            unknown.warn("misfire", "FUTURE").assert().isTrue()

            unknown.seen.assert().containsExactlyInAnyOrder("status=FUTURE", "status=OTHER", "misfire=FUTURE")
            appender.list.map { it.level }.assert().containsExactly(Level.WARN, Level.WARN, Level.WARN)
            appender.list.first().formattedMessage.assert().startsWith("the timers's status holds FUTURE, a value")
        } finally {
            logger.detachAppender(appender)
        }
    }
}
