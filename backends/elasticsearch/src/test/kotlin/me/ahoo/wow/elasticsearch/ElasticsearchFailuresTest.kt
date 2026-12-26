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

package me.ahoo.wow.elasticsearch

import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch._types.ErrorCause
import co.elastic.clients.elasticsearch._types.ErrorResponse
import co.elastic.clients.transport.TransportException
import co.elastic.clients.transport.http.TransportHttpClient
import co.elastic.clients.transport.rest5_client.low_level.Response
import co.elastic.clients.transport.rest5_client.low_level.ResponseException
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import org.apache.hc.core5.http.ContentTooLongException
import org.junit.jupiter.api.Test
import java.io.IOException

class ElasticsearchFailuresTest {
    @Test
    fun `a bulk item's failure is transient, a refused value, or a defect by its status`() {
        ElasticsearchFailures.itemFailure(429, "the document [a]", "rejected")
            .assert().isInstanceOf(StorageUnavailableException::class.java)
        ElasticsearchFailures.itemFailure(503, "the document [a]", "unavailable_shards_exception")
            .assert().isInstanceOf(StorageUnavailableException::class.java)
        val refused = ElasticsearchFailures.itemFailure(400, "the document [a]", "mapper_parsing_exception")
        refused.assert().isInstanceOf(IllegalArgumentException::class.java)
        refused.message.assert().isEqualTo("Elasticsearch answered 400 for the document [a]: mapper_parsing_exception")
        ElasticsearchFailures.itemFailure(500, "the document [a]", null)
            .assert().isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `an answer longer than the client holds is no outage, whatever wraps it`() {
        val tooLong = ContentTooLongException("entity content is too long [2] for the configured buffer limit [1]")
        listOf(tooLong, IOException(tooLong)).forEach { failure ->
            ElasticsearchFailures.isTransient(failure).assert().isFalse()
            ElasticsearchFailures.translate(failure).assert().isSameAs(failure)
        }
        ElasticsearchFailures.translate(IOException("reset")).assert()
            .isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `HTTP 413 content too large is non-transient across every client exception shape (#10754)`() {
        val es413 = ElasticsearchException(
            "es/bulk",
            ErrorResponse.of { response ->
                response.status(413).error { it.type("content_too_large").reason("request body too large") }
            },
        )
        val transport413 = transportException(413)
        val response413 = responseException(413)
        val wrappedTransport = IOException("bulk failed", transport413)
        val wrappedResponse = IOException("bulk failed", response413)
        val wrappedEs = IOException("bulk failed", es413)
        val transportWrappingResponse413 = transportException(500, cause = response413)

        listOf(
            es413,
            transport413,
            response413,
            wrappedTransport,
            wrappedResponse,
            wrappedEs,
            transportWrappingResponse413,
        ).forEach { failure ->
            ElasticsearchFailures.isContentTooLarge(failure).assert().isTrue()
            ElasticsearchFailures.isTransient(failure).assert().isFalse()
            val translated = ElasticsearchFailures.translate(failure)
            translated.assert()
                .isInstanceOf(StorageRefusedException::class.java)
                .isNotInstanceOf(StorageUnavailableException::class.java)
            translated.cause.assert().isSameAs(failure)
        }

        // Transient transport/response statuses remain transient.
        listOf(transportException(503), responseException(503)).forEach { failure ->
            ElasticsearchFailures.isContentTooLarge(failure).assert().isFalse()
            ElasticsearchFailures.isTransient(failure).assert().isTrue()
            ElasticsearchFailures.translate(failure).assert().isInstanceOf(StorageUnavailableException::class.java)
        }

        // A 413 item status is refused (unrecoverable, non-transient).
        ElasticsearchFailures.isTransient(ElasticsearchFailures.CONTENT_TOO_LARGE).assert().isFalse()
        ElasticsearchFailures.itemFailure(ElasticsearchFailures.CONTENT_TOO_LARGE, "the document [a]", "too_large")
            .assert()
            .isInstanceOf(StorageRefusedException::class.java)
            .isNotInstanceOf(StorageUnavailableException::class.java)
    }

    private fun transportException(status: Int, cause: Throwable? = null): TransportException {
        val response = mockk<TransportHttpClient.Response> {
            every { node() } returns null
            every { statusCode() } returns status
            every { close() } just runs
        }
        return if (cause == null) {
            TransportException(response, "HTTP $status", "es/bulk")
        } else {
            TransportException(response, "HTTP $status", "es/bulk", cause)
        }
    }

    private fun responseException(status: Int): ResponseException {
        val response = mockk<Response> { every { statusCode } returns status }
        return mockk<ResponseException> {
            every { this@mockk.response } returns response
            every { cause } returns null
        }
    }

    @Test
    fun `a bulk item refused for want of its alias is told by its 404 and its index_not_found`() {
        ElasticsearchFailures.isMissingAlias(404, "index_not_found_exception").assert().isTrue()
        ElasticsearchFailures.isMissingAlias(404, "document_missing_exception").assert().isFalse()
        ElasticsearchFailures.isMissingAlias(400, "index_not_found_exception").assert().isFalse()
        ElasticsearchFailures.isMissingAlias(404, null).assert().isFalse()
    }

    @Test
    fun `a search refused past maxClauseCount is translated into storage-unsupported (#8042)`() {
        val rootCauseFailure = ElasticsearchException(
            "search",
            ErrorResponse.of { response ->
                response.status(400).error { error ->
                    error.type("search_phase_execution_exception")
                        .reason("all shards failed")
                        .rootCause(
                            ErrorCause.of { root ->
                                root.type("query_shard_exception")
                                    .reason("failed to create query: maxClauseCount is set to 1024")
                            },
                        )
                }
            },
        )
        val nestedCauseFailure = ElasticsearchException(
            "search",
            ErrorResponse.of { response ->
                response.status(400).error { error ->
                    error.type("search_phase_execution_exception")
                        .reason("all shards failed")
                        .causedBy(
                            ErrorCause.of { cause ->
                                cause.type("query_shard_exception")
                                    .reason("failed to create query")
                                    .causedBy(
                                        ErrorCause.of { inner ->
                                            inner.type("too_many_nested_clauses")
                                                .reason("Query contains too many nested clauses")
                                        },
                                    )
                            },
                        )
                }
            },
        )
        listOf(rootCauseFailure, nestedCauseFailure).forEach { failure ->
            val translated = ElasticsearchFailures.translate(failure)
            translated.assert().isInstanceOf(QuerySchemaValidationException::class.java)
            (translated as QuerySchemaValidationException).violation.assert()
                .isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        }

        val otherBadRequest = ElasticsearchException(
            "search",
            ErrorResponse.of { response ->
                response.status(400).error { error ->
                    error.type("parsing_exception").reason("unknown query [bad]")
                }
            },
        )
        ElasticsearchFailures.translate(otherBadRequest).assert().isSameAs(otherBadRequest)
    }

    @Test
    fun `fields beyond an index's limit are told from another refused mapping by the reason (#10757)`() {
        val limit = "Limit of total fields [1000] has been exceeded while adding new fields [1]"
        val cause = ErrorCause.of { it.type("illegal_argument_exception").reason(limit) }

        listOf(
            refusedMapping(limit),
            refusedMapping("remote") { it.rootCause(cause) },
            refusedMapping("failed to put mappings") { it.causedBy(cause) },
        ).forEach { ElasticsearchFailures.isFieldLimit(it).assert().isTrue() }

        listOf(
            refusedMapping(limit, status = 500),
            refusedMapping(null),
            refusedMapping("mapper [state.a] cannot be changed from type [keyword] to [long]"),
        ).forEach { ElasticsearchFailures.isFieldLimit(it).assert().isFalse() }
    }

    @Test
    fun `only a 400 failure naming search_after is recognized as an invalid cursor`() {
        fun searchError(status: Int, rootType: String, rootReason: String): ElasticsearchException =
            ElasticsearchException(
                "search",
                ErrorResponse.of { response ->
                    response.status(status).error { error ->
                        error.type("search_phase_execution_exception")
                            .reason("all shards failed")
                            .rootCause(ErrorCause.of { root -> root.type(rootType).reason(rootReason) })
                    }
                },
            )
        val direct = ElasticsearchException(
            "search",
            ErrorResponse.of { response ->
                response.status(400).error { error ->
                    error.type("parsing_exception").reason("failed to parse [search_after] value")
                }
            },
        )
        val rootCause = searchError(400, "illegal_argument_exception", "search_after has [2] values, expected [3]")
        val unrelated = searchError(400, "illegal_argument_exception", "Result window is too large")
        val tooMany = searchError(
            400,
            "illegal_argument_exception",
            "failed to create query: maxClauseCount is set to 1024",
        )
        val notFound = searchError(404, "index_not_found_exception", "no such index")
        ElasticsearchFailures.isInvalidSearchAfter(direct).assert().isTrue()
        ElasticsearchFailures.isInvalidSearchAfter(rootCause).assert().isTrue()
        ElasticsearchFailures.isInvalidSearchAfter(unrelated).assert().isFalse()
        ElasticsearchFailures.isInvalidSearchAfter(tooMany).assert().isFalse()
        ElasticsearchFailures.isInvalidSearchAfter(notFound).assert().isFalse()
    }

    private fun refusedMapping(
        reason: String?,
        status: Int = 400,
        causes: (ErrorCause.Builder) -> ErrorCause.Builder = { it },
    ): ElasticsearchException = ElasticsearchException(
        "es/indices.put_mapping",
        ErrorResponse.of { response ->
            response.status(status).error { error ->
                causes(error.type("illegal_argument_exception").reason(reason))
            }
        },
    )
}
