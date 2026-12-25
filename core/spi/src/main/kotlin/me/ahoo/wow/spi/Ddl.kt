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

import me.ahoo.wow.api.annotation.WowSpi

/**
 * How the framework manages the structures it owns: a store's tables, collections and indexes (the logs, snapshots,
 * timers, reservations, leases, checkpoints and the failure ledger, with their format records), the query
 * indexes the Manifest declares, the Kafka topics and the ClickHouse tables. One setting, `wow.ddl`, overridden by
 * `wow.stores.<store>.ddl`, `wow.kafka.ddl` and `wow.clickhouse.ddl`; each mode means the same everywhere.
 *
 * **Stored-format upgrade rule**: any breaking structural change (dropping, renaming or narrowing a column or field,
 * tightening a constraint, or changing stored semantics) must increment the structure's `wow_format` and roll out in
 * two minors—first a minor that reads both formats while still writing the old one, and only after every node runs it
 * a minor that writes the new format. Even under [NONE], stores still verify `wow_format` on existing structures and
 * refuse any format version this version of Wow cannot read.
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
@WowSpi
enum class Ddl {
    /** Creates what is missing, then checks the format of what exists: the default. */
    AUTO,

    /**
     * Creates nothing and checks that each structure exists in the format this version reads: for an account without
     * DDL rights, whose schema a migration or an earlier `auto` run created. A missing or incompatible one refuses the
     * startup, naming what is missing.
     */
    VALIDATE,

    /**
     * Skips DDL creation, migration and shape checks: the schema is someone else's, and a missing structure fails at
     * its first use. Skipping DDL does **not** skip `wow_format` compatibility checks: a store still refuses an
     * existing structure recorded at a format version this version of Wow cannot read. Nor does it skip the unique keys
     * writes rely on to refuse duplicate commits: on MongoDB a collection's unique keys are checked before its first
     * write that may insert, and on PostgreSQL a log table's version and request unique keys are checked before its
     * first append or void (every other PostgreSQL store's writes use `ON CONFLICT (<columns>)`, which PostgreSQL
     * refuses itself when the key is missing). Nor does it skip the check of PostgreSQL's `wow_database_life`: a store
     * whose snapshots its checkpoints cover refuses the startup, naming the statement that mends it, where that table
     * is missing, logged, or not the role's to read and write. Without it a crash that loses such snapshots would pass
     * unseen, where any other missing structure fails its first use.
     */
    NONE,
    ;

    /** Whether this mode creates what is missing: [AUTO]. */
    val creates: Boolean get() = this == AUTO

    /** Whether this mode checks what exists: [AUTO] and [VALIDATE]. */
    val checks: Boolean get() = this != NONE
}
