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

import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * When a warning that may repeat is due again, by key: the first of a key at once, then at most once each [interval],
 * with how many of that key were held back since the last line (#7537). It decides only: it holds no logger and formats
 * nothing, so each caller logs with its own.
 *
 * It keeps one entry per key for as long as it lives, so the keys must come from a bounded set (an extension's class,
 * a collection's name), never from values such as a request's ids. Safe under concurrent callers: each key's decision
 * is taken atomically, so no call is lost from a count and one interval gives one line. Time is read from
 * [timeSource], monotonic, never a wall clock.
 */
@InternalWowApi
class RepeatedWarnings(
    private val interval: Duration = 1.minutes,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val lines = ConcurrentHashMap<Any, Line>()

    /**
     * The number of [key]'s warnings held back since its last line when a line is due now (0 for the first), which
     * counts as that line; else null, and this one is counted as held back.
     */
    fun due(key: Any): Long? {
        var held: Long? = null
        lines.compute(key) { _, last ->
            if (last == null || last.at.elapsedNow() >= interval) {
                held = last?.held ?: 0
                Line(timeSource.markNow(), 0)
            } else {
                Line(last.at, last.held + 1)
            }
        }
        return held
    }

    /** A key's last line, [at], and the warnings held back since. */
    private class Line(val at: TimeMark, val held: Long)
}
