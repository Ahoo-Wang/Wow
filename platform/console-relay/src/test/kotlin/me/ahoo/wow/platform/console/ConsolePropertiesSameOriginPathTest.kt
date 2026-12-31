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

package me.ahoo.wow.platform.console

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Files
import java.nio.file.Path

/**
 * Cross-language same-origin path parity and diagnostic checks for [ConsoleProperties.isSameOriginPath] and
 * [ConsoleProperties.ViewStore.normalizedBasePath], backed by `edge/client/src/test/resources/same-origin-paths.json`.
 */
class ConsolePropertiesSameOriginPathTest {
    @Test
    fun `console view-store base-path acceptance should match the shared same-origin paths fixture`() {
        val fixture = Path.of("..", "..", "edge", "client", "src", "test", "resources", "same-origin-paths.json")
        val cases = WowJson.mapper.readTree(Files.readString(fixture))["cases"].values()
        cases.assert().isNotEmpty()
        cases.forEach { row ->
            val what = row["what"].asString()
            val value = row["value"].asString()
            val allowed = row["allowed"].asBoolean()
            ConsoleProperties.isSameOriginPath(value).assert().describedAs(what).isEqualTo(allowed)
            val viewStore = ConsoleProperties.ViewStore(basePath = value)
            if (allowed) {
                viewStore.normalizedBasePath().assert().describedAs(what).isEqualTo(value.trimEnd('/'))
            } else {
                assertThrows<IllegalArgumentException>(what) {
                    viewStore.normalizedBasePath()
                }
            }
        }
        // Control characters around an otherwise valid path are refused before trimming.
        listOf("\n/api", "\t/api", "/api\r", "\u0000").forEach { bad ->
            assertThrows<IllegalArgumentException>("raw control char in $bad") {
                ConsoleProperties.ViewStore(basePath = bad).normalizedBasePath()
            }
        }
    }

    @Test
    fun `base-path refusal message names all refused forms and never echoes the raw value`() {
        val basePathSecret = "s3cret-basepath-pw"
        listOf(
            "absolute URL" to "https://admin:$basePathSecret@view-store.internal/vs",
            "second slash" to "//admin:$basePathSecret@view-store.internal/vs",
            "dot segment" to "/$basePathSecret/../vs",
            "scheme marker" to "/view-store.internal://$basePathSecret",
            "query" to "/vs?apiKey=$basePathSecret",
            "fragment" to "/vs#$basePathSecret",
            "backslash" to "/vs\\$basePathSecret",
            "whitespace" to "/vs $basePathSecret",
            "trailing line break" to "/$basePathSecret\n",
        ).forEach { (kind, badPath) ->
            val failure = assertThrows<IllegalArgumentException>(kind) {
                ConsoleProperties(ConsoleProperties.ViewStore(basePath = badPath)).viewStore.validate()
            }
            failure.cause.assert().describedAs("$kind cause must be omitted").isNull()
            failure.message.orEmpty().assert()
                .describedAs("Validation failure for wow.console.view-store.base-path ($kind)")
                .contains(
                    "wow.console.view-store.base-path",
                    "must be empty or a same-origin path starting with a single '/'",
                    "a dot segment",
                    "'://'",
                    "'?'",
                    "'#'",
                    "'\\'",
                    "whitespace",
                    "a control character (including a trailing line break)",
                    "the value is not shown, as it may hold a credential.",
                )
                .doesNotContain(badPath, basePathSecret, "view-store.internal")
        }
    }
}
