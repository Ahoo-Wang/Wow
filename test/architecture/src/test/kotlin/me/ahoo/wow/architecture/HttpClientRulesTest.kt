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

/** JDK `HttpClient` ownership and bounded non-blocking exchange guardrails ([HttpClientRules]). */
class HttpClientRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `every HttpClient constructed outside allowlisted factories should be AutoCloseable`() {
        HttpClientRules.unownedClients(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `edge and spring-boot should not use blocking HttpClient send or uncapped body handlers`() {
        HttpClientRules.blockingOrUncappedExchanges(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `edge and spring-boot HttpClient streams should not pin Dispatchers IO with readLine`() {
        HttpClientRules.pinnedIoReads(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `unowned HttpClient, blocking send, uncapped handler, and pinned readLine are caught`(@TempDir root: File) {
        val dir = File(root, "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/sample")
        dir.mkdirs()
        File(dir, "LeakyClient.kt").writeText(
            """
            package me.ahoo.wow.spring.boot.sample
            import kotlinx.coroutines.Dispatchers
            import kotlinx.coroutines.withContext
            import java.io.BufferedReader
            import java.net.http.HttpClient
            import java.net.http.HttpRequest
            import java.net.http.HttpResponse

            class LeakyClient {
                private val httpClient = HttpClient.newBuilder().build()
                suspend fun fetch(req: HttpRequest, reader: BufferedReader) {
                    httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray())
                    httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    withContext(Dispatchers.IO) { reader.readLine() }
                }
            }
            """.trimIndent(),
        )
        File(dir, "CleanClient.kt").writeText(
            """
            package me.ahoo.wow.spring.boot.sample
            import java.net.http.HttpClient
            import java.net.http.HttpRequest
            import java.net.http.HttpResponse

            class CleanClient : AutoCloseable {
                private val httpClient = HttpClient.newBuilder().build()
                fun fetch(req: HttpRequest) = httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofPublisher())
                override fun close() = httpClient.close()
            }
            """.trimIndent(),
        )
        val leakyPath = "host/spring-boot/src/main/kotlin/me/ahoo/wow/spring/boot/sample/LeakyClient.kt"
        HttpClientRules.unownedClients(root).assert().containsExactly(leakyPath)
        HttpClientRules.blockingOrUncappedExchanges(root).assert().containsExactly(
            "$leakyPath:12: blocking HttpClient.send",
            "$leakyPath:13: uncapped BodyHandlers.ofByteArray/ofString",
        )
        HttpClientRules.pinnedIoReads(root).assert().containsExactly(leakyPath)
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
