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
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.SystemCommandGroups
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * [ManifestTools.generateContract] and [ManifestTools.assembleContract] resolve subscription command references to
 * wire names via own contexts, [SystemCommandGroups.SENT_BY_A_SAGA], and peer contracts on the classpath (#9260).
 */
class PeerContractCommandReferencesToolsTest {
    @TempDir
    lateinit var directory: File

    private fun def(binary: String): Map<String, Any?> = mapOf("type" to "object", CLASS_KEYWORD to binary)

    private fun contractOf(
        context: String,
        aggregate: String,
        stateBinary: String,
        commandName: String,
        commandBinary: String,
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                context,
                aggregates = listOf(
                    AggregateManifest(
                        aggregate,
                        state = StateManifest(schemaRef("$context.$aggregate")),
                        commands = listOf(
                            CommandManifest(commandName, schema = schemaRef("$context.$aggregate.$commandName"))
                        ),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "$context.$aggregate" to def(stateBinary),
            "$context.$aggregate.$commandName" to def(commandBinary),
        ),
    )

    private fun shopWithSaga(systemClass: String): Manifest =
        contractOf("shop", "cart", "shop.CartState", "CreateCart", "shop.api.CreateCart").let { base ->
            val saga = SubscriptionManifest(
                name = "CartSaga.onEvent",
                kind = SubscriptionKind.SAGA,
                source = SubscriptionSource(),
                function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onEvent"),
                derives = listOf(
                    schemaRef("shop.CreateCartRef"),
                    schemaRef("shop.ReserveStock"),
                    schemaRef("shop.SystemCmd"),
                    schemaRef("shop.Undecided"),
                ),
            )
            base.copyWith(
                contexts = listOf(base.contexts.single().copyWith(subscriptions = listOf(saga))),
                defs = base.defs + mapOf(
                    "shop.CreateCartRef" to def("shop.api.CreateCart"),
                    "shop.ReserveStock" to def("inventory.api.ReserveStock"),
                    "shop.SystemCmd" to def(systemClass),
                    "shop.Undecided" to def("other.api.Undecided"),
                ),
            )
        }

    @Test
    fun `generateContract should resolve peer and system command references to wire names and ignore own stale contracts`() {
        val systemEntry = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass.entries.first()
        val peer = contractOf(
            "inventory",
            "stock",
            "inventory.StockState",
            "ReserveStock",
            "inventory.api.ReserveStock"
        )
        val staleOwn = contractOf("shop", "cart", "shop.CartState", "OldCreateCart", "shop.api.CreateCart")
        val fragmentFile = File(directory, "shop.json").also { ManifestJson.write(shopWithSaga(systemEntry.key), it) }
        val peerDir = File(
            directory,
            "inventory-api"
        ).also { ManifestJson.write(peer, File(it, PeerContracts.RESOURCE)) }
        val staleDir = File(
            directory,
            "stale-shop-api"
        ).also { ManifestJson.write(staleOwn, File(it, PeerContracts.RESOURCE)) }
        val contractFile = File(directory, "out/contract.json")
        val packagesFile = File(directory, "out/contract-package.properties")

        ManifestTools.generateContract(
            fragments = listOf(fragmentFile),
            service = "shop-service",
            contractPackage = "com.example.shop.api",
            module = ":shop-domain",
            unpaired = emptyMap(),
            output = contractFile,
            packages = packagesFile,
            classpath = listOf(peerDir, staleDir, File(directory, "plain")),
        )

        val generated = ManifestJson.read(contractFile)
        generated.contexts.single().subscriptions.single().derives.assert().containsExactlyElementsOf(
            listOf(
                schemaRef("shop.Undecided"),
                "inventory.stock.ReserveStock",
                "shop.cart.CreateCart",
                systemEntry.value,
            ).sorted(),
        )
        generated.defs.keys.assert()
            .contains("shop.cart", "shop.cart.CreateCart", "shop.Undecided")
            .doesNotContain("shop.CreateCartRef", "shop.ReserveStock", "shop.SystemCmd")
    }

    @Test
    fun `assembleContract should resolve system command references to wire names`() {
        val systemEntry = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass.entries.first()
        val contract = contractOf("shop", "cart", "shop.CartState", "CreateCart", "shop.api.CreateCart").let { base ->
            val saga = SubscriptionManifest(
                name = "CartSaga.onEvent",
                kind = SubscriptionKind.SAGA,
                source = SubscriptionSource(),
                function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onEvent"),
                derives = listOf(schemaRef("shop.SystemCmd")),
            )
            base.copyWith(
                contexts = listOf(base.contexts.single().copyWith(subscriptions = listOf(saga))),
                defs = base.defs + ("shop.SystemCmd" to def(systemEntry.key)),
            )
        }
        val contractFile = File(directory, "assemble/shop-contract.json").also { ManifestJson.write(contract, it) }
        val classes = File(directory, "assemble/classes").also { dir ->
            File(dir, "shop/api/CreateCart.class").apply { parentFile.mkdirs() }.writeText("")
        }
        val output = File(directory, "assemble/out")

        ManifestTools.assembleContract(
            contracts = listOf(contractFile),
            owners = mapOf(contractFile.path to "project ':shop-domain'"),
            classes = listOf(classes),
            owner = "project ':shop-api'",
            output = output,
        ).assert().isTrue()

        val assembled = ManifestJson.read(File(output, PeerContracts.RESOURCE))
        assembled.contexts.single().subscriptions.single().derives.assert().containsExactly(systemEntry.value)
        assembled.defs.keys.assert().doesNotContain("shop.SystemCmd")
    }

    private fun writeFuturePeer(dir: File): File = dir.also {
        val peer = contractOf(
            "inventory",
            "stock",
            "inventory.StockState",
            "ReserveStock",
            "inventory.api.ReserveStock",
        ).let { base ->
            val sub = SubscriptionManifest(
                name = "Future.on",
                kind = SubscriptionKind.SAGA,
                source = SubscriptionSource(),
                function = FunctionManifest(FunctionKind.SAGA, "inventory", "Future", "on"),
            )
            base.copyWith(contexts = listOf(base.contexts.single().copyWith(subscriptions = listOf(sub))))
        }
        val file = File(it, PeerContracts.RESOURCE)
        ManifestJson.write(peer, file)
        file.writeText(file.readText().replace("\"kind\" : \"saga\"", "\"kind\" : \"future-kind\""))
    }

    @Test
    fun `generateContract should read peer contracts leniently and report warnings`() {
        val futurePeer = writeFuturePeer(File(directory, "future/peer-api"))
        val systemEntry = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass.entries.first()
        val fragmentFile = File(directory, "future/shop.json").also {
            ManifestJson.write(shopWithSaga(systemEntry.key), it)
        }
        val contractFile = File(directory, "future/out/contract.json")
        val packagesFile = File(directory, "future/out/contract-package.properties")
        val warnings = mutableListOf<String>()

        ManifestTools.generateContract(
            fragments = listOf(fragmentFile),
            service = "shop-service",
            contractPackage = "com.example.shop.api",
            module = ":shop-domain",
            unpaired = emptyMap(),
            output = contractFile,
            packages = packagesFile,
            classpath = listOf(futurePeer),
            warn = warnings::add,
        )
        warnings.assert().isNotEmpty()
        ManifestJson.read(contractFile).contexts.single().subscriptions.single().derives.assert()
            .contains("inventory.stock.ReserveStock")

        // Also exercises the default no-op warn consumer when no callback is supplied.
        ManifestTools.generateContract(
            fragments = listOf(fragmentFile),
            service = "shop-service",
            contractPackage = "com.example.shop.api",
            module = ":shop-domain",
            unpaired = emptyMap(),
            output = contractFile,
            packages = packagesFile,
            classpath = listOf(futurePeer),
        )
    }
}
