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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A service whose class path holds a module an earlier version of the plugin completed (#7294): its fragment holds the
 * references of an event a subscription takes by type and of the commands it schedules without their schemas, which
 * `Manifest.schemaRefs` left out. The merge resolves the event and names the commands a contract decides before it
 * looks for a schema it lacks; a scheduled command no Manifest at hand decides is refused, naming the module's
 * fragment and what to do.
 */
class OlderFragmentsMergeTest {
    @TempDir
    lateinit var directory: File

    private fun ref(key: String) = Manifest.schemaRef(key)

    private val objectSchema = mapOf("type" to "object")

    /** The payment domain's fragment as an earlier version completed it: [scheduled] and the event without schemas. */
    private fun olderFragment(scheduled: String): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "eshop-payment",
                aggregates = listOf(
                    AggregateManifest(
                        "payment",
                        state = StateManifest(ref("payment.PaymentState")),
                        schedules = listOf(ref(scheduled)),
                    ),
                ),
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "OrderPaymentSaga.onOrderStockConfirmed",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(
                            events = listOf("OrderStockConfirmed"),
                            eventSchemas = listOf(ref("ordering.OrderStockConfirmed")),
                        ),
                        function = FunctionManifest(
                            FunctionKind.SAGA,
                            "eshop-payment",
                            "OrderPaymentSaga",
                            "onOrderStockConfirmed",
                        ),
                        derives = emptyList(),
                        schedules = listOf(ref(scheduled)),
                    ),
                ),
            ),
        ),
        defs = mapOf("payment.PaymentState" to objectSchema),
    )

    /** The ordering's contract on the class path: it lists the event and decides `CancelOrder`. */
    private val ordering = Manifest(
        contexts = listOf(
            ContextManifest(
                "eshop-ordering",
                aggregates = listOf(
                    AggregateManifest(
                        "order",
                        state = StateManifest(ref("ordering.OrderState")),
                        commands = listOf(CommandManifest("CancelOrder", schema = ref("ordering.CancelOrder"))),
                        events = listOf(
                            EventManifest("OrderStockConfirmed", schema = ref("ordering.OrderStockConfirmed")),
                        ),
                    ),
                ),
            ),
        ),
        defs = listOf("ordering.OrderState", "ordering.CancelOrder", "ordering.OrderStockConfirmed")
            .associateWith { objectSchema },
    )

    private fun merge(fragment: Manifest, output: File): Int {
        val domain = File(directory, "payment-domain").also {
            ManifestJson.write(fragment, File(it, "${Manifest.FRAGMENT_DIRECTORY}/eshop-payment-domain.json"))
        }
        val api = File(directory, "ordering-api")
        ManifestJson.write(ordering, File(api, PeerContracts.RESOURCE))
        val owners = mapOf(
            domain.path to "project ':eshop-payment-domain'",
            api.path to "project ':eshop-ordering-api'",
        )
        return ManifestTools.merge(listOf(domain, api), owners, "eshop-payment-service", "fallback", null, output)
    }

    @Test
    fun `an older fragment's event taken by type and a scheduled command a contract decides should merge`() {
        val output = File(directory, "manifest.json")
        merge(olderFragment("ordering.CancelOrder"), output).assert().isEqualTo(1)
        val manifest = ManifestJson.read(output)
        val context = manifest.contexts.single()
        val saga = context.subscriptions.single()
        saga.source.context.assert().isEqualTo("eshop-ordering")
        saga.source.eventSchemas.assert().isEmpty()
        saga.schedules.assert().containsExactly("eshop-ordering.order.CancelOrder")
        context.aggregates.single().schedules.assert().containsExactly("eshop-ordering.order.CancelOrder")
        SchemaReferences.dangling(manifest).assert().isEmpty()
    }

    @Test
    fun `an older fragment's scheduled command no Manifest decides should be refused, naming the module to rebuild`() {
        val output = File(directory, "manifest.json")
        val refused = assertThrows<IllegalStateException> { merge(olderFragment("ordering.RemindLater"), output) }
        refused.message.assert().isEqualTo(
            "The Manifest refers to schemas no fragment holds: #/\$defs/ordering.RemindLater (in project " +
                "':eshop-payment-domain' META-INF/wow/manifest/eshop-payment-domain.json). A fragment this version " +
                "of the Wow Gradle plugin completes holds the " +
                "schema of every class it refers to: rebuild each module named with this version (one an earlier " +
                "version completed may lack the schema of a command its subscriptions or aggregates schedule), " +
                "and apply the me.ahoo.wow plugin to a module whose fragment is not completed.",
        )
        output.exists().assert().isFalse()
    }
}
