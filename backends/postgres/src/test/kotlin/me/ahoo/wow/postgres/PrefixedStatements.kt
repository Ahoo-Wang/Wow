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

import io.mockk.every
import java.sql.PreparedStatement
import java.sql.ResultSet
import kotlin.time.Duration.Companion.minutes

/**
 * Answers this statement mock with [rows] whichever way it is run: a plain query (`executeQuery`), or an append's insert
 * prepared after its bound ([PostgresAppendDeadline.prefixed]), whose rows come after the bound's results
 * ([PostgresAppendDeadline.query]). [rows] runs once an execution, and may throw what the statement fails with.
 */
internal fun PreparedStatement.answering(rows: () -> ResultSet) {
    var last: ResultSet? = null
    every { executeQuery() } answers { rows() }
    // The bound's SELECT answers rows of its own first, then the insert its rows.
    every { execute() } answers {
        last = rows()
        true
    }
    every { moreResults } returns true
    every { resultSet } answers { checkNotNull(last) }
}

/**
 * A deadline no runner reaches, for a test that drives the appenders directly and is not about the bound
 * ([PostgresAppendDeadline]): a mocked group of thousands of streams takes seconds on a loaded runner, which the
 * production default of 5 seconds would cut short.
 */
internal fun unreachedDeadline(): PostgresAppendDeadline = PostgresAppendDeadline(UNREACHED.inWholeMilliseconds)

private val UNREACHED = 10.minutes
