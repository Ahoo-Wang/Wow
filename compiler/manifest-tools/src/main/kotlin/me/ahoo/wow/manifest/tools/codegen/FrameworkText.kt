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

package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.ManifestCompatibility
import me.ahoo.wow.manifest.tools.compat.BaselineDifference
import me.ahoo.wow.manifest.tools.compat.BaselineDifferences
import me.ahoo.wow.manifest.tools.schema.SchemaWords

/**
 * The members the framework writes into every service's Manifest, and of them its own text, which a service's
 * baseline need not equal (#9029, the owner's decision B).
 *
 * The framework writes the top-level `errors` (its table of `wow.*` codes, in its order) and the `$defs` of its types,
 * keyed `wow.*` (its system commands, `wow.lifecycle.TransferOwner`, …). Of these, its TEXT is the description, retry and
 * retry-after of each `wow.*` error code, and the words of a `wow.*` schema anywhere within it ([TEXT_KEYWORDS]:
 * `title`, `description`, `examples`, `$comment`): a framework release that rewords one would otherwise leave every
 * service's baseline stale with nothing of its own changed. The text stays in the baseline file and is rewritten at the
 * service's next record; until then the baseline, and a client generated from it, keep the earlier text. The rest is
 * still judged: a framework code's status, its presence, the table's order, and every other keyword of a schema
 * (`readOnly`, `writeOnly`, `default`, `deprecated` among the annotations), which say how a value is read or written.
 *
 * The comparison of the Manifests ([ManifestCompatibility]) reads none of the schema words, nor an error's description
 * or retry advice, and it runs on the Manifests whole: the text is left out of the gate's equality alone. A service's
 * own schema override on a framework type writes into such a `$defs` entry too, and its words are told as these.
 */
internal object FrameworkText {
    /** The top-level error codes, the framework's table. */
    const val ERRORS: String = "errors"

    private const val DEFS = "\$defs"

    /** The roots of the paths ([BaselineDifferences]) of what the framework writes, its codes' table aside. */
    val ROOTS: List<String> = listOf("$ERRORS[${FrameworkCodes.PREFIX}", "$DEFS[${FrameworkCodes.PREFIX}")

    /** The members of an error code that are its text, beside its code and status. */
    private val ERROR_TEXT = setOf("description", "retry", "retryAfter")

    /** The words of a schema: what it is said to be, which no rule of its values and no reader of them reads. */
    private val TEXT_KEYWORDS = setOf(SchemaWords.TITLE, SchemaWords.DESCRIPTION, "examples", "\$comment")

    /** Whether [path] lies under a member the framework writes into every service's Manifest. */
    fun owns(path: String): Boolean = path == ERRORS || ROOTS.any { path.startsWith(it) }

    /** The report's section of the framework [text] that differs in [baseline] and that [update] rewrites. */
    fun report(text: List<BaselineDifference>, baseline: String, update: String): String =
        "Framework text: ${text.size} path(s) of $baseline differ in the framework's own text alone (the description, " +
            "retry and retry-after of its wow.* error codes, the words of its wow.* schemas), " +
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

    /** [schema] without its words, walked as every schema walk is ([me.ahoo.wow.manifest.SchemaWalk]). */
    private fun stripSchema(schema: Any?): Any? = when (schema) {
        is Map<*, *> -> schema.entries.filterNot { it.key in TEXT_KEYWORDS }.associate { (keyword, value) ->
            val name = keyword.toString()
            keyword to when {
                SensitiveSchemas.holdsValues(name) -> value
                name in SensitiveSchemas.NAMED && value is Map<*, *> -> value.mapValues { stripSchema(it.value) }
                else -> stripSchema(value)
            }
        }

        is List<*> -> schema.map(::stripSchema)
        else -> schema
    }
}
