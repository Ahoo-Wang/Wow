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

package me.ahoo.wow.clickhouse

/**
 * What a read with `FINAL` answers never depends on the server's or the user's profile: each read sends these settings
 * off. Each makes `FINAL` faster by leaving out of the merge rows that a condition, or another partition, rules out,
 * and a row left out may be the one that replaces a row read: the superseded row is then answered as the current one.
 *
 * Their safe forms are ClickHouse's defaults at the minimum version ([ClickHouseServerVersion.MIN_VERSION]). A later
 * one reads skipping indexes exactly under `FINAL`, by a setting the minimum version does not know; such a read is
 * answered without them.
 */
internal object FinalReads {
    val SETTINGS: Map<String, String> = mapOf(
        "use_skip_indexes_if_final" to "0",
        "do_not_merge_across_partitions_select_final" to "0",
        "optimize_move_to_prewhere_if_final" to "0",
    )
}
