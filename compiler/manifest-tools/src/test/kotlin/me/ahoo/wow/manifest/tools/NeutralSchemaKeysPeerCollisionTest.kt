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

package me.ahoo.wow.manifest.tools

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.NeutralSchemaKeys
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.openapi.ManifestOpenApi
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/**
 * Regression tests for #8695: peer subscription, schedule, and `transformsTo` references must never steal an
 * own-context `$defs` key or leave an orphaned `_2` suffix after [ManifestAssembly.assemble] prunes peer schemas.
 */
@OptIn(ExperimentalCompilerApi::class)
class NeutralSchemaKeysPeerCollisionTest {
    private fun obj(className: String, properties: Map<String, Any?> = emptyMap()): Map<String, Any?> = buildMap {
        put("type", "object")
        put(CLASS_KEYWORD, className)
        if (properties.isNotEmpty()) put("properties", properties)
    }

    private fun enumDef(className: String, vararg values: String): Map<String, Any?> = mapOf(
        "type" to "string",
        "enum" to values.toList(),
        CLASS_KEYWORD to className,
    )

    private fun refProp(key: String): Map<String, Any?> = mapOf("\$ref" to schemaRef(key))

    private fun peerCollisionFragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "work-order",
                aggregates = listOf(
                    AggregateManifest(
                        name = "work_order",
                        state = StateManifest(schemaRef("com.example.workorder.api.WorkOrderState")),
                        commands = listOf(
                            CommandManifest(
                                name = "MountAdjust",
                                schema = schemaRef("com.example.workorder.api.MountAdjust"),
                                mounted = true,
                                transformsTo = listOf(schemaRef("com.example.wms.api.command.AdjustStock")),
                            ),
                        ),
                        schedules = listOf(schemaRef("com.example.wms.api.command.RecountStock")),
                    ),
                    AggregateManifest(
                        name = "dispatch",
                        state = StateManifest(schemaRef("com.example.workorder.api.DispatchState")),
                    ),
                ),
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "StockSaga.onStockChanged",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(
                            events = listOf("StockChanged"),
                            eventSchemas = listOf(schemaRef("com.example.wms.api.event.StockChanged")),
                        ),
                        function = FunctionManifest(FunctionKind.SAGA, "work-order", "StockSaga", "onStockChanged"),
                        derives = listOf(schemaRef("com.example.wms.api.command.ReserveStock")),
                    ),
                ),
                routes = listOf(
                    ServiceRouteManifest(
                        name = "list",
                        route = RouteManifest("GET", "/work-order/list"),
                        parameters = listOf(
                            RouteParameterManifest(
                                name = "filter",
                                location = RouteParameterManifest.Location.QUERY,
                                schema = refProp("com.example.workorder.api.FilterKind"),
                            ),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun ownDefs(): Map<String, Map<String, Any?>> = mapOf(
        "com.example.workorder.api.WorkOrderState" to obj(
            "com.example.workorder.api.WorkOrderState",
            mapOf(
                "inventoryType" to refProp("com.example.workorder.api.common.inventory.InventoryType"),
                "page" to refProp("com.example.workorder.api.Page(java.lang.String)"),
                "line" to refProp("com.example.workorder.api.OrderLine"),
                "reason" to refProp("com.example.workorder.api.AdjustReason"),
                "money" to refProp("com.example.common.Money"),
            ),
        ),
        "com.example.workorder.api.DispatchState" to obj(
            "com.example.workorder.api.DispatchState",
            mapOf(
                "inventoryType" to refProp("com.example.workorder.api.common.inventory.InventoryType"),
                "page" to refProp("com.example.workorder.api.Page(java.lang.String)"),
            ),
        ),
        "com.example.workorder.api.MountAdjust" to obj("com.example.workorder.api.MountAdjust"),
        "com.example.workorder.api.common.inventory.InventoryType" to
            enumDef("com.example.workorder.api.common.inventory.InventoryType", "OWN"),
        "com.example.workorder.api.Page(java.lang.String)" to obj("com.example.workorder.api.Page"),
        "com.example.workorder.api.OrderLine" to obj("com.example.workorder.api.OrderLine"),
        "com.example.workorder.api.AdjustReason" to enumDef("com.example.workorder.api.AdjustReason", "LOCAL"),
        "com.example.workorder.api.FilterKind" to enumDef("com.example.workorder.api.FilterKind", "OPEN"),
        "com.example.common.Money" to obj("com.example.common.Money"),
    )

    private fun peerDefs(): Map<String, Map<String, Any?>> = mapOf(
        "com.example.wms.api.event.StockChanged" to obj(
            "com.example.wms.api.event.StockChanged",
            mapOf(
                "inventoryType" to refProp("com.example.wms.api.inventory.InventoryType"),
                "page" to refProp("com.example.wms.api.Page(java.lang.String)"),
                "filter" to refProp("com.example.wms.api.FilterKind"),
                "money" to refProp("com.example.common.Money"),
            ),
        ),
        "com.example.wms.api.command.ReserveStock" to obj(
            "com.example.wms.api.command.ReserveStock",
            mapOf("inventoryType" to refProp("com.example.wms.api.inventory.InventoryType")),
        ),
        "com.example.wms.api.command.RecountStock" to obj(
            "com.example.wms.api.command.RecountStock",
            mapOf("line" to refProp("com.example.wms.api.OrderLine")),
        ),
        "com.example.wms.api.command.AdjustStock" to obj(
            "com.example.wms.api.command.AdjustStock",
            mapOf("reason" to refProp("com.example.wms.api.AdjustReason")),
        ),
        "com.example.wms.api.inventory.InventoryType" to
            enumDef("com.example.wms.api.inventory.InventoryType", "WMS"),
        "com.example.wms.api.Page(java.lang.String)" to obj("com.example.wms.api.Page"),
        "com.example.wms.api.OrderLine" to obj("com.example.wms.api.OrderLine"),
        "com.example.wms.api.AdjustReason" to enumDef("com.example.wms.api.AdjustReason", "WMS"),
        "com.example.wms.api.FilterKind" to enumDef("com.example.wms.api.FilterKind", "WMS_FILTER"),
    )

    private fun wmsPeerContract(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "wms",
                aggregates = listOf(
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(schemaRef("wms.stock")),
                        commands = listOf(
                            CommandManifest("ReserveStock", schema = schemaRef("wms.stock.ReserveStock")),
                            CommandManifest("RecountStock", schema = schemaRef("wms.stock.RecountStock")),
                            CommandManifest("AdjustStock", schema = schemaRef("wms.stock.AdjustStock")),
                        ),
                        events = listOf(
                            EventManifest("StockChanged", schema = schemaRef("wms.stock.StockChanged")),
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "wms.stock" to obj("com.example.wms.api.StockState"),
            "wms.stock.ReserveStock" to obj("com.example.wms.api.command.ReserveStock"),
            "wms.stock.RecountStock" to obj("com.example.wms.api.command.RecountStock"),
            "wms.stock.AdjustStock" to obj("com.example.wms.api.command.AdjustStock"),
            "wms.stock.StockChanged" to obj("com.example.wms.api.event.StockChanged"),
        ),
    )

    @Test
    fun `peer subscription, schedule and transformsTo references never displace own-context keys`() {
        val rewritten = NeutralSchemaKeys.rewrite(peerCollisionFragment(), ownDefs() + peerDefs()) { null }.manifest
        rewritten.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()

        // Own-context types keep their clean unsuffixed keys in the fragment even when peer packages sort earlier.
        (rewritten.defs.getValue("work-order.InventoryType") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.workorder.api.common.inventory.InventoryType")
        (rewritten.defs.getValue("work-order.Page(String)") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.workorder.api.Page")
        (rewritten.defs.getValue("work-order.FilterKind") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.workorder.api.FilterKind")
        (rewritten.defs.getValue("work-order.work_order.OrderLine") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.workorder.api.OrderLine")
        (rewritten.defs.getValue("work-order.work_order.AdjustReason") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.workorder.api.AdjustReason")
        // A shared class used by one own aggregate and a peer event stays owned by that aggregate.
        (rewritten.defs.getValue("work-order.work_order.Money") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.common.Money")

        // Colliding peer-only types take the displaced keys in the fragment.
        (rewritten.defs.getValue("work-order.InventoryType_2") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.wms.api.inventory.InventoryType")
        (rewritten.defs.getValue("work-order.Page_2(String)") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.wms.api.Page")
        (rewritten.defs.getValue("work-order.FilterKind_2") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.wms.api.FilterKind")
        (rewritten.defs.getValue("work-order.work_order.OrderLine_2") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.wms.api.OrderLine")
        (rewritten.defs.getValue("work-order.work_order.MountAdjust.AdjustReason") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.example.wms.api.AdjustReason")

        // After manifest assembly resolves peer references, peer copies are pruned with zero orphaned _2 keys.
        val assembled = ManifestAssembly.assemble(
            fragments = listOf(ManifestFragment("work-order.json", rewritten)),
            service = ServiceInfo("work-order-service"),
            contracts = listOf(wmsPeerContract()),
            systemCommands = emptyMap(),
        ) { null }
        SchemaReferences.check(assembled, "work-order.json")
        assembled.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        assembled.defs.keys.filter { "_2" in it }.assert().isEmpty()
        assembled.defs.keys.assert().containsExactlyInAnyOrder(
            "work-order.work_order",
            "work-order.work_order.MountAdjust",
            "work-order.dispatch",
            "work-order.InventoryType",
            "work-order.Page(String)",
            "work-order.FilterKind",
            "work-order.work_order.OrderLine",
            "work-order.work_order.AdjustReason",
            "work-order.work_order.Money",
        )
        val context = assembled.contexts.single()
        val saga = context.subscriptions.single()
        saga.source.context.assert().isEqualTo("wms")
        saga.source.aggregates.assert().containsExactly("stock")
        saga.source.eventSchemas.assert().isEmpty()
        saga.derives.assert().containsExactly("wms.stock.ReserveStock")
        val workOrder = context.aggregates.single { it.name == "work_order" }
        workOrder.schedules.assert().containsExactly("wms.stock.RecountStock")
        workOrder.commands.single { it.name == "MountAdjust" }.transformsTo
            .assert().containsExactly("wms.stock.AdjustStock")

        val openApi = ManifestJson.pretty(ManifestOpenApi.write(assembled))
        openApi.assert().contains("work-order.InventoryType").doesNotContain("work-order.InventoryType_2")
    }

    private fun wmsPeerSource(): SourceFile = SourceFile.kotlin(
        "WmsPeer.kt",
        """
        package com.aaa.wms.api

        enum class InventoryType { RAW, FINISHED }
        data class StockStateView(val id: String)
        data class StockChanged(val inventoryType: InventoryType, val backupType: InventoryType?)
        """.trimIndent(),
    )

    private fun workOrderDomainSource(): SourceFile = SourceFile.kotlin(
        "WorkOrderDomain.kt",
        """
        package com.zzz.workorder

        import com.aaa.wms.api.StockChanged
        import com.aaa.wms.api.StockStateView
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.OnEvent
        import me.ahoo.wow.api.annotation.Saga
        import me.ahoo.wow.api.subscribe.StateTypedEvent

        @BoundedContext(name = "work-order")
        object WorkOrderContext

        enum class InventoryType { WORKSHOP, OUTSOURCED }

        @CreateAggregate
        data class CreateWorkOrder(val inventoryType: InventoryType, val fallbackType: InventoryType?)
        data class WorkOrderCreated(val inventoryType: InventoryType)
        class WorkOrderState(val id: String) {
            var inventoryType: InventoryType = InventoryType.WORKSHOP
            fun onSourcing(event: WorkOrderCreated) { inventoryType = event.inventoryType }
        }
        @AggregateRoot
        class WorkOrder(private val state: WorkOrderState) {
            fun onCommand(command: CreateWorkOrder) = WorkOrderCreated(command.inventoryType)
        }

        @CreateAggregate
        data class CreateDispatch(val inventoryType: InventoryType)
        data class DispatchCreated(val inventoryType: InventoryType)
        class DispatchState(val id: String) {
            var inventoryType: InventoryType = InventoryType.WORKSHOP
            fun onSourcing(event: DispatchCreated) { inventoryType = event.inventoryType }
        }
        @AggregateRoot
        class Dispatch(private val state: DispatchState) {
            fun onCommand(command: CreateDispatch) = DispatchCreated(command.inventoryType)
        }

        @Saga
        class WmsStockSaga {
            @OnEvent
            fun onStockChanged(event: StateTypedEvent<StockStateView?, StockChanged>) = Unit
        }
        """.trimIndent(),
    )

    private fun compiledWmsPeerContract(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "wms",
                aggregates = listOf(
                    AggregateManifest(
                        name = "stock",
                        state = StateManifest(schemaRef("wms.stock")),
                        events = listOf(EventManifest("StockChanged", schema = schemaRef("wms.stock.StockChanged"))),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "wms.stock" to obj("com.aaa.wms.api.StockState"),
            "wms.stock.StockChanged" to obj("com.aaa.wms.api.StockChanged"),
        ),
    )

    @Test
    fun `compiled KSP domain with peer event sharing enum simple name keeps clean own-context key end to end`() {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(wmsPeerSource(), workOrderDomainSource())
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragmentFile = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragmentFile))

        completed.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        (completed.defs.getValue("work-order.InventoryType") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.zzz.workorder.InventoryType")
        (completed.defs.getValue("work-order.InventoryType_2") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.aaa.wms.api.InventoryType")

        val assembled = ManifestAssembly.assemble(
            fragments = listOf(ManifestFragment("work-order.json", completed)),
            service = ServiceInfo("work-order-service"),
            contracts = listOf(compiledWmsPeerContract()),
            systemCommands = emptyMap(),
        ) { null }
        SchemaReferences.check(assembled, "work-order.json")
        assembled.defs.keys.filter { "_2" in it }.assert().isEmpty()
        (assembled.defs.getValue("work-order.InventoryType") as Map<*, *>)[CLASS_KEYWORD]
            .assert().isEqualTo("com.zzz.workorder.InventoryType")
        val openApi = ManifestJson.pretty(ManifestOpenApi.write(assembled))
        openApi.assert().contains("work-order.InventoryType").doesNotContain("work-order.InventoryType_2")
    }
}
