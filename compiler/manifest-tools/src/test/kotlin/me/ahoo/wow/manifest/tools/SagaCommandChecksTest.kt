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
 * The merge's check of the commands a saga derives or calls ([ManifestTools.undecidedCommands]), as a node checks them
 * at its start: a call goes to another context's gateway, so a system command, which no context's gateway takes, is
 * refused as a call and kept as a derive, and each verb is told what to do.
 */
class SagaCommandChecksTest {
    class CartState

    class Reserve

    @TempDir
    lateinit var directory: File

    /** The merge of a fragment of `shop` whose saga `CartSaga.onEvent` derives [derives] and calls [calls]. */
    private fun merge(derives: List<String> = emptyList(), calls: List<String> = emptyList()): File {
        val saga = SubscriptionManifest(
            name = "CartSaga.onEvent",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onEvent"),
            derives = derives,
            calls = calls,
        )
        val referred = (derives + calls + schemaRef(CartState::class.java.name)).filter { it.startsWith("#") }
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(name = "cart", state = StateManifest(schemaRef(CartState::class.java.name))),
                    ),
                    subscriptions = listOf(saga),
                ),
            ),
            defs = referred.associate { Manifest.schemaKey(it) to mapOf("type" to "object") },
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
    fun `each verb should be told what to do, a call never to name a command of the service`() {
        val reserve = schemaRef(Reserve::class.java.name)
        val derived = assertThrows<IllegalStateException> { merge(derives = listOf(reserve)) }.message!!
        derived.assert().contains("- shop/CartSaga.onEvent derives ${Reserve::class.java.name}")
            .contains(DERIVED).doesNotContain(CALLED)
        val called = assertThrows<IllegalStateException> { merge(calls = listOf(reserve)) }.message!!
        called.assert().contains("- shop/CartSaga.onEvent calls ${Reserve::class.java.name}")
            .contains(CALLED).doesNotContain(DERIVED)
        val both = assertThrows<IllegalStateException> { merge(derives = listOf(reserve), calls = listOf(reserve)) }
        both.message.assert().contains(DERIVED).contains(CALLED)
    }

    @Test
    fun `a class several decided commands share should be no undecided command, derived or called`() {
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
        )
        ManifestTools.undecidedCommands(manifest, emptyList()).assert().isEmpty()
    }

    private companion object {
        const val DERIVED = "A derived command: depend on the api module of the context that decides it (its jar " +
            "carries the context's contract), or name a command of the service."
        const val CALLED = "A called command: depend on the api module of the context that decides it (its jar carries " +
            "the context's contract). A saga calls another context's command, never one of its own service's or a " +
            "system command: it derives those."
    }
}
