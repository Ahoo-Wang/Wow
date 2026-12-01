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

    @ParameterizedTest(name = "{0}")
    @MethodSource("integers")
    fun `the schema should accept an integer of the format exactly when the reader reads it as an Int`(
        name: String,
        tree: Map<String, Any?>,
        reads: Boolean,
    ) = `the schema should accept a Manifest exactly when the reader reads it`(name, tree, reads)

    @ParameterizedTest(name = "{0}")
    @MethodSource("unstated")
    fun `the schema should accept what only the reader can refuse, as its description says`(
        name: String,
        tree: Map<String, Any?>,
    ) {
        val json = MAPPER.writeValueAsString(tree)
        SCHEMA.validate(json, InputFormat.JSON).map { it.toString() }.assert().describedAs(name).isEmpty()
        runCatching { ManifestTree.read(MAPPER.readValue<Map<String, Any?>>(json), ManifestTree.REFUSE) }
            .isFailure.assert().describedAs(name).isTrue()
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

        private fun revision(value: Long) = mapOf("enabled" to true, "stateRevision" to value)

        /** [tree] with its one context listed twice, or that context's one aggregate listed twice. */
        @Suppress("UNCHECKED_CAST")
        private fun repeated(tree: Map<String, Any?>, aggregate: Boolean): Map<String, Any?> {
            val context = (tree.getValue("contexts") as List<*>).single() as Map<String, Any?>
            if (!aggregate) return tree + ("contexts" to listOf(context, context))
            val one = (context.getValue("aggregates") as List<*>).single()
            return tree + ("contexts" to listOf(context + ("aggregates" to listOf(one, one))))
        }

        /** What the reader refuses that no JSON Schema of the format states: [ManifestSchema] says so. */
        @JvmStatic
        fun unstated(): List<Arguments> = listOf(
            Arguments.of("two contexts of one name", repeated(manifest(), aggregate = false)),
            Arguments.of("two aggregates of one name", repeated(manifest(), aggregate = true)),
            Arguments.of(
                "a requires marker the reader does not know",
                manifest() + ("requires" to listOf("x-unknown")),
            ),
        )

        private fun access(name: String) = listOf(mapOf("name" to name, "type" to "string"))

        /** [tree] with its one context changed by [change]. */
        @Suppress("UNCHECKED_CAST")
        private fun context(
            tree: Map<String, Any?>,
            change: (Map<String, Any?>) -> Map<String, Any?>,
        ): Map<String, Any?> {
            val context = (tree.getValue("contexts") as List<*>).single() as Map<String, Any?>
            return tree + ("contexts" to listOf(change(context)))
        }

        /** [node] with the first entry of its list [field] changed by [change]. */
        @Suppress("UNCHECKED_CAST")
        private fun first(
            node: Map<String, Any?>,
            field: String,
            change: (Map<String, Any?>) -> Map<String, Any?>,
        ): Map<String, Any?> {
            val entries = node.getValue(field) as List<Map<String, Any?>>
            val changed = listOf(change(entries.first())) + entries.drop(1)
            return node + (field to changed)
        }

        /** Each integer of the format, by what it is, and a Manifest that holds a value in its place. */
        private val INTEGERS: Map<String, (Any) -> Map<String, Any?>> = mapOf(
            "the format" to { manifest() + ("format" to it) },
            "a state revision" to { manifest(snapshot = mapOf("enabled" to true, "stateRevision" to it)) },
            "an event's revision" to { value ->
                context(manifest()) { context ->
                    first(context, "aggregates") { aggregate -> first(aggregate, "events") { it + ("revision" to value) } }
                }
            },
            "an error's status" to { manifest(error = mapOf("code" to "shop.summary.closed", "status" to it)) },
            "a Retry-After" to { manifest(error = error("retry" to "same-request", "retryAfter" to it)) },
            "a retry's maxAttempts" to { value ->
                context(manifest()) { context ->
                    first(context, "subscriptions") { it + ("retry" to mapOf("maxAttempts" to value)) }
                }
            },
        )

        /**
         * Every integer of the format read as an Int exactly (#7525): one an Int does not hold, past its maximum (2^32 + 1
         * wraps to 1) or below its minimum, or with a fraction, or written as `1e10`, is refused by both, as by no
         * narrowing; one at an Int's maximum reads where the field takes it.
         */
        @JvmStatic
        fun integers(): List<Arguments> = INTEGERS.flatMap { (field, at) ->
            listOf(
                example("$field at an Int's maximum", at(Int.MAX_VALUE), reads = field != "the format"),
                example("$field past an Int's maximum", at(Int.MAX_VALUE + 1L), reads = false),
                example("$field of 2^32 + 1, which an Int wraps to 1", at(4_294_967_297L), reads = false),
                example("$field below an Int's minimum", at(Int.MIN_VALUE - 1L), reads = false),
                example("$field with a fraction", at(1.5), reads = false),
                example("$field written as 1e10", at(1e10), reads = false),
            )
        }

        @JvmStatic
        fun examples(): List<Arguments> = listOf(
            example("a fragment", manifest(), reads = true),
            example("state revision 2", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to 2)), true),
            example("state revision 0", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to 0)), false),
            example("state revision -1", manifest(snapshot = mapOf("enabled" to true, "stateRevision" to -1)), false),
            example("state revision at an Int's maximum", manifest(snapshot = revision(Int.MAX_VALUE.toLong())), true),
            example("state revision past an Int", manifest(snapshot = revision(Int.MAX_VALUE + 1L)), false),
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
