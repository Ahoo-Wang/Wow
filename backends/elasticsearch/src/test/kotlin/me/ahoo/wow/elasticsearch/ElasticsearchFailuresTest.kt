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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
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
}
