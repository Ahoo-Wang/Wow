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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.components
import me.ahoo.wow.openapi.OpenApiFixtures.ref
import me.ahoo.wow.openapi.OpenApiFixtures.responses
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The error responses of the document ([ErrorResponses]): their statuses, and one registration per name. */
class ErrorResponsesTest {
    private val document = ManifestOpenApi.write(MANIFEST)

    @Test
    fun `the host's error statuses should win over the tables`() {
        val document = ManifestOpenApi.write(
            MANIFEST,
            OpenApiOptions(
                errorStatuses = mapOf(FrameworkCodes.AGGREGATE_VERSION_MISMATCH to 409, "shop.cart.full" to 400),
            ),
        )

        @Suppress("UNCHECKED_CAST")
        val responses = (document["components"] as Map<String, Any?>)["responses"] as Map<String, Map<String, Any?>>
        responses.keys.assert().doesNotContain("shop.command.412")
        (responses.getValue("shop.command.400")["x-wow-error-codes"] as List<*>).assert().contains("shop.cart.full")
        OpenApiChecks.check(document)
    }

    @Test
    fun `each operation should list what its route answers, and no code of another route's`() {
        // A service route's, a job's, a filter's and a timer's codes are no command route's (#7317).
        ErrorResponses.COMMAND.assert().doesNotContain(
            FrameworkCodes.ROUTE_MALFORMED,
            FrameworkCodes.SCHEDULE_JOB_INVALID,
            FrameworkCodes.SCHEDULE_NOT_DUE,
            FrameworkCodes.REQUEST_RATE_LIMITED,
            FrameworkCodes.AUTH_UNAVAILABLE,
        )
        ErrorResponses.JOB_COMMAND.assert().isEqualTo(ErrorResponses.COMMAND + FrameworkCodes.SCHEDULE_JOB_INVALID)
        // A streamed list while the node stops; a snapshot model's table removed, which an events model has none of.
        codes(component("wow.query.503")).assert().contains(FrameworkCodes.NODE_CLOSING)
        responses(operation("post", "/shop/cart/snapshot/query"))["409"].assert()
            .isEqualTo(ref("responses", "wow.query.409"))
        codes(component("wow.query.409")).assert().containsExactly(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        responses(operation("post", "/shop/order/events/query")).assert().doesNotContainKey("409")
        // An unexpected failure, a 500 whose answer names no code: a state read and a trace list it too.
        listOf("/shop/cart/{id}/state", "/shop/cart/{id}/state/trace").forEach { path ->
            responses(operation("get", path))["500"].assert().isEqualTo(ref("responses", "wow.state.500"))
        }
        component("wow.state.500").let {
            it["description"].assert().isEqualTo(ErrorResponses.UNEXPECTED.second)
            it.assert().doesNotContainKey("x-wow-error-codes")
        }
        listOf("wow.command.500", "wow.query.500", "wow.descriptor.500").forEach { name ->
            component(name)["description"].toString().assert().describedAs(name)
                .contains(ErrorResponses.UNEXPECTED.second)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun operation(method: String, path: String): Map<String, Any?> =
        ((document["paths"] as Map<String, Map<String, Any?>>).getValue(path)).getValue(method) as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun component(name: String): Map<String, Any?> =
        document.components("responses").getValue(name) as Map<String, Any?>

    private fun codes(response: Map<String, Any?>): List<*> = response["x-wow-error-codes"] as List<*>

    @Test
    fun `a code one route of a kind lists and its sibling does not, moved to any of the sibling's statuses, builds (#9829)`() {
        // The state read and the trace (kind state), the snapshot and the events query (query), the job command and
        // the command: a host may move the code one lists alone to a status the other lists too.
        val pairs = listOf(
            ErrorResponses.STATE_READ to ErrorResponses.STATE,
            ErrorResponses.SNAPSHOT_QUERY to ErrorResponses.QUERY,
            ErrorResponses.JOB_COMMAND to ErrorResponses.COMMAND,
        )

        @Suppress("UNCHECKED_CAST")
        val defaults = (document["components"] as Map<String, Any?>)["responses"] as Map<String, Map<String, Any?>>

        fun listing(responses: Map<String, Map<String, Any?>>, code: String): Boolean =
            responses.values.any { code in (it["x-wow-error-codes"] as? List<*>).orEmpty() }
        pairs.forEach { (one, sibling) ->
            val statuses = sibling.mapNotNull { FrameworkErrors.BY_CODE[it]?.status }.distinct()
            (one - sibling.toSet()).forEach { code ->
                statuses.forEach { status ->
                    val moved = ManifestOpenApi.write(MANIFEST, OpenApiOptions(errorStatuses = mapOf(code to status)))
                    OpenApiChecks.check(moved)

                    @Suppress("UNCHECKED_CAST")
                    val responses = (moved["components"] as Map<String, Any?>)["responses"]
                        as Map<String, Map<String, Any?>>
                    // Listed wherever the tables' statuses list it: no operation loses it.
                    listing(responses, code).assert().describedAs("$code at $status")
                        .isEqualTo(listing(defaults, code))
                }
            }
        }
    }

    @Test
    fun `a response registered twice with another content should fail`() {
        val responses = ErrorResponses(MANIFEST, emptyMap())
        responses.register("x", mapOf("description" to "one"))
        responses.register("x", mapOf("description" to "one")).assert().isEqualTo(ref("responses", "x"))
        assertThrows<IllegalStateException> { responses.register("x", mapOf("description" to "two")) }
        assertThrows<IllegalStateException> { responses.of("command", emptyList(), domain = true) }
    }
}
