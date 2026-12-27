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

package me.ahoo.wow.clickhouse

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.GovernedAggregates
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord

/**
 * What the frozen ClickHouse samples are written from, by the unit guard and by the samples of a server: an order whose
 * state has a flat column of every type, an access attribute of every type and marks for `wow_catalog`, read by a
 * declarative policy; and its commits, with fixed ids and times. A change here changes the current minor's samples, so
 * it is for a format that changed, never for another test: those have fixtures of their own.
 */
object ClickHouseFrozenFixture {
    val ORDER = AggregateType("shop", "order")

    private data class OrderState(val region: String)

    private val ORDER_STATE_SCHEMA: Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to linkedMapOf(
            "status" to mapOf("type" to "string", "enum" to listOf("PLACED", "PAID")),
            "note" to mapOf("type" to listOf("string", "null")),
            "buyerId" to mapOf("type" to "string", "x-wow-reference" to mapOf("aggregate" to "buyer", "context" to "crm")),
            "phone" to mapOf(
                "type" to "string",
                "x-wow-sensitive" to mapOf("level" to "display"),
                "x-wow-mask" to linkedMapOf("keepPrefix" to 3, "keepSuffix" to 4),
            ),
            "quantity" to mapOf("type" to "integer", "format" to "int32"),
            "units" to mapOf("type" to "integer"),
            "total" to mapOf("type" to "number", "format" to "decimal", "x-wow-decimal" to mapOf("scale" to 2)),
            "discount" to mapOf("type" to listOf("number", "null"), "format" to "decimal"),
            "rate" to mapOf("type" to "number"),
            "paid" to mapOf("type" to "boolean"),
            "version" to mapOf("type" to "integer", "format" to "int32"),
            "lines" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/OrderLine")),
        ),
    )

    val MANIFEST = Manifest(
        service = ServiceInfo("shop-service"),
        contexts = listOf(
            ContextManifest(
                name = ORDER.context,
                aggregates = listOf(
                    AggregateManifest(
                        name = ORDER.name,
                        state = StateManifest("#/\$defs/OrderState"),
                        events = listOf(
                            EventManifest("order_placed", revision = 1, schema = "#/\$defs/OrderPlaced"),
                            EventManifest("order_noted", revision = 2, schema = "#/\$defs/OrderNoted"),
                        ),
                        access = listOf(
                            AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                            AccessAttributeManifest("colors", AccessAttributeManifest.Type.STRING, multiple = true),
                            AccessAttributeManifest("rank", AccessAttributeManifest.Type.INTEGER),
                            AccessAttributeManifest("vip", AccessAttributeManifest.Type.BOOLEAN),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "OrderState" to ORDER_STATE_SCHEMA,
            "OrderLine" to mapOf(
                "type" to "object",
                "properties" to linkedMapOf(
                    "sku" to mapOf("type" to "string"),
                    "price" to mapOf("type" to "number", "format" to "decimal"),
                ),
            ),
            "OrderPlaced" to mapOf(
                "type" to "object",
                "properties" to linkedMapOf(
                    "total" to mapOf("type" to "number", "format" to "decimal"),
                    "phone" to mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential")),
                ),
            ),
            "OrderNoted" to mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string"))),
        ),
    )

    /** The order's read policy, a rule `wow_catalog` holds: an auditor, or whoever claims the order's region. */
    val GOVERNED: GovernedAggregates by lazy {
        val region = AccessAttribute.single<OrderState, String>("region", String::class.java)
        val policy = accessPolicy<OrderState> {
            read(anyOf(callerHasRole("auditor"), region eq callerClaim("region")))
            write(denyAll())
        }
        AccessPolicies.of(
            manifest = MANIFEST,
            contexts = setOf(ORDER.context),
            policies = listOf(policy),
            aggregatesOf = { listOf(ORDER) },
        ).governedAggregates()
    }

    /** 2026-01-01T00:00:00Z. */
    private const val NEW_YEAR = 1_767_225_600_000L

    private val ACCESS: Map<String, Any?> = linkedMapOf(
        "owner" to "owner-1",
        "space" to "space-1",
        "region" to "eu",
        "colors" to listOf("blue", "red"),
        "rank" to 4_200_000_000L,
        "vip" to true,
    )

    private val HEADERS: Map<String, String> = linkedMapOf(
        RequestFacts.APP_ID to "console",
        RequestFacts.REMOTE_IP to "203.0.113.9",
        RequestFacts.USER_AGENT to "shop-app/1.0",
        "X-Trace" to "trace-1",
    )

    /** Three events, each at its place. */
    val PLACED: StateEventRecord = StateEventRecord(
        ref = ORDER.ref("tenant-1", "order-1"),
        version = 1,
        commandId = "command-1",
        requestId = "request-1",
        commandType = "shop.order.PlaceOrder",
        commitTime = NEW_YEAR + 123L,
        events = listOf(
            StateEventPayload.ofText("order_placed", 1, """{"total":12.30,"phone":"000-0000-0001"}"""),
            StateEventPayload.ofText("order_audited", 1, """{"ok":true}"""),
            StateEventPayload.ofText("order_noted", 2, """{"note":"fast"}"""),
        ),
        state = PublishedState.ofText(
            1,
            "fingerprint-1",
            """{"status":"PLACED","note":null,"buyerId":"buyer-1","phone":"000-0000-0001","quantity":2,""" +
                """"units":9007199254740993,"total":12.30,"discount":null,"rate":0.5,"paid":false,"version":1,""" +
                """"lines":[{"sku":"A-1","price":12.30}]}""",
        ),
        scope = Scope("owner-1", "space-1"),
        access = ACCESS,
        causation = Causation("correlation-1", "upstream@1"),
        headers = HEADERS,
        operator = Operator("alice", "tenant-0", actedElsewhere = true),
        accessVersion = 1,
    )

    /** An update, its access attributes of a walk's claim. */
    val PAID: StateEventRecord = StateEventRecord(
        ref = ORDER.ref("tenant-1", "order-1"),
        version = 2,
        commandId = "command-2",
        requestId = "request-2",
        commandType = "shop.order.PayOrder",
        commitTime = NEW_YEAR + 1_123L,
        events = listOf(StateEventPayload.ofText("order_paid", 1, """{"total":99.90}""")),
        state = PublishedState.ofText(
            2,
            "fingerprint-1",
            """{"status":"PAID","note":"fast","buyerId":"buyer-1","phone":"000-0000-0001","quantity":2,""" +
                """"units":9007199254740993,"total":99.90,"discount":1.50,"rate":0.5,"paid":true,"version":2,"lines":[]}""",
        ),
        scope = Scope("owner-1", "space-1"),
        access = ACCESS,
        causation = Causation("correlation-1", "shop.order/tenant-1/order-1@1"),
        headers = HEADERS,
        operator = Operator("alice", "tenant-0", actedElsewhere = true),
        accessVersion = 2,
        accessEpoch = 1,
    )

    /** A commit of three events, the first two since retired: the one left says its stored position. */
    val NOTED: StateEventRecord = StateEventRecord(
        ref = ORDER.ref("tenant-1", "order-1"),
        version = 3,
        commandId = "command-3",
        requestId = "request-3",
        commandType = "shop.order.NoteOrder",
        commitTime = NEW_YEAR + 2_123L,
        events = listOf(StateEventPayload.ofText("order_noted", 2, """{"note":"after"}""", index = 2)),
        state = PublishedState.ofText(
            3,
            "fingerprint-1",
            """{"status":"PAID","note":"after","buyerId":"buyer-1","phone":"000-0000-0001","quantity":2,""" +
                """"units":9007199254740993,"total":99.90,"discount":1.50,"rate":0.5,"paid":true,"version":3,"lines":[]}""",
        ),
        scope = Scope("owner-1", "space-1"),
        access = ACCESS,
        headers = HEADERS,
        accessVersion = 3,
        accessEpoch = 2,
    )

    /** A commit without any of what a commit may leave out, of another tenant and month. */
    val MINIMAL: StateEventRecord = StateEventRecord(
        ref = ORDER.ref("tenant-2", "order-2"),
        version = 1,
        commandId = "command-4",
        requestId = "request-4",
        commandType = "shop.order.PlaceOrder",
        commitTime = NEW_YEAR + 2_678_400_000L,
        events = listOf(StateEventPayload.ofText("order_placed", 1, """{"total":0,"phone":""}""")),
        state = PublishedState.ofText(
            1,
            "fingerprint-1",
            """{"status":"PLACED","note":null,"buyerId":"buyer-2","phone":"","quantity":0,"units":0,"total":0,""" +
                """"discount":null,"rate":0.0,"paid":false,"version":1,"lines":[]}""",
        ),
        deleted = true,
    )

    /** Every commit, in the order they are written. */
    val COMMITS: List<StateEventRecord> = listOf(PLACED, PAID, NOTED, MINIMAL)
}
