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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The runtime's background loops go through `launchLoop` ([BackgroundLoopRules]). */
class BackgroundLoopRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `the runtime should write no unbounded loop but the bounded ones listed`() {
        BackgroundLoopRules.unboundedLoops(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `each listed bounded loop should still be in the runtime`() {
        val listed = BackgroundLoopRules.BOUNDED.keys
        val found = BackgroundLoopRules.unboundedLoops(repositoryRoot, listedToo = true)
            .map { it.substringBefore(":") to it.substringAfterLast(": ") }.toSet()
        (listed - found).assert().describedAs("Listed loops no longer in the runtime").isEmpty()
    }

    @Test
    fun `each scope of the runtime, host, and edge should carry the node's handler, or be listed`() {
        BackgroundLoopRules.unhandledScopes(repositoryRoot).assert().isEmpty()
        val listed = BackgroundLoopRules.GIVEN.keys
        val found = BackgroundLoopRules.unhandledScopes(repositoryRoot, listedToo = true)
            .map { it.substringBefore(":") }.toSet()
        (listed - found).assert().describedAs("Listed GIVEN scopes no longer unhandled").isEmpty()
    }

    @Test
    fun `a background loop written as a while should be caught in runtime, a bounded one and a comment not`(
        @TempDir root: File,
    ) {
        val runtimeFile = "core/runtime/src/main/kotlin/me/ahoo/wow/runtime/New.kt"
        File(root, runtimeFile).apply {
            parentFile.mkdirs()
            writeText(
                """
                class New {
                    // while (true) in a comment
                    fun start() = scope.launch {
                        while (isActive) {
                            delay(interval)
                        }
                    }
                    private suspend fun drain() {
                        while (queued.size < max) take()
                    }
                    val scope = CoroutineScope(Dispatchers.Default)
                    val child = CoroutineScope(parent.coroutineContext + job)
                }
                """.trimIndent(),
            )
        }
        BackgroundLoopRules.unboundedLoops(root).assert().containsExactly("$runtimeFile:4: start")
        BackgroundLoopRules.unhandledScopes(root).assert().containsExactly("$runtimeFile:11")
    }

    @Test
    fun `unhandled scopes and unbounded loops in host and edge should be caught, multi-line contextOf allowed`(
        @TempDir root: File,
    ) {
        val hostFile = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/NewHostLoop.kt"
        val edgeFile = "edge/http/src/main/kotlin/me/ahoo/wow/http/NewEdgeLoop.kt"
        File(root, hostFile).apply {
            parentFile.mkdirs()
            writeText(
                """
                class NewHostLoop {
                    val ok = CoroutineScope(
                        SupervisorJob() + fatals.contextOf(Component.NODE, "ok"),
                    )
                    val bad = CoroutineScope(Dispatchers.IO)
                    fun poll() {
                        while (true) {}
                    }
                }
                """.trimIndent(),
            )
        }
        File(root, edgeFile).apply {
            parentFile.mkdirs()
            writeText("class NewEdgeLoop { val bad = CoroutineScope(Dispatchers.Default) }\n")
        }
        BackgroundLoopRules.unboundedLoops(root).assert().containsExactly("$hostFile:7: poll")
        BackgroundLoopRules.unhandledScopes(root).assert().containsExactly("$edgeFile:1", "$hostFile:5")
    }

    @Test
    fun `string literals with parentheses or contextOf text should not fool scope or loop scanning`(
        @TempDir root: File,
    ) {
        val file = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/Strings.kt"
        File(root, file).apply {
            parentFile.mkdirs()
            writeText(
                """
                class Strings {
                    val literal = "CoroutineScope(Dispatchers.IO); while (true) {}"
                    val spoofed = CoroutineScope(Dispatchers.IO + CoroutineName("a) contextOf("))
                    val valid = CoroutineScope(Dispatchers.IO + CoroutineName("a)b") + fatals.contextOf(NODE, "ok"))
                }
                """.trimIndent(),
            )
        }
        BackgroundLoopRules.unboundedLoops(root).assert().isEmpty()
        BackgroundLoopRules.unhandledScopes(root).assert().containsExactly("$file:3")
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
