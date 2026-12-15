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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * Verifies that `wow_catalog` records `access_attributes` and declarative/delegated policy metadata on format 1,
 * and that `_state_flat` projects the aggregate's `access_*` columns for zero-semi-join pushdown.
 */
class CatalogAccessMetadataTest {
    private data class OrderState(val id: String, val department: String)

    private val departmentAttr: AccessAttribute.Single<OrderState, String> =
        AccessAttribute.single("department", String::class.java)
    private val tagsAttr: AccessAttribute.Multiple<OrderState, String> =
        AccessAttribute.multiple("sharedWith", String::class.java)

    private val orderType = AggregateType("shop", "order")
    private val manifest = Manifest(
        service = ServiceInfo(name = "shop-service"),
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        ownership = Ownership.OWNER,
                        state = StateManifest("#/\$defs/OrderState"),
                        access = listOf(
                            AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("sharedWith", AccessAttributeManifest.Type.STRING, multiple = true),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "id" to mapOf("type" to "string"),
                    "department" to mapOf("type" to "string"),
                ),
            ),
        ),
    )

    @Test
    fun `wow_catalog records access_attributes and declarative policy metadata on state and state_flat`() {
        val policy = accessPolicy<OrderState> {
            read(anyOf(callerHasRole("auditor"), departmentAttr eq callerClaim("dept")))
            write(denyAll())
        }
        val policies = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop"),
            policies = listOf(policy),
            aggregatesOf = { listOf(orderType) },
        )
        val sinks = ClickHouseSinks(
            RecordingStatements(),
            manifest,
            governed = policies.governedAggregates(),
        )
        val entries = sinks.catalogOf(orderType).associateBy { it.role }

        val expectedAttrs = listOf(
            CatalogAccessAttribute("owner", "string", multiple = false),
            CatalogAccessAttribute("space", "string", multiple = false),
            CatalogAccessAttribute("department", "string", multiple = false),
            CatalogAccessAttribute("sharedWith", "string", multiple = true),
        )
        val state = entries.getValue("state")
        state.access.assert().isEqualTo(ClickHouseCatalog.ACCESS_POLICY)
        state.accessAttributes.assert().isEqualTo(expectedAttrs)
        state.accessPolicyMode.assert().isEqualTo("declarative")
        state.accessPolicyDigest.assert().isNotBlank()
        state.accessPolicyRule.assert().contains("\"department\"")

        val flat = entries.getValue("state_flat")
        flat.accessAttributes.assert().isEqualTo(expectedAttrs)
        flat.accessPolicyMode.assert().isEqualTo("declarative")
        flat.accessPolicyDigest.assert().isEqualTo(state.accessPolicyDigest)

        // History tables carry no computed access_* columns.
        entries.getValue("state_events").accessAttributes.assert().isEmpty()
        entries.getValue("events").accessAttributes.assert().isEmpty()

        // Fingerprint changes when accessAttributes or policy digest changes.
        state.copy(accessPolicyDigest = "other").fingerprint.assert().isNotEqualTo(state.fingerprint)

        // Serializes into JSONEachRow under the format-1 column names.
        val row = WowJson.mapper.readTree(ClickHouseCatalog.rowOf("default", state, "uuid"))
        row[ClickHouseCatalog.ACCESS_ATTRIBUTES].size().assert().isEqualTo(4)
        row[ClickHouseCatalog.ACCESS_POLICY_MODE].asString().assert().isEqualTo("declarative")
        row[ClickHouseCatalog.ACCESS_POLICY_DIGEST].asString().assert().isEqualTo(state.accessPolicyDigest)
        row[ClickHouseCatalog.ACCESS_POLICY_RULE].asString().assert().isEqualTo(state.accessPolicyRule)
        ClickHouseCatalog.ddl("default").assert()
            .contains("`${ClickHouseCatalog.ACCESS_ATTRIBUTES}` Array(Tuple(name String, type String, multiple Bool))")
            .contains("`${ClickHouseCatalog.ACCESS_POLICY_MODE}` LowCardinality(String)")
            .contains("`${ClickHouseCatalog.ACCESS_POLICY_DIGEST}` String")
            .contains("`${ClickHouseCatalog.ACCESS_POLICY_RULE}` String")

        // _state_flat projects the computed access_* columns directly from _state FINAL.
        val schema = sinks.schemaOf(orderType)
        val flatView = schema.flatView(FlatLineage.EMPTY.then(schema.flatFingerprint))
        flatView.assert()
            .contains("`access`")
            .contains("`access_owner`")
            .contains("`access_space`")
            .contains("`access_department`")
            .contains("`access_sharedWith`")
    }

    @Test
    fun `delegated closure policy records delegated mode with empty rule and digest`() {
        val policy = accessPolicy<OrderState> {
            read { caller ->
                val dept = caller.claims("dept").firstOrNull() ?: return@read AccessPredicate.Denied
                departmentAttr eq dept
            }
            write(denyAll())
        }
        val policies = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop"),
            policies = listOf(policy),
            aggregatesOf = { listOf(orderType) },
        )
        val sinks = ClickHouseSinks(
            RecordingStatements(),
            manifest,
            governed = policies.governedAggregates(),
        )
        val state = sinks.catalogOf(orderType).first { it.role == "state" }
        state.accessPolicyMode.assert().isEqualTo("delegated")
        state.accessPolicyDigest.assert().isEmpty()
        state.accessPolicyRule.assert().isEmpty()
        tagsAttr.name.assert().isEqualTo("sharedWith")
    }
}
