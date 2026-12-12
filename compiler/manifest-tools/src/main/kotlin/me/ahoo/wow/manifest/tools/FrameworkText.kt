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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.api.result.FrameworkCodes

/**
 * The members the framework writes into every service's Manifest, and of them its own text, which a service's
 * baseline need not equal (#9029, the owner's decision B).
 *
 * The framework writes the top-level `errors` (its table of `wow.*` codes, in its order) and the `$defs` of its system
 * commands (`wow.lifecycle.TransferOwner`, …). Of these, its TEXT is the description, retry and retry-after of each
 * `wow.*` error code, and the annotation keywords ([SchemaShapes.ANNOTATIONS]: `title`, `description`, `examples`, …)
 * anywhere in a `wow.*` system command's schema: a framework release that rewords one would otherwise leave every
 * service's baseline stale with nothing of its own changed. The text stays in the baseline file and is rewritten at the
 * service's next record; until then the baseline, and a client generated from it, keep the earlier text. The rest is
 * still judged: a framework code's status, its presence, the table's order, a system command's shape.
 *
 * None of this text is read by the comparison of the Manifests ([ManifestCompatibility]): it is left out of the
 * equality alone, so nothing a change line classifies passes unseen.
 */
internal object FrameworkText {
    /** The top-level error codes, the framework's table. */
    const val ERRORS: String = "errors"

    private const val DEFS = "\$defs"

    /** The roots of the paths ([BaselineDifferences]) of what the framework writes, its codes' table aside. */
    val ROOTS: List<String> = listOf("$ERRORS[${FrameworkCodes.PREFIX}", "$DEFS[${FrameworkCodes.PREFIX}")

    /** The members of an error code that are its text, beside its code and status. */
    private val ERROR_TEXT = setOf("description", "retry", "retryAfter")

    /** A schema's keywords whose value names schemas, which are walked by their values alone. */
    private val NAMED_SCHEMAS = setOf("properties", "patternProperties", DEFS, "definitions", "dependentSchemas")

    /** A schema's keywords whose value is a JSON value, not a schema: never walked. */
    private val VALUES = setOf("enum", "const")

    /** Whether [path] lies under a member the framework writes into every service's Manifest. */
    fun owns(path: String): Boolean = path == ERRORS || ROOTS.any { path.startsWith(it) }

    /** The report's section of the framework [text] that differs in [baseline] and that [update] rewrites. */
    fun report(text: List<BaselineDifference>, baseline: String, update: String): String =
        "Framework text: ${text.size} path(s) of $baseline differ in the framework's own text alone (the description, " +
            "retry and retry-after of its wow.* error codes, the annotations of its wow.* system commands' schemas), " +
            "which the baseline need not equal; the next $update rewrites them:\n" +
            text.joinToString("") { "  - $it\n" }

    /** The baseline's [tree] without the framework's text: the members the gate's equality reads. */
    fun strip(tree: Map<String, Any?>): Map<String, Any?> = tree.mapValues { (key, value) ->
        when (key) {
            ERRORS -> (value as? List<*>)?.map(::stripError) ?: value
            DEFS -> (value as? Map<*, *>)?.entries?.associate { (name, schema) ->
                name to if (name is String && name.startsWith(FrameworkCodes.PREFIX)) stripSchema(schema) else schema
            } ?: value
            else -> value
        }
    }

    private fun stripError(error: Any?): Any? {
        val entry = error as? Map<*, *> ?: return error
        val code = entry["code"] as? String ?: return error
        if (!code.startsWith(FrameworkCodes.PREFIX)) return error
        return entry.filterKeys { it !in ERROR_TEXT }
    }

    private fun stripSchema(schema: Any?): Any? = when (schema) {
        is Map<*, *> -> schema.entries.filterNot { it.key in SchemaShapes.ANNOTATIONS }.associate { (keyword, value) ->
            keyword to when (keyword) {
                in VALUES -> value
                in NAMED_SCHEMAS -> (value as? Map<*, *>)?.mapValues { stripSchema(it.value) } ?: stripSchema(value)
                else -> stripSchema(value)
            }
        }

        is List<*> -> schema.map(::stripSchema)
        else -> schema
    }
}
