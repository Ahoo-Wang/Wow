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

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * A column as `system.columns` reads it: its [name] and its [type]; for a column ClickHouse computes on insert
 * (`MATERIALIZED`), [computed] is its comment, null for a stored one. A stored column the Sink expects that Wow added
 * within the format has its [added] default, which `ddl: auto` adds it with to a table that lacks it; null for a column
 * every table of the format has.
 */
@InternalWowApi
data class ClickHouseColumn(
    val name: String,
    val type: String,
    val computed: String? = null,
    val added: String? = null,
)
