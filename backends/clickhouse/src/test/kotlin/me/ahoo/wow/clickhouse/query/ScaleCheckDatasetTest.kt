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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.clickhouse.sink.SinkFixtures
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetFiles
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.nameWithoutExtension

/**
 * Holds the access scale check's dataset (`test/benchmarks/harness/measure/transfer.account_rows.json`, which
 * `bench.sh measure` serves over a ClickHouse table it fills by hand) to this version's dataset checks, as
 * [me.ahoo.wow.clickhouse.sink.ScaleCheckDdlTest] holds its warehouse to the Sink (#7426). The file is read as a node
 * reads a dataset file and served as a node serves it over the ClickHouse dataset backend, whose sources know the
 * Sink's tables alone. Until it declared `"lineage": "none"`, its node served it unavailable (`source unknown`), every
 * timed query of the suite was answered 409, and the suite measured nothing: a key the checks come to require fails
 * here first.
 */
class ScaleCheckDatasetTest {
    @TempDir
    lateinit var config: Path

    @Test
    fun `the scale check's dataset should be served, not unavailable`() {
        val file = Path.of(checkNotNull(System.getProperty(PROPERTY)) { "The build sets $PROPERTY." })
        // Where measure.sh copies it: the node's dataset directory.
        Files.copy(file, config.resolve("wow").resolve("dataset").createDirectories().resolve(file.fileName))
        val name = QueryDataset.nameOf(file.nameWithoutExtension)
        val datasets = QueryDatasetFiles(config).loadAll(listOf(name))
        // A node of the benchmark's account, as the dataset is bound to it. Its table is read in memory, and what the
        // table holds is told by the ClickHouse dataset backend's sources, which know the account's Sink tables and
        // not the scale check's own, as on the benchmark's node.
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    ACCOUNT.context,
                    aggregates = listOf(AggregateManifest(ACCOUNT.name, state = StateManifest("#/\$defs/OrderState"))),
                ),
            ),
            defs = SinkFixtures.MANIFEST.defs,
        )
        val storage = InMemoryDatasetStorage(sources = ClickHouseDatasetSources(manifest, DATABASE))
        storage.put(TABLE, emptyList())
        QueryEngine.Builder(manifest).datasets(datasets, storage).build()
        checkNotNull(datasets[name]).unavailable.assert().describedAs("why $name is unavailable").isNull()
    }

    private companion object {
        const val PROPERTY = "wow-test.clickhouse.scale-check-dataset"
        const val DATABASE = "default"
        const val TABLE = "account_rows"
        val ACCOUNT = AggregateType("transfer", "account")
    }
}
