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
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * Conformance test for the shared subscription wait-hops table (`wait-hops.json`), read by both Kotlin
 * [ContractSources] and TypeScript `wow-generator` (#10690).
 */
class ContractWaitHopsTest {
    @Test
    fun `generated contract Wait hops match the shared conformance table`() {
        val cases = TABLE.path("cases").values().toList()
        cases.assert().isNotEmpty()
        cases.forEach { row ->
            val name = row.get("name").asString()
            val expected = row.path("hops").values().map { it.asString() }
            val subscriptions = row.path("subscriptions").values().map(::subscriptionOf)
            val context = ContextManifest(name = "shop", subscriptions = subscriptions)
            val contract = ContractSources.of(
                context,
                emptyMap(),
                mapOf("shop" to "com.acme.shop.contract"),
                queryFields = false,
            ).text
            val actual = HANDLED_HOP.findAll(contract).map { it.groupValues[1] }.toList()
            actual.assert().describedAs(name).isEqualTo(expected)
        }
    }

    private fun subscriptionOf(node: JsonNode): SubscriptionManifest {
        val name = node.get("name").asString()
        val kind = SubscriptionKind.valueOf(node.get("kind").asString().uppercase())
        val events = node.path("events").values().map { it.asString() }
        val handlers = node.path("handlers").values().map { handler ->
            SubscriptionHandlerManifest(
                name = handler.get("name").asString(),
                events = handler.path("events").values().map { it.asString() },
            )
        }
        val rejected = if (node.has("rejected") && !node.get("rejected").isNull) {
            node.get("rejected").values().map { it.asString() }
        } else {
            null
        }
        val committed = if (node.has("committed") && !node.get("committed").isNull) {
            node.get("committed").values().map { it.asString() }
        } else {
            null
        }
        val parts = name.split('.', limit = 2)
        val processor = parts[0]
        val member = parts.getOrElse(1) { name }
        val functionKind = when (kind) {
            SubscriptionKind.PROJECTION -> FunctionKind.PROJECT
            SubscriptionKind.REACTOR -> FunctionKind.REACT
            SubscriptionKind.SAGA -> FunctionKind.SAGA
        }
        return SubscriptionManifest(
            name = name,
            kind = kind,
            source = SubscriptionSource(events = events),
            function = FunctionManifest(functionKind, "shop", processor, member),
            rejected = rejected,
            committed = committed,
            handlers = handlers,
        )
    }

    private companion object {
        private val HANDLED_HOP = Regex("""Hop\.handled\("([^"]+)", ShopContract\.NAME\)""")
        private val TABLE: JsonNode = ObjectMapper().readTree(
            Path.of(System.getProperty("wow-test.repository.root"))
                .resolve("typescript/wow-generator/test/fixtures/wait-hops.json").toFile(),
        )
    }
}
