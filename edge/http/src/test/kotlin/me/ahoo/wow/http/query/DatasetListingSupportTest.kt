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

package me.ahoo.wow.http.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.function.server.ServerRequest
import java.net.URI

class DatasetListingSupportTest {
    private val statuses = ErrorStatuses(Manifest())

    private fun request(uri: String, vararg ifNoneMatch: String): ServerRequest {
        val builder = MockServerHttpRequest.method(HttpMethod.GET, URI.create(uri))
        ifNoneMatch.forEach { builder.header(HttpHeaders.IF_NONE_MATCH, it) }
        return ServerRequest.create(MockServerWebExchange.from(builder), emptyList())
    }

    @Test
    fun `tagParameter accepts absent or single trimmed tag and refuses unknown, blank, or duplicate params`() {
        DatasetListingSupport.tagParameter(request("/wow/dataset"), statuses).assert().isNull()
        DatasetListingSupport.tagParameter(request("/wow/dataset?tag=%20retail%20"), statuses).assert()
            .isEqualTo("retail")

        listOf(
            "/wow/dataset?other=1" to "other",
            "/wow/dataset?tag=" to "tag",
            "/wow/dataset?tag=%20%20" to "tag",
            "/wow/dataset?tag=a&tag=b" to "tag",
        ).forEach { (uri, path) ->
            val failure = assertThrows<ProblemException> {
                DatasetListingSupport.tagParameter(request(uri), statuses)
            }
            failure.problem.status.assert().describedAs(uri).isEqualTo(400)
            failure.problem.code.assert().describedAs(uri).isEqualTo(FrameworkCodes.QUERY_INVALID)
            failure.problem.violations.single().path.assert().describedAs(uri).isEqualTo(path)
        }
    }

    @Test
    fun `matchesIfNoneMatch enforces RFC 9110 weak comparison and refuses W-star and malformed lists`() {
        val tag = "\"sha256:abcdef0123456789\""
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset"), tag).assert().isFalse()
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", "*"), tag).assert().isTrue()
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", tag), tag).assert().isTrue()
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", "W/$tag"), tag).assert().isTrue()
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", "\"other\"", "W/$tag"), tag).assert().isTrue()

        listOf("W/*", "*, $tag", "w/$tag", "\"other\"").forEach { value ->
            DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", value), tag).assert()
                .describedAs(value).isFalse()
        }
        DatasetListingSupport.matchesIfNoneMatch(request("/wow/dataset", "*", tag), tag).assert().isFalse()
    }
}
