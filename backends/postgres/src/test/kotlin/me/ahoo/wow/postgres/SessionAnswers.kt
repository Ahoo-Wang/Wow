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
import io.mockk.mockk
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Statement

/**
 * Answers what a store asks a mocked connection it borrows, before anything else ([SESSION_PROBE]): its [isolation]
 * level and its `synchronous_commit` ([commit]), set by [source]. A mock that does not answer it is refused.
 */
internal fun Connection.answersSession(
    isolation: String? = "read committed",
    commit: String? = "on",
    source: String? = null,
) {
    val statement = mockk<Statement>(relaxed = true)
    statement.answersSession(isolation, commit, source)
    every { createStatement() } returns statement
}

/** [answersSession] for a connection whose test hands out its own statement. */
internal fun Statement.answersSession(
    isolation: String? = "read committed",
    commit: String? = "on",
    source: String? = null,
) {
    every { executeQuery(SESSION_PROBE) } answers {
        mockk<ResultSet>(relaxed = true) {
            every { next() } returnsMany listOf(true, false)
            every { getString(1) } returns isolation
            every { getString(2) } returns commit
            every { getString(3) } returns source
        }
    }
}
