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

/**
 * The outcome of [MappingCheck]: [problems] stop the import (principle 5: one missing entry and it does
 * not start); [warnings] do not.
 */
internal data class MappingReport(
    val problems: List<String>,
    val warnings: List<String>,
    val inventories: List<NineXInventory>,
    val prepareKeys: Map<String, Long> = emptyMap(),
    val compensation: NineXCompensationInventory? = null,
) {
    /** Whether the import may start. */
    val passed: Boolean get() = problems.isEmpty()

    /** The report as text, for the command line. */
    fun render(): String = buildString {
        appendLine("9.x store:")
        if (inventories.isEmpty()) {
            appendLine("  no event streams")
        }
        inventories.forEach { inventory ->
            appendLine(
                "  ${inventory.aggregate}${inventory.strayIn?.let { " in $it" }.orEmpty()}: ${inventory.streams} streams, " +
                    "${inventory.events.values.sum()} events of ${inventory.events.size} types",
            )
        }
        prepareKeys.forEach { (name, keys) -> appendLine("  PrepareKey $name: $keys keys") }
        compensation?.let { inventory ->
            appendLine(
                "  9.x compensation: ${inventory.unresolved.sumOf { it.executions }} unresolved executions of " +
                    "${inventory.unresolved.map { it.function }.distinct().size} functions, ${inventory.resolved} " +
                    "resolved (history, not imported)",
            )
        }
        problems.forEach { appendLine("PROBLEM $it") }
        warnings.forEach { appendLine("WARNING $it") }
        append(if (passed) "Mapping check passed." else "Mapping check failed: ${problems.size} problems.")
    }
}
