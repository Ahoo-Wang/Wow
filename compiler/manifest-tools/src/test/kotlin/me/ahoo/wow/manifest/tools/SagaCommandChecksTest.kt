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
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The merge's check of the commands a saga derives or calls ([ManifestTools.untakenCommands]), as a node checks them
 * at its start: a call goes to another context's gateway, so a system command, which no context's gateway takes, and a
 * command of the service's own context are refused as calls and kept as derives, and each kind is told what to do.
 */
class SagaCommandChecksTest {
    class CartState

    class Reserve

    class Checkout

    @TempDir
    lateinit var directory: File

    /**
     * The merge of a fragment of `shop` whose saga `CartSaga.onEvent` derives [derives] and calls [calls], and whose
     * aggregate `cart` decides [commands].
     */
    private fun merge(
        derives: List<String> = emptyList(),
        calls: List<String> = emptyList(),
        commands: List<CommandManifest> = emptyList(),
    ): File {
        val saga = SubscriptionManifest(
            name = "CartSaga.onEvent",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onEvent"),
            derives = derives,
            calls = calls,
        )
        val referred = (derives + calls + commands.map { it.schema } + schemaRef(CartState::class.java.name))
            .filter { it.startsWith("#") }
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(schemaRef(CartState::class.java.name)),
                            commands = commands,
                        ),
                    ),
                    subscriptions = listOf(saga),
                ),
            ),
            defs = referred.associate {
                val key = Manifest.schemaKey(it)
                key to mapOf("type" to "object", CLASS_KEYWORD to key)
            },
        )
        val classes = File(directory, "classes")
        ManifestJson.write(fragment, File(classes, "${Manifest.FRAGMENT_DIRECTORY}/shop.json"))
        val output = File(directory, "manifest.json")
        ManifestTools.merge(listOf(classes), emptyMap(), "store", "fallback", null, output)
        return output
    }

    @Test
    fun `a saga's call of a system command should be refused, as the node refuses it, and its derive kept`() {
        val transfer = schemaRef(TransferOwner::class.java.name)
        assertThrows<IllegalStateException> { merge(calls = listOf(transfer)) }.message.assert()
            .contains("- shop/CartSaga.onEvent calls wow.lifecycle.TransferOwner, a system command")
        // The framework decides a system command a saga derives: it goes through its context's command topic.
        ManifestJson.read(merge(derives = listOf(transfer))).contexts.single().subscriptions.single().derives
            .assert().containsExactly("wow.lifecycle.TransferOwner")
    }

    @Test
    fun `a saga's call by a reference keyed by a system command's name should be refused as a system command's`() {
        // A system command's body is keyed by its name in `$defs`, and every aggregate lists the system commands it
        // takes so, as decided commands: a reference to one names the system command, which no gateway takes.
        val keyed = schemaRef("wow.lifecycle.TransferOwner")
        val listed = CommandManifest("wow.lifecycle.TransferOwner", schema = keyed, system = true)
        assertThrows<IllegalStateException> { merge(calls = listOf(keyed), commands = listOf(listed)) }.message.assert()
            .contains("- shop/CartSaga.onEvent calls wow.lifecycle.TransferOwner, a system command")
            .contains(SYSTEM).doesNotContain(CALLED)
    }

    @Test
    fun `a saga's call of a command of the service's own context should be refused, as the node refuses it`() {
        val checkout = CommandManifest("Checkout", schema = schemaRef(Checkout::class.java.name))
        val own = "- shop/CartSaga.onEvent calls shop.cart.Checkout, a command of the service's own context shop"
        listOf(checkout.schema, "shop.cart.Checkout").forEach { call ->
            assertThrows<IllegalStateException> { merge(calls = listOf(call), commands = listOf(checkout)) }
                .message.assert().describedAs(call).contains(own).contains(OWN).doesNotContain(CALLED)
        }
        // Derived, it goes to its own context's command bus.
        ManifestJson.read(merge(derives = listOf(checkout.schema), commands = listOf(checkout)))
            .contexts.single().subscriptions.single().derives.assert().containsExactly("shop.cart.Checkout")
    }

    @Test
    fun `each kind should be told what to do in a line of its own`() {
        val reserve = schemaRef(Reserve::class.java.name)
        val derived = assertThrows<IllegalStateException> { merge(derives = listOf(reserve)) }.message!!
        derived.assert().startsWith(HEADER).contains("- shop/CartSaga.onEvent derives ${Reserve::class.java.name}")
            .contains(DERIVED).doesNotContain(CALLED)
        val called = assertThrows<IllegalStateException> { merge(calls = listOf(reserve)) }.message!!
        called.assert().contains("- shop/CartSaga.onEvent calls ${Reserve::class.java.name}")
            .contains(CALLED).doesNotContain(DERIVED).doesNotContain(SYSTEM)
        val system = schemaRef(TransferOwner::class.java.name)
        val all = assertThrows<IllegalStateException> {
            merge(derives = listOf(reserve), calls = listOf(reserve, system))
        }
        all.message.assert().contains("$DERIVED\n$CALLED\n$SYSTEM")
    }

    @Test
    fun `a class several decided commands share should be no undecided command, and its call the service's own`() {
        // The merge keeps such a reference as the class: it names none of the commands alone.
        val shared = schemaRef(Reserve::class.java.name)
        fun aggregate(name: String) = AggregateManifest(
            name = name,
            state = StateManifest(schemaRef(CartState::class.java.name)),
            commands = listOf(CommandManifest("Reserve", schema = shared)),
        )
        val saga = SubscriptionManifest(
            name = "CartSaga.onEvent",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onEvent"),
            derives = listOf(shared),
            calls = listOf(shared),
        )
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(aggregate("cart"), aggregate("wishlist")),
                    subscriptions = listOf(saga),
                ),
            ),
            defs = mapOf(
                CartState::class.java.name to mapOf("type" to "object", CLASS_KEYWORD to CartState::class.java.name),
                Reserve::class.java.name to mapOf("type" to "object", CLASS_KEYWORD to Reserve::class.java.name),
            ),
        )
        ManifestTools.untakenCommands(manifest, emptyList()).map { it.toString() }.assert().containsExactly(
            "shop/CartSaga.onEvent calls ${Reserve::class.java.name}, a command of the service's own context shop",
        )
    }

    private companion object {
        const val HEADER = "The Manifest's sagas send commands no context will take:\n"
        const val DERIVED = "A derived command: depend on the api module of the context that decides it (its jar " +
            "carries the context's contract), or name a command of the service."
        const val CALLED = "A called command no context decides: depend on the api module of the context that decides " +
            "it (its jar carries the context's contract)."
        const val OWN = "A command of the service's own context: derive it, since a call goes to another context's " +
            "gateway."
        const val SYSTEM = "A system command: derive it, since no context's gateway takes one; a derived one goes " +
            "through a command topic."
    }
}
