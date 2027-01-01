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
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import me.ahoo.wow.openapi.OpenApiFixtures.schema
import org.junit.jupiter.api.Test

/** Accuracy tests for partial snapshot projection schemas and `idProperty` command descriptions. */
@Suppress("UNCHECKED_CAST")
class OpenApiAccuracyTest {
    @Test
    fun `partial snapshot projections should validate across query kinds while full state reads stay strict`() {
        val ordering = ManifestOpenApi.write(EShopOpenApiSnapshotTest.manifest("ordering"))
        OpenApiChecks.check(ordering)
        val querySchema = responseSchema(ordering, "/eshop-ordering/order/snapshot/query", "post")
        val kinds = querySchema["anyOf"] as List<Map<String, Any?>>
        val stateSchema = responseSchema(ordering, "/eshop-ordering/order/{id}/state", "get")
        val traceSchema = responseSchema(ordering, "/eshop-ordering/order/{id}/state/trace", "get")

        val partialRecord = """{"aggregateId":"o-1","state":{"status":"PAID","items":[{"productId":"p-1"}]}}"""
        val stateOmitted = """{"aggregateId":"o-1","version":2}"""
        val fullState = """{"confirmedProducts":["p-1"],"items":[{"productId":"p-1","quantity":1,"unitPrice":10}],""" +
            """"status":"PAID","totalAmount":10,"cancelReason":null,"paymentId":"pay-1"}"""
        val fullSnapshot = """{"tenantId":"t","aggregateId":"o-1","version":2,"ownerId":"u","spaceId":null,""" +
            """"deleted":false,"access":{},"firstEventTime":1,"lastEventTime":2,"operator":null,""" +
            """"firstOperator":null,"schedules":{},"state":$fullState}"""

        // Validate each query kind branch directly (list, paged, cursor, single) so wow.Snapshot cannot mask failures.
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
        listOf(
            kinds[0] to """{"list":[{"aggregateId":"o-1","state":123}],"limited":false}""",
            kinds[1] to """{"total":1,"exact":true,"list":[{"aggregateId":"o-1","state":null}]}""",
            kinds[2] to """{"list":[{"aggregateId":"o-1","state":[]}],"nextCursor":null}""",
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
    fun `body idProperty commands should describe the body property and never say the server chooses the id`() {
        val rendered = ManifestOpenApi.write(manifestWithBodyIds())
        OpenApiChecks.check(rendered)
        val paths = rendered["paths"] as Map<String, Map<String, Map<String, Any?>>>

        val restock = paths.getValue("/shop/cart/restock").getValue("post")["description"].toString()
        restock.assert().contains("taken from the body's `sku` property.")
            .doesNotContain("the server chooses", "names no aggregate id", "generated")

        val renamed = paths.getValue("/shop/cart/rename-stock").getValue("post")["description"].toString()
        renamed.assert().contains("taken from the body's `item_sku` property.")
            .doesNotContain("the server chooses", "names no aggregate id")

        listOf("/shop/cart/stock-nullable", "/shop/cart/upsert-optional", "/shop/cart/stock-nullable-ref").forEach {
            val description = paths.getValue(it).getValue("post")["description"].toString()
            description.assert().describedAs(it)
                .contains("taken from the body's `sku` property; when omitted or null, an id is generated.")
                .doesNotContain("the server chooses", "names no aggregate id")
        }

        val stockRequired = paths.getValue("/shop/cart/stock-required").getValue("post")["description"].toString()
        stockRequired.assert().contains("taken from the body's `sku` property.")
            .doesNotContain("the server chooses", "generated")

        val pathId = paths.getValue("/shop/cart/{id}/put-item").getValue("post")["description"].toString()
        pathId.assert().doesNotContain("taken from the body's", "names no aggregate id", "the server chooses")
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
            bodyCommand("StockNullable", Creation.REQUIRED, "sku"),
            bodyCommand("UpsertOptional", Creation.ALLOWED, "sku"),
            bodyCommand("StockNullableRef", Creation.REQUIRED, "sku"),
            bodyCommand("StockRequired", Creation.REQUIRED, "sku"),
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
                "sample.StockNullable" to objectDef("sku", mapOf("type" to listOf("string", "null")), required = true),
                "sample.UpsertOptional" to objectDef("sku", mapOf("type" to "string"), required = false),
                "sample.StockNullableRef" to objectDef(
                    "sku",
                    mapOf("anyOf" to listOf(mapOf("\$ref" to "#/$" + "defs/sample.Sku"), mapOf("type" to "null"))),
                    required = true,
                ),
                "sample.StockRequired" to objectDef("sku", mapOf("type" to "string"), required = true),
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
