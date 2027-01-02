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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.migrate.example.CartItemAdded
import me.ahoo.wow.migrate.example.CartItemRemoved
import me.ahoo.wow.migrate.example.CartQuantityChanged
import me.ahoo.wow.migrate.example.CartState
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files

internal class MigrationManifestCheckTest : MigrateDataFixtures() {
    private fun manifestChangingCart(change: (AggregateManifest) -> AggregateManifest): Manifest =
        NineXExample.manifest.copyWith(
            contexts = NineXExample.manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map { if (it.name == "cart") change(it) else it },
                )
            },
        )

    @Test
    fun `agreeing Manifest and models produce no differences, and aggregates absent from either side are skipped`() {
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        MigrationManifestCheck.differences(NineXExample.manifest, models).assert().isEmpty()
        MigrationManifestCheck.requireAligned(NineXExample.manifest, models)
        // Missing from Manifest (partial Manifest by design).
        val cartOnlyManifest = NineXExample.manifest.copyWith(
            contexts = NineXExample.manifest.contexts.map { context ->
                context.copyWith(aggregates = context.aggregates.filter { it.name == "cart" })
            },
        )
        MigrationManifestCheck.differences(cartOnlyManifest, models).assert().isEmpty()
        // Missing from models (extra Manifest entries whose models are not loaded).
        MigrationManifestCheck.differences(NineXExample.manifest, MigrationModels(listOf(NineXExample.cartModel)))
            .assert().isEmpty()
    }

    @Test
    fun `reports ownership, idSource, access attribute, retired event and event differences`() {
        val region = AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)
        val duplicateRegion = AccessAttributeManifest("Region", AccessAttributeManifest.Type.STRING)
        val tags = AccessAttributeManifest("tags", AccessAttributeManifest.Type.INTEGER, multiple = true)
        val extraInManifest = AccessAttributeManifest("tier", AccessAttributeManifest.Type.STRING)
        val differing = manifestChangingCart { cart ->
            cart.copyWith(
                ownership = Ownership.TENANT,
                idSource = AggregateIdSource.OWNER,
                access = listOf(region, duplicateRegion, tags, extraInManifest),
                retired = listOf("CartCleared"),
                events = listOf(
                    EventManifest(
                        "CartItemAdded",
                        revision = 3,
                        aliases = listOf("LegacyItemAdded"),
                        schema = Manifest.schemaRef("example.CartItemAdded"),
                    ),
                    EventManifest("GhostEvent", schema = Manifest.schemaRef("example.GhostEvent")),
                ),
            )
        }
        val cartModel = aggregate<CartState>(NineXExample.CONTEXT, "cart") {
            initial { CartState(it.id) }
            evolve<CartItemAdded> { items = items + it.added }
            alias<CartItemAdded>("example.cart.OldItemAdded")
            evolve<CartQuantityChanged> { items = items }
            evolve<CartItemRemoved> { items = items }
            retired("example.cart.OldRetired")
            access(AccessAttribute.single("region", String::class.java)) { "east" }
            access(AccessAttribute.single("tags", String::class.java)) { "vip" }
            access(AccessAttribute.single("channel", String::class.java)) { "web" }
        }
        val diffs = MigrationManifestCheck.differences(differing, MigrationModels(listOf(cartModel)))
        diffs.assert().containsExactlyInAnyOrder(
            "aggregate example.cart is of ownership TENANT in the Manifest, OWNER in the model",
            "aggregate example.cart takes its id from OWNER in the Manifest, ASSIGNED in the model",
            "access attribute Region of example.cart is listed more than once in the Manifest",
            "access attribute tier of example.cart is in the Manifest but the model does not declare it",
            "access attribute channel of example.cart is declared by the model but not in the Manifest",
            "access attribute tags of example.cart holds several INTEGER values in the Manifest, one STRING value in the model",
            "event example.cart.CartCleared is retired in the Manifest but not by the model of example.cart",
            "event example.cart.OldRetired is retired by the model of example.cart but not in the Manifest",
            "event example.cart.CartItemAdded is of revision 3 in the Manifest, 1 in the model",
            "event example.cart.CartItemAdded has the former name example.cart.LegacyItemAdded in the Manifest but not in the model of example.cart",
            "event example.cart.CartItemAdded has the former name example.cart.OldItemAdded in the model of example.cart but not in the Manifest",
            "event example.cart.GhostEvent is in the Manifest but the model of example.cart does not name it so",
            "event example.cart.CartQuantityChanged is named by the model of example.cart but not in the Manifest",
            "event example.cart.CartItemRemoved is named by the model of example.cart but not in the Manifest",
        )
    }

    @Test
    fun `DecodeCheck, SnapshotWriter and StateComparison fail on a disagreeing Manifest and allow a partial Manifest`() =
        runTest {
            val cart = NineXAggregate("example-service", "cart")
            val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
            val mismatchPlan = MigrationPlan(
                NineXExample.map,
                manifestChangingCart { it.copyWith(ownership = Ownership.TENANT) }
            )
            val checkpoints = InMemoryCheckpointRepository()
            EventStreamImporter(source, mismatchPlan, { log }, checkpoints).importAll(cart)

            assertThrows<MigrationException> {
                DecodeCheck(source, mismatchPlan, models, codec = EventCodec()).check(cart)
            }.message.assert().contains(
                "aggregate example.cart is of ownership TENANT in the Manifest, OWNER in the model"
            )

            assertThrows<MigrationException> {
                SnapshotWriter(
                    source,
                    mismatchPlan,
                    models,
                    { log },
                    { store },
                    checkpoints,
                    codec = EventCodec()
                ).writeAll(cart)
            }.message.assert().contains(
                "aggregate example.cart is of ownership TENANT in the Manifest, OWNER in the model"
            )

            assertThrows<MigrationException> {
                StateComparison(
                    nineXSnapshots,
                    source,
                    mismatchPlan,
                    models,
                    { log },
                    checkpoints,
                    codec = EventCodec()
                ).compare(cart)
            }.message.assert().contains(
                "aggregate example.cart is of ownership TENANT in the Manifest, OWNER in the model"
            )

            // A partial Manifest that lacks the aggregate is allowed by design.
            val partialPlan = MigrationPlan(NineXExample.map, Manifest())
            DecodeCheck(source, partialPlan, models, codec = EventCodec()).check(cart).passed.assert().isTrue()
        }

    @Test
    fun `CLI commands refuse a disagreeing Manifest when models are loaded or classpath is configured`() = runTest {
        val mismatched = manifestChangingCart { it.copyWith(ownership = Ownership.TENANT) }
        val lib = Files.createDirectories(directory.resolve("lib"))
        val withClasspath = config(
            manifests = "\"manifests\": [\"manifest.json\"], \"classpath\": [\"${lib.fileName}\"],"
        )
        Files.writeString(directory.resolve("manifest.json"), NineXExample.manifestText(mismatched))

        // With classpath configured, check and import fail before writing any stream.
        run("check", "--config", withClasspath.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
            .contains("aggregate example.cart is of ownership TENANT in the Manifest, OWNER in the model")
        output.reset()

        run("import", "--config", withClasspath.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
        log.read(NineXExample.cartModel.type.ref("(0)", NineXExample.CART_ID)).toList().assert().isEmpty()
        output.reset()

        // Without classpath, import --snapshots still fails before writing any stream.
        val manifestsOnly = config()
        Files.writeString(directory.resolve("manifest.json"), NineXExample.manifestText(mismatched))
        run("import", "--config", manifestsOnly.toString(), "--snapshots").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
        log.read(NineXExample.cartModel.type.ref("(0)", NineXExample.CART_ID)).toList().assert().isEmpty()
        output.reset()

        // Without classpath, manifests-only check and import do not require domain jars, while decode/snapshot/compare still check models.
        run("check", "--config", manifestsOnly.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        output.reset()
        run("import", "--config", manifestsOnly.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        output.reset()

        run("check", "--config", manifestsOnly.toString(), "--decode").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
        output.reset()

        run("snapshot", "--config", manifestsOnly.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
        output.reset()

        run("compare", "--config", manifestsOnly.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED The Manifest and the V10 aggregate models disagree:")
    }

    @Test
    fun `import --snapshots with classpath loads models once and reuses them for snapshots`() = runTest {
        val lib = Files.createDirectories(directory.resolve("lib"))
        val withClasspath = config(
            manifests = "\"manifests\": [\"manifest.json\"], \"classpath\": [\"${lib.fileName}\"],",
        )
        var loads = 0
        val cli = MigrateData(
            java.io.PrintStream(output, true),
            { _, _ -> connections },
            models = {
                loads++
                MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
            },
        )
        cli.run(listOf("import", "--config", withClasspath.toString(), "--snapshots"))
            .assert().describedAs(printed).isEqualTo(MigrateData.OK)
        loads.assert().isEqualTo(1)
    }
}
