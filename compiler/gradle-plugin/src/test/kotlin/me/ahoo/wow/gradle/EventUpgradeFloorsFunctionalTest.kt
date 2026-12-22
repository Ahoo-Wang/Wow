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
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The Manifest gate keeps the earliest revision a typed consumer reads of a published event from rising (#7644,
 * D635 §6) on a service whose aggregate is in the service module and whose event is in its api module (Gradle
 * TestKit): the floor the compiler lists beside the service module's own fragment reaches the gate, which records it
 * and refuses a later revision whose upgrade stays in the service module. (An event whose class the service compiles is
 * listed by no floor and not judged: `TravellingUpgradesTest` and `EventUpgradeFloorsTest` hold that.)
 */
class EventUpgradeFloorsFunctionalTest {
    @TempDir
    lateinit var root: File

    private fun write(path: String, content: String) = ContextsFixture.write(root, path, content)

    /** The api's `ItemAdded` at [revision], its companion object holding [upgrades]. */
    private fun writeEvent(revision: Int, upgrades: String) = write(
        "shop-api/src/main/kotlin/shop/api/ItemAdded.kt",
        """
        package shop.api

        import me.ahoo.wow.api.annotation.CreateAggregate
        import me.ahoo.wow.api.annotation.Revision
        import me.ahoo.wow.api.annotation.Upgrade
        import tools.jackson.databind.node.ObjectNode

        @CreateAggregate
        data class AddItem(val productId: String)

        @Revision($revision)
        data class ItemAdded(val productId: String, val quantity: Int = 1, val note: String = "") {
            companion object {
                $upgrades
            }
        }
        """,
    )

    /** The service's cart, sourcing the api's `ItemAdded`, with the further declarations [extra]. */
    private fun writeCart(extra: String = "") = write(
        "shop-server/src/main/kotlin/shop/Cart.kt",
        """
        package shop

        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.Upgrade
        import shop.api.AddItem
        import shop.api.ItemAdded
        import tools.jackson.databind.node.ObjectNode

        @BoundedContext(name = "shop")
        object ShopContext

        @AggregateRoot
        class Cart(private val state: CartState) {
            fun onCommand(command: AddItem): ItemAdded = ItemAdded(command.productId)
        }

        class CartState(val id: String) {
            var productId: String? = null

            fun onSourcing(event: ItemAdded) { productId = event.productId }
        }

        $extra
        """,
    )

    private fun runner(vararg tasks: String): GradleRunner = GradleRunner.create()
        .withProjectDir(root)
        .withPluginClasspath()
        .withArguments(*tasks, "--offline", "--stacktrace")
        .forwardOutput()

    private val baseline get() = File(root, "shop-server/${WowPlugin.BASELINE_FILE}")

    @Test
    @Suppress("LongMethod") // The two modules and their three releases.
    fun `the gate should read the service module's own floors and refuse an upgrade left in it`() {
        write("settings.gradle.kts", "rootProject.name = \"shop\"\ninclude(\"shop-api\", \"shop-server\")")
        ContextsFixture.properties(root)
        write(
            "shop-api/build.gradle.kts",
            """
            plugins {
                id("org.jetbrains.kotlin.jvm")
            }

            repositories {
                ${FixtureRepositories.central}
            }

            dependencies {
                implementation(files(${classpath("wow-test.fixture.compileClasspath")}))
            }
            """,
        )
        ContextsFixture.module(
            root,
            "shop-server",
            WowPlugin.SERVICE_ID,
            "implementation(project(\":shop-api\"))",
            "version = \"1.0.0\"",
        )
        writeEvent(revision = 1, upgrades = "")
        writeCart()
        runner(":shop-server:${WowPlugin.UPDATE_BASELINE_TASK}").build()
        baseline.readText().assert().doesNotContain("eventUpgrades")

        // Revision 2 with its upgrade on the event's class: passes, and the baseline records the floor.
        writeEvent(
            revision = 2,
            upgrades = """
                @Upgrade(event = ItemAdded::class, from = 1)
                fun addQuantity(node: ObjectNode): ObjectNode = node.put("quantity", 1)
            """,
        )
        runner(":shop-server:${WowPlugin.UPDATE_BASELINE_TASK}").build()
        baseline.readText().assert().contains("\"eventUpgrades\"", "\"shop.cart.ItemAdded\" : 1")
        runner(":shop-server:check", "-x", "test").build()

        // Revision 3 with its upgrade in the service module: a consumer that takes the api parks revisions 1 and 2.
        writeEvent(
            revision = 3,
            upgrades = """
                @Upgrade(event = ItemAdded::class, from = 1)
                fun addQuantity(node: ObjectNode): ObjectNode = node.put("quantity", 1)
            """,
        )
        writeCart(
            """
            @Upgrade(event = ItemAdded::class, from = 2)
            fun addNote(node: ObjectNode): ObjectNode = node.put("note", "")
            """,
        )
        val refused = runner(":shop-server:${WowPlugin.UPDATE_BASELINE_TASK}").buildAndFail()
        refused.output.assert().contains(
            "contexts[shop].aggregates[cart].events[ItemAdded].upgrades: the earliest revision a typed consumer on " +
                "the JVM reads of the event ItemAdded",
            "raised from 1 to 3: a consumer that takes this api parks its records published at revisions 1 to 2",
            "in the companion object of shop.api.ItemAdded, in its api module",
        )
    }

    private fun classpath(property: String): String =
        requireNotNull(System.getProperty(property)) { "System property $property is not set." }
            .split(File.pathSeparator)
            .joinToString(", ") { "\"${it.replace("\\", "/")}\"" }
}
