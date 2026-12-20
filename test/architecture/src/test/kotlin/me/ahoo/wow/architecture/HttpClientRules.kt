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

import java.io.File

/**
 * JDK `HttpClient` ownership and non-blocking bounded-exchange guardrails across the HTTP edge and Spring Boot host:
 *
 * - [unownedClients]: every `HttpClient.newBuilder(` or `HttpClient.newHttpClient(` call must live either in an
 *   allowlisted shared client factory ([FACTORIES]) or in a type implementing `AutoCloseable` with `override fun close()`.
 *   JDK 21 `HttpClient` owns selector threads and executors that leak when unclosed.
 * - [blockingOrUncappedExchanges]: files using `java.net.http.HttpClient` must not call synchronous blocking
 *   `httpClient.send(` / `client.send(` or unbounded `BodyHandlers.ofByteArray()` / `BodyHandlers.ofString()` outside
 *   [ALLOWED_BYTE_ARRAY_HANDLERS]; use bounded async `sendAsync` exchanges (`BoundedHttpExchange` / `ofPublisher()`).
 * - [pinnedIoReads]: files using `java.net.http.HttpClient` must not pair `Dispatchers.IO` with `readLine(`, which
 *   pins a carrier thread for the lifetime of an idle stream.
 */
object HttpClientRules {
    /** Modules whose main Kotlin sources are audited for JDK `HttpClient` ownership and exchange safety. */
    private val MODULES: List<WowProject> = listOf(
        ArchitectureRules.HTTP,
        ArchitectureRules.CLIENT,
        ArchitectureRules.OPENAPI,
        ArchitectureRules.COSEC,
        ArchitectureRules.OBSERVABILITY,
        ArchitectureRules.SPRING_BOOT,
    )

    /** Shared factories that intentionally construct and return a caller-owned `HttpClient`. */
    val FACTORIES: Map<String, String> = mapOf(
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/InternalHttp.kt" to
            "factory returning a Spring-managed or caller-closed internal HttpClient",
        "edge/client/src/main/kotlin/me/ahoo/wow/client/HttpCommandCaller.kt" to
            "factory returning a Spring-managed or caller-closed peer HttpClient",
    )

    /** Async exchanges that legitimately read byte arrays under an already-enforced port message cap. */
    val ALLOWED_BYTE_ARRAY_HANDLERS: Map<String, String> = mapOf(
        "edge/http/src/main/kotlin/me/ahoo/wow/http/internal/ClusterTransport.kt" to
            "internal cluster forwards are bounded by InternalHttp.messageLimit and deadline-cancelled",
    )

    private val NEW_CLIENT = Regex("""HttpClient\.(?:newBuilder|newHttpClient)\(""")
    private val CLOSE_OVERRIDE = Regex("""override\s+fun\s+close\s*\(\s*\)""")
    private val BLOCKING_SEND = Regex("""\b(?:httpClient|client)\s*\.\s*send\s*\(""")
    private val UNCAPPED_BODY_HANDLER = Regex("""BodyHandlers\.(?:ofByteArray|ofString)\(""")
    private val READ_LINE = Regex("""\breadLine\s*\(""")
    private val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
    private val LINE_COMMENT = Regex("""(?m)(^|[^:"])//.*$""")

    /** Files constructing a JDK `HttpClient` outside [FACTORIES] without implementing `AutoCloseable` + `close()`. */
    fun unownedClients(repositoryRoot: File): List<String> = sources(repositoryRoot).mapNotNull { (path, text) ->
        if (path in FACTORIES || !NEW_CLIENT.containsMatchIn(text)) {
            null
        } else if ("AutoCloseable" in text && CLOSE_OVERRIDE.containsMatchIn(text)) {
            null
        } else {
            path
        }
    }

    /** Blocking `HttpClient.send(` or uncapped `BodyHandlers.ofByteArray`/`ofString` lines outside allowlists. */
    fun blockingOrUncappedExchanges(repositoryRoot: File): List<String> =
        sources(repositoryRoot).flatMap { (path, text) ->
            if ("import java.net.http.HttpClient" !in text) {
                return@flatMap emptyList()
            }
            text.lines().mapIndexedNotNull { index, line ->
                when {
                    BLOCKING_SEND.containsMatchIn(line) -> "$path:${index + 1}: blocking HttpClient.send"
                    UNCAPPED_BODY_HANDLER.containsMatchIn(line) && path !in ALLOWED_BYTE_ARRAY_HANDLERS ->
                        "$path:${index + 1}: uncapped BodyHandlers.ofByteArray/ofString"
                    else -> null
                }
            }
        }

    /** Files pairing `java.net.http.HttpClient`, `Dispatchers.IO`, and `readLine(`. */
    fun pinnedIoReads(repositoryRoot: File): List<String> = sources(repositoryRoot).mapNotNull { (path, text) ->
        path.takeIf {
            "import java.net.http.HttpClient" in text &&
                "Dispatchers.IO" in text &&
                READ_LINE.containsMatchIn(text)
        }
    }

    private fun sources(repositoryRoot: File): List<Pair<String, String>> = MODULES.flatMap { module ->
        val root = File(repositoryRoot, "${module.dir}/src/main/kotlin")
        if (!root.isDirectory) return@flatMap emptyList()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.map { file ->
            file.relativeTo(repositoryRoot).invariantSeparatorsPath to blankComments(file.readText())
        }.toList()
    }

    private fun blankComments(source: String): String =
        source.replace(BLOCK_COMMENT) { match -> "\n".repeat(match.value.count { it == '\n' }) }
            .replace(LINE_COMMENT, "$1")
}
