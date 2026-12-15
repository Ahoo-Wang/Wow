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

package me.ahoo.wow.ops.server

import me.ahoo.test.asserts.assert
import me.ahoo.wow.platform.console.ConsoleProperties
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spring.boot.ConfigurationMetadata
import org.junit.jupiter.api.Test
import kotlin.io.path.readText

/**
 * The ops service defines no configuration keys of its own: `wow.console.*` metadata ships in `:console-relay`
 * (#9102). The server's own metadata file stays empty (no duplicate keys) while `:console-relay`'s metadata on the
 * classpath supplies every `wow.console.view-store.*` key.
 */
class OpsMetadataTest {
    @Test
    fun `ops-server should ship no duplicate metadata of its own and inherit console-relay metadata on the classpath`() {
        val local = WowJson.mapper.readTree(ConfigurationMetadata.FILE.readText())
        local["groups"].isEmpty.assert().isTrue()
        local["properties"].isEmpty.assert().isTrue()

        val classpathNames = javaClass.classLoader.getResources("META-INF/spring-configuration-metadata.json")
            .asSequence()
            .flatMap { url -> WowJson.mapper.readTree(url.readText())["properties"].values().asSequence() }
            .map { it["name"].asString() }
            .toSet()
        classpathNames.assert().containsAll(
            listOf(
                "${ConsoleProperties.PREFIX}.view-store.enabled",
                "${ConsoleProperties.PREFIX}.view-store.base-path",
                "${ConsoleProperties.PREFIX}.view-store.upstream-url",
                "${ConsoleProperties.PREFIX}.view-store.timeout",
            ),
        )
    }
}
