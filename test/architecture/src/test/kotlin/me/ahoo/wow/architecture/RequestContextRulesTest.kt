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

/** Work done for a request outside its coroutine keeps the request's context ([RequestContextRules]). */
class RequestContextRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `work that leaves a request's coroutine should carry its context, or be listed`() {
        RequestContextRules.detached(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `each listed call should still be there`() {
        val found = RequestContextRules.detached(repositoryRoot, listedToo = true).toSet()
        (RequestContextRules.LISTED.keys - found).assert().describedAs("Listed calls no longer made").isEmpty()
    }

    @Test
    fun `each way out of a coroutine should be caught, a child and one that carries the context not`(
        @TempDir root: File,
    ) {
        val project = ArchitectureRules.HTTP
        File(root, "${project.dir}/src/main/kotlin/New.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                import reactor.core.publisher.Flux
                // scope.launch { } in a comment
                suspend fun half() = scope.produce(currentCoroutineContext()[ReactorContext] ?: Empty) { send(1) }
                suspend fun none() = scope
                    .async { 1 }.await()
                suspend fun recorded() = scope.asyncRecorded { 1 }.await()
                fun routes() = path("/orders/**") { scope?.launch { work() } }
                /** A comment that would end one opened in the string above. */
                suspend fun inline() = CoroutineScope(Dispatchers.IO).launch { work() }
                suspend fun global() = GlobalScope.launch { work() }
                suspend fun shared() = rows.produceIn(scope)
                suspend fun publisher() = mono { work() }
                fun Flux<Int>.read() = subscribe(subscriber)
                suspend fun <T> Flow<T>.body() = ServerResponse.ok().bodyAndAwait(this)
                suspend fun twice() = scope.launch { scope.launch(requestContext()) { scope.launch { work() } } }
                suspend fun whole() = scope.launch(requestContext() + CoroutineName("whole")) { work() }
                suspend fun children() = coroutineScope { launch { work() }; async { work() }.await() }
                suspend fun wholeBody() = ServerResponse.ok().bodyAndAwait(rows.flowOn(requestContext()))
                fun named() = Lookups.async { work() }
                fun subscribe(listener: Listener) = listeners.add(listener)
                """.trimIndent(),
            )
        }
        RequestContextRules.detached(root, listOf(project)).map { it.substringAfter("New.kt ") }.assert()
            .containsExactly(
                "half: produce",
                "none: async",
                "recorded: asyncRecorded",
                "routes: launch",
                "inline: launch",
                "global: launch",
                "shared: produceIn",
                "publisher: mono",
                "read: subscribe",
                "body: bodyAndAwait",
                "twice: launch",
                "twice: launch (2)",
            )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
