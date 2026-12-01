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
 * `Manifest.schemaRefs` left out. A node refuses to start on such a fragment, whatever a contract decides, so the merge
 * refuses it before it assembles, naming the module's fragment and what to do.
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
    fun `an older fragment should be refused, naming the module to rebuild, whether or not a contract decides its command`() {
        // CancelOrder the ordering's contract decides, RemindLater no Manifest at hand: a node refuses both fragments.
        listOf("ordering.CancelOrder", "ordering.RemindLater").forEach { scheduled ->
            val output = File(directory, "manifest.json")
            val refused = assertThrows<IllegalStateException> { merge(olderFragment(scheduled), output) }
            val references = listOf(ref(scheduled), ref("ordering.OrderStockConfirmed")).sorted().joinToString()
            refused.message.assert().isEqualTo(
                "The fragment project ':eshop-payment-domain' META-INF/wow/manifest/eshop-payment-domain.json refers " +
                    "to schemas it does not hold: $references. Every #/\$defs/ reference of a Manifest keeps its " +
                    "schema in the document: rebuild the module with this version of the Wow Gradle plugin (a " +
                    "fragment an earlier one completed may lack the schema of a peer's event a subscription takes by " +
                    "type, or of a command its subscriptions or aggregates schedule; apply the me.ahoo.wow plugin to a " +
                    "module whose fragment is not completed), and refer only to definitions the fragment holds in a " +
                    "schema declared in wow { schemaOverrides }.",
            )
            output.exists().assert().isFalse()
        }
    }
}
