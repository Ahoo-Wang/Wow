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

import me.ahoo.wow.spi.store.StorageNames

/**
 * Names of the database objects this module creates, as [StorageNames] makes them: per-context tables
 * (`wow_log_partition__<context>`), per-aggregate tables (`wow_log__<context>__<aggregate>`,
 * `wow_snapshot__<context>__<aggregate>`) and the names derived from them.
 */
internal object PostgresIdentifiers {
    /** PostgreSQL's identifier limit, in bytes; the names here are ASCII. */
    const val MAX_LENGTH = StorageNames.MAX_LENGTH

    /** [StorageNames.part]. */
    fun part(name: String): String = StorageNames.part(name)

    /** The per-context table of [context] under [prefix]: [StorageNames.of]. */
    fun of(prefix: String, context: String): String = StorageNames.of(prefix, context)

    /** The table of [aggregate] in [context] under [prefix]: [StorageNames.of]. */
    fun of(prefix: String, context: String, aggregate: String): String = StorageNames.of(prefix, context, aggregate)

    /** What `pg_class` is scanned by for the tables of [context] before [matchesContext]: [StorageNames.scanPrefix]. */
    fun scanPrefix(prefix: String, context: String): String = StorageNames.scanPrefix(prefix, context)

    /** Whether [name] is a per-aggregate table of [context] under [prefix]: [StorageNames.matchesContext]. */
    fun matchesContext(prefix: String, context: String, name: String): Boolean =
        StorageNames.matchesContext(prefix, context, name)

    /** [name] within [MAX_LENGTH]: [StorageNames.limited]. */
    fun limited(name: String): String = StorageNames.limited(name)

    /** The index or constraint [suffix] of the table [base], within [MAX_LENGTH]: [StorageNames.limited]. */
    fun limited(base: String, suffix: String): String = StorageNames.limited(base, suffix)
}
