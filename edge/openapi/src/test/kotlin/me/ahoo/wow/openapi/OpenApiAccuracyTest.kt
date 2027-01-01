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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.components
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import me.ahoo.wow.openapi.OpenApiFixtures.schema
import org.junit.jupiter.api.Test

/** Accuracy tests for partial snapshot projection schemas and `idProperty` command descriptions. */
@Suppress("UNCHECKED_CAST")
class OpenApiAccuracyTest {
    @Test
    fun `partial snapshot projections should preserve declared field types while full state reads stay strict`() {
        val ordering = ManifestOpenApi.write(EShopOpenApiSnapshotTest.manifest("ordering"))
        OpenApiChecks.check(ordering)
        val querySchema = responseSchema(ordering, "/eshop-ordering/order/snapshot/query", "post")
        val kinds = querySchema["anyOf"] as List<Map<String, Any?>>
        val stateSchema = responseSchema(ordering, "/eshop-ordering/order/{id}/state", "get")
        val traceSchema = responseSchema(ordering, "/eshop-ordering/order/{id}/state/trace", "get")

        // Projection component is generated for required-constrained state while full state stays untouched.
        ordering.components("schemas").assert()
            .containsKey("eshop-ordering.order")
            .containsKey("eshop-ordering.orderProjection")
            .containsKey("eshop-ordering.OrderItemProjection")

        val partialRecord = """{"aggregateId":"o-1","state":{"status":"PAID","items":[{"productId":"p-1"}]}}"""
        val stateOmitted = """{"aggregateId":"o-1","version":2}"""
        val fullState = """{"confirmedProducts":["p-1"],"items":[{"productId":"p-1","quantity":1,"unitPrice":10}],""" +
            """"status":"PAID","totalAmount":10,"cancelReason":null,"paymentId":"pay-1"}"""
        val fullSnapshot = """{"tenantId":"t","aggregateId":"o-1","version":2,"ownerId":"u","spaceId":null,""" +
            """"deleted":false,"access":{},"firstEventTime":1,"lastEventTime":2,"operator":null,""" +
            """"firstOperator":null,"schedules":{},"state":$fullState}"""

        listOf(
            kinds[0] to """{"list":[$partialRecord,$stateOmitted],"limited":false}""",
            kinds[1] to """{"total":1,"exact":true,"list":[$partialRecord]}""",
            kinds[2] to """{"list":[$partialRecord],"nextCursor":null}""",
            kinds[3] to partialRecord,
            kinds[3] to stateOmitted,
            kinds[3] to fullSnapshot,
        ).forEach { (branch, payload) ->
            validateInline(ordering, branch, payload).assert().describedAs(payload).isEmpty()
        }
        // Retained fields keep their declared types and nested item schemas, and non-object state is rejected.
        listOf(
            kinds[0] to """{"list":[{"aggregateId":"o-1","state":{"status":7,"items":"invalid"}}],"limited":false}""",
            kinds[1] to """{"total":1,"exact":true,"list":[{"aggregateId":"o-1","state":{"items":[{"productId":123}]}}]}""",
            kinds[2] to """{"list":[{"aggregateId":"o-1","state":{"status":"NOT_A_STATUS"}}],"nextCursor":null}""",
            kinds[3] to """{"aggregateId":"o-1","state":"not-an-object"}""",
        ).forEach { (branch, invalid) ->
            validateInline(ordering, branch, invalid).assert().describedAs(invalid).isNotEmpty()
        }
        validateInline(ordering, stateSchema, fullSnapshot).assert().isEmpty()
        validateInline(ordering, stateSchema, partialRecord).assert().isNotEmpty()
        val partialTrace = """{"ref":{"type":{"context":"eshop-ordering","name":"order"},"tenantId":"t","id":"o-1"},""" +
            """"commits":[{"aggregateId":"o-1","tenantId":"t","version":1,"commitTime":1,"commandId":"c",""" +
            """"requestId":"r","commandType":"eshop-ordering.order.PlaceOrder","ownerId":null,"spaceId":null,""" +
            """"operator":null,"access":{"owner":null,"space":null},"events":[],"deleted":false,""" +
            """"state":{"status":"PAID"}}],"next":null}"""
        validateInline(ordering, traceSchema, partialTrace).assert().isNotEmpty()
    }

    @Test
    fun `body and computed idProperty commands should describe target resolution without misstating defaults`() {
        val rendered = ManifestOpenApi.write(manifestWithBodyIds())
        OpenApiChecks.check(rendered)
        val paths = rendered["paths"] as Map<String, Map<String, Map<String, Any?>>>

        fun desc(path: String): String = paths.getValue(path).getValue("post")["description"].toString()

        desc("/shop/cart/restock").assert().contains("taken from the body's `sku` property.")
            .doesNotContain("the server chooses", "names no aggregate id", "generated")
        desc("/shop/cart/rename-stock").assert().contains("taken from the body's `item_sku` property.")
            .doesNotContain("the server chooses", "names no aggregate id")
        // Defaulted non-null and required non-null create IDs never promise generation on omission.
        listOf("/shop/cart/upsert-defaulted", "/shop/cart/stock-required").forEach { path ->
            desc(path).assert().describedAs(path)
                .contains("taken from the body's `sku` property.")
                .doesNotContain("the server chooses", "names no aggregate id", "generated")
        }
        // Nullable create IDs (required nullable, optional nullable, nullable $ref) generate only when value is null.
        listOf(
            "/shop/cart/stock-required-nullable",
            "/shop/cart/stock-optional-nullable",
            "/shop/cart/stock-nullable-ref",
        ).forEach { path ->
            desc(path).assert().describedAs(path)
                .contains("taken from the body's `sku` property; when its value is null, an id is generated.")
                .doesNotContain("the server chooses", "names no aggregate id", "when omitted")
        }
        // Computed read-only IDs state that the service computes them from the command.
        desc("/shop/cart/receive-computed").assert()
            .contains("computed by the service from the command (`item`).")
            .doesNotContain("taken from the body's", "the server chooses", "generated")
        desc("/shop/cart/create-computed-nullable").assert()
            .contains("computed by the service from the command (`item`); when its value is null, an id is generated.")
            .doesNotContain("taken from the body's", "the server chooses")
        // Path ID command mentions neither body ID nor missing aggregate ID.
        desc("/shop/cart/{id}/put-item").assert()
            .doesNotContain("taken from the body's", "computed by the service", "names no aggregate id")
    }

    @Test
    fun `OWNER and mounted command descriptions should remain distinct from idProperty commands`() {
        val ownedDoc = ManifestOpenApi.write(ownedManifest())
        OpenApiChecks.check(ownedDoc)
        val paths = ownedDoc["paths"] as Map<String, Map<String, Map<String, Any?>>>

        paths.getValue("/shop/cart/put-item").getValue("post")["description"].toString()
            .assert().contains("caller's own aggregate").doesNotContain("the server chooses", "taken from the body's")
        paths.getValue("/shop/cart/import").getValue("post")["description"].toString()
            .assert().contains("A mounted command: a transformer", "the server chooses it, or the transformer finds")
    }

    private fun responseSchema(document: Map<String, Any?>, path: String, method: String): Map<String, Any?> {
        val paths = document["paths"] as Map<String, Map<String, Map<String, Any?>>>
        return schema(responses(paths.getValue(path).getValue(method))["200"]) as Map<String, Any?>
    }

    private fun validateInline(
        document: Map<String, Any?>,
        inline: Map<String, Any?>,
        instance: String,
    ): List<String> {
        val components = document["components"] as Map<String, Any?>
        val schemas = components["schemas"] as Map<String, Any?>
        val wrapped = document + ("components" to (components + ("schemas" to (schemas + ("__probe__" to inline)))))
        return OpenApiChecks.validate(wrapped, "__probe__", instance)
    }

    private fun bodyCommand(name: String, creation: Creation, idProperty: String): CommandManifest = CommandManifest(
        name = name,
        schema = Manifest.schemaRef("sample.$name"),
        creation = creation,
        routes = listOf(CommandRoutes.unaddressed("shop", "cart", name)),
        idProperty = idProperty,
    )

    private fun manifestWithBodyIds(): Manifest {
        val commands = listOf(
            bodyCommand("Restock", Creation.NONE, "sku"),
            bodyCommand("RenameStock", Creation.NONE, "item_sku"),
            bodyCommand("UpsertDefaulted", Creation.ALLOWED, "sku"),
            bodyCommand("StockRequired", Creation.REQUIRED, "sku"),
            bodyCommand("StockRequiredNullable", Creation.REQUIRED, "sku"),
            bodyCommand("StockOptionalNullable", Creation.ALLOWED, "sku"),
            bodyCommand("StockNullableRef", Creation.REQUIRED, "sku"),
            bodyCommand("ReceiveComputed", Creation.NONE, "item"),
            bodyCommand("CreateComputedNullable", Creation.REQUIRED, "item"),
        )
        return MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { aggregate ->
                        if (aggregate.name != "cart") return@map aggregate
                        aggregate.copyWith(commands = aggregate.commands + commands)
                    },
                )
            },
            defs = MANIFEST.defs + mapOf(
                "sample.Sku" to mapOf("type" to "string"),
                "sample.Restock" to objectDef("sku", mapOf("type" to "string"), required = true),
                "sample.RenameStock" to objectDef("item_sku", mapOf("type" to "string"), required = true),
                "sample.UpsertDefaulted" to objectDef("sku", mapOf("type" to "string"), required = false),
                "sample.StockRequired" to objectDef("sku", mapOf("type" to "string"), required = true),
                "sample.StockRequiredNullable" to objectDef(
                    "sku",
                    mapOf("type" to listOf("string", "null")),
                    required = true,
                ),
                "sample.StockOptionalNullable" to objectDef(
                    "sku",
                    mapOf("type" to listOf("string", "null")),
                    required = false,
                ),
                "sample.StockNullableRef" to objectDef(
                    "sku",
                    mapOf("anyOf" to listOf(mapOf("\$ref" to "#/$" + "defs/sample.Sku"), mapOf("type" to "null"))),
                    required = true,
                ),
                "sample.ReceiveComputed" to objectDef(
                    "item",
                    mapOf("type" to "string", "readOnly" to true),
                    required = true,
                ),
                "sample.CreateComputedNullable" to objectDef(
                    "item",
                    mapOf("type" to listOf("string", "null"), "readOnly" to true),
                    required = false,
                ),
            ),
        )
    }

    private fun objectDef(name: String, prop: Map<String, Any?>, required: Boolean): Map<String, Any?> =
        mapOf("type" to "object", "properties" to mapOf(name to prop)) +
            if (required) mapOf("required" to listOf(name)) else emptyMap()

    private fun ownedManifest(): Manifest = MANIFEST.copyWith(
        contexts = MANIFEST.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map { aggregate ->
                    if (aggregate.name != "cart") return@map aggregate
                    aggregate.copyWith(
                        idSource = AggregateIdSource.OWNER,
                        commands = aggregate.commands.map { command ->
                            when {
                                command.name.startsWith("wow.lifecycle.") ->
                                    SystemCommands.lifecycle("shop", "cart", command.name, owned = true)

                                command.system -> command
                                else -> command.copyWith(
                                    routes = CommandRoutes.of("shop", "cart", command.name, command.creation, true),
                                )
                            }
                        },
                    )
                },
            )
        },
    )
}
