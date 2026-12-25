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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.api.query.annotation.SensitivityLevel.DISPLAY
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryScope
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryOperation
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * A dataset compares its identity and its eventTime raw (#7810): its identity is the target of id filters and the
 * tie-breaker of every list, page and cursor, its eventTime the order of FIRST and LAST metrics. So neither may be a
 * sensitive column, whether its declaration, its file or its table's source protects it; and a system-field filter is
 * gated as any comparison is, should a schema still protect the column it names.
 */
class DatasetSensitiveIdentityTest {
    private val storage = InMemoryDatasetStorage()

    private fun dataset(block: QueryDatasetBuilder.() -> Unit = {}): QueryDataset = QueryDataset.of(ORDERS) {
        tenant("tenant_id")
        owner("owner_id")
        identity("id")
        eventTime("at")
        storage(InMemoryDatasetStorage.binding(TABLE))
        listOf("id", "tenant_id", "owner_id", "at", "phone").forEach { field(it) { types(QueryValueType.STRING) } }
        block()
    }

    private fun engine(dataset: QueryDataset): QueryEngine =
        QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(dataset)), storage).build()

    @Test
    fun `a dataset that marks its identity or eventTime sensitive should be refused at either level`() {
        SensitivityLevel.entries.forEach { level ->
            ROLES.forEach { (field, role) ->
                assertThrows<IllegalArgumentException> { dataset { sensitive(field, level) } }.message.assert()
                    .contains("Dataset [shop.orders] names [$field] as its $role, but [$field] is sensitive ($level)")
                    .contains("the $role column cannot be sensitive")
            }
        }
        // Any other column may be.
        dataset { sensitive("phone", CONFIDENTIAL) }.identity.assert().isEqualTo(QueryField("id"))
    }

    @Test
    fun `a dataset file whose identity or eventTime is sensitive should not load`(@TempDir config: Path) {
        val directory = Files.createDirectories(config.resolve("wow").resolve("dataset"))
        ROLES.forEach { (field, role) ->
            Files.writeString(directory.resolve("shop.orders.json"), document(sensitive = field))
            val failure = assertThrows<QuerySchemaUnavailableException> { QueryDatasetFiles(config).load(ORDERS) }
            failure.cause!!.message.assert()
                .contains("Dataset [shop.orders] names [$field] as its $role, but [$field] is sensitive (DISPLAY)")
        }
        Files.writeString(directory.resolve("shop.orders.json"), document(sensitive = "phone"))
        QueryDatasetFiles(config).load(ORDERS).identity.assert().isEqualTo(QueryField("id"))
    }

    @Test
    fun `a dataset whose identity or eventTime its table's source protects should be refused, declaring nothing`() {
        ROLES.forEach { (field, role) ->
            storage.protect(TABLE, mapOf(field to QueryDatasetSource.Masked.of("state.$field", DISPLAY)))
            // The declaration marks nothing: the protection comes through the lineage alone.
            val declared = dataset()
            assertThrows<IllegalArgumentException> { engine(declared) }.message.assert()
                .contains("Dataset [shop.orders] names [$field] as its $role, but [$field] is sensitive (DISPLAY)")
                .contains("its table's source protects it")
            // One that joins the engine later is refused as it joins.
            storage.protect(TABLE, emptyMap())
            val datasets = QueryDatasets()
            QueryEngine.Builder(Manifest()).datasets(datasets, storage).build()
            storage.protect(TABLE, mapOf(field to QueryDatasetSource.Masked.of("state.$field", CONFIDENTIAL)))
            assertThrows<IllegalArgumentException> { datasets.put(declared) }.message.assert()
                .contains("names [$field] as its $role, but [$field] is sensitive (CONFIDENTIAL)")
            datasets[ORDERS].assert().isNull()
        }
        // The same dataset over a table whose source protects another column is served, that column masked.
        storage.protect(TABLE, mapOf("phone" to QueryDatasetSource.Masked.of("state.phone", CONFIDENTIAL)))
        engine(dataset()).datasets[ORDERS].assert().isNotNull()
    }

    @Test
    fun `a sensitive value inside or above the identity or eventTime should be refused, naming it`() {
        fun nested(block: QueryDatasetBuilder.() -> Unit) = dataset {
            listOf("pay", "payload", "payload.ref", "payload.phone").forEach {
                field(it) { types(QueryValueType.STRING) }
            }
            block()
        }
        assertThrows<IllegalArgumentException> {
            nested {
                identity("payload")
                sensitive("payload.phone", CONFIDENTIAL)
            }
        }.message.assert()
            .contains("names [payload] as its identity, but [payload.phone] is sensitive (CONFIDENTIAL)")
            .contains("in id filters and as the tie-breaker of every list, page and cursor")
        assertThrows<IllegalArgumentException> {
            nested {
                eventTime("payload.ref")
                sensitive("payload", DISPLAY)
            }
        }.message.assert()
            .contains("names [payload.ref] as its eventTime, but [payload] is sensitive (DISPLAY)")
            .contains("as the order of FIRST and LAST metrics")
        // A sibling of a sensitive value is not inside it.
        nested {
            identity("payload.ref")
            sensitive("payload.phone", CONFIDENTIAL)
        }.identity.assert().isEqualTo(QueryField("payload.ref"))
        // Nor is a column whose name only starts the same.
        nested {
            identity("pay")
            sensitive("payload", CONFIDENTIAL)
        }.identity.assert().isEqualTo(QueryField("pay"))
    }

    @Test
    fun `a model whose schema source protects its identity or eventTime should not be queried`() = runTest {
        storage.put(TABLE, emptyList())
        fun engine(vararg protectedFields: String): QueryEngine {
            val registration = QuerySchemaRegistration(
                QuerySchemaContext(ORDERS, QueryModel.DATASET),
                QuerySchemaDeclaration(
                    protectedFields.associate {
                        QueryField(it) to QueryFieldDeclaration(maskRule = DeclarationValue.Set(MaskRule(CONFIDENTIAL)))
                    },
                ),
            )
            return QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(dataset())), storage)
                .schemaSources(listOf(BeanQuerySchemaSource(listOf(registration)))).build()
        }
        ROLES.forEach { (field, role) ->
            val gateway = checkNotNull(engine(field).datasets[ORDERS])
            assertThrows<QuerySchemaConflictException> {
                gateway.count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS)
            }.message.assert()
                .contains("The $role [$field] of the")
                .contains("is protected (CONFIDENTIAL)")
        }
        // The same source protecting another column leaves the model queried.
        checkNotNull(engine("phone").datasets[ORDERS]).count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS)
            .count.assert().isEqualTo(0L)
    }

    /**
     * A dataset model whose schema protects its identity and owner columns, as a schema source of a higher priority
     * than the dataset's own declaration may: the dataset itself marks neither.
     */
    private val protectedSchema: QueryModelSchema = boundSchemaFixture(
        objectFixture(
            "id" to protectedString(),
            "tenant_id" to scalarFixture(),
            "owner_id" to protectedString(),
            "at" to scalarFixture(),
            "phone" to scalarFixture(),
        ),
        model = QueryModel.DATASET,
        profile = dataset().profile,
    )

    private suspend fun admit(
        query: CountQuery,
        caller: QueryCaller = QueryCaller.IN_PROCESS,
    ): AdmittedQuery<CountQuery> =
        QueryAdmission(ORDERS, model = QueryModel.DATASET)
            .admit(QueryOperation.COUNT, query, caller, { protectedSchema })

    private suspend fun violationOf(query: CountQuery): QueryViolation? = try {
        admit(query)
        null
    } catch (rejected: QuerySchemaValidationException) {
        rejected.violation
    }

    @Test
    fun `a caller's id filters on a protected identity should be refused`() = runTest {
        violationOf(CountQuery(IdFilter("o-1"))).assert()
            .isEqualTo(QueryViolation.ProtectedComparison(QueryField("id")))
        violationOf(CountQuery(IdsFilter(listOf("o-1", "o-2")))).assert()
            .isEqualTo(QueryViolation.ProtectedComparison(QueryField("id")))
        // Every system field is gated alike: the owner column its schema protects too.
        violationOf(CountQuery(OwnerIdFilter("u-1"))).assert()
            .isEqualTo(QueryViolation.ProtectedComparison(QueryField("owner_id")))
        // An unprotected one is compared as before.
        violationOf(CountQuery(TenantIdFilter("t-1"))).assert().isNull()
    }

    @Test
    fun `a dataset whose identity or scope key is masked by a LEFT MASK_COLUMNS access source is refused`() {
        fun accessSource(
            alias: String = "pay",
            role: DatasetAccessSourceRole = DatasetAccessSourceRole.LEFT,
            mode: DatasetJoinAccessMode = DatasetJoinAccessMode.MASK_COLUMNS,
            dependentColumns: Set<String> = setOf("id"),
        ) = QueryDatasetAccessSource.of(
            alias = alias,
            aggregate = AggregateType("pay", "payment"),
            role = role,
            mode = mode,
            accessColumnPrefix = "__access_${alias}_",
            rawAccessColumn = "__access_${alias}__raw",
            dependentColumns = dependentColumns,
        )

        // Masked identity, tenant, owner, space, and access.id are all refused, naming dataset, key, and aliases.
        listOf(
            "id" to "identity",
            "tenant_id" to "scope",
            "owner_id" to "scope",
            "space_id" to "scope",
            "agg_id" to "scope",
        ).forEach { (col, role) ->
            assertThrows<IllegalArgumentException> {
                dataset {
                    field("space_id") { types(QueryValueType.STRING) }
                    field("agg_id") { types(QueryValueType.STRING) }
                    space("space_id")
                    access("shop.order", "agg_id")
                    accessSource(accessSource(alias = "pay", dependentColumns = setOf(col)))
                    accessSource(accessSource(alias = "ship", dependentColumns = setOf(col)))
                }
            }.message.assert()
                .contains("Dataset [shop.orders]")
                .contains("[$col]")
                .contains(role)
                .contains("[pay, ship]")
                .contains("Name a column no masked source feeds, or join that source with RESTRICT.")
        }

        // RESTRICT, REFERENCE_ONLY, INNER, and unmasked columns are allowed.
        dataset {
            accessSource(accessSource(mode = DatasetJoinAccessMode.RESTRICT, dependentColumns = setOf("id")))
            accessSource(
                accessSource(
                    alias = "ref",
                    mode = DatasetJoinAccessMode.REFERENCE_ONLY,
                    dependentColumns = setOf("id"),
                ),
            )
            accessSource(
                accessSource(
                    alias = "inner_pay",
                    role = DatasetAccessSourceRole.INNER,
                    mode = DatasetJoinAccessMode.RESTRICT,
                    dependentColumns = setOf("id"),
                ),
            )
            accessSource(accessSource(alias = "other", dependentColumns = setOf("phone")))
        }.identity.assert().isEqualTo(QueryField("id"))
    }

    @Test
    fun `admission's own selection and scope on protected system fields should still pass`() = runTest {
        val caller = QueryCaller.IN_PROCESS.withSelection(IdFilter("o-1"))
            .withScope(QueryScope.of(authenticated = OwnerIdFilter("u-1")))
        val filter = admit(CountQuery(MatchAllFilter), caller).query.filter
        (filter as AndFilter).operands.map { it::class }.assert()
            .containsExactlyInAnyOrder(IdFilter::class, OwnerIdFilter::class)
    }

    private fun protectedString() = QueryValueSchema(
        QueryValueKind.SCALAR,
        valueTypes = setOf(QueryValueType.STRING),
        maskRule = MaskRule(CONFIDENTIAL),
    )

    private fun document(sensitive: String): String =
        """
        {
          "identity": "id",
          "eventTime": "at",
          "scope": { "tenant": "tenant_id" },
          "storage": { "table": "$TABLE" },
          "fields": {
            "id": { "types": ["string"] },
            "tenant_id": { "types": ["string"] },
            "at": { "types": ["string"] },
            "phone": { "types": ["string"] }
          }
        }
        """.trimIndent().replace(
            "\"$sensitive\": { \"types\": [\"string\"] }",
            "\"$sensitive\": { \"types\": [\"string\"], \"sensitive\": { \"level\": \"display\" } }",
        )

    companion object {
        private val ORDERS = AggregateType("shop", "orders")
        private const val TABLE = "orders"
        private val ROLES = listOf("id" to "identity", "at" to "eventTime")
    }
}
