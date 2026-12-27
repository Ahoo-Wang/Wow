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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.DistributedFinal
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Table-driven contract for [ClickHouseTable.supportsFinal] and [DistributedFinal]:
 * merging MergeTree engines (including `Replicated*` / `Shared*`), `Distributed` tables whose local engine merges and
 * whose sharding key names columns of the local sorting key only using accepted deterministic expressions, and
 * fail-closed rejection of misaligned, non-deterministic, disallowed, missing, or uninspectable local tables.
 */
class ClickHouseTableSupportsFinalTest {
    private fun table(
        engine: String,
        engineFull: String = "",
        localEngine: String? = null,
        localSortingKey: String? = null,
    ) = ClickHouseTable("db", "t", engine, emptyList(), engineFull, localEngine, localSortingKey)

    @ParameterizedTest
    @ValueSource(
        strings = [
            "ReplacingMergeTree",
            "CollapsingMergeTree",
            "VersionedCollapsingMergeTree",
            "SummingMergeTree",
            "AggregatingMergeTree",
            "CoalescingMergeTree",
            "ReplicatedReplacingMergeTree",
            "ReplicatedCollapsingMergeTree",
            "ReplicatedVersionedCollapsingMergeTree",
            "ReplicatedSummingMergeTree",
            "ReplicatedAggregatingMergeTree",
            "ReplicatedCoalescingMergeTree",
            "SharedReplacingMergeTree",
            "SharedCollapsingMergeTree",
            "SharedVersionedCollapsingMergeTree",
            "SharedSummingMergeTree",
            "SharedAggregatingMergeTree",
            "SharedCoalescingMergeTree",
        ],
    )
    fun `merging MergeTree engines and their replicated or shared variants should support FINAL`(engine: String) {
        table(engine).supportsFinal.assert().isTrue()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "MergeTree",
            "ReplicatedMergeTree",
            "SharedMergeTree",
            "Memory",
            "Log",
            "TinyLog",
            "StripeLog",
            "View",
            "MaterializedView",
            "Null",
            "Dictionary",
            "ReplicatedSharedReplacingMergeTree",
        ],
    )
    fun `non-merging engines should not support FINAL`(engine: String) {
        table(engine).supportsFinal.assert().isFalse()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Distributed('default', 'db', 't_local', id)",
            "Distributed('default', 'db', 't_local', `tenant_id`)",
            "Distributed('default', 'db', 't_local', \"tenant_id\")",
            "Distributed('default', 'db', 't_local', random_seed)",
            "Distributed('default', 'db', 't_local', sipHash64(id))",
            "Distributed('{cluster}', `default`, `shop__order__state_local`, sipHash64(tenant_id, aggregate_id))",
            "Distributed('default', currentDatabase(), 't_local', cityHash64(tenant_id, id))",
            "Distributed('default', 'db', 't_local', intHash64(id))",
            "Distributed('default', 'db', 't_local', xxHash64(concat(tenant_id, ':', id)))",
            "Distributed('c,1', 'd''b', 't_local', cityHash64(`tenant_id`, id) % 16)",
            "Distributed('c', 'd\\'b', 't_local', sipHash64(id), 'policy_a')",
            "Distributed('c', 'db', 't_local', sipHash64(id)) SETTINGS fsync_after_insert = 1",
            "Distributed('c', 'db', 't_local', 1)",
        ],
    )
    fun `Distributed tables with sorting-key-aligned sharding keys over merging local engines should support FINAL`(
        engineFull: String,
    ) {
        val sortingKey = "tenant_id, aggregate_id, id, random_seed"
        table("Distributed", engineFull, localEngine = "ReplacingMergeTree", localSortingKey = sortingKey)
            .supportsFinal.assert().isTrue()
        table("Distributed", engineFull, localEngine = "ReplicatedReplacingMergeTree", localSortingKey = sortingKey)
            .supportsFinal.assert().isTrue()
        table("Distributed", engineFull, localEngine = "SharedCollapsingMergeTree", localSortingKey = sortingKey)
            .supportsFinal.assert().isTrue()
        // Without an inspected local table, FINAL must fail closed.
        table("Distributed", engineFull).supportsFinal.assert().isFalse()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "Distributed('default', 'db', 't_local', sipHash64(id))",
            "Distributed('default', 'db', 't_local', id)",
            "Distributed('default', 'db', 't_local', sipHash64(tenant_id, owner_id))",
            "Distributed('default', 'db', 't_local', sipHash64(tenant_id, aggregate_id, version))",
            "Distributed('default', 'db', 't_local', xxHash64(concat(tenant_id, ':', status)))",
            "Distributed('default', 'db', 't_local', cityHash64(commit_time))",
            "Distributed('default', 'db', 't_local', `id`)",
        ],
    )
    fun `Distributed tables with deterministic sharding keys outside the local sorting key should reject FINAL`(
        engineFull: String,
    ) {
        val t = table(
            "Distributed",
            engineFull,
            localEngine = "ReplacingMergeTree",
            localSortingKey = "tenant_id, aggregate_id, toDate(commit_time)",
        )
        t.supportsFinal.assert().isFalse()
        val verdict = t.finalVerdict as DistributedFinal.Verdict.Unsupported
        verdict.reason.assert().contains("outside the local sorting key")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "MergeTree()",
            "Distributed('default', 'db', 't_local')",
            "Distributed('default', 'db', 't_local', )",
            "Distributed('default', 'db', 't_local', , 'policy')",
            "Distributed('default', 'db', 't_local', id, 'policy', 'extra')",
            "Distributed('default', 'db', 't_local', sipHash64(id)",
            "Distributed('default', 'db', 't_local', sipHash64(id)))",
            "Distributed('default', 'db', 't_local', 'unclosed)",
            "Distributed('default', 'db', 't_local', 'literal_only')",
            "Distributed('default', 'db', 't_local', ())",
            "Distributed('default', 'db', 't_local', rand())",
            "Distributed('default', 'db', 't_local', RAND())",
            "Distributed('default', 'db', 't_local', rand64())",
            "Distributed('default', 'db', 't_local', randCanonical())",
            "Distributed('default', 'db', 't_local', canonicalRand())",
            "Distributed('default', 'db', 't_local', shardNum())",
            "Distributed('default', 'db', 't_local', shardCount())",
            "Distributed('default', 'db', 't_local', transactionID())",
            "Distributed('default', 'db', 't_local', transactionLatestSnapshot())",
            "Distributed('default', 'db', 't_local', transactionOldestSnapshot())",
            "Distributed('default', 'db', 't_local', queryStartTime())",
            "Distributed('default', 'db', 't_local', initialQueryStartTime())",
            "Distributed('default', 'db', 't_local', getServerPort('tcp_port'))",
            "Distributed('default', 'db', 't_local', serverTimeZone())",
            "Distributed('default', 'db', 't_local', filesystemFree())",
            "Distributed('default', 'db', 't_local', initialUser())",
            "Distributed('default', 'db', 't_local', authenticatedUser())",
            "Distributed('default', 'db', 't_local', sipHash64(id, canonicalRand()))",
            "Distributed('default', 'db', 't_local', randomString(8))",
            "Distributed('default', 'db', 't_local', generateUUIDv4())",
            "Distributed('default', 'db', 't_local', generateUUIDv7())",
            "Distributed('default', 'db', 't_local', now())",
            "Distributed('default', 'db', 't_local', now64(3))",
            "Distributed('default', 'db', 't_local', today())",
            "Distributed('default', 'db', 't_local', currentUser())",
            "Distributed('default', 'db', 't_local', rowNumberInBlock())",
            "Distributed('default', 'db', 't_local', dictGet('d', 'k', id))",
            "Distributed('default', 'db', 't_local', sleep(1))",
            "Distributed('default', 'db', 't_local', sipHash64(tenant_id, rand()))",
            "Distributed('default', 'db', 't_local', cityHash64(id, now()))",
            "Distributed('default', 'db', 't_local', `rand`())",
            "Distributed('default', 'db', 't_local', unknownHash(id))",
            "Distributed('default', 'db', 't_local', sipHash64())",
            "Distributed('default', 'db', 't_local', NULL)",
            "Distributed('default', 'db', 't_local', CURRENT_TIMESTAMP)",
            "Distributed('default', 'db', 't_local', id; DROP TABLE x)",
            "Distributed('default', 'db', 't_local', id -- comment)",
            "Distributed('default', 'db', 't_local', id /* comment */)",
            "Distributed('default', 'db', 't_local', id */)",
        ],
    )
    fun `Distributed tables with missing, malformed, or disallowed sharding keys should reject FINAL`(
        engineFull: String,
    ) {
        val sortingKey = "tenant_id, id"
        table("Distributed", engineFull).supportsFinal.assert().isFalse()
        table("Distributed", engineFull, localEngine = "ReplacingMergeTree", localSortingKey = sortingKey)
            .supportsFinal.assert().isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["MergeTree", "ReplicatedMergeTree", "SharedMergeTree", "Memory", "Log", "Distributed"])
    fun `Distributed tables over a non-merging local engine should reject FINAL`(localEngine: String) {
        val engineFull = "Distributed('default', 'db', 't_local', sipHash64(tenant_id, id))"
        val t = table("Distributed", engineFull, localEngine = localEngine, localSortingKey = "tenant_id, id")
        t.supportsFinal.assert().isFalse()
        if (localEngine == "Distributed") {
            t.finalVerdict.assert().isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
        } else {
            t.finalVerdict.assert().isEqualTo(DistributedFinal.Verdict.Direct)
        }
    }

    @Test
    fun `DistributedFinal should parse sorting keys and resolve concrete local targets`() {
        DistributedFinal.sortingKeyColumns("tenant_id, aggregate_id")
            .assert().containsExactly("tenant_id", "aggregate_id")
        DistributedFinal.sortingKeyColumns("(tenant_id, `aggregate_id` DESC, toDate(commit_time))")
            .assert().containsExactly("tenant_id", "aggregate_id")
        DistributedFinal.sortingKeyColumns("tuple()").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("").assert().isEmpty()

        DistributedFinal.localTarget("analytics", "Distributed('default', 'bi', 'orders_local', sipHash64(id))")
            .assert().isEqualTo("bi" to "orders_local")
        DistributedFinal.localTarget("analytics", "Distributed('default', `bi`, `orders_local`, id)")
            .assert().isEqualTo("bi" to "orders_local")
        DistributedFinal.localTarget("analytics", "Distributed(c, default, orders_local, rand())")
            .assert().isEqualTo("default" to "orders_local")
        DistributedFinal.localTarget("analytics", "Distributed('default', currentDatabase(), 'orders_local', id)")
            .assert().isEqualTo("analytics" to "orders_local")
        // An empty database means the cluster's default database in ClickHouse, so verdicts fail closed by default.
        DistributedFinal.localTarget("analytics", "Distributed('default', '', 'orders_local', id)")
            .assert().isNull()
        DistributedFinal.localTarget("shop", "Distributed('c', '', 'orders_local')")
            .assert().isNull()
        DistributedFinal.evaluate(
            "Distributed",
            "Distributed('default', '', 'orders_local', sipHash64(id))",
            localEngine = null,
            localSortingKey = null,
        ).assert().isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
        DistributedFinal.shardingKeyProblem("", "id").assert().contains("no sharding key")
        DistributedFinal.shardingKeyProblem("'unclosed", "id").assert().contains("unsupported sharding key")
        DistributedFinal.shardingKeyProblem("`unclosed", "id").assert().contains("unsupported sharding key")
    }

    @Test
    fun `DistributedFinal localTarget handles opt-in empty database, macro chars, escapes, and rejections`() {
        // Conservative callers (such as catalog spread linking) may opt in to resolving '' and quoted special chars.
        DistributedFinal.localTarget("shop", "Distributed('c', '', 'orders_local')", emptyDatabase = "shop")
            .assert().isEqualTo("shop" to "orders_local")
        DistributedFinal.localTarget("shop", "Distributed('c', 'db(1)', 'part{2}')")
            .assert().isNull()
        DistributedFinal.localTarget("shop", "Distributed('c', 'db(1)', 'part{2}')", allowMacroChars = true)
            .assert().isEqualTo("db(1)" to "part{2}")
        // Bracketed array sharding keys keep their commas inside the 4th argument rather than inflating arg count.
        DistributedFinal.localTarget("shop", "Distributed('c', 'shop', 'part', [a, b, c][1])")
            .assert().isEqualTo("shop" to "part")
        DistributedFinal.localTarget("shop", "Distributed('c', 'shop', 'part', [a, b)")
            .assert().isNull()
        // Escaped quotes and backslashes inside quoted database/table names unescape once cleanly.
        DistributedFinal.localTarget("shop", "Distributed('a, b', 'it\\'s', 'x\\\\y')")
            .assert().isEqualTo("it's" to "x\\y")
        DistributedFinal.localTarget("shop", "Distributed('a', 'it''s', `a``b`)")
            .assert().isEqualTo("it's" to "a`b")
        // Macros, expressions, blank unquoted args, whitespace-only names, and empty table names stay rejected.
        DistributedFinal.localTarget("analytics", "Distributed('{cluster}', '{database}', 'orders_local', id)")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('{cluster}', 'bi', '{table}', id)")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('c', concat('a', 'b'), 'orders_local')")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('default', , 'orders_local', id)")
            .assert().isNull()
        DistributedFinal.localTarget(
            "analytics",
            "Distributed('default', , 'orders_local', id)",
            emptyDatabase = "analytics",
        ).assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('default', '   ', 'orders_local', id)")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('default', 'bi', '', id)")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "Distributed('default', 'bi')")
            .assert().isNull()
        DistributedFinal.localTarget("analytics", "MergeTree()")
            .assert().isNull()
    }

    @Test
    fun `DistributedFinal should handle grouping, unary minus, quoted functions, sorting key modifiers, and malformed syntax`() {
        val sorting = "tenant_id, id"
        // Valid expressions: parenthesized, arithmetic, unary minus, quoted allowed function, string literal in call.
        listOf(
            "(id)",
            "(tenant_id + 1) % 8",
            "-id",
            "`sipHash64`(tenant_id, id)",
            "\"cityHash64\"(id)",
            "sipHash64(tenant_id, 'salt', (id * 2) - 1)",
        ).forEach { expr ->
            DistributedFinal.shardingKeyProblem(expr, sorting).assert().describedAs(expr).isNull()
        }

        // Malformed / disallowed expressions: unclosed parens, trailing operators, float/bad int, empty quotes, comments.
        listOf(
            "(id",
            "id)",
            "id +",
            "id + 'a'",
            "'a' + 1",
            "1.5",
            "1abc",
            "``",
            "\"\"",
            "sipHash64(id, )",
            "sipHash64(id",
            "sipHash64(id extra)",
            "sipHash64(id, 'unclosed)",
            "id + /* comment */ 1",
            "/* comment */ id",
            "-",
            "sipHash64(tenant_id) + 1 -- trailing",
        ).forEach { expr ->
            DistributedFinal.shardingKeyProblem(expr, sorting).assert().describedAs(expr)
                .contains("unsupported sharding key")
        }

        // Sorting-key parsing edge cases: quotes, modifiers, multiple top-level parens, unclosed/unbalanced parens, keywords.
        DistributedFinal.sortingKeyColumns("`tenant_id` ASC NULLS FIRST, \"id\" DESC NULLS LAST")
            .assert().containsExactly("tenant_id", "id")
        DistributedFinal.sortingKeyColumns("(a), (b)").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("('a,b'), tenant_id").assert().containsExactly("tenant_id")
        DistributedFinal.sortingKeyColumns("(tenant_id").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("tenant_id)").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("toString(`a,b`), tenant_id").assert().containsExactly("tenant_id")
        DistributedFinal.sortingKeyColumns("NULL, `a` extra, `unclosed").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("('unclosed").assert().isEmpty()
        DistributedFinal.sortingKeyColumns("arr[1, leaked, 2], tenant_id").assert().containsExactly("tenant_id")
        DistributedFinal.sortingKeyColumns("arr[1, 2, tenant_id").assert().isEmpty()

        // Malformed local targets.
        DistributedFinal.localTarget("db", "Distributed('c', 'a'extra, 't', id)").assert().isNull()
        DistributedFinal.localTarget("db", "Distributed('c', 123, 't', id)").assert().isNull()
        DistributedFinal.localTarget("db", "Distributed('c', 'db', 't', id, 'p', 'extra')").assert().isNull()
        DistributedFinal.localTarget("db", "Distributed('c', 'unclosed, 't', id)").assert().isNull()

        // Direct default-arg evaluate calls.
        DistributedFinal.evaluate("MergeTree", "MergeTree").assert().isEqualTo(DistributedFinal.Verdict.Direct)
        DistributedFinal.evaluate("ReplacingMergeTree", "ReplacingMergeTree").assert()
            .isEqualTo(DistributedFinal.Verdict.Final)
        DistributedFinal.evaluate("Distributed", "Distributed('c', 'db', 't', id)").assert()
            .isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
    }

    @Test
    fun `Distributed over indirect local engines should be refused while plain storage engines return Direct`() {
        listOf("View", "MaterializedView", "Merge", "Buffer", "Distributed").forEach { localEngine ->
            val verdict = DistributedFinal.evaluate(
                engine = "Distributed",
                engineFull = "Distributed('c', 'db', 'local_t', sipHash64(id))",
                localEngine = localEngine,
                localSortingKey = "id",
            )
            verdict.assert().describedAs(localEngine).isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
            (verdict as DistributedFinal.Verdict.Unsupported).reason.assert().contains(localEngine)
        }
        listOf("MergeTree", "ReplicatedMergeTree", "SharedMergeTree", "Memory", "Log", "TinyLog", "StripeLog")
            .forEach { localEngine ->
                DistributedFinal.evaluate(
                    engine = "Distributed",
                    engineFull = "Distributed('c', 'db', 'local_t', rand())",
                    localEngine = localEngine,
                    localSortingKey = "id",
                ).assert().describedAs(localEngine).isEqualTo(DistributedFinal.Verdict.Direct)
            }
    }

    @Test
    fun `only plain storage engines and views should be read directly`() {
        listOf("MergeTree", "ReplicatedMergeTree", "SharedMergeTree", "Memory", "Log", "TinyLog", "StripeLog", "View")
            .forEach { table(it).finalVerdict.assert().describedAs(it).isEqualTo(DistributedFinal.Verdict.Direct) }
        listOf("GraphiteMergeTree", "ReplicatedGraphiteMergeTree")
            .forEach { table(it).finalVerdict.assert().describedAs(it).isEqualTo(DistributedFinal.Verdict.Final) }
        // Forwarding engines point at other ClickHouse tables; external or unknown engines must be copied to MergeTree.
        listOf("Merge", "Buffer", "Alias", "StorageProxy", "LiveView", "WindowView").forEach { engine ->
            val t = table(engine, "$engine('db', 'orders_.*')")
            t.supportsFinal.assert().describedAs(engine).isFalse()
            val verdict = t.finalVerdict
            verdict.assert().describedAs(engine).isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
            (verdict as DistributedFinal.Verdict.Unsupported).reason.assert()
                .contains("[$engine]", "underlying storage cannot be verified", "read the table behind it instead")
        }
        listOf("MaterializedView", "Dictionary", "Join", "Set", "Null", "URL", "Remote", "PostgreSQL", "FutureEngine", "")
            .forEach { engine ->
                val t = table(engine, "$engine('db', 'orders_.*')")
                t.supportsFinal.assert().describedAs(engine).isFalse()
                val verdict = t.finalVerdict
                verdict.assert().describedAs(engine).isInstanceOf(DistributedFinal.Verdict.Unsupported::class.java)
                (verdict as DistributedFinal.Verdict.Unsupported).reason.assert()
                    .contains(
                        "[$engine]",
                        "underlying storage cannot be verified",
                        "copy its rows into a MergeTree table",
                    )
            }
    }
}
