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

package me.ahoo.wow.query.json

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * A dataset's capability descriptor as the query route writes it (`GET /wow/dataset/{context}/{dataset}/query`, the
 * gateway's HTTP description in [QueryJson.mapper]), which `typescript/wow-client`'s `test/datasetNumbers.test.ts`
 * reads a dataset's exact numbers from (#8975): it fails when the committed fixture no longer says what the server
 * writes. The dataset holds each shape the client marks: an integer field with an alias, an array of objects whose
 * field is scoped to its element, and a map whose key pattern excludes a declared key.
 *
 * Regenerate the fixture, never edit it by hand:
 * `./gradlew :query:test --tests "*TypeScriptDatasetDescriptorTest" --rerun -Dwow-test.snapshot.update=true`.
 */
class TypeScriptDatasetDescriptorTest {
    @Test
    fun `the fixture should hold the descriptor a dataset's query route writes`() = runTest {
        val storage = InMemoryDatasetStorage()
        val dataset = QueryDataset.of(DatasetName.of("shop", "orders")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("orders", emptyList()))
            field("id") { types(QueryValueType.STRING) }
            field("tenant") { types(QueryValueType.STRING) }
            field("member") {
                types(QueryValueType.INTEGER)
                aliases("memberId")
            }
            field("lines") {
                kind(QueryValueKind.ARRAY)
                items {
                    kind(QueryValueKind.OBJECT)
                    property("sku") { types(QueryValueType.INTEGER) }
                }
            }
            field("attributes") {
                kind(QueryValueKind.OBJECT)
                property("count") { types(QueryValueType.INTEGER) }
                values { types(QueryValueType.INTEGER) }
            }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets)
        val schema = QuerySchemaCatalog(
            storages = storages,
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        ).schema(QueryModelRef.Dataset(dataset.name))
        val gateway = DefaultQueryGateway(
            QueryModelRef.Dataset(dataset.name),
            checkNotNull(storage.binding(dataset)).backend,
            FixedQueryModelSchemaProvider(schema),
        )
        val described = gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, DEFAULT_LIST_SIZE)
        val actual = QueryJson.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(described) + "\n"
        if (System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)) {
            FIXTURE.writeText(actual)
        }
        FIXTURE.readText().assert()
            .describedAs(
                "Regenerate $FIXTURE with ./gradlew :query:test --tests \"*TypeScriptDatasetDescriptorTest\" " +
                    "--rerun -Dwow-test.snapshot.update=true, then make typescript/wow-client follow until its " +
                    "datasetNumbers.test.ts passes.",
            )
            .isEqualTo(actual)
    }

    private companion object {
        const val DEFAULT_LIST_SIZE = 20
        val FIXTURE: Path =
            Path.of("..", "..", "typescript", "wow-client", "test", "fixtures", "dataset-descriptor.json")
    }
}
