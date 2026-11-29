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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.Socket

/**
 * D485 ⑪ on a host's public port, with raw requests: a command's body sent with no `Content-Type`, of a known length
 * or chunked, is 415 and the command does not run, and so is a POST with no body and no type (#7331); with its type,
 * with a body or none, it runs.
 */
class MissingContentTypeTest {
    private fun send(port: Int, vararg lines: String, body: String = ""): String = Socket().use { client ->
        client.connect(InetSocketAddress("127.0.0.1", port), 1_000)
        client.soTimeout = 10_000
        val head = (listOf("POST /bank/account/open-account HTTP/1.1", "Host: 127.0.0.1", "Connection: close") + lines)
            .joinToString("\r\n", postfix = "\r\n\r\n")
        client.getOutputStream().apply {
            write((head + body).toByteArray())
            flush()
        }
        client.getInputStream().readAllBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun `a body with no Content-Type should be 415, of a known length or chunked`() {
        startHost().use { host ->
            val port = host.publicPort
            val opening = """{"owner":"alice"}"""
            val length = "Content-Length: ${opening.length}"
            val chunked = "Transfer-Encoding: chunked"
            listOf(send(port, length, body = opening), send(port, chunked, body = chunked(opening))).forEach { answer ->
                answer.assert().startsWith("HTTP/1.1 415").contains("application/problem+json").contains(REFUSED)
            }
            send(port, JSON, length, body = opening).assert().startsWith("HTTP/1.1 200")
            send(port, JSON, chunked, body = chunked(opening)).assert().startsWith("HTTP/1.1 200")
            // With no body, a POST takes its type too: a browser sends one cross-site with none (#7331). With it, the
            // command's body is its empty object.
            send(port, "Content-Length: 0").assert().startsWith("HTTP/1.1 415").contains(REFUSED)
            send(port).assert().startsWith("HTTP/1.1 415").contains(REFUSED)
            send(port, JSON, "Content-Length: 0").assert().startsWith("HTTP/1.1 200")
            send(port, JSON).assert().startsWith("HTTP/1.1 200")
        }
    }

    private fun chunked(text: String): String = "${text.length.toString(16)}\r\n$text\r\n0\r\n\r\n"

    private companion object {
        const val JSON = "Content-Type: application/json"
        const val REFUSED = "A command is sent with Content-Type application/json or application/*+json; none was given."
    }
}
