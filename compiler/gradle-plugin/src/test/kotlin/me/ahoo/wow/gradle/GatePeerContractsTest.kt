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
package me.ahoo.wow.gradle

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.ManifestJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * `checkWowManifest` and `updateWowManifestBaseline` read the peer contracts of the class path the Manifest was merged
 * from: a peer's command renamed with its old name kept as an alias is no change for the service that sends it.
 */
class GatePeerContractsTest {
    @TempDir
    lateinit var directory: File

    /** A class path entry holding the contract of `inventory`, whose `stock` decides `Reserve`, once `ReserveStock`. */
    private fun inventoryApi(): File {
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
            defs = mapOf("inventory.api.StockState" to emptyMap<String, Any?>(), "inventory.api.Reserve" to emptyMap()),
        )
        return File(directory, "inventory-api").also { ManifestJson.write(contract, File(it, PeerContracts.RESOURCE)) }
    }

    private fun shop(version: String, derives: String) = Manifest(
        service = ServiceInfo("shop", version),
        contexts = listOf(
            ContextManifest(
                "shop",
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "OrderSaga.onOrder",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(),
                        function = FunctionManifest(FunctionKind.SAGA, "shop", "OrderSaga", "onOrder"),
                        derives = listOf(derives),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `the gate's tasks should take the class path of the merge and hand it to the tools`() {
        val project = wowProject(directory, true, WowPlugin.SERVICE_ID)
        val api = inventoryApi()
        val merge = project.tasks.getByName(WowPlugin.MERGE_TASK) as MergeManifest
        merge.classpath.setFrom(api)
        val check = project.tasks.getByName(WowPlugin.CHECK_TASK) as CheckManifestCompatibility
        val update = project.tasks.getByName(WowPlugin.UPDATE_BASELINE_TASK) as UpdateManifestBaseline
        check.classpath.files.assert().containsExactly(api)
        update.classpath.files.assert().containsExactly(api)

        val manifest = File(directory, "build/wow/manifest.json")
        val queue = inProcessQueue(project)
        ManifestJson.write(shop("1.0.0", "inventory.stock.ReserveStock"), manifest)
        update.submit(queue)
        // The peer renamed its command and kept the old name: 1.1.0, on the line 1, records the new name.
        ManifestJson.write(shop("1.1.0", "inventory.stock.Reserve"), manifest)
        // The check finds no break, only a baseline that does not record the new name yet.
        assertThrows<IllegalStateException> { check.submit(queue) }.message.assert()
            .contains("0 additive change(s), 0 breaking one(s)")
        update.submit(queue)
        check.submit(queue)
        check.report.get().asFile.readText().assert()
            .startsWith("Manifest against its baseline: 0 unreadable, 0 breaking")

        // Without the contract on their class path the tools cannot tell, and refuse the rename.
        File(directory, WowPlugin.BASELINE_FILE).delete()
        ManifestJson.write(shop("1.0.0", "inventory.stock.ReserveStock"), manifest)
        update.submit(queue)
        ManifestJson.write(shop("1.1.0", "inventory.stock.Reserve"), manifest)
        update.classpath.setFrom()
        check.classpath.setFrom()
        assertThrows<IllegalStateException> { update.submit(queue) }.message.assert().contains("refuses to record")
        assertThrows<IllegalStateException> { check.submit(queue) }.message.assert()
            .contains("derived command inventory.stock.ReserveStock removed")
    }
}
