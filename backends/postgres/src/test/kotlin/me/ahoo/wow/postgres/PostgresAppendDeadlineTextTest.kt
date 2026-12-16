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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class PostgresAppendDeadlineTextTest {
    @Test
    fun `an insert after its bound is one statement before it, with no SET LOCAL`() {
        PostgresAppendDeadline.prefixedText("INSERT INTO t VALUES (1)", 4_000).assert().isEqualTo(
            "SELECT set_config('statement_timeout', '4000', true), set_config('lock_timeout', '4000', true); " +
                "INSERT INTO t VALUES (1)",
        )
        PostgresAppendDeadline.PREFIX_STATEMENTS.assert().isEqualTo(1)
    }

    @Test
    fun `the same insert and bound use one kept text, and another bound its own`() {
        val sql = "INSERT INTO kept VALUES (1)"
        val first = PostgresAppendDeadline.prefixedText(sql, 4_000)
        // The same text, not an equal one: nothing is built again.
        PostgresAppendDeadline.prefixedText(String(sql.toCharArray()), 4_000).assert().isSameAs(first)
        val other = PostgresAppendDeadline.prefixedText(sql, 3_000)
        other.assert().isNotSameAs(first).contains("'3000'")
        PostgresAppendDeadline.prefixedText(sql, 3_000).assert().isSameAs(other)
    }

    @Test
    fun `an append's text is the kept one for what is left`() {
        var now = 1_000_000_000L
        val deadline = PostgresAppendDeadline(10_500) { now }
        val sql = "INSERT INTO left_now VALUES (1)"
        val first = deadline.prefixed(sql)
        first.assert().isSameAs(
            PostgresAppendDeadline.prefixedText(sql, PostgresAppendDeadline.serverMillis(deadline.left())),
        )
        // Advancing across a whole-second boundary switches to the kept text for the new remaining bound.
        now += TimeUnit.MILLISECONDS.toNanos(600)
        deadline.prefixed(sql).assert()
            .isNotSameAs(first)
            .isSameAs(PostgresAppendDeadline.prefixedText(sql, PostgresAppendDeadline.serverMillis(deadline.left())))
    }

    @Test
    fun `the kept texts are the most recently used, at most their bound`() {
        val first = PostgresAppendDeadline.prefixedText("INSERT INTO evicted VALUES (0)", 1_000)
        repeat(PostgresAppendDeadline.KEPT) {
            PostgresAppendDeadline.prefixedText("INSERT INTO evicted VALUES (${it + 1})", 1_000)
        }
        PostgresAppendDeadline.prefixedText("INSERT INTO evicted VALUES (0)", 1_000).assert().isNotSameAs(first)
    }
}
