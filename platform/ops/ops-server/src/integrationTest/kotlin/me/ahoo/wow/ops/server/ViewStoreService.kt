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

import me.ahoo.wow.test.server.WowHttp
import java.io.File
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The view store service of this build (`:view-store-server:installDist`, whose `lib` the `integrationTest` task names
 * in [LIB_PROPERTY]) in a JVM of its own, as the view store contract job runs it: on the memory backend, in the
 * development profile, where it takes its callers from the `Wow-*` headers, every port bound to 0. The upstream of the
 * console's `/view-store/...` relay.
 *
 * Keep it textually parallel with its copy in the analytics catalog server's integration tests (#9102).
 */
class ViewStoreService private constructor(
    private val process: Process,
    /** The service's base URL, `http://127.0.0.1:<port>`, without a trailing slash. */
    val url: String,
) : AutoCloseable {
    /** A client of the service itself, past the relay. */
    val http: WowHttp by lazy { WowHttp(URI.create("$url/")) }

    override fun close() {
        process.destroy()
        if (!process.waitFor(STOP_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        const val LIB_PROPERTY: String = "test.view-store.lib"
        private const val MAIN = "me.ahoo.wow.viewstore.server.ViewStoreServerKt"
        private const val START_SECONDS = 120L
        private const val STOP_SECONDS = 10L
        private val LISTENING = Regex("Netty started on port (\\d+)")

        /** Starts the service and answers once it listens. */
        fun start(): ViewStoreService {
            val lib = System.getProperty(LIB_PROPERTY)?.let(::File)
            check(lib != null && lib.isDirectory) {
                "The view store service is not built: run `./gradlew :view-store-server:installDist` ($LIB_PROPERTY=$lib)."
            }
            val java = ProcessHandle.current().info().command().orElse("java")
            val process = ProcessBuilder(
                java,
                "-cp",
                "${lib.absolutePath}${File.separator}*",
                MAIN,
                "--server.address=127.0.0.1",
                "--server.port=0",
                "--wow.internal.port=0",
                // On this machine alone: a development node, which may take its callers from headers.
                "--wow.internal.host=127.0.0.1",
                "--spring.profiles.active=dev",
            ).redirectErrorStream(true).start()
            val output = StringBuffer()
            val port = CompletableFuture<Int>()
            Thread {
                process.inputStream.bufferedReader().forEachLine { line ->
                    output.append(line).append('\n')
                    LISTENING.find(line)?.let { port.complete(it.groupValues[1].toInt()) }
                }
                port.completeExceptionally(
                    IllegalStateException("The view store service exited:\n${output.takeLast(4000)}")
                )
            }.apply { isDaemon = true }.start()
            val listening = try {
                port.get(START_SECONDS, TimeUnit.SECONDS)
            } catch (failure: ExecutionException) {
                notListening(process, output, failure)
            } catch (failure: TimeoutException) {
                notListening(process, output, failure)
            }
            return ViewStoreService(process, "http://127.0.0.1:$listening")
        }

        private fun notListening(process: Process, output: StringBuffer, failure: Exception): Nothing {
            process.destroyForcibly()
            throw IllegalStateException("The view store service did not listen:\n${output.takeLast(4000)}", failure)
        }
    }
}
