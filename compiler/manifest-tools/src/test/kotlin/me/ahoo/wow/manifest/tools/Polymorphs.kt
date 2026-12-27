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

import me.ahoo.wow.manifest.Manifest

/** Reading a polymorphic type's schema wherever it is: a definition, in a property that lists its subtypes, or nested. */
object Polymorphs {
    /** [schema], or the definition it refers to (following chained `$ref`s). */
    fun resolved(defs: Map<String, Any?>, schema: Map<*, *>, seen: Set<String> = emptySet()): Map<*, *> {
        val ref = schema["\$ref"] as? String ?: return schema
        if (ref in seen) return schema
        return resolved(defs, defs.getValue(Manifest.schemaKey(ref)) as Map<*, *>, seen + ref)
    }

    /** The schema of [holder]'s property [name], resolved; an array's or a map's is its items' or its values'. */
    fun property(defs: Map<String, Any?>, holder: Class<*>, name: String): Map<*, *> {
        val owner = resolved(defs, SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), holder))
        val schema = resolved(defs, (owner["properties"] as Map<*, *>)[name] as Map<*, *>)
        val element = schema["items"] ?: schema["additionalProperties"].takeIf { it is Map<*, *> }
        return element?.let { resolved(defs, it as Map<*, *>) } ?: schema
    }

    /** The alternatives of the polymorphic [schema], each resolved. */
    fun alternatives(defs: Map<String, Any?>, schema: Map<*, *>): List<Map<*, *>> =
        ((schema["anyOf"] ?: schema["allOf"]) as List<*>).map { resolved(defs, it as Map<*, *>) }

    /** The `const` [schema] gives its property [name], itself or in an `allOf` part. */
    fun constOf(schema: Map<*, *>, name: String): Any? =
        ((schema["properties"] as? Map<*, *>)?.get(name) as? Map<*, *>)?.get("const")
            ?: (schema["allOf"] as? List<*>).orEmpty().firstNotNullOfOrNull { constOf(it as Map<*, *>, name) }
}
