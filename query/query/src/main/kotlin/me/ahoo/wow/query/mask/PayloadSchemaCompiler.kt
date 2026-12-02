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

package me.ahoo.wow.query.mask

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.KeepMaskStrategy
import me.ahoo.wow.query.schema.ManifestSchemaReader
import me.ahoo.wow.query.schema.MaskStrategyResolver
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaException
import me.ahoo.wow.query.schema.QuerySchemaMerger
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.spi.read.PayloadSchemaReader

/**
 * The read side's compile of a payload's schema (#7725): the one function [PayloadMasks] compiles a state, an event's
 * body or a scheduled command by at its first read, and the node's start asks of each own state and event's body
 * through [PayloadSchemaReader] ([refusal]), found on the class path
 * (`META-INF/services/me.ahoo.wow.spi.read.PayloadSchemaReader`). What it refuses (a `@Sensitive` value below a key no
 * read walks, a reference no walk follows or that names no schema, a sensitive value under a name no query path takes,
 * a write-only property below a union, ...) fails the start, rather than the payload's first read.
 *
 * The start compiles with every custom mask strategy resolved ([ANY_STRATEGY]): the strategies are the application's,
 * registered where the host assembles its read side, which compiles the node's own payloads' masks with them at the
 * start too ([PayloadMasks.requireCompiled]).
 *
 * A refusal is the read side's own ([reasonOf]); any other failure of the compile is a defect, not the fragment's, and
 * fails as itself.
 */
@InternalWowApi
class PayloadSchemaCompiler : PayloadSchemaReader {
    @Suppress("TooGenericExceptionCaught") // Each failure is asked whether it is a refusal; any other is thrown again.
    override fun refusal(defs: Map<String, Any?>, context: String, schema: String): String? = try {
        compile(defs, context, schema, ANY_STRATEGY)
        null
    } catch (failure: RuntimeException) {
        reasonIn(failure)
    }

    internal companion object {
        /** Resolves every name, to the built-in mask: the start compiles a schema, and masks nothing. */
        private val ANY_STRATEGY = KeepMaskStrategy().let { strategy -> MaskStrategyResolver { strategy } }
        private const val REF = "\$ref"

        /**
         * The read side's reason when [failure] is its refusal of a schema, its message: a [QuerySchemaException] (the
         * reader's conflicts, a model's validation) or an [IllegalArgumentException] (a `require` of what it reads, an
         * `x-wow-index` that is no array). Null for any other failure, or one that says nothing: a defect, not the
         * schema's.
         */
        fun reasonOf(failure: RuntimeException): String? =
            failure.message?.takeIf { failure is QuerySchemaException || failure is IllegalArgumentException }

        /** The reason of [failure], the read side's refusal ([reasonOf]); a failure that is no refusal is thrown again. */
        fun reasonIn(failure: RuntimeException): String = reasonOf(failure) ?: throw failure

        /**
         * [failure] of the read side's compile of [what], said as the start says a refusal (`<what>: <reason>`); a
         * failure that is no refusal ([reasonOf]) fails as itself instead, [what] named and the failure kept as the
         * cause.
         */
        fun refusalOf(what: String, failure: RuntimeException): String = reasonOf(failure)
            ?.let { "$what: ${it.removeSuffix(".")}" }
            ?: throw IllegalStateException("The read side failed on $what: $failure", failure)

        /** The root every payload is compiled below, a snapshot's `state`. */
        val PAYLOAD = QueryField(SnapshotFields.STATE)

        /**
         * The model of the payload whose schema [ref] of [context] [defs] hold, declared as a snapshot's `state` is
         * ([me.ahoo.wow.query.schema.ManifestQuerySchemaSource]), whatever the payload, below `state`: what a masked
         * read answers of it and how. A mask names nothing: it reads no alias nor deprecation, which only a query
         * model's paths need. It throws what it refuses, naming the place below `state`, an event's body's too: the
         * snapshot model's payload root is not a name alone (a mask needs its declared domain there).
         */
        fun compile(
            defs: Map<String, Any?>,
            context: String,
            ref: String,
            strategies: MaskStrategyResolver,
        ): QueryModelSchema {
            val declaration = ManifestSchemaReader(defs, context, strategies, queryFacts = false)
                .declaration(mapOf(REF to ref), PAYLOAD)
            val logical = QuerySchemaMerger().merge(
                QuerySchemaDeclaration(mapOf(PAYLOAD to declaration)),
                emptyList(),
                extensionRoots = null,
            )
            return QueryModelSchema(QueryModel.SNAPSHOT, emptySet(), logical, emptyMap())
        }
    }
}
