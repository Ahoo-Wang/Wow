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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * An instance whose V10 state does not rebuild (#7876): `compare` prints it as `FAILED`, compares every other
 * instance, moves its checkpoint past it, and fails once every aggregate is compared; the next run compares it again
 * and does not stop on it.
 */
internal class CompareFailuresTest : MigrateDataFixtures() {
    @BeforeEach
    fun unrebuilt() {
        // The cart `cart-null`, whose last event removes `[null]`: a shape 9.x stored and the V10 model refuses, with
        // a 9.x snapshot at that version to compare it with.
        NineXExample.cartRemoving(CART, "[null]").forEach(source::add)
        val snapshot = NineXExample.resource("cart-snapshot.json").replace(NineXExample.CART_ID, CART)
        nineXSnapshots = InMemoryNineXSnapshotSource(NineXExample.snapshots() + NineXSnapshot.parse(snapshot), source)
    }

    @Test
    fun `compare names the instance whose state does not rebuild, compares the rest, and fails`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)

        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "FAILED example.cart/(0)/$CART, the 9.x instance example-service.cart/(0)/$CART v4: " +
                "example.cart/(0)/$CART v4: the event example.cart.CartItemRemoved@1 does not read",
        )
            .contains(
                "example-service.order compared: 1 of 1 instances have a 9.x snapshot (100.0%), 1 compared, 0 differ",
            )
            .contains(
                "example-service.cart compared: 2 of 2 instances have a 9.x snapshot (100.0%), 1 compared, 0 differ, " +
                    "1 failed",
            )
            .contains(
                "FAILED 1 instances of [example-service.cart] were not compared, their V10 state not rebuilding, each " +
                    "printed above: fix them, then run compare again, which compares them again.",
            )
            .doesNotContain("Comparison done: every state compared equals its 9.x snapshot")
        checkpoint().also {
            it.completed.assert().isTrue()
            it.compared.assert().isEqualTo(1)
            it.failed.assert().isEqualTo(1)
            it.failedInstances.assert().containsExactly(CART)
        }
    }

    @Test
    fun `the next compare compares the instance again, and fails again while it does not rebuild`() {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        run("compare", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        output.reset()

        run("compare", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.assert().contains("FAILED example.cart/(0)/$CART, the 9.x instance example-service.cart/(0)/$CART v4: ")
            .contains(
                "example-service.cart compared again: 1 instances changed since the last comparison or differing or " +
                    "failed then, 1 compared; 0 differ in all, 1 failed",
            )
        checkpoint().failedInstances.assert().containsExactly(CART)
    }

    @Test
    fun `an instance excluded after it failed is compared no more, and the comparison passes`() {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        run("compare", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        output.reset()

        // The map leaves the instance out: compared in full again (the map is an input), and it passes.
        val excluded = NineXExample.MAP_TEXT.replaceFirst(
            "\"format\": 1,",
            "\"format\": 1, \"excluded\": [{ \"aggregate\": \"example-service.cart\", \"stream\": \"$CART\", " +
                "\"reason\": \"Its last event removes [null]\" }],",
        )
        run("compare", "--config", config(excluded).toString()).assert().describedAs(printed)
            .isEqualTo(MigrateData.OK)
        printed.assert().doesNotContain("FAILED example.cart/(0)/$CART")
        checkpoint().failed.assert().isEqualTo(0)
    }

    private fun checkpoint(): CompareCheckpoint = checkNotNull(
        FileCheckpointRepository(directory.resolve("migrate-data.checkpoint.json")).load()
            .comparisonOf(NineXAggregate("example-service", "cart")),
    )

    private companion object {
        const val CART = "cart-null"
    }
}
