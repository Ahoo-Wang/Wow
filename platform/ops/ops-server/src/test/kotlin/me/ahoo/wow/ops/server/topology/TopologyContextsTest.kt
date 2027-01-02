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

package me.ahoo.wow.ops.server.topology

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.ops.api.topology.TopologyContext
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Verifies [TopologyContexts] projects every committed `manifest/baseline.json` and full-feature synthetic Manifest
 * into typed [TopologyContext] commands with deterministic NON_NULL SHA-256 digests and non-blank service names.
 */
@OptIn(InternalWowApi::class)
class TopologyContextsTest {
    @Test
    fun `maps a full-feature synthetic manifest deterministically with NON_NULL canonical JSON and digest`() {
        val manifest = syntheticManifest()
        val sync = checkNotNull(TopologyContexts.syncCommand(manifest, "billing", 1_700_000_000_000L))
        sync.service.assert().isEqualTo("billing-service")
        sync.version.assert().isEqualTo("2.1.0")
        sync.syncedAt.assert().isEqualTo(1_700_000_000_000L)
        sync.context.name.assert().isEqualTo("billing")
        sync.context.description.assert().isNull()

        val canonical = String(TopologyContexts.canonicalBytesOf(sync.context), Charsets.UTF_8)
        canonical.assert().isEqualTo(SYNTHETIC_CANONICAL_JSON)
        sync.digest.assert().isEqualTo(SYNTHETIC_DIGEST)

        // Round-trips cleanly through WowJson.mapper into an equal TopologyContext.
        val decoded = WowJson.mapper.readValue(canonical, TopologyContext::class.java)
        decoded.assert().isEqualTo(sync.context)
    }

    @Test
    fun `maps non-null context, aggregate, command, and event descriptions into canonical JSON and digest`() {
        val manifest = Manifest(
            service = ServiceInfo("billing-service", "2.1.0"),
            contexts = listOf(
                ContextManifest(
                    name = "billing",
                    description = "Billing domain",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "invoice",
                            description = "Customer invoice",
                            state = StateManifest("#/\$defs/InvoiceState"),
                            commands = listOf(
                                CommandManifest(
                                    name = "IssueInvoice",
                                    schema = "#/\$defs/IssueInvoice",
                                    creation = Creation.REQUIRED,
                                    description = "Issues an invoice",
                                ),
                            ),
                            events = listOf(
                                EventManifest(
                                    name = "InvoiceIssued",
                                    revision = 1,
                                    schema = "#/\$defs/InvoiceIssued",
                                    description = "Invoice was issued",
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val sync = checkNotNull(TopologyContexts.syncCommand(manifest, "billing", 1_700_000_000_000L))
        sync.context.description.assert().isEqualTo("Billing domain")
        val agg = sync.context.aggregates.single()
        agg.description.assert().isEqualTo("Customer invoice")
        agg.commands.single().description.assert().isEqualTo("Issues an invoice")
        agg.events.single().description.assert().isEqualTo("Invoice was issued")
        val canonical = String(TopologyContexts.canonicalBytesOf(sync.context), Charsets.UTF_8)
        canonical.assert()
            .contains(""""description":"Billing domain"""")
            .contains(""""description":"Customer invoice"""")
            .contains(""""description":"Issues an invoice"""")
            .contains(""""description":"Invoice was issued"""")
    }

    @Test
    fun `falls back to context name when manifest service is missing or blank`() {
        val noService = Manifest(contexts = listOf(ContextManifest(name = "inventory")))
        val blankService = Manifest(
            service = ServiceInfo("   ", "1.0.0"),
            contexts = listOf(ContextManifest(name = "inventory")),
        )
        checkNotNull(TopologyContexts.syncCommand(noService, "inventory", 100L)).service
            .assert().isEqualTo("inventory")
        checkNotNull(TopologyContexts.syncCommand(blankService, "inventory", 100L)).service
            .assert().isEqualTo("inventory")
    }

    @Test
    fun `returns null when the manifest does not declare the requested context`() {
        val manifest = Manifest(
            service = ServiceInfo("other-service", "1.0.0"),
            contexts = listOf(ContextManifest(name = "other")),
        )
        TopologyContexts.syncCommand(manifest, "eshop-ordering", 100L).assert().isNull()
    }

    @Test
    fun `maps every committed manifest baseline cleanly`() {
        val root = findRepositoryRoot()
        val baselines = root.walkTopDown()
            .onEnter { dir -> dir.name !in setOf(".git", "build", "node_modules", ".gradle", ".claude", ".kotlin") }
            .filter { file -> file.isFile && file.name == "baseline.json" && file.parentFile?.name == "manifest" }
            .sortedBy { it.relativeTo(root).invariantSeparatorsPath }
            .toList()
        baselines.size.assert().isGreaterThanOrEqualTo(9)

        baselines.forEach { file ->
            val raw = WowJson.mapper.readValue(file.readBytes(), Map::class.java)
            val manifest = ManifestTree.read(raw, ManifestTree.ReadMode.Lenient {})
            val commands = TopologyContexts.syncCommands(manifest, 1_700_000_000_000L)
            commands.assert().isNotEmpty()
            commands.forEach { cmd ->
                cmd.service.isNotBlank().assert().isTrue()
                cmd.digest.length.assert().isEqualTo(64)
                val source = manifest.contexts.single { it.name == cmd.context.name }
                cmd.context.description.assert().isEqualTo(source.description)
                cmd.context.aggregates.map { it.name to it.description }.assert()
                    .isEqualTo(source.aggregates.map { it.name to it.description })
                val decoded = WowJson.mapper.readValue(
                    TopologyContexts.canonicalBytesOf(cmd.context),
                    TopologyContext::class.java,
                )
                decoded.assert().isEqualTo(cmd.context)
            }
        }
    }

    private fun findRepositoryRoot(): File {
        var dir = File(System.getProperty("user.dir")).canonicalFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            dir = requireNotNull(dir.parentFile) { "Could not locate repository root from ${System.getProperty("user.dir")}" }
        }
        return dir
    }

    private companion object {
        private fun syntheticAggregate(): AggregateManifest = AggregateManifest(
            name = "invoice",
            description = null,
            state = StateManifest("#/\$defs/InvoiceState"),
            commands = listOf(
                CommandManifest(
                    name = "IssueInvoice",
                    schema = "#/\$defs/IssueInvoice",
                    creation = Creation.REQUIRED,
                    produces = listOf("InvoiceIssued"),
                    routes = listOf(RouteManifest("POST", "/billing/invoice/issue")),
                    mounted = true,
                    transformsTo = listOf("billing.invoice.Finalize"),
                    description = null,
                    system = false,
                    internal = true,
                ),
            ),
            events = listOf(EventManifest(name = "InvoiceIssued", revision = 2, schema = "#/\$defs/InvoiceIssued")),
            queries = listOf(QueryManifest(model = "snapshot")),
            schedules = listOf("billing.invoice.Expire"),
            ownership = Ownership.TENANT,
        )

        private fun syntheticSubscription(): SubscriptionManifest = SubscriptionManifest(
            name = "BillingSaga.onInvoiceIssued",
            kind = SubscriptionKind.SAGA,
            function = FunctionManifest(
                kind = FunctionKind.SAGA,
                context = "billing",
                processor = "BillingSaga",
                name = "onInvoiceIssued",
            ),
            source = SubscriptionSource(
                context = "billing",
                aggregates = listOf("invoice"),
                events = listOf("InvoiceIssued"),
            ),
            derives = listOf("payment.charge.Collect"),
            calls = listOf("ledger.entry.Post"),
            schedules = listOf("billing.invoice.Remind"),
            rejected = listOf("payment.charge.Collect"),
            committed = listOf("ledger.entry.Post"),
            job = JobManifest("DailySweep", "0 0 * * *", "Asia/Shanghai", JobScope.TENANT),
        )

        fun syntheticManifest(): Manifest = Manifest(
            service = ServiceInfo("billing-service", "2.1.0"),
            contexts = listOf(
                ContextManifest(
                    name = "billing",
                    description = null,
                    aggregates = listOf(syntheticAggregate()),
                    subscriptions = listOf(syntheticSubscription()),
                    published = listOf(PublishedManifest("invoice", "wow.billing.invoice.state", includeState = false)),
                ),
            ),
        )

        // Exact canonical JSON produced by TopologyPayload (NON_NULL fields in declaration order) before removal.
        const val SYNTHETIC_CANONICAL_JSON =
            """{"name":"billing","aggregates":[{"name":"invoice","commands":[{"name":"IssueInvoice",""" +
                """"creation":"required","produces":["InvoiceIssued"],"routes":[{"method":"POST",""" +
                """"path":"/billing/invoice/issue"}],"mounted":true,"transformsTo":["billing.invoice.Finalize"],""" +
                """"system":false,"internal":true}],"events":[{"name":"InvoiceIssued","revision":2}],""" +
                """"queries":["snapshot"],"schedules":["billing.invoice.Expire"],"ownership":"tenant"}],""" +
                """"subscriptions":[{"name":"BillingSaga.onInvoiceIssued","kind":"saga","processor":"BillingSaga",""" +
                """"function":"onInvoiceIssued","source":{"context":"billing","aggregates":["invoice"],""" +
                """"events":["InvoiceIssued"]},"derives":["payment.charge.Collect"],"calls":["ledger.entry.Post"],""" +
                """"schedules":["billing.invoice.Remind"],"rejected":["payment.charge.Collect"],""" +
                """"committed":["ledger.entry.Post"],"job":{"name":"DailySweep","cron":"0 0 * * *",""" +
                """"timeZone":"Asia/Shanghai","scope":"tenant"}}],"published":[{"aggregate":"invoice",""" +
                """"topic":"wow.billing.invoice.state","includeState":false}]}"""

        const val SYNTHETIC_DIGEST = "a533dbeee45d8be7f31d58a4ebf38e33c0866b482e91243ceec84c13584edafd"
    }
}
