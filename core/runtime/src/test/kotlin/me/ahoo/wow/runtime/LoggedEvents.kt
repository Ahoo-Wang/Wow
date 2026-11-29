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

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * What a logger logs from now on, read by a test while its subject may still log on threads of its own (#7328).
 * Logback's [ListAppender] appends into a plain list under the appender's monitor (`AppenderBase.doAppend` is
 * synchronized), so each read here copies the list under that monitor and hands the copy on: a test never iterates
 * the list a logging thread appends to. [close] stops listening.
 */
class LoggedEvents(private val logger: Logger) : AutoCloseable {
    private val appender = ListAppender<ILoggingEvent>().apply { start() }.also { logger.addAppender(it) }

    /** What was logged until now: a copy, which a line logged later does not change. */
    val events: List<ILoggingEvent> get() = synchronized(appender) { appender.list.toList() }

    /** The messages logged until now, formatted, in order. */
    val messages: List<String> get() = events.map { it.formattedMessage }

    override fun close() {
        logger.detachAppender(appender)
    }

    companion object {
        /** What the logger named [name] logs from now on. */
        fun of(name: String): LoggedEvents = LoggedEvents(LoggerFactory.getLogger(name) as Logger)

        /** What [T]'s logger logs from now on. */
        inline fun <reified T> of(): LoggedEvents = of(T::class.java.name)
    }
}
