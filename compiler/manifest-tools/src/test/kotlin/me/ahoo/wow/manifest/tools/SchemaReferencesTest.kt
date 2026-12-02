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
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A completed fragment and a context's contract that would hold a reference whose schema they do not fail where they
 * are written, naming each reference (#7294), as the merge refuses one for the service's Manifest.
 */
class SchemaReferencesTest {
    class LedgerState(val id: String)

    @TempDir
    lateinit var directory: File

    private val state = Manifest.schemaRef(LedgerState::class.java.name)

    @Test
    fun `completing a fragment whose declared schema refers to a definition it does not hold should fail, naming it`() {
        val skeleton = File(directory, "ledger.json").also {
            ManifestJson.write(
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "ledger",
                            aggregates = listOf(AggregateManifest("book", state = StateManifest(state))),
                        ),
                    ),
                ),
                it,
            )
        }
        val output = File(directory, "out/ledger.json")
        val declared = """{"type":"object","properties":{"owner":{"${'$'}ref":"#/${'$'}defs/com.example.Owner"}}}"""
        assertThrows<IllegalStateException> {
            ManifestTools.completeFragment(skeleton, output, mapOf(LedgerState::class.java.name to declared))
        }.message.assert().isEqualTo(
            "The completed fragment ledger.json refers to schemas it does not hold: #/\$defs/com.example.Owner. " +
                "Every #/\$defs/ reference of a Manifest keeps its schema in the document: rebuild the module with " +
                "this version of the Wow Gradle plugin (a fragment an earlier one completed may lack the schema of a " +
                "peer's event a subscription takes by type, or of a command its subscriptions or aggregates schedule; " +
                "apply the me.ahoo.wow plugin to a module whose fragment is not completed), and refer only to " +
                "definitions the fragment holds in a schema declared in wow { schemaOverrides }.",
        )
        output.exists().assert().isFalse()
    }

    @Test
    fun `completing a fragment whose declared schema holds values that read like references should pass (#7697)`() {
        val skeleton = File(directory, "ledger.json").also {
            ManifestJson.write(
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "ledger",
                            aggregates = listOf(AggregateManifest("book", state = StateManifest(state))),
                        ),
                    ),
                ),
                it,
            )
        }
        val output = File(directory, "out/ledger.json")
        val legacy = "#/${'$'}defs/legacy"
        val declared = """{"type":"object","properties":{"id":{"type":"string","const":"$legacy",""" +
            """"enum":["$legacy"],"default":"$legacy","examples":["$legacy"],"description":"$legacy",""" +
            """"title":"$legacy","x-wow-note":"$legacy"}}}"""
        ManifestTools.completeFragment(skeleton, output, mapOf(LedgerState::class.java.name to declared))
        val id = (ManifestJson.read(output).defs[LedgerState::class.java.name] as Map<*, *>)["properties"]
            .let { (it as Map<*, *>)["id"] as Map<*, *> }
        id["const"].assert().isEqualTo(legacy)
        id["title"].assert().isEqualTo(legacy)
    }

    @Test
    fun `a contract of a fragment completed before the fix, its peer event without its schema, should fail, naming it`() {
        // The eShop payment domain's completed fragment on main: OrderPaymentSaga takes the ordering's event by type,
        // and Manifest.schemaRefs left the event references out, so its schema was never generated.
        val event = Manifest.schemaRef("me.ahoo.wow.example.eshop.ordering.api.order.OrderStockConfirmed")
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "eshop-payment",
                    aggregates = listOf(AggregateManifest("payment", state = StateManifest(state))),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "OrderPaymentSaga.onOrderStockConfirmed",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource(
                                events = listOf("OrderStockConfirmed"),
                                eventSchemas = listOf(event),
                            ),
                            function = FunctionManifest(
                                FunctionKind.SAGA,
                                "eshop-payment",
                                "OrderPaymentSaga",
                                "onOrderStockConfirmed",
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(LedgerState::class.java.name to mapOf("type" to "object")),
        )
        val file = File(directory, "fragment/eshop-payment-domain.json").also { ManifestJson.write(fragment, it) }
        val contract = File(directory, "domain/contract.json")
        assertThrows<IllegalStateException> {
            ManifestTools.generateContract(
                listOf(file),
                null,
                "me.ahoo.wow.example.eshop.payment.api",
                ":eshop-payment-domain",
                emptyMap(),
                contract,
                File(directory, "domain/contract-package.properties"),
            )
        }.message.assert().startsWith(
            "The contract of project ':eshop-payment-domain' refers to schemas it does not hold: $event. ",
        )
        contract.exists().assert().isFalse()
        // With the event's schema, which this version's completion keeps, it is written.
        val eventSchema = Manifest.schemaKey(event) to mapOf("type" to "object")
        val withEvent = fragment.copyWith(defs = fragment.defs + eventSchema)
        val completed = File(directory, "fragment/complete.json").also { ManifestJson.write(withEvent, it) }
        ManifestTools.generateContract(
            listOf(completed),
            null,
            "me.ahoo.wow.example.eshop.payment.api",
            ":eshop-payment-domain",
            emptyMap(),
            contract,
            File(directory, "domain/contract-package.properties"),
        )
        SchemaReferences.dangling(ManifestJson.read(contract)).assert().isEmpty()
    }
}
