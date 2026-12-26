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
package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.Schedules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A command a saga refers to by its class is named by its wire name once a Manifest says which command that is: the
 * references of a service's Manifest name no class a peer may move.
 */
class CommandReferencesTest {
    private fun command(name: String, type: String, mounted: Boolean = false) =
        CommandManifest(name = name, schema = Manifest.schemaRef(type), mounted = mounted)

    private fun aggregate(name: String, vararg commands: CommandManifest) = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef("sample.${name}State")),
        commands = commands.toList(),
    )

    private val inventory = Manifest(
        contexts = listOf(
            ContextManifest(
                "inventory",
                aggregates = listOf(
                    aggregate(
                        "stock",
                        command("Reserve", "inventory.stock.Reserve"),
                        command("Release", "inventory.stock.Release"),
                        command("Audit", "inventory.stock.Audit"),
                        command("Import", "inventory.stock.Import", mounted = true),
                    ),
                    aggregate("warehouse", command("Audit", "inventory.warehouse.Audit")),
                ),
            ),
        ),
        defs = mapOf(
            "inventory.stock.Reserve" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.ReserveStock"),
            "inventory.stock.Release" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.ReleaseStock"),
            "inventory.stock.Audit" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Shared"),
            "inventory.stock.Import" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.ImportStock"),
            "inventory.warehouse.Audit" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Shared"),
        ),
    )

    private fun saga(
        derives: List<String>? = emptyList(),
        calls: List<String>? = null,
        rejected: List<String>? = null,
        committed: List<String>? = null,
        schedules: List<String>? = null,
    ) = SubscriptionManifest(
        name = "OrderSaga.on",
        kind = SubscriptionKind.SAGA,
        source = SubscriptionSource(),
        function = FunctionManifest(FunctionKind.SAGA, "ordering", "OrderSaga", "on"),
        derives = derives,
        calls = calls,
        rejected = rejected,
        committed = committed,
        schedules = schedules,
    )

    private fun ref(type: String) = Manifest.schemaRef(type)

    private fun ordering(subscription: SubscriptionManifest, vararg defs: String) = Manifest(
        contexts = listOf(
            ContextManifest(
                "ordering",
                aggregates = listOf(aggregate("order", command("Cancel", "ordering.api.CancelOrder"))),
                subscriptions = listOf(subscription),
            ),
        ),
        defs = (listOf("sample.orderState", "ordering.api.CancelOrder") + defs).associateWith {
            mapOf("type" to "object", "x-wow-class" to it)
        },
    )

    private fun Manifest.subscription() = contexts.single().subscriptions.single()

    /** The system commands a saga sends, as `SystemCommandGroups.SENT_BY_A_SAGA` of `wow-spi` gives them. */
    private val sent = Lifecycle.COMMANDS + Schedules.COMMANDS + Ledger.COMMANDS
    private val sentByClass = sent.entries.associate { (name, type) -> type.name to name }

    private fun resolve(manifest: Manifest, contracts: List<Manifest>): Manifest =
        CommandReferences(listOf(manifest) + contracts, sentByClass).resolve(manifest)

    @Test
    fun `a peer's command should be named by its full type name, in each of the four lists`() {
        val reserve = ref("inventory.api.ReserveStock")
        val release = ref("inventory.api.ReleaseStock")
        val service = ordering(
            saga(
                derives = listOf(reserve, "ordering.order.Cancel"),
                calls = listOf(release),
                rejected = listOf(reserve),
                committed = listOf("ordering.order.Cancel", "inventory.stock.Audit"),
            ),
            "inventory.api.ReserveStock",
            "inventory.api.ReleaseStock",
        )
        val resolved = resolve(service, listOf(inventory)).subscription()
        // Sorted again: a name stands where its schema reference stood.
        resolved.derives.assert().containsExactly("inventory.stock.Reserve", "ordering.order.Cancel")
        resolved.calls.assert().containsExactly("inventory.stock.Release")
        resolved.rejected.assert().containsExactly("inventory.stock.Reserve")
        // A list none of whose references is named anew stays as it was written.
        resolved.committed.assert().containsExactly("ordering.order.Cancel", "inventory.stock.Audit")
    }

    @Test
    fun `a command a context of the service decides should be named through the service's own Manifest`() {
        // Another module of the service wrote the saga: it refers to the command by its class.
        val service = ordering(saga(derives = listOf(ref("ordering.api.CancelOrder"))))
        resolve(service, emptyList()).subscription().derives.assert()
            .containsExactly("ordering.order.Cancel")
        // The contract of the service's own context on the class path names the same command: still one.
        resolve(service, listOf(service)).subscription().derives.assert()
            .containsExactly("ordering.order.Cancel")
    }

    @Test
    fun `a system command's class should be named by its system name`() {
        val classes = sent.values.map { it.name }
        val service = ordering(saga(derives = classes.map(::ref)), *classes.toTypedArray())
        val resolved = resolve(service, listOf(inventory))
        resolved.subscription().derives.assert().containsExactlyElementsOf(sent.keys.sorted())
        resolved.defs.keys.assert().containsExactlyInAnyOrder("sample.orderState", "ordering.api.CancelOrder")
    }

    @Test
    fun `a class several commands share, a mounted command's or one no Manifest decides should stay a reference`() {
        val kept = listOf("inventory.api.ImportStock", "inventory.api.Shared", "elsewhere.api.Unknown").map(::ref)
        val service = ordering(saga(derives = kept), "inventory.api.Shared")
        val resolved = resolve(service, listOf(inventory))
        resolved.assert().isSameAs(service)
        resolved.subscription().derives.assert().containsExactlyElementsOf(kept)
        kept.forEach { CommandReferences(listOf(service, inventory), sentByClass).wireNameOf(it).assert().isNull() }
    }

    @Test
    fun `a schema only a rewritten reference held should leave, and one something else holds should stay`() {
        val reserve = ref("inventory.api.ReserveStock")
        val service = ordering(saga(derives = listOf(reserve)), "inventory.api.ReserveStock", "inventory.api.Line")
        // The command's schema holds another; a declared one nothing refers to was there before and stays.
        val nested = service.copyWith(
            defs = service.defs + mapOf(
                "inventory.api.ReserveStock" to mapOf(
                    "type" to "object",
                    CLASS_KEYWORD to "inventory.api.ReserveStock",
                    "properties" to mapOf("line" to mapOf("\$ref" to ref("inventory.api.Line"))),
                ),
                "ordering.api.Unreferenced" to mapOf("type" to "object"),
            ),
        )
        resolve(nested, listOf(inventory)).defs.keys.assert()
            .containsExactlyInAnyOrder("sample.orderState", "ordering.api.CancelOrder", "ordering.api.Unreferenced")
        // The state holds the line too: it stays, and only the command's schema leaves.
        val shared = nested.copyWith(
            defs = nested.defs + (
                "sample.orderState" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("line" to mapOf("\$ref" to ref("inventory.api.Line"))),
                )
                ),
        )
        resolve(shared, listOf(inventory)).defs.keys.assert().containsExactlyInAnyOrder(
            "sample.orderState",
            "ordering.api.CancelOrder",
            "ordering.api.Unreferenced",
            "inventory.api.Line",
        )
        // A reference that stays keeps its schema.
        val ambiguous = ordering(
            saga(derives = listOf(reserve, ref("inventory.api.Shared"))),
            "inventory.api.ReserveStock",
            "inventory.api.Shared",
        )
        resolve(ambiguous, listOf(inventory)).defs.keys.assert()
            .containsExactlyInAnyOrder("sample.orderState", "ordering.api.CancelOrder", "inventory.api.Shared")
    }

    @Test
    fun `a name should be itself, and a reference one Manifest decides its command`() {
        val reserveDefs = Schemas(
            mapOf("ordering.ReserveStock" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.ReserveStock"))
        )
        CommandReferences(emptyList(), sentByClass).wireNameOf("inventory.stock.Reserve").assert()
            .isEqualTo("inventory.stock.Reserve")
        CommandReferences(listOf(inventory), sentByClass).wireNameOf(ref("ordering.ReserveStock"), reserveDefs).assert()
            .isEqualTo("inventory.stock.Reserve")
        CommandReferences(
            emptyList(),
            sentByClass
        ).wireNameOf(ref("ordering.ReserveStock"), reserveDefs).assert().isNull()
        val (lifecycleName, lifecycleClass) = Lifecycle.COMMANDS.entries.first()
        val lifecycleDefs = Schemas(
            mapOf("ordering.Lifecycle" to mapOf("type" to "object", CLASS_KEYWORD to lifecycleClass.name))
        )
        CommandReferences(emptyList(), sentByClass).wireNameOf(ref("ordering.Lifecycle"), lifecycleDefs).assert()
            .isEqualTo(lifecycleName)
    }

    @Test
    fun `a system command should be named only by the set its caller gives`() {
        val (name, type) = Lifecycle.COMMANDS.entries.first()
        val defs = Schemas(mapOf("ordering.Lifecycle" to mapOf("type" to "object", CLASS_KEYWORD to type.name)))
        CommandReferences(emptyList(), emptyMap()).wireNameOf(ref("ordering.Lifecycle"), defs).assert().isNull()
        CommandReferences(emptyList(), mapOf(type.name to name)).wireNameOf(ref("ordering.Lifecycle"), defs).assert()
            .isEqualTo(name)
    }

    @Test
    fun `the one assembly should name the commands, the build's and the node's alike`() {
        val service = ordering(saga(derives = listOf(ref("inventory.api.ReserveStock"))), "inventory.api.ReserveStock")
        val assembled = ManifestAssembly.assemble(
            listOf(ManifestFragment("ordering-domain", service)),
            ServiceInfo("ordering-service", "10.0.0"),
            listOf(inventory),
            sentByClass,
        ) { null }
        assembled.subscription().derives.assert().containsExactly("inventory.stock.Reserve")
        assembled.defs.keys.assert().doesNotContain("inventory.api.ReserveStock")
    }

    @Test
    fun `an event no contract lists should be told of every fragment at once, before they are compared`() {
        fun taking(event: String): ManifestFragment {
            val manifest = ordering(saga(), event)
            val context = manifest.contexts.single()
            val subscriptions = context.subscriptions.map {
                it.copyWith(source = it.source.copyWith(eventSchemas = listOf(ref(event))))
            }
            return ManifestFragment(
                event,
                manifest.copyWith(contexts = listOf(context.copyWith(subscriptions = subscriptions))),
            )
        }
        // Both declare the context too, which the merge would refuse.
        val fragments = listOf(taking("billing.api.Charged"), taking("billing.api.Refunded"))
        val service = ServiceInfo("ordering-service")
        assertThrows<ContractException> {
            ManifestAssembly.assemble(fragments, service, listOf(inventory), sentByClass) { null }
        }.problems.map { it.substringAfter(" takes ").substringBefore(',') }.assert()
            .containsExactly("billing.api.Charged", "billing.api.Refunded")
    }

    @Test
    fun `a scheduled command should be named as the four lists name it, a subscription's and an aggregate's alike`() {
        val reserve = ref("inventory.api.ReserveStock")
        val shared = ref("inventory.api.Shared")
        val scheduling = saga(schedules = listOf(reserve, shared))
        val service = ordering(scheduling, "inventory.api.ReserveStock", "inventory.api.Shared")
            .let { manifest ->
                val context = manifest.contexts.single()
                val order = context.aggregates.single().copyWith(schedules = listOf("ordering.order.Cancel", reserve))
                manifest.copyWith(contexts = listOf(context.copyWith(aggregates = listOf(order))))
            }
        // Both lists are schema references until named, so a schema they alone hold is generated and kept.
        service.schemaRefs.assert().contains(reserve, shared)
        val resolved = resolve(service, listOf(inventory))
        // A class two aggregates share has no one name: it stays its reference, with its schema.
        resolved.subscription().schedules.assert().containsExactly(shared, "inventory.stock.Reserve")
        resolved.contexts.single().aggregates.single().schedules.assert()
            .containsExactly("inventory.stock.Reserve", "ordering.order.Cancel")
        resolved.defs.keys.assert().contains("inventory.api.Shared").doesNotContain("inventory.api.ReserveStock")
    }

    private fun mountedOrdering(transformsTo: List<String>, extraDefs: List<String>): Manifest {
        val mounted = CommandManifest(
            name = "ImportOrder",
            schema = ref("ordering.api.ImportOrder"),
            mounted = true,
            transformsTo = transformsTo,
        )
        val plain = CommandManifest(name = "Plain", schema = ref("ordering.api.Plain"), mounted = true)
        val order = aggregate("order", command("Cancel", "ordering.api.CancelOrder"), mounted, plain)
        val baseKeys = listOf(
            "sample.orderState",
            "ordering.api.CancelOrder",
            "ordering.api.ImportOrder",
            "ordering.api.Plain",
            "inventory.api.Line",
        ) + extraDefs
        val reserveSchema = mapOf(
            "type" to "object",
            CLASS_KEYWORD to "inventory.api.ReserveStock",
            "properties" to mapOf("line" to mapOf("\$ref" to ref("inventory.api.Line"))),
        )
        return Manifest(
            contexts = listOf(ContextManifest("ordering", aggregates = listOf(order))),
            defs = baseKeys.associateWith<String, Any?> { mapOf("type" to "object", CLASS_KEYWORD to it) } +
                ("inventory.api.ReserveStock" to reserveSchema),
        )
    }

    @Test
    fun `a mounted command's transformsTo should be in schemaRefs and named like the other command references`() {
        val reserve = ref("inventory.api.ReserveStock")
        val shared = ref("inventory.api.Shared")
        val imported = ref("inventory.api.ImportStock")
        val unknown = ref("elsewhere.api.Unknown")
        val (lifecycleName, lifecycleClass) = Lifecycle.COMMANDS.entries.first()
        val lifecycleRef = ref(lifecycleClass.name)
        val service = mountedOrdering(
            transformsTo = listOf(reserve, "ordering.order.Cancel", shared, imported, unknown, lifecycleRef),
            extraDefs = listOf(
                "inventory.api.Shared",
                "inventory.api.ImportStock",
                "elsewhere.api.Unknown",
                lifecycleClass.name,
            ),
        )
        service.schemaRefs.assert().contains(reserve, shared, imported, unknown, lifecycleRef)
        service.copyWith(defs = emptyMap()).unresolvedSchemaRefs.assert()
            .contains(reserve, shared, imported, unknown, lifecycleRef)

        val assembled = ManifestAssembly.assemble(
            listOf(ManifestFragment("ordering-domain", service)),
            ServiceInfo("ordering-service", "10.0.0"),
            listOf(inventory),
            sentByClass,
        ) { null }
        val commands = assembled.contexts.single().aggregates.single().commands.associateBy { it.name }
        commands.getValue("ImportOrder").transformsTo.assert().containsExactlyElementsOf(
            listOf(unknown, imported, shared, "inventory.stock.Reserve", "ordering.order.Cancel", lifecycleName)
                .sorted(),
        )
        // A null transformsTo stays null, never turned into an empty list.
        commands.getValue("Plain").transformsTo.assert().isNull()
        commands.getValue("Cancel").transformsTo.assert().isNull()
        // Resolved targets and transitive defs only they held leave; unresolved targets keep their schemas.
        assembled.defs.keys.assert()
            .doesNotContain("inventory.api.ReserveStock", "inventory.api.Line", lifecycleClass.name)
            .contains("inventory.api.Shared", "inventory.api.ImportStock", "elsewhere.api.Unknown")
        assembled.danglingSchemaRefs.assert().isEmpty()
    }

    @Test
    fun `a context command's transformsTo should be in schemaRefs and named, deduplicating resolved targets`() {
        val reserve = ref("inventory.api.ReserveStock")
        val runJob = CommandManifest(
            name = "wow.job.Run",
            schema = ref("ordering.api.RunJob"),
            system = true,
            transformsTo = listOf(reserve, "inventory.stock.Reserve"),
        )
        val stopJob = CommandManifest(name = "wow.job.Stop", schema = ref("ordering.api.StopJob"), system = true)
        val service = Manifest(
            contexts = listOf(ContextManifest("ordering", commands = listOf(runJob, stopJob))),
            defs = mapOf(
                "ordering.api.RunJob" to mapOf("type" to "object", CLASS_KEYWORD to "ordering.api.RunJob"),
                "ordering.api.StopJob" to mapOf("type" to "object", CLASS_KEYWORD to "ordering.api.StopJob"),
                "inventory.api.ReserveStock" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.ReserveStock"),
            ),
        )
        service.schemaRefs.assert().contains(reserve)
        service.copyWith(defs = emptyMap()).unresolvedSchemaRefs.assert().contains(reserve)
        val resolved = resolve(service, listOf(inventory))
        val commands = resolved.contexts.single().commands.associateBy { it.name }
        commands.getValue("wow.job.Run").transformsTo.assert().containsExactly("inventory.stock.Reserve")
        commands.getValue("wow.job.Stop").transformsTo.assert().isNull()
        resolved.defs.keys.assert().containsExactlyInAnyOrder("ordering.api.RunJob", "ordering.api.StopJob")
        resolved.danglingSchemaRefs.assert().isEmpty()
    }

    @Test
    fun `an unheld definition referencing a resolved command keeps the referenced definition so no ref dangles (#7798)`() {
        val reserve = ref("inventory.api.ReserveStock")
        val service = Manifest(
            contexts = listOf(
                ContextManifest(
                    "ordering",
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "OrderSaga.onCreated",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("ordering", listOf("order")),
                            function = FunctionManifest(FunctionKind.SAGA, "ordering", "OrderSaga", "onCreated"),
                            derives = listOf(reserve),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "ordering.api.Other" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("target" to Manifest.refSchema("inventory.api.ReserveStock")),
                ),
                "inventory.api.ReserveStock" to mapOf(
                    "type" to "object",
                    CLASS_KEYWORD to "inventory.api.ReserveStock",
                    "properties" to mapOf("line" to Manifest.refSchema("inventory.api.Line")),
                ),
                "inventory.api.Line" to mapOf("type" to "object"),
            ),
        )
        val resolved = resolve(service, listOf(inventory))
        resolved.defs.keys.assert()
            .containsExactlyInAnyOrder("ordering.api.Other", "inventory.api.ReserveStock", "inventory.api.Line")
        resolved.danglingSchemaRefs.assert().isEmpty()
    }
}
