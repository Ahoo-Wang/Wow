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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.Manifest

/**
 * A nullable reference spelled as the Manifest spells one (Guide › The Manifest and Compatibility): `anyOf` of
 * `{"type": "null"}` and the reference to the type's own definition, the `null` first, and never a definition of a
 * nullable variant of a type, whose key would be outside the key grammar.
 *
 * The schema generator writes a nullable property of a type it defines in `$defs` as a reference to a definition of
 * the type's nullable variant, under a key of its own ([variantName]), when the type is referred to
 * more than once: that variant holds a nullable reference to the type's definition when the type is referred to
 * non-null too, and, when it is referred to only nullable, the type's whole schema made nullable (`null` among its
 * types, or an `anyOf` of `{"type": "null"}` and the schema), the type then having no definition of its own. Whether
 * a variant is written depends on how many nullable uses the generator counted, so the key a property refers to did
 * too.
 *
 * [respelled] replaces each reference to a variant by the nullable reference to the type's definition, the reference's
 * siblings kept, and each variant by the type's own definition: the variant's schema without its `null` when the type
 * had none. A nullable value the generator writes in place, a type it refers to once, it leaves as written. The
 * generator is not asked to write every nullable value in place instead (its `Option.INLINE_NULLABLE_SCHEMAS`): a type
 * referred to only nullable, several times, would then be copied into each use and have no key at all.
 */
internal object NullableReferences {
    private const val TYPE = "type"
    private const val ANY_OF = "anyOf"
    private const val NULL = "null"
    private const val REF = "\$ref"
    private val NULL_SCHEMA = mapOf(TYPE to NULL)

    /**
     * What the key of a nullable variant starts with ([variantName]): a `(`, which starts no key of the grammar, every
     * one of which starts with a binary name, so a variant is never taken for a type, a parameterized one whose last
     * argument is nullable (`a.Box(java.lang.String?)`) included, nor a type for a variant.
     */
    private const val VARIANT_MARK = "(nullable)"

    /** The key the generator is given for the nullable variant of the definition [definitionName]. */
    fun variantName(definitionName: String): String = VARIANT_MARK + definitionName

    /** Whether [key] is a nullable variant's ([variantName]). */
    private fun isVariant(key: String): Boolean = key.startsWith(VARIANT_MARK)

    /** The key of the type whose nullable variant's key is [variant]. */
    private fun typeOf(variant: String): String = variant.removePrefix(VARIANT_MARK)

    /** The [generated] definitions, keys and references spelled as [TypeArguments.restored] spells them, respelled. */
    fun respelled(generated: Map<String, Map<String, Any?>>): Map<String, Map<String, Any?>> {
        val variants = generated.filterKeys(::isVariant)
        if (variants.isEmpty()) return generated
        val owned = variants.mapNotNull { (variant, schema) ->
            val key = typeOf(variant)
            if (key in generated) null else key to nonNull(variant, schema)
        }.toMap()
        @Suppress("UNCHECKED_CAST")
        return (generated - variants.keys + owned)
            .mapValues { (_, schema) -> withoutVariants(schema) as Map<String, Any?> }
    }

    /** The schema of the type whose nullable variant [variant] is [schema]: the schema without its `null`. */
    private fun nonNull(variant: String, schema: Map<String, Any?>): Map<String, Any?> {
        val type = schema[TYPE]
        if (type is List<*> && NULL in type) {
            val types = type - NULL
            return schema + (TYPE to (types.singleOrNull() ?: types))
        }
        val alternatives = schema[ANY_OF] as? List<*>
        check(schema.size == 1 && alternatives?.size == 2 && alternatives[0] == NULL_SCHEMA) {
            "The schema generator wrote the nullable variant $variant in a shape this introspector does not know: " +
                "$schema"
        }
        @Suppress("UNCHECKED_CAST")
        return alternatives[1] as Map<String, Any?>
    }

    /** [node] with each reference to a variant replaced by the nullable reference to its type, in its place. */
    private fun withoutVariants(node: Any?): Any? = when (node) {
        is Map<*, *> -> {
            val variant = (node[REF] as? String)?.takeIf(Manifest::isSchemaRef)?.let(Manifest::schemaKey)
                ?.takeIf(::isVariant)
            node.entries.associate { (keyword, value) ->
                if (variant != null && keyword == REF) {
                    ANY_OF to Manifest.nullableSchema(Manifest.refSchema(typeOf(variant)))[ANY_OF]
                } else {
                    keyword.toString() to withoutVariants(value)
                }
            }
        }
        is List<*> -> node.map(::withoutVariants)
        else -> node
    }
}
