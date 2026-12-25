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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** Unit tests for the shared root lexical helpers in [ClickHouseSql]. */
class ClickHouseSqlTest {
    @Test
    fun `identifier, qualified, and literal escape backslashes and quotes`() {
        ClickHouseSql.identifier("orders").assert().isEqualTo("`orders`")
        ClickHouseSql.identifier("""a\`b""").assert().isEqualTo("""`a\\\`b`""")
        ClickHouseSql.qualified("shop`db", "order\\tbl").assert().isEqualTo("""`shop\`db`.`order\\tbl`""")
        ClickHouseSql.literal("it's \\ here").assert().isEqualTo("""'it\'s \\ here'""")
    }

    @Test
    fun `isQuote, scanQuoted, and unquote handle escapes and malformed inputs`() {
        ClickHouseSql.isQuote('\'').assert().isTrue()
        ClickHouseSql.isQuote('`').assert().isTrue()
        ClickHouseSql.isQuote('"').assert().isTrue()
        ClickHouseSql.isQuote('a').assert().isFalse()

        ClickHouseSql.scanQuoted("plain", 0).assert().isNull()
        ClickHouseSql.scanQuoted("'a'", 5).assert().isNull()
        ClickHouseSql.scanQuoted("'unclosed", 0).assert().isNull()

        ClickHouseSql.unquote("'it''s \\'ok\\''").assert().isEqualTo("it's 'ok'")
        ClickHouseSql.unquote("`col``name`").assert().isEqualTo("col`name")
        ClickHouseSql.unquote("\"quoted\"").assert().isEqualTo("quoted")
        ClickHouseSql.unquote("").assert().isNull()
        ClickHouseSql.unquote("bare").assert().isNull()
        ClickHouseSql.unquote("'a' trailing").assert().isNull()
        ClickHouseSql.unquote("'unclosed").assert().isNull()
    }

    @Test
    fun `unwrapParentheses removes exactly one outer layer and rejects non-wrapping parens`() {
        ClickHouseSql.unwrapParentheses("(a, b)").assert().isEqualTo("a, b")
        ClickHouseSql.unwrapParentheses("  ((a, b))  ").assert().isEqualTo("(a, b)")
        ClickHouseSql.unwrapParentheses("(')')").assert().isEqualTo("')'")
        ClickHouseSql.unwrapParentheses("(a) + (b)").assert().isNull()
        ClickHouseSql.unwrapParentheses("a, b").assert().isNull()
        ClickHouseSql.unwrapParentheses("(").assert().isNull()
        ClickHouseSql.unwrapParentheses("('unclosed)").assert().isNull()
        ClickHouseSql.unwrapParentheses("((a)").assert().isNull()
    }

    @Test
    fun `splitTopLevel respects quotes, parentheses, and brackets and rejects unbalanced input`() {
        ClickHouseSql.splitTopLevel("a, b, c").assert().containsExactly("a", " b", " c")
        ClickHouseSql.splitTopLevel("arr[1, 2], fn(a, b), 'x,y'").assert()
            .containsExactly("arr[1, 2]", " fn(a, b)", " 'x,y'")
        ClickHouseSql.splitTopLevel("nested([1, (2, 3)], 'a]b'), id").assert()
            .containsExactly("nested([1, (2, 3)], 'a]b')", " id")
        ClickHouseSql.splitTopLevel("a, [1, 2").assert().isNull()
        ClickHouseSql.splitTopLevel("a, 1, 2]").assert().isNull()
        ClickHouseSql.splitTopLevel("a, ([)]").assert().isNull()
        ClickHouseSql.splitTopLevel("a, (1, 2").assert().isNull()
        ClickHouseSql.splitTopLevel("a, 1, 2)").assert().isNull()
        ClickHouseSql.splitTopLevel("a, 'unclosed").assert().isNull()
    }

    @Test
    fun `indexOfKeyword matches unquoted top-level whole words case-sensitively`() {
        ClickHouseSql.indexOfKeyword("ORDER BY id TTL commit_time", "TTL").assert().isEqualTo(12)
        ClickHouseSql.indexOfKeyword("ORDER BY id\nTTL commit_time", "TTL").assert().isEqualTo(12)
        ClickHouseSql.indexOfKeyword("ORDER BY ttl TTL commit_time", "TTL").assert().isEqualTo(13)
        ClickHouseSql.indexOfKeyword("PARTITION BY ttl ORDER BY id", "TTL").assert().isNull()
        ClickHouseSql.indexOfKeyword("ORDER BY settings SETTINGS x = 1", "SETTINGS").assert().isEqualTo(18)
        ClickHouseSql.indexOfKeyword("Replicated('/path/ TTL /x') ORDER BY id", "TTL").assert().isNull()
        ClickHouseSql.indexOfKeyword("fn(TTL) ORDER BY [TTL] MY_TTL TTL_COL", "TTL").assert().isNull()
        ClickHouseSql.indexOfKeyword("TTL a WHERE note != ' SETTINGS ' SETTINGS x = 1", "SETTINGS", from = 3)
            .assert().isEqualTo(33)
        ClickHouseSql.indexOfKeyword("TTL a", "").assert().isNull()
        ClickHouseSql.indexOfKeyword("TTL a", "TTL", from = 10).assert().isNull()
        ClickHouseSql.indexOfKeyword("'unclosed TTL", "TTL").assert().isNull()
        ClickHouseSql.indexOfKeyword("TTL", "TTL").assert().isEqualTo(0)
    }
}
