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

/** How PostgreSQL's batch statements (a group append, a batch of snapshot saves) bind their rows. */
internal object PostgresBatches {
    /**
     * The rows above which a batch statement binds each column as one array, one text whatever its size, rather than a
     * list of values, a text a size. Small batches (`1..8` rows) repeat a handful of sizes, stay in PGJDBC's statement
     * cache, and run with simple `VALUES` lists. Above 8 rows, every batch size shares one fixed `unnest(...)` plan
     * prepared once per table shape, avoiding 50+ distinct `VALUES` plans, PGJDBC `Parser.parseJdbcSql` cache churn, and
     * per-size PostgreSQL planning overhead across both single-partition and cross-partition appends and snapshot saves.
     */
    const val ARRAYS_ABOVE: Int = 8

    /** A statement whose parameters do not match what it binds: a defect of the statement, never a refused row. */
    const val INVALID_PARAMETER_VALUE: String = "22023"
}
