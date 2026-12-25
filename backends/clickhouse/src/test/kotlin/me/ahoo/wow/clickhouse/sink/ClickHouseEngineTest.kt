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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** A table's engine as `system.tables` reads it, compared with the Sink's (#8546). */
class ClickHouseEngineTest {
    private val state = ClickHouseEngine("ReplacingMergeTree", "version", "tenant_id, aggregate_id", "", null)
    private val ttl = "toDateTime(commit_time) + toIntervalSecond(2592000)"
    private val history =
        ClickHouseEngine("ReplacingMergeTree", null, "tenant_id, aggregate_id, version", "toYYYYMM(commit_time)", ttl)

    @Test
    fun `an engine's arguments, partition and TTL should be read from its full definition`() {
        ClickHouseEngine.of(
            "ReplacingMergeTree",
            "ReplacingMergeTree(version) ORDER BY (tenant_id, aggregate_id) SETTINGS index_granularity = 8192",
            "tenant_id, aggregate_id",
            "",
        ).assert().isEqualTo(state)
        ClickHouseEngine.of(
            "ReplacingMergeTree",
            "ReplacingMergeTree PARTITION BY toYYYYMM(commit_time) ORDER BY (tenant_id, aggregate_id, version) " +
                "TTL $ttl SETTINGS non_replicated_deduplication_window = 1000",
            "tenant_id, aggregate_id, version",
            "toYYYYMM(commit_time)",
        ).assert().isEqualTo(history)
    }

    @Test
    fun `a replicated or shared engine should be the same engine, its replication's arguments aside`() {
        ClickHouseEngine.of(
            "ReplicatedReplacingMergeTree",
            "ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/t', '{replica}', version) " +
                "ORDER BY (tenant_id, aggregate_id)",
            "tenant_id, aggregate_id",
            "",
        ).assert().isEqualTo(state)
        ClickHouseEngine.of(
            "SharedReplacingMergeTree",
            "SharedReplacingMergeTree('/clickhouse/tables/{uuid}/{shard}', '{replica}') PARTITION BY " +
                "toYYYYMM(commit_time) ORDER BY (tenant_id, aggregate_id, version) TTL $ttl",
            "tenant_id, aggregate_id, version",
            "toYYYYMM(commit_time)",
        ).assert().isEqualTo(history)
    }

    @Test
    fun `another engine, version, order or partition should each be named, the TTL compared apart`() {
        state.mismatch(state).assert().isNull()
        state.mismatch(state.copy(engine = "MergeTree", version = null)).assert()
            .isEqualTo("is a MergeTree, where the Sink makes a ReplacingMergeTree(version)")
        history.mismatch(history.copy(sortingKey = "tenant_id", partitionKey = "", ttl = null)).assert().isEqualTo(
            "is ordered by (tenant_id), where the Sink orders it by (tenant_id, aggregate_id, version) and " +
                "is partitioned by nothing, where the Sink partitions it by toYYYYMM(commit_time)",
        )
        state.copy(partitionKey = "toYYYYMM(commit_time)").mismatch(state).assert()
            .isEqualTo("is partitioned by nothing, where the Sink partitions it by toYYYYMM(commit_time)")
        history.ttlDiffers(history.copy(ttl = null)).assert().isTrue()
        val spaced = history.copy(ttl = "toDateTime(commit_time)  +\ntoIntervalSecond(2592000)")
        history.ttlDiffers(spaced).assert().isFalse()
    }

    @Test
    fun `an argument with parentheses of its own should stay one, and a TTL may end the definition`() {
        ClickHouseEngine.arguments("Distributed", "Distributed('{cluster}', db, t, sipHash64(tenant_id, aggregate_id))")
            .assert().containsExactly("'{cluster}'", "db", "t", "sipHash64(tenant_id, aggregate_id)")
        ClickHouseEngine.of("ReplacingMergeTree", "ReplacingMergeTree ORDER BY id TTL $ttl", "id", "").ttl
            .assert().isEqualTo(ttl)
        ClickHouseEngine.of("ReplacingMergeTree", "ReplacingMergeTree ORDER BY ttl TTL $ttl", "ttl", "").ttl
            .assert().isEqualTo(ttl)
        ClickHouseEngine.of("MergeTree", "MergeTree PARTITION BY ttl ORDER BY id", "id", "ttl").ttl
            .assert().isNull()
        state.mismatch(state.copy(version = "revision")).assert()
            .isEqualTo("is a ReplacingMergeTree(revision), where the Sink makes a ReplacingMergeTree(version)")
        ClickHouseEngine.of("Replicated", "Replicated", "", "").engine.assert().isEqualTo("Replicated")
    }

    @Test
    fun `an engine without arguments or a TTL should have none`() {
        ClickHouseEngine.of("MergeTree", "MergeTree ORDER BY tuple()", "", "").assert()
            .isEqualTo(ClickHouseEngine("MergeTree", null, "", "", null))
        ClickHouseEngine.of("MergeTree", "MergeTree() ORDER BY tuple()", "", "").assert()
            .isEqualTo(ClickHouseEngine("MergeTree", null, "", "", null))
        ClickHouseEngine.of(
            "ReplicatedReplacingMergeTree",
            "ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/a,b', '{replica}', version) " +
                "ORDER BY (tenant_id, aggregate_id)",
            "tenant_id, aggregate_id",
            "",
        ).assert().isEqualTo(state)
        ClickHouseEngine.of("View", "", "", "").version.assert().isNull()
    }

    @Test
    fun `a Distributed table's sharding key should reference columns of the local sorting key only`() {
        val distributed = state.copy(
            table = "`db`.`shop__order__state_local`",
            cluster = "'default'",
            shardingKey = "sipHash64(tenant_id, aggregate_id)",
        )
        state.mismatch(distributed).assert().isNull()
        state.mismatch(distributed.copy(shardingKey = "sipHash64(tenant_id)")).assert().isNull()
        history.mismatch(
            history.copy(
                table = "`db`.`shop__order__state_events_local`",
                cluster = "'default'",
                shardingKey = "sipHash64(tenant_id, aggregate_id)",
            ),
        ).assert().isNull()

        state.mismatch(distributed.copy(shardingKey = "sipHash64(id)")).assert()
            .contains("sipHash64(id)", "[id]", "outside the local sorting key (tenant_id, aggregate_id)")
        state.mismatch(distributed.copy(shardingKey = "sipHash64(owner_id)")).assert()
            .contains("sipHash64(owner_id)", "[owner_id]", "outside the local sorting key")
        state.mismatch(distributed.copy(shardingKey = "rand()")).assert()
            .contains("unsupported sharding key (rand())")
        state.mismatch(distributed.copy(shardingKey = null)).assert()
            .contains("has no sharding key")
        state.mismatch(ClickHouseEngine("Distributed", null, "", "", null)).assert()
            .contains("Distributed table whose local table cannot be inspected")
    }

    @Test
    fun `ttlOf ignores TTL and SETTINGS inside quotes and matches whole keywords across whitespace`() {
        ClickHouseEngine.of(
            "ReplicatedReplacingMergeTree",
            "ReplicatedReplacingMergeTree('/clickhouse/tables/ TTL /shard', '{replica}', version) " +
                "ORDER BY (tenant_id, aggregate_id)",
            "tenant_id, aggregate_id",
            "",
        ).ttl.assert().isNull()

        ClickHouseEngine.of(
            "ReplacingMergeTree",
            "ReplacingMergeTree ORDER BY id TTL commit_time + INTERVAL 1 DAY WHERE note != ' SETTINGS ' " +
                "SETTINGS index_granularity = 8192",
            "id",
            "",
        ).ttl.assert().isEqualTo("commit_time + INTERVAL 1 DAY WHERE note != ' SETTINGS '")

        ClickHouseEngine.of(
            "ReplacingMergeTree",
            "ReplacingMergeTree ORDER BY id\nTTL $ttl\nSETTINGS index_granularity = 8192",
            "id",
            "",
        ).ttl.assert().isEqualTo(ttl)
    }
}
