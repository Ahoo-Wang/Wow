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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test
import java.nio.charset.Charset

/**
 * The encoding of a body a port reads (#7701): a command's body, which the log keeps, is UTF-8 alone, so that the NUL
 * check reads what a store would keep; a query's body, which nothing keeps, is read in any encoding JSON allows.
 */
class BodyEncodingRoutesTest {
    private val node = HttpNode()

    private fun post(
        path: String,
        json: String,
        charset: Charset,
        type: String = "application/json",
        on: HttpNode = node,
    ): Answer = on.client.post().uri(path).header("X-User", "alice").header("Content-Type", type)
        .bodyValue(json.toByteArray(charset)).answer()

    @Test
    fun `a command's body in UTF-16 should be malformed, whatever charset its type declares`() {
        val escaped = """{"sku":"a\\u0000b"}"""
        for (type in listOf("application/json", "application/json;charset=UTF-16BE")) {
            val refused = post("/shop/cart/c-1/add-item", escaped, Charsets.UTF_16BE, type)
            refused.status.assert().isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            refused.body["detail"].asString().assert()
                .isEqualTo("The body is not UTF-8: it holds a zero byte, which a command's JSON in UTF-8 never writes.")
        }
        // The parameter is not read: a body in UTF-8 is taken whatever charset the type declares.
        post("/shop/cart/c-2/add-item", """{"sku":"apple"}""", Charsets.UTF_8, "application/json;charset=UTF-16")
            .status.assert().isEqualTo(200)
    }

    @Test
    fun `a query's body should be read in UTF-16, which nothing keeps`() {
        val query = """{"kind":"list","filter":{"op":"match-all"}}"""
        val read = post("/shop/cart/snapshot/query", query, Charsets.UTF_16LE, on = QueryNode().http)
        read.status.assert().isEqualTo(200)
    }
}
