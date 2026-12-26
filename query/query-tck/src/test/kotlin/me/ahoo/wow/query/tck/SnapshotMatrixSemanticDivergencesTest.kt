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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.tck.SnapshotMatrixCases.Companion.ELEMENT_RECORD_KEY_UNORDERED
import me.ahoo.wow.query.tck.SnapshotMatrixCases.Companion.OVERLONG_KEYWORD_SKIPPED
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Verifies the [SnapshotMatrixCases] semantic divergence branches for [ELEMENT_RECORD_KEY_UNORDERED] (#8007) and
 * [OVERLONG_KEYWORD_SKIPPED] (#8015) against both standard and diverging in-memory backend behavior.
 */
class SnapshotMatrixSemanticDivergencesTest {
    private val mapper = JsonMapper.builder().build()

    private fun harness(
        divergences: Set<String> = emptySet(),
        transformSnapshot: (SnapshotRecord) -> SnapshotRecord = { it },
        wrapBackend: (QueryBackend) -> QueryBackend = { it },
        skipsOverlongName: Boolean = false,
    ): SnapshotMatrixCases = object : SnapshotMatrixCases() {
        private val storage = InMemoryQueryStorage()

        override val semanticDivergences: Set<String> = divergences

        override val matrixColumn: String = WowColumns.MEMORY

        override suspend fun store(snapshots: List<SnapshotRecord>) {
            snapshots.map(transformSnapshot).forEach(storage::save)
        }

        override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
            storage.binding(type).let { base ->
                val adapter = if (skipsOverlongName) markOverlongName(base.storage) else base.storage
                QueryBackendBinding(wrapBackend(base.backend), adapter)
            }
    }

    private fun markOverlongName(delegate: QueryStorageAdapter): QueryStorageAdapter = object : QueryStorageAdapter {
        private val namePath = QueryPathTemplate.of(
            QueryPathSegment.Property("state"),
            QueryPathSegment.Property("name"),
        )

        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            val base = delegate.facts(logicalSchema)
            val updated = base.bindings.mapValues { (path, value) ->
                if (path == namePath) {
                    QueryValueBindings.of(
                        value.bindings,
                        value.projectionPath,
                        value.responsePath,
                        skipsOverlong = true,
                    )
                } else {
                    value
                }
            }
            return QueryStorageFacts(
                bindings = updated,
                capabilities = base.capabilities,
                fullProjectionAvailable = base.fullProjectionAvailable,
                approximateMetrics = base.approximateMetrics,
                storage = base.storage,
                provisional = base.provisional,
            )
        }
    }

    /** Simulates a nested-document store that cannot order element ties by the enclosing record's key (#8007). */
    private class UnorderedElementBackend(private val delegate: QueryBackend) : QueryBackend by delegate {
        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> =
            delegate.aggregate(query, window).map { row ->
                if (query.query.elements.isEmpty()) return@map row
                val copy = row.deepCopy()
                for (field in listOf("any", "first", "last")) {
                    val value = copy.get(field)?.asString()
                    if (value == "Q") copy.put(field, "P") else if (value == "P") copy.put(field, "Q")
                }
                copy
            }
    }

    /** Simulates a keyword doc-value length cap (`ignore_above = 8,191`, #8015) that skips overlong strings. */
    private fun skipOverlongName(record: SnapshotRecord): SnapshotRecord {
        val tree = mapper.readTree(record.state) as? ObjectNode ?: return record
        val name = tree.get("name")?.asString() ?: return record
        if (name.length <= KEYWORD_IGNORE_ABOVE) return record
        tree.remove("name")
        return SnapshotRecord(
            ref = record.ref,
            version = record.version,
            schemaFingerprint = record.schemaFingerprint,
            state = mapper.writeValueAsString(tree),
            scope = record.scope,
            deleted = record.deleted,
            firstEventTime = record.firstEventTime,
            lastEventTime = record.lastEventTime,
            access = record.access,
            operator = record.operator,
            firstOperator = record.firstOperator,
            schedules = record.schedules,
        )
    }

    @Test
    fun `ANY_IN_ELEMENTS and EDGE_TIES_IN_ELEMENTS mark unordered nested ties out of contract when declared`() {
        val declared = harness(
            divergences = setOf(ELEMENT_RECORD_KEY_UNORDERED),
            wrapBackend = ::UnorderedElementBackend,
        )
        declared.`matrix - ANY inside elements is the first element by the record's key`()
        declared.`matrix - FIRST and LAST inside elements answer a tie by the record's key`()

        val undeclaredUnordered = harness(wrapBackend = ::UnorderedElementBackend)
        val anyFailure = runCatching {
            undeclaredUnordered.`matrix - ANY inside elements is the first element by the record's key`()
        }.exceptionOrNull()
        (anyFailure is AssertionError).assert().describedAs("$anyFailure").isTrue()
        anyFailure!!.message.assert().contains(SnapshotMatrixKnown.ANY_IN_ELEMENTS.key)

        val edgeFailure = runCatching {
            undeclaredUnordered.`matrix - FIRST and LAST inside elements answer a tie by the record's key`()
        }.exceptionOrNull()
        (edgeFailure is AssertionError).assert().describedAs("$edgeFailure").isTrue()
        edgeFailure!!.message.assert().contains(SnapshotMatrixKnown.EDGE_TIES_IN_ELEMENTS.key)

        val standard = harness()
        standard.`matrix - ANY inside elements is the first element by the record's key`()
        standard.`matrix - FIRST and LAST inside elements answer a tie by the record's key`()
    }

    @Test
    fun `OVERLONG_KEYWORD_ANY_EDGE asserts skipped fallback when OVERLONG_KEYWORD_SKIPPED is declared`() {
        val skippedDeclared = harness(
            divergences = setOf(OVERLONG_KEYWORD_SKIPPED),
            transformSnapshot = ::skipOverlongName,
            skipsOverlongName = true,
        )
        skippedDeclared.`matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`()

        // Declaring OVERLONG_KEYWORD_SKIPPED without schema skipsOverlong fails the schema check.
        val missingSchemaFact = harness(
            divergences = setOf(OVERLONG_KEYWORD_SKIPPED),
            transformSnapshot = ::skipOverlongName,
        )
        val missingFactFailure = runCatching {
            missingSchemaFact.`matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`()
        }.exceptionOrNull()
        (missingFactFailure is AssertionError).assert().describedAs("$missingFactFailure").isTrue()
        missingFactFailure!!.message.assert().contains("skipsOverlong must match OVERLONG_KEYWORD_SKIPPED")

        // Declaring OVERLONG_KEYWORD_SKIPPED still asserts the skipped answer rather than skipping the cell.
        val unskippedButDeclared = harness(divergences = setOf(OVERLONG_KEYWORD_SKIPPED), skipsOverlongName = true)
        val declaredMismatch = runCatching {
            unskippedButDeclared.`matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`()
        }.exceptionOrNull()
        (declaredMismatch is AssertionError).assert().describedAs("$declaredMismatch").isTrue()
        declaredMismatch!!.message.assert().contains(SnapshotMatrixKnown.OVERLONG_KEYWORD_ANY_EDGE.key)

        val skippedUndeclared = harness(transformSnapshot = ::skipOverlongName)
        val undeclaredMismatch = runCatching {
            skippedUndeclared.`matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`()
        }.exceptionOrNull()
        (undeclaredMismatch is AssertionError).assert().describedAs("$undeclaredMismatch").isTrue()
        undeclaredMismatch!!.message.assert().contains(SnapshotMatrixKnown.OVERLONG_KEYWORD_ANY_EDGE.key)

        val standard = harness()
        standard.`matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`()
    }

    private companion object {
        const val KEYWORD_IGNORE_ABOVE = 8_191
    }
}
