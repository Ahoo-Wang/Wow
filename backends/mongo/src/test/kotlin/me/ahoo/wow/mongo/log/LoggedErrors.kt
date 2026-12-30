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

package me.ahoo.wow.mongo.log

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/** The errors the log says, in the category its tails' lines keep, while [block] runs. */
internal inline fun errors(block: () -> Unit): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger(MongoEventLog::class.java) as Logger
    val lines = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(lines)
    try {
        block()
    } finally {
        logger.detachAppender(lines)
    }
    return lines.list.filter { it.level == Level.ERROR }
}
