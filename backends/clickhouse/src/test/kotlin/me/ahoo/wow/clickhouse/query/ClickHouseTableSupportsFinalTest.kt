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
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Table-driven contract for [ClickHouseTable.supportsFinal] and [DistributedEngine]:
 * merging MergeTree engines (including `Replicated*` / `Shared*`), `Distributed` tables with deterministic sharding
 * keys, and fail-closed rejection of non-deterministic, missing, or malformed sharding keys and non-merging engines.
 */
class ClickHouseTableSupportsFinalTest {
    private fun table(engine: String, engineFull: String = "", localEngine: String? = null) =
        ClickHouseTable("db", "t", engine, emptyList(), engineFull, localEngine)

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
    fun `Distributed tables with deterministic sharding keys should support FINAL`(engineFull: String) {
        table("Distributed", engineFull).supportsFinal.assert().isTrue()
        table("Distributed", engineFull, localEngine = "ReplacingMergeTree").supportsFinal.assert().isTrue()
        table("Distributed", engineFull, localEngine = "ReplicatedReplacingMergeTree").supportsFinal.assert().isTrue()
        table("Distributed", engineFull, localEngine = "SharedCollapsingMergeTree").supportsFinal.assert().isTrue()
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
            "Distributed('default', 'db', 't_local', NULL)",
            "Distributed('default', 'db', 't_local', CURRENT_TIMESTAMP)",
            "Distributed('default', 'db', 't_local', id; DROP TABLE x)",
            "Distributed('default', 'db', 't_local', id -- comment)",
            "Distributed('default', 'db', 't_local', id /* comment */)",
            "Distributed('default', 'db', 't_local', id */)",
        ],
    )
    fun `Distributed tables with missing, malformed, or non-deterministic sharding keys should reject FINAL`(
        engineFull: String,
    ) {
        table("Distributed", engineFull).supportsFinal.assert().isFalse()
        table("Distributed", engineFull, localEngine = "ReplacingMergeTree").supportsFinal.assert().isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["MergeTree", "ReplicatedMergeTree", "SharedMergeTree", "Memory", "Log", "Distributed"])
    fun `Distributed tables over a non-merging local engine should reject FINAL`(localEngine: String) {
        val engineFull = "Distributed('default', 'db', 't_local', sipHash64(tenant_id, id))"
        table("Distributed", engineFull, localEngine = localEngine).supportsFinal.assert().isFalse()
    }

    @Test
    fun `DistributedEngine should resolve concrete local targets and skip macros or malformed definitions`() {
        DistributedEngine.localTarget("analytics", "Distributed('default', 'bi', 'orders_local', sipHash64(id))")
            .assert().isEqualTo("bi" to "orders_local")
        DistributedEngine.localTarget("analytics", "Distributed('default', `bi`, `orders_local`, id)")
            .assert().isEqualTo("bi" to "orders_local")
        DistributedEngine.localTarget("analytics", "Distributed('default', currentDatabase(), 'orders_local', id)")
            .assert().isEqualTo("analytics" to "orders_local")
        DistributedEngine.localTarget("analytics", "Distributed('{cluster}', '{database}', 'orders_local', id)")
            .assert().isNull()
        DistributedEngine.localTarget("analytics", "Distributed('{cluster}', 'bi', '{table}', id)")
            .assert().isNull()
        DistributedEngine.localTarget("analytics", "Distributed('default', '', 'orders_local', id)")
            .assert().isNull()
        DistributedEngine.localTarget("analytics", "Distributed('default', 'bi')")
            .assert().isNull()
        DistributedEngine.localTarget("analytics", "MergeTree()")
            .assert().isNull()
        DistributedEngine.isDeterministic("").assert().isFalse()
        DistributedEngine.isDeterministic("'unclosed").assert().isFalse()
        DistributedEngine.isDeterministic("`unclosed").assert().isFalse()
    }
}
