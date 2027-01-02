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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

class ManifestTreeAccessTest {
    private val mapper = JsonMapper.builder().build()
    private val base = Manifests.fragment()

    @Test
    fun `ManifestTree refuses duplicate access attribute names ignoring case before leaving out unknown types (#7861)`() {
        val region = AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING)
        val sameCase = base.copyWith(
            contexts = base.contexts.map { context ->
                context.copyWith(aggregates = context.aggregates.map { it.copyWith(access = listOf(region, region)) })
            },
        )
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(ManifestTree.write(sameCase), ManifestTree.ReadMode.Strict)
        }.message.assert().contains("access attribute region more than once")

        val differingCase = base.copyWith(
            contexts = base.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        it.copyWith(
                            access = listOf(
                                AccessAttributeManifest("regionCode", AccessAttributeManifest.Type.STRING),
                                AccessAttributeManifest("regioncode", AccessAttributeManifest.Type.INTEGER),
                            ),
                        )
                    },
                )
            },
        )
        val json = mapper.writeValueAsString(ManifestTree.write(differingCase))
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(mapper.readValue(json, Map::class.java), ManifestTree.ReadMode.Strict)
        }.message.assert().contains("access attribute regioncode more than once")

        // Even when an entry carries an unknown type, duplicates are refused rather than silently left out.
        val withUnknownType = json.replace("\"type\":\"integer\"", "\"type\":\"blob\"")
        assertThrows<IllegalArgumentException> {
            ManifestTree.read(mapper.readValue(withUnknownType, Map::class.java), ManifestTree.ReadMode.Lenient {})
        }.message.assert().contains("access attribute regioncode more than once")
    }
}
