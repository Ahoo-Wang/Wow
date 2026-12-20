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
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import me.ahoo.wow.manifest.tools.compat.Baseline
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The gate reads the peer contracts on the class path the Manifest was merged from: within a stable line a break
 * cannot be recorded, so a peer's rename that keeps the old name as an alias must be no change for its senders.
 */
class PeerContractGateTest {
    @TempDir
    lateinit var directory: File

    private val baseline by lazy { File(directory, "manifest/baseline.json") }
    private val current by lazy { File(directory, "build/manifest.json") }
    private val report by lazy { File(directory, "build/report.txt") }
    private val owner = "project ':shop-server'"

    /** A class path entry holding the contract of `inventory`, whose `stock` decides `Reserve`, once `ReserveStock`. */
    private val inventoryApi by lazy {
        val contract = Manifest(
            contexts = listOf(
                ContextManifest(
                    "inventory",
                    aggregates = listOf(
                        AggregateManifest(
                            "stock",
                            state = StateManifest(Manifest.schemaRef("inventory.api.StockState")),
                            commands = listOf(
                                CommandManifest(
                                    "Reserve",
                                    aliases = listOf("ReserveStock"),
                                    schema = Manifest.schemaRef("inventory.api.Reserve"),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "inventory.api.StockState" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.StockState"),
                "inventory.api.Reserve" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Reserve"),
            ),
        )
        File(directory, "inventory-api").also { ManifestJson.write(contract, File(it, PeerContracts.RESOURCE)) }
    }

    private fun deriving(reference: String, version: String?) =
        BASELINE.subscription { it.copyWith(derives = listOf(reference)) }
            .copyWith(service = ServiceInfo("shop-service", version))

    private fun gate(vararg classpath: File) =
        ManifestTools.checkCompatibility(baseline, current, report, owner, classpath.toList())

    private fun record(vararg classpath: File) = ManifestTools.recordBaseline(
        current,
        baseline,
        false,
        File(directory, "build/record.txt"),
        owner,
        classpath.toList(),
    )

    /** A stable service, 10.1.0 on the line 10, whose baseline holds [recorded] and whose build writes the new name. */
    private fun renamedBy(recorded: String) {
        Baseline.of(deriving(recorded, null), 10).write(baseline)
        ManifestJson.write(deriving("inventory.stock.Reserve", "10.1.0"), current)
    }

    @Test
    fun `a peer's rename that keeps the old name should be recorded within a stable line`() {
        renamedBy("inventory.stock.ReserveStock")
        // Nothing breaks: the baseline only has to record the name the build writes.
        assertThrows<IllegalStateException> { gate(inventoryApi) }.message.assert()
            .contains("does not record the Manifest this build produces (0 additive change(s), 0 breaking one(s)")
        record(inventoryApi)
        // An entry of the class path that carries no contract is passed over.
        gate(File(directory, "classes").apply { mkdirs() }, inventoryApi).assert().isZero()
    }

    @Test
    fun `without the peer's contract on the class path the rename should break, and not be recorded`() {
        renamedBy("inventory.stock.ReserveStock")
        assertThrows<IllegalStateException> { gate() }.message.assert().contains(
            "derived command inventory.stock.ReserveStock removed (no contract of its context is on the class path",
        )
        assertThrows<IllegalStateException> { record() }.message.assert().contains("refuses to record")
    }

    @Test
    fun `a baseline that names a peer's command by its class should be recorded within a stable line`() {
        renamedBy(Manifest.schemaRef("inventory.api.Reserve"))
        val recordedWithDef = Baseline.read(baseline).manifest.let {
            it.copyWith(
                defs = it.defs + ("inventory.api.Reserve" to mapOf("type" to "object", CLASS_KEYWORD to "inventory.api.Reserve"))
            )
        }
        Baseline.of(recordedWithDef, 10).write(baseline)
        record(inventoryApi)
        gate(inventoryApi).assert().isZero()
        // Without the contract the class is one name removed and another added.
        renamedBy(Manifest.schemaRef("inventory.api.Reserve"))
        Baseline.of(recordedWithDef, 10).write(baseline)
        assertThrows<IllegalStateException> { record() }.message.assert().contains("refuses to record")
    }
}
