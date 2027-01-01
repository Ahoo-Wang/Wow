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

package me.ahoo.wow.postgres

/** The key of a group append's statement: its partition, its one table, and how many streams it takes. */
internal data class SingleGroupKey(val partition: Int, val table: String, val size: Int)

/** The key of a group append's statement over several tables: its partition, the tables, and each stream's table. */
internal data class GroupKey(val partition: Int, val tables: List<String>, val branches: IntArrayKey)

/** The key of an append's statement across partitions: its tables, and each stream's table. */
internal data class AcrossKey(val tables: List<String>, val branches: IntArrayKey)

/** An array of ints compared by what it holds, its hash taken once: [values] is never changed after. */
internal class IntArrayKey(private val values: IntArray) {
    private val hash: Int = values.contentHashCode()
    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean = other is IntArrayKey && values.contentEquals(other.values)
}
