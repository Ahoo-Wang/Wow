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

package me.ahoo.wow.manifest

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * The invariants [ManifestTree.read] holds a Manifest to that its JSON Schema ([ManifestSchema]) states too: each
 * example is accepted by both or refused by both, so a tool that writes a Manifest and checks it against the published
 * schema writes one a reader reads.
 */
class ManifestSchemaInvariantsTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("examples")
    fun `the schema should accept a Manifest exactly when the reader reads it`(
        name: String,
        tree: Map<String, Any?>,
        reads: Boolean,
    ) {
        val json = MAPPER.writeValueAsString(tree)
        val problems = SCHEMA.validate(json, InputFormat.JSON).map { it.toString() }
        val read = runCatching { ManifestTree.read(MAPPER.readValue<Map<String, Any?>>(json), ManifestTree.REFUSE) }
        read.isSuccess.assert().describedAs("$name: read ${read.exceptionOrNull()}").isEqualTo(reads)
        problems.isEmpty().assert().describedAs("$name: schema $problems").isEqualTo(reads)
    }

    companion object {
        private val MAPPER = jacksonObjectMapper()
        private val SCHEMA = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(MAPPER.writeValueAsString(ManifestSchema.schema), InputFormat.JSON)

        private fun parameter(location: String, required: Boolean) =
            mapOf("name" to "day", "in" to location, "schema" to mapOf("type" to "string"), "required" to required)

        private fun error(vararg retry: Pair<String, Any?>) =
            mapOf("code" to "shop.summary.closed", "status" to 409) + retry

        /**
         * The tree of a fragment whose aggregate has [snapshot] and [access], and whose context has a service route
         * of [parameter] and the error [error].
         */
        private fun manifest(
            snapshot: Map<String, Any?> = mapOf("enabled" to true),
            access: List<Map<String, Any?>> = emptyList(),
            parameter: Map<String, Any?> = parameter("path", required = true),
            error: Map<String, Any?> = error(),
        ): Map<String, Any?> {
            val written = MAPPER.writeValueAsString(ManifestTree.write(Manifests.fragment()))
            val tree = MAPPER.readValue<Map<String, Any?>>(written)
            val context = (tree.getValue("contexts") as List<*>).single() as Map<*, *>
            val aggregate = (context["aggregates"] as List<*>).single() as Map<*, *>
            val route = mapOf(
                "name" to "summary",
                "route" to mapOf("method" to "GET", "path" to "/shop/summary/{day}"),
                "parameters" to listOf(parameter),
            )
            val aggregates = listOf(aggregate + mapOf("snapshot" to snapshot, "access" to access))
            val changed = context + mapOf("aggregates" to aggregates, "routes" to listOf(route), "errors" to listOf(error))
            return tree + ("contexts" to listOf(changed))
        }

        private fun example(name: String, tree: Map<String, Any?>, reads: Boolean) = Arguments.of(name, tree, reads)

        private fun access(name: String) = listOf(mapOf("name" to name, "type" to "string"))

        @JvmStatic
        fun examples(): List<Arguments> = listOf(
            example("a fragment", manifest(), reads = true),
            example("state revision 2", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to 2)), true),
            example("state revision 0", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to 0)), false),
            example("state revision -1", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to -1)), false),
            example("a path variable required", manifest(parameter = parameter("path", required = true)), true),
            example("a path variable not required", manifest(parameter = parameter("path", required = false)), false),
            example("a query parameter not required", manifest(parameter = parameter("query", required = false)), true),
            example("retry none", manifest(error = error("retry" to "none")), true),
            example(
                "retry none with a Retry-After",
                manifest(error = error("retry" to "none", "retryAfter" to 5)),
                false,
            ),
            example(
                "retry same-request with a Retry-After",
                manifest(error = error("retry" to "same-request", "retryAfter" to 5)),
                true,
            ),
            example(
                "retry new-request without a Retry-After",
                manifest(error = error("retry" to "new-request")),
                false,
            ),
            // As the reader has read it since the format began: a Retry-After beside no retry is not read.
            example("no retry with a Retry-After", manifest(error = error("retryAfter" to 5)), true),
            example("an access attribute named region", manifest(access = access("region")), true),
            example("an access attribute named owner", manifest(access = access("owner")), false),
            example("an access attribute named space", manifest(access = access("space")), false),
        )
    }
}
