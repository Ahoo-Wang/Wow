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

package me.ahoo.wow.migrate

import java.util.concurrent.atomic.AtomicLong

/**
 * The conversion of one 9.x [aggregate]'s streams ([ConversionCheck]): the [streams] read, and how many of them do not
 * convert ([unconverted]).
 */
internal data class ConversionReport(val aggregate: NineXAggregate, val streams: Long, val unconverted: Long) {
    /** Whether every stream converts. */
    val passed: Boolean get() = unconverted == 0L

    fun render(): String = "$aggregate converted: $streams streams, " +
        if (passed) "every one converts" else "$unconverted do not convert"
}

/**
 * Converts every 9.x stream of an aggregate as the import converts it ([StreamConverter.convert]), appending none, and
 * [report]s each that does not convert, so that `check` names, before anything is imported, each stream the target
 * would refuse half-way: a text holding U+0000, on a target that does not keep one ([MigrationPlan.keepsNul]). No
 * query of the 9.x store finds a text at any depth of a payload, so it reads them all ([StreamWalk]).
 */
internal class ConversionCheck(
    source: NineXEventSource,
    plan: MigrationPlan,
    options: ImportOptions = ImportOptions(),
    private val report: (String) -> Unit = {},
) {
    private val walk = StreamWalk(source, plan, options)
    private val converter = StreamConverter(plan)

    /** Converts [aggregate]'s streams, reporting each that does not convert. */
    suspend fun check(aggregate: NineXAggregate): ConversionReport {
        val streams = AtomicLong()
        val unconverted = AtomicLong()
        fun problem(text: String) {
            unconverted.incrementAndGet()
            report("PROBLEM $text")
        }
        walk.walk(aggregate, { streamsOf, unreadable -> problem("$streamsOf do not read: ${reasonOf(unreadable)}") }) {
            streams.incrementAndGet()
            try {
                converter.convert(it)
            } catch (refused: MigrationException) {
                problem(reasonOf(refused))
            }
        }
        return ConversionReport(aggregate, streams.get(), unconverted.get())
    }
}
