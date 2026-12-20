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

import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas

/**
 * Pure naming, disambiguation, parameterized-key neutralization, and schema-tree `$ref` rewriting helpers for
 * [NeutralSchemaKeys].
 */
internal object NeutralSchemaRewriter {
    private const val REF = "\$ref"

    fun ownerPrefix(owners: Set<String>, fallback: String): String {
        if (owners.isEmpty()) return fallback
        if (owners.size == 1) return owners.single()
        val split = owners.map { it.split('.') }
        val common = split.reduce { acc, next -> acc.zip(next).takeWhile { it.first == it.second }.map { it.first } }
        return if (common.isNotEmpty()) common.joinToString(".") else owners.sorted().first().substringBefore('.')
    }

    fun disambiguatedCandidate(
        oldKey: String,
        base: String,
        specifics: Set<String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val simple = localName(oldKey, loadOrNull)
        val owner = base.substringBeforeLast('.')
        val uniqueRoot = specifics.singleOrNull()
        if (uniqueRoot != null && uniqueRoot != owner) {
            return "$uniqueRoot.$simple"
        }
        val nestedPart = oldKey.substringAfterLast('.')
        if ('$' in nestedPart) {
            val enclosing = nestedPart.substringBeforeLast('$').substringAfterLast('$')
            if (enclosing.isNotEmpty()) return "$owner.$enclosing.$simple"
        }
        return base
    }

    fun neutralizeParameterized(
        oldKey: String,
        owners: Set<String>,
        fallbackOwner: String,
        canonical: Map<String, String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val open = oldKey.indexOf('(')
        val rawClass = oldKey.substring(0, open)
        val argsText = oldKey.substring(open + 1, oldKey.length - 1)
        val base = canonical[rawClass] ?: "${ownerPrefix(owners, fallbackOwner)}.${localName(rawClass, loadOrNull)}"
        val args = splitTypeArguments(argsText).map { arg ->
            neutralizeTypeArgument(arg, owners, fallbackOwner, canonical, loadOrNull)
        }
        return "$base(${args.joinToString(",")})"
    }

    private fun neutralizeTypeArgument(
        arg: String,
        owners: Set<String>,
        fallbackOwner: String,
        canonical: Map<String, String>,
        loadOrNull: (String) -> Class<*>?,
    ): String {
        val nullable = arg.endsWith('?')
        val bare = if (nullable) arg.dropLast(1) else arg
        val neutral = when {
            '(' in bare -> neutralizeParameterized(bare, owners, fallbackOwner, canonical, loadOrNull)
            bare in canonical -> canonical.getValue(bare)
            bare in NeutralSchemaKeys.SYSTEM_BY_CLASS -> NeutralSchemaKeys.SYSTEM_BY_CLASS.getValue(bare)
            else -> localName(bare, loadOrNull)
        }
        return if (nullable) "$neutral?" else neutral
    }

    private fun splitTypeArguments(argsText: String): List<String> {
        val result = mutableListOf<String>()
        var depth = 0
        var start = 0
        argsText.forEachIndexed { index, ch ->
            when (ch) {
                '(' -> depth++
                ')' -> depth--
                ',' -> if (depth == 0) {
                    result += argsText.substring(start, index).trim()
                    start = index + 1
                }
            }
        }
        if (start < argsText.length) {
            result += argsText.substring(start).trim()
        }
        return result
    }

    fun localName(binary: String, loadOrNull: (String) -> Class<*>?): String {
        val annotated = loadOrNull(binary)?.getAnnotation(Name::class.java)?.value?.trim()?.takeIf { it.isNotEmpty() }
        return annotated ?: binary.substringAfterLast('.').substringAfterLast('$')
    }

    fun free(candidate: String, used: MutableSet<String>): String {
        if (used.add(candidate)) return candidate
        val open = candidate.indexOf('(')
        val prefix = if (open >= 0) candidate.substring(0, open) else candidate
        val tail = if (open >= 0) candidate.substring(open) else ""
        var suffix = 2
        while (!used.add("${prefix}_$suffix$tail")) {
            suffix++
        }
        return "${prefix}_$suffix$tail"
    }

    fun rewriteRefs(refs: List<String>?, keyMap: Map<String, String>): List<String>? = refs?.map { ref ->
        if (Manifest.isSchemaRef(ref)) {
            val oldKey = Manifest.schemaKey(ref)
            Manifest.schemaRef(keyMap[oldKey] ?: oldKey)
        } else {
            ref
        }
    }

    fun rewriteNode(node: Any?, keyMap: Map<String, String>): Any? = when (node) {
        is Map<*, *> -> rewriteMap(node, keyMap)
        is List<*> -> node.map { rewriteNode(it, keyMap) }
        else -> node
    }

    private fun rewriteMap(node: Map<*, *>, keyMap: Map<String, String>): Map<String, Any?> =
        LinkedHashMap<String, Any?>().also { out ->
            node.forEach { (rawKey, value) ->
                val keyword = rawKey.toString()
                out[keyword] = when {
                    keyword == REF && value is String && Manifest.isSchemaRef(value) -> {
                        val oldKey = Manifest.schemaKey(value)
                        Manifest.schemaRef(keyMap[oldKey] ?: oldKey)
                    }
                    SensitiveSchemas.holdsValues(keyword) -> value
                    keyword in SensitiveSchemas.NAMED && value is Map<*, *> ->
                        LinkedHashMap<String, Any?>().also { named ->
                            value.forEach { (member, schema) -> named[member.toString()] = rewriteNode(schema, keyMap) }
                        }
                    else -> rewriteNode(value, keyMap)
                }
            }
        }
}
