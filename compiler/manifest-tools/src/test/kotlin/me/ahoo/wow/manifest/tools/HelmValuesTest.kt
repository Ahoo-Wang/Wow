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
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.tools.codegen.HelmValues
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The `wow-service` chart's `values.schema.json` name checks in [HelmValues]. */
class HelmValuesTest {
    private fun manifestNamed(name: String, context: String = "shop"): Manifest =
        Manifest(service = ServiceInfo(name, "1.0.0"), contexts = listOf(ContextManifest(context)))

    @Test
    fun `conforming service and peer names should be written`() {
        val exact55 = "a" + "b".repeat(54)
        val exact63 = "p" + "q".repeat(62)
        val values = HelmValues.of(
            manifestNamed(exact55),
            listOf(
                manifestNamed(exact63, context = "billing"),
                Manifest(service = null, contexts = listOf(ContextManifest("mail"))),
            ),
        )
        values.service.assert().isEqualTo(exact55)
        values.peers.assert().containsExactly(
            HelmValues.Peer("billing", exact63),
            HelmValues.Peer("mail", null),
        )
        // Single lower-case letter is valid too.
        HelmValues.of(manifestNamed("a"), emptyList()).service.assert().isEqualTo("a")
    }

    @Test
    fun `service names refused by the chart schema should fail with wow service guidance`() {
        listOf("My_Service", "Shop", "1service", "shop-", "shop_service", "").forEach { bad ->
            assertThrows<IllegalStateException> {
                HelmValues.of(manifestNamed(bad), emptyList())
            }.message.assert().describedAs("service name [$bad]").contains("wow { service }", "values.schema.json")
        }
        val tooLong = "inventory-management-service-europe-west-region-primaryx"
        tooLong.length.assert().isEqualTo(56)
        assertThrows<IllegalStateException> {
            HelmValues.of(manifestNamed(tooLong), emptyList())
        }.message.assert().contains(tooLong, "56", "55", "wow { service }")
    }

    @Test
    fun `peer service names refused by the chart schema should fail naming the peer context`() {
        assertThrows<IllegalStateException> {
            HelmValues.of(manifestNamed("shop-service"), listOf(manifestNamed("Peer_Service", context = "billing")))
        }.message.assert().contains("billing", "Peer_Service", "wow { service }", "values.schema.json")

        val tooLongPeer = "p" + "q".repeat(63)
        tooLongPeer.length.assert().isEqualTo(64)
        assertThrows<IllegalStateException> {
            HelmValues.of(manifestNamed("shop-service"), listOf(manifestNamed(tooLongPeer, context = "billing")))
        }.message.assert().contains("billing", tooLongPeer, "64", "63", "wow { service }")

        assertThrows<IllegalStateException> {
            HelmValues.of(manifestNamed("shop-service"), listOf(manifestNamed("", context = "billing")))
        }.message.assert().contains("billing", "empty", "wow { service }")
    }
}
