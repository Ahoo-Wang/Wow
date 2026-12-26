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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.maskRecord
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.paged
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.backend.toQueryRecord
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.observe.audits
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Sensitivity end to end, from the Manifest's `x-wow-sensitive` through the gateway: every response masks both levels
 * for every caller; neither DISPLAY nor CONFIDENTIAL compares by default (an explicit `displayComparable = true`
 * policy opts DISPLAY into comparison), and neither is aggregated or cursor-sorted.
 */
class SensitivityGatewayTest {
    private suspend fun gateway(
        sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
        observer: QueryObserver = QueryObserver.NONE,
    ): Pair<QueryGateway, QueryModelSchema> {
        val storage = InMemoryQueryStorage()
        storage.save(order("o1", "13812345678"))
        storage.save(order("o2", "13900000000"))
        val schema = ManifestFixtures.orderSchema(sensitivity)
        val binding = storage.binding(ManifestFixtures.ORDER)
        val gateway = DefaultQueryGateway(
            QueryModelRef.Snapshot(ManifestFixtures.ORDER),
            binding.backend,
            FixedQueryModelSchemaProvider(schema),
            observer = observer,
        )
        return gateway to schema
    }

    @Test
    fun `responses mask every sensitive value whatever its level and whoever asks`() {
        runTest {
            val (gateway, _) = gateway()
            listOf(
                QueryCaller.IN_PROCESS,
                QueryCaller(Caller(tenantId = "t"), entry = QueryEntry.HTTP)
            ).forEach { caller ->
                val rows = gateway.list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(ID, Sort.Direction.ASC)), limit = 10),
                    caller
                ).toList()
                rows.first().path("state").run {
                    path("phone").stringValue().assert().isEqualTo("138****5678")
                    path("password").stringValue().assert().isEqualTo("******")
                    path("token").stringValue().assert().isEqualTo("***")
                    path("backupPhone").stringValue().assert().isEqualTo("*****")
                    path("email").stringValue().assert().isEqualTo("[redacted]")
                    path("address").path("street").stringValue().assert().isEqualTo("**********")
                    path("address").path("city").stringValue().assert().isEqualTo("Shanghai")
                    path("buyer").stringValue().assert().isEqualTo("Alice")
                }
            }
            gateway.single(SingleQuery(AggregateIdFilter("o2")), QueryCaller.IN_PROCESS)!!
                .path("state").path("phone").stringValue().assert().isEqualTo("139****0000")
            gateway.paged(PagedQuery(MatchAllFilter), QueryCaller.IN_PROCESS).list
                .map { it.path("state").path("password").stringValue() }.assert().containsOnly("******")
            gateway.cursor(CursorQuery(MatchAllFilter, size = 1), QueryCaller.IN_PROCESS).list.single()
                .path("state").path("phone").stringValue().assert().isEqualTo("138****5678")
        }
    }

    @Test
    fun `DISPLAY and CONFIDENTIAL values refuse comparison by default`() {
        runTest {
            val (gateway, schema) = gateway()
            schema.field(PHONE)?.comparable.assert().isFalse()
            schema.field(PASSWORD)?.comparable.assert().isFalse()
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.count(CountQuery(EqualFilter(PHONE, "13812345678")), QueryCaller.IN_PROCESS)
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.count(CountQuery(GreaterThanFilter(PHONE, "138")), QueryCaller.IN_PROCESS)
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(PHONE, Sort.Direction.DESC))),
                    QueryCaller.IN_PROCESS
                ).toList()
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.count(CountQuery(EqualFilter(PASSWORD, "secret")), QueryCaller.IN_PROCESS)
            }
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.list(
                    ListQuery(MatchAllFilter, sort = listOf(Sort(PASSWORD, Sort.Direction.ASC))),
                    QueryCaller.IN_PROCESS
                ).toList()
            }
            // Nested values and aliases of a protected path are protected too.
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.count(
                    CountQuery(EqualFilter(QueryField("state.deliverTo.street"), "x")),
                    QueryCaller.IN_PROCESS
                )
            }
        }
    }

    @Test
    fun `the sensitivity policy can opt DISPLAY values into comparison while CONFIDENTIAL still refuses`() {
        runTest {
            val (gateway, schema) = gateway(QuerySensitivityPolicy(displayComparable = true))
            schema.field(PHONE)?.comparable.assert().isTrue()
            schema.field(PASSWORD)?.comparable.assert().isFalse()
            gateway.count(CountQuery(EqualFilter(PHONE, "13812345678")), QueryCaller.IN_PROCESS)
                .count.assert().isEqualTo(1L)
            gateway.count(CountQuery(GreaterThanFilter(PHONE, "13899999999")), QueryCaller.IN_PROCESS)
                .count.assert().isEqualTo(1L)
            gateway.list(
                ListQuery(MatchAllFilter, sort = listOf(Sort(PHONE, Sort.Direction.DESC))),
                QueryCaller.IN_PROCESS
            )
                .toList().map { it.path("aggregateId").stringValue() }.assert().containsExactly("o2", "o1")
            rejected(QueryErrorCodes.PROTECTED_COMPARISON) {
                gateway.count(CountQuery(EqualFilter(PASSWORD, "secret")), QueryCaller.IN_PROCESS)
            }
        }
    }

    @Test
    fun `no protected value is aggregated or orders a cursor`() {
        runTest {
            val (gateway, _) = gateway()
            rejected(QueryErrorCodes.PROTECTED_AGGREGATION) {
                gateway.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(PHONE, "phone")),
                        metrics = listOf(AggregationMetric.Count("count")),
                    ),
                    QueryCaller.IN_PROCESS,
                ).toList()
            }
            assertThrows<QuerySchemaValidationException> {
                gateway.cursor(
                    CursorQuery(MatchAllFilter, sort = listOf(Sort(PHONE, Sort.Direction.ASC))),
                    QueryCaller.IN_PROCESS
                )
            }
        }
    }

    @Test
    fun `a point read returns the record masked`() {
        runTest {
            val (_, schema) = gateway()
            val record = order("o1", "13812345678").toQueryRecord()
            val admitted = QueryAdmission(QueryModelRef.Snapshot(ManifestFixtures.ORDER)).admitRecord(
                AggregateIdFilter("o1"),
                record,
                schema,
                QueryCaller.IN_PROCESS,
            )
            admitted!!.path("state").path("phone").stringValue().assert().isEqualTo("138****5678")
            schema.maskRecord(order("o1", "13812345678").toQueryRecord())
                .path("state").path("password").stringValue().assert().isEqualTo("******")
        }
    }

    @Test
    fun `the audit names the masked fields a response carries`() {
        runTest {
            val audits = mutableListOf<QueryAudit>()
            val observer = object : QueryObserver {
                override val audits: Boolean = true

                override fun onAudit(audit: QueryAudit) {
                    audits += audit
                }
            }
            val (gateway, _) = gateway(observer = observer)
            gateway.list(ListQuery(MatchAllFilter), QueryCaller.IN_PROCESS).toList()
            gateway.list(
                ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("state.address")))),
                QueryCaller.IN_PROCESS,
            ).toList()
            gateway.list(
                ListQuery(MatchAllFilter, projection = Projection(exclude = listOf(QueryField("state")))),
                QueryCaller.IN_PROCESS,
            ).toList()
            gateway.count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS)
            audits[0].maskedFields.assert().contains("state.phone", "state.password", "state.address.street")
            audits[1].maskedFields.assert().containsExactly("state.address.street")
            audits[2].maskedFields.assert().isEmpty()
            audits[3].maskedFields.assert().isEmpty()
            audits[0].toString().assert().contains("maskedFields=")
        }
    }

    @Test
    fun `a query that reveals DISPLAY values should return them raw, each CONFIDENTIAL one masked`() {
        runTest {
            val (gateway, _) = gateway()
            listOf(
                QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true),
                QueryCaller(entry = QueryEntry.UNBOUNDED, revealsDisplay = true),
                QueryCaller(Caller.ofService("billing", "tenant"), QueryEntry.HTTP, revealsDisplay = true),
            ).forEach { caller ->
                val sorted = ListQuery(MatchAllFilter, sort = listOf(Sort(ID, Sort.Direction.ASC)), limit = 10)
                val first = gateway.list(sorted, caller)
                    .toList().first()
                first.path("state").run {
                    path("phone").stringValue().assert().isEqualTo("13812345678")
                    // DISPLAY with a custom strategy: the strategy is not asked.
                    path("email").stringValue().assert().isEqualTo("a@b.c")
                    path("password").stringValue().assert().isEqualTo("******")
                    path("token").stringValue().assert().isEqualTo("***")
                    path("backupPhone").stringValue().assert().isEqualTo("*****")
                    path("address").path("street").stringValue().assert().isEqualTo("**********")
                }
                gateway.single(SingleQuery(AggregateIdFilter("o2")), caller)!!
                    .path("state").path("phone").stringValue().assert().isEqualTo("13900000000")
                gateway.paged(PagedQuery(MatchAllFilter), caller).list
                    .map { it.path("state").path("phone").stringValue() }.assert()
                    .containsExactlyInAnyOrder("13812345678", "13900000000")
                gateway.cursor(CursorQuery(MatchAllFilter, size = 1), caller).list.single()
                    .path("state").path("phone").stringValue().assert().isEqualTo("13812345678")
                gateway.stream(sorted, caller)
                    .toList().map { it.record.path("state").path("phone").stringValue() }.assert()
                    .containsExactly("13812345678", "13900000000")
            }
            // The same queries of a caller that does not ask stay masked.
            gateway.single(SingleQuery(AggregateIdFilter("o2")), QueryCaller.IN_PROCESS)!!
                .path("state").path("phone").stringValue().assert().isEqualTo("139****0000")
        }
    }

    @Test
    fun `a point read that reveals DISPLAY values should return them raw, its history masked whole`() {
        runTest {
            val (_, schema) = gateway()
            val revealing = QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true)
            val admitted = QueryAdmission(QueryModelRef.Snapshot(ManifestFixtures.ORDER)).admitRecord(
                AggregateIdFilter("o1"),
                order("o1", "13812345678").toQueryRecord(),
                schema,
                revealing,
            )!!.path("state")
            admitted.path("phone").stringValue().assert().isEqualTo("13812345678")
            admitted.path("password").stringValue().assert().isEqualTo("******")
            schema.maskRecord(order("o1", "13812345678").toQueryRecord(), revealsDisplay = true)
                .path("state").path("email").stringValue().assert().isEqualTo("a@b.c")
            val (gateway, compiled) = gateway()
            gateway.recordSchema().assert().isSameAs(compiled)
            gateway.maskRecord(order("o1", "13812345678").toQueryRecord(), QueryCaller.IN_PROCESS)
                .path("state").path("phone").stringValue().assert().isEqualTo("138****5678")
            // A state of the history is masked for its caller as its latest state is (#7300).
            gateway.maskRecord(order("o1", "13812345678").toQueryRecord(), revealing).path("state").let {
                it.path("phone").stringValue().assert().isEqualTo("13812345678")
                it.path("password").stringValue().assert().isEqualTo("******")
            }
        }
    }

    @Test
    fun `the audit of a revealing query should name the fields it returned raw apart from those it masked`() {
        runTest {
            val audits = mutableListOf<QueryAudit>()
            val observer = object : QueryObserver {
                override val audits: Boolean = true

                override fun onAudit(audit: QueryAudit) {
                    audits += audit
                }
            }
            val (gateway, _) = gateway(observer = observer)
            gateway.list(ListQuery(MatchAllFilter), QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true))
                .toList()
            gateway.list(ListQuery(MatchAllFilter), QueryCaller.IN_PROCESS).toList()
            gateway.list(
                ListQuery(MatchAllFilter, projection = Projection(include = listOf(QueryField("state.address")))),
                QueryCaller(entry = QueryEntry.IN_PROCESS, revealsDisplay = true),
            ).toList()
            audits[0].revealedFields.assert().containsExactlyInAnyOrder("state.phone", "state.email")
            audits[0].maskedFields.assert().contains("state.password", "state.address.street")
                .doesNotContain("state.phone", "state.email")
            audits[1].revealedFields.assert().isEmpty()
            audits[1].maskedFields.assert().contains("state.phone", "state.email", "state.password")
            audits[2].revealedFields.assert().isEmpty()
            audits[2].maskedFields.assert().containsExactly("state.address.street")
            audits[0].toString().assert().contains("revealedFields=[")
        }
    }

    private suspend fun rejected(code: String, block: suspend () -> Unit) {
        val error = runCatching { block() }.exceptionOrNull()
        (error as QueryError).violations.first().code.assert().isEqualTo(code)
    }

    private companion object {
        val ID = QueryField("aggregateId")
        val PHONE = QueryField("state.phone")
        val PASSWORD = QueryField("state.password")

        fun order(id: String, phone: String) = SnapshotRecord(
            ref = ManifestFixtures.ORDER.ref("tenant", id),
            version = 1,
            schemaFingerprint = "test",
            state = """
                {"address":{"city":"Shanghai","street":"Nanjing Rd"},"backupPhone":"12345","buyer":"Alice",
                 "buyerId":"m1","createdAt":1,"currency":"CNY","lines":[{"quantity":1.5,"sku":"A"}],"note":"n",
                 "paid":1.25,"password":"secret","phone":"$phone","placedAt":"2026-01-01T00:00:00Z",
                 "productIds":["p1"],"rate":0.1,"timeout":30,"tip":1,"token":"abc","total":10,
                 "email":"a@b.c","shipping":null}
            """.trimIndent(),
            scope = Scope("owner"),
            firstEventTime = 1,
            lastEventTime = 1,
        )
    }
}
