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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test

/** Layer 3 [DatasetPolicyResolver] contract and monotonic tightening composition tests. */
class DatasetPolicyResolverTest {
    private val dataset = QueryDataset.of(AggregateType("sales", "orders_wide")) {
        tenant("tenant_id")
        identity("order_id")
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("customer_ssn") { types(QueryValueType.STRING) }
        field("customer_phone") { types(QueryValueType.STRING) }
        sensitive("customer_ssn", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
        sensitive("customer_phone", SensitivityLevel.DISPLAY, QueryMask.Keep(suffix = 4))
    }

    private val action = ReadAction.of(
        dataset.name,
        QueryModel.DATASET,
        QueryType.AGGREGATION,
        QueryEntry.HTTP,
    )

    private val regionPred = AccessPredicate.Comparison(
        AccessAttribute.single<Any, String>("region", String::class.java),
        AccessOperator.EQUAL,
        listOf("us-east"),
    )

    private val deptPred = AccessPredicate.Comparison(
        AccessAttribute.single<Any, String>("department", String::class.java),
        AccessOperator.IN,
        listOf("sales", "ops"),
    )

    @Test
    fun `monotonic intersection tightens rowFilter via AND, takes strictest columnAction and max minGroupCount`() {
        val first = DatasetPolicyDecision.of(
            rowFilter = regionPred,
            columnActions = mapOf(
                "email" to ColumnAction.ALLOW,
                "phone" to ColumnAction.MASK,
                "ssn" to ColumnAction.REDACT,
                "only_first" to ColumnAction.MASK,
            ),
            minGroupCount = 5,
        )
        val second = DatasetPolicyDecision.of(
            rowFilter = deptPred,
            columnActions = mapOf(
                "email" to ColumnAction.MASK,
                "phone" to ColumnAction.REDACT,
                "ssn" to ColumnAction.DENY,
                "only_second" to ColumnAction.REDACT,
            ),
            minGroupCount = 10,
        )

        val composed = DatasetPolicyDecisions.intersect(first, second)
        composed.authorized.assert().isTrue()
        composed.denyCode.assert().isNull()
        composed.rowFilter.assert().isEqualTo(AccessPredicate.AllOf(listOf(regionPred, deptPred)))
        composed.columnActions.assert().isEqualTo(
            mapOf(
                "email" to ColumnAction.MASK,
                "phone" to ColumnAction.REDACT,
                "ssn" to ColumnAction.DENY,
                "only_first" to ColumnAction.MASK,
                "only_second" to ColumnAction.REDACT,
            ),
        )
        composed.minGroupCount.assert().isEqualTo(10)

        // Strictest precedence holds regardless of order: DENY > REDACT > MASK > ALLOW.
        DatasetPolicyDecisions.intersect(second, first).columnActions.assert().isEqualTo(composed.columnActions)
        DatasetPolicyDecisions.intersect(second, first).minGroupCount.assert().isEqualTo(10)
    }

    @Test
    fun `denial dominates intersection and rowFilter intersection never loosens source policy`() {
        val allowed = DatasetPolicyDecision.of(rowFilter = regionPred, minGroupCount = 3)
        val denied = DatasetPolicyDecision.deny("custom.denied")

        val composed = DatasetPolicyDecisions.intersect(allowed, denied)
        composed.authorized.assert().isFalse()
        composed.denyCode.assert().isEqualTo("custom.denied")
        composed.rowFilter.assert().isEqualTo(AccessPredicate.Denied)

        // Source policy AND Layer 3 decision: tighten-only.
        DatasetPolicyDecisions.intersectRowFilter(regionPred, DatasetPolicyDecision.ALLOW)
            .assert().isEqualTo(regionPred)
        DatasetPolicyDecisions.intersectRowFilter(AccessPredicate.Denied, DatasetPolicyDecision.ALLOW)
            .assert().isEqualTo(AccessPredicate.Denied)
        DatasetPolicyDecisions.intersectRowFilter(regionPred, DatasetPolicyDecision.of(rowFilter = deptPred))
            .assert().isEqualTo(AccessPredicate.AllOf(listOf(regionPred, deptPred)))
        DatasetPolicyDecisions.intersectRowFilter(regionPred, denied)
            .assert().isEqualTo(AccessPredicate.Denied)
    }

    @Test
    fun `static CONFIDENTIAL floor cannot be weakened to plaintext ALLOW`() {
        val permissive = DatasetPolicyDecision.of(
            columnActions = mapOf(
                "customer_ssn" to ColumnAction.ALLOW,
                "customer_phone" to ColumnAction.ALLOW,
            ),
        )
        val enforced = DatasetPolicyDecisions.enforceConfidentialFloor(permissive, dataset)
        enforced.columnActions["customer_ssn"].assert().isEqualTo(ColumnAction.REDACT)
        enforced.columnActions["customer_phone"].assert().isEqualTo(ColumnAction.ALLOW)

        // Stronger DENY on CONFIDENTIAL column is preserved (never downgraded to REDACT).
        val strict = DatasetPolicyDecision.of(columnActions = mapOf("customer_ssn" to ColumnAction.DENY))
        DatasetPolicyDecisions.enforceConfidentialFloor(strict, dataset)
            .columnActions["customer_ssn"].assert().isEqualTo(ColumnAction.DENY)

        // Explicit floor cannot be ALLOW.
        assertThrownBy<IllegalArgumentException> {
            DatasetPolicyDecisions.enforceConfidentialFloor(permissive, setOf("customer_ssn"), ColumnAction.ALLOW)
        }
    }

    @Test
    fun `DatasetPolicyResolver allOf composes multiple resolvers monotonically`() = runTest {
        val caller = Caller.of(subject = "alice", roles = listOf("analyst"))
        val resolver = DatasetPolicyResolver.allOf(
            listOf(
                DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.of(
                        rowFilter = regionPred,
                        columnActions = mapOf("customer_ssn" to ColumnAction.ALLOW),
                        minGroupCount = 5,
                    )
                },
                DatasetPolicyResolver { _, _, _ ->
                    DatasetPolicyDecision.of(
                        rowFilter = deptPred,
                        columnActions = mapOf("customer_ssn" to ColumnAction.MASK),
                        minGroupCount = 15,
                    )
                },
            ),
        )

        val decision = resolver.resolve(caller, dataset, action)
        decision.authorized.assert().isTrue()
        decision.rowFilter.assert().isEqualTo(AccessPredicate.AllOf(listOf(regionPred, deptPred)))
        decision.columnActions["customer_ssn"].assert().isEqualTo(ColumnAction.MASK)
        decision.minGroupCount.assert().isEqualTo(15)

        DatasetPolicyResolver.allOf(emptyList()).assert().isSameAs(DatasetPolicyResolver.ALLOW_ALL)
        DatasetPolicyResolver.ALLOW_ALL.resolve(caller, dataset, action)
            .assert().isEqualTo(DatasetPolicyDecision.ALLOW)
    }

    @Test
    fun `DatasetPolicyDecision validates invariants and value semantics`() {
        assertThrownBy<IllegalArgumentException> { DatasetPolicyDecision.of(minGroupCount = 0) }
        assertThrownBy<IllegalArgumentException> { DatasetPolicyDecision.of(minGroupCount = -5) }
        assertThrownBy<IllegalArgumentException> {
            DatasetPolicyDecision.of(authorized = true, denyCode = FrameworkCodes.AUTH_FORBIDDEN)
        }
        assertThrownBy<IllegalArgumentException> { DatasetPolicyDecision.deny("  ") }
        assertThrownBy<IllegalArgumentException> {
            DatasetPolicyDecision.of(columnActions = mapOf(" " to ColumnAction.MASK))
        }

        val one = DatasetPolicyDecision.of(
            rowFilter = regionPred,
            columnActions = mapOf("email" to ColumnAction.MASK),
            minGroupCount = 5,
        )
        val same = DatasetPolicyDecision.of(
            rowFilter = regionPred,
            columnActions = mapOf("email" to ColumnAction.MASK),
            minGroupCount = 5,
        )
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.toString().assert().isNotBlank()
    }

    @Test
    fun `compose, allOf short-circuit, AllOf flattening and empty confidential floor hold invariants`() = runTest {
        val caller = Caller.of(subject = "alice")
        val single = DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.of(minGroupCount = 3) }
        DatasetPolicyResolver.allOf(listOf(single)).assert().isSameAs(single)

        var secondCalled = false
        val shortCircuit = DatasetPolicyResolver.allOf(
            listOf(
                DatasetPolicyResolver { _, _, _ -> DatasetPolicyDecision.deny("first.denied") },
                DatasetPolicyResolver { _, _, _ ->
                    secondCalled = true
                    DatasetPolicyDecision.ALLOW
                },
            ),
        )
        shortCircuit.toString().assert().contains("DatasetPolicyResolver.allOf")
        val denied = shortCircuit.resolve(caller, dataset, action)
        denied.authorized.assert().isFalse()
        denied.denyCode.assert().isEqualTo("first.denied")
        secondCalled.assert().isFalse()

        // Compose folds decisions monotonically, preserving left/right minGroupCount and flattening AllOf.
        val composed = DatasetPolicyDecisions.compose(
            listOf(
                DatasetPolicyDecision.of(rowFilter = AccessPredicate.AllOf(listOf(regionPred)), minGroupCount = 4),
                DatasetPolicyDecision.of(rowFilter = AccessPredicate.AllOf(listOf(deptPred))),
                DatasetPolicyDecision.of(minGroupCount = 8),
            ),
        )
        composed.rowFilter.assert().isEqualTo(AccessPredicate.AllOf(listOf(regionPred, deptPred)))
        composed.minGroupCount.assert().isEqualTo(8)

        // Intersect with left denied vs right denied without explicit denyCode.
        val silentDenied = DatasetPolicyDecision.of(authorized = false)
        DatasetPolicyDecisions.intersect(silentDenied, DatasetPolicyDecision.ALLOW)
            .denyCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        DatasetPolicyDecisions.intersect(DatasetPolicyDecision.ALLOW, silentDenied)
            .denyCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

        // IntersectRowFilter identity on Allowed and Denied.
        DatasetPolicyDecisions.intersectRowFilter(
            AccessPredicate.Allowed,
            DatasetPolicyDecision.of(rowFilter = deptPred)
        )
            .assert().isEqualTo(deptPred)
        DatasetPolicyDecisions.intersectRowFilter(
            regionPred,
            DatasetPolicyDecision.of(rowFilter = AccessPredicate.Denied)
        )
            .assert().isEqualTo(AccessPredicate.Denied)

        // Empty confidential set is a no-op; missing column gets floor applied.
        val base = DatasetPolicyDecision.ALLOW
        DatasetPolicyDecisions.enforceConfidentialFloor(base, emptySet()).assert().isSameAs(base)
        DatasetPolicyDecisions.enforceConfidentialFloor(base, setOf("secret"))
            .columnActions["secret"].assert().isEqualTo(ColumnAction.REDACT)
    }
}
