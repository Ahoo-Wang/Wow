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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import java.lang.reflect.Array as JvmArray

/**
 * Single-leaf variant generator for [DeclaredTypeFidelity] (#10389): recurses into containers, maps (varying both
 * keys and values), references, arrays, and public Kotlin constructors so each variant changes one leaf at a time.
 */
internal object DeclaredTypeLeafVariants {
    private const val MAX_VARIANT_DEPTH = 2

    class Variant(val memberName: String?, val value: Any, val confirmed: Boolean)

    class ParamVariants(val variants: List<Variant>, val hadUnvaried: Boolean)

    @Suppress("ReturnCount")
    fun leafVariants(
        type: JavaType,
        current: Any?,
        depth: Int,
        prefix: String? = null,
        preferAlt: Boolean = false,
    ): ParamVariants {
        if (depth > MAX_VARIANT_DEPTH) return ParamVariants(emptyList(), hadUnvaried = true)
        val raw = type.rawClass
        DeclaredTypeVariants.distinctCleanScalar(raw, current, preferAlt)?.let { scalar ->
            return ParamVariants(
                listOf(Variant(prefix, scalar, confirmed = !StateSnapshotProbe.valuesEqual(scalar, current))),
                hadUnvaried = false,
            )
        }
        if (DeclaredTypeSamples.isContainerOrReference(raw)) {
            return containerLeafVariants(type, current, depth, prefix)
        }
        val ctor = publicKotlinCtor(raw)
        if (ctor != null) {
            return kotlinLeafVariants(type, ctor, current, depth, prefix)
        }
        val concrete = current?.javaClass
        if (concrete != null && concrete != raw) {
            return leafVariants(StateJson.mapper.constructType(concrete), current, depth + 1, prefix, preferAlt)
        }
        return ParamVariants(emptyList(), hadUnvaried = true)
    }

    private fun kotlinLeafVariants(
        type: JavaType,
        ctor: KFunction<Any>,
        current: Any?,
        depth: Int,
        prefix: String?,
    ): ParamVariants {
        val variants = mutableListOf<Variant>()
        var hadUnvaried = false
        for (param in ctor.parameters) {
            val part = kotlinParamLeafVariants(type, param, current, depth, prefix)
            variants += part.variants
            if (part.hadUnvaried) hadUnvaried = true
        }
        return ParamVariants(variants, hadUnvaried)
    }

    private fun kotlinParamLeafVariants(
        type: JavaType,
        param: KParameter,
        current: Any?,
        depth: Int,
        prefix: String?,
    ): ParamVariants {
        val name = param.name
        val paramType = StateSnapshotProbe.resolveKType(param.type, type.bindings)
        if (name == null || paramType == null) return ParamVariants(emptyList(), hadUnvaried = true)
        val propReader = DeclaredTypeSamples.propertyReader(type, name)
        val currentVal = if (current != null && propReader != null) attempt { propReader(current) } else null
        val childPrefix = if (prefix != null) "$prefix.$name" else name
        val sub = leafVariants(paramType, currentVal, depth + 1, childPrefix, preferAlt = propReader == null)
        var hadUnvaried = sub.hadUnvaried || sub.variants.isEmpty()
        val variants = mutableListOf<Variant>()
        for (sv in sub.variants) {
            val rebuilt = DeclaredTypeSamples.rebuildKotlinFrom(type, current, name, sv.value)
            val unchanged = rebuilt == null ||
                (propReader != null && StateSnapshotProbe.valuesEqual(attempt { propReader(rebuilt) }, currentVal))
            if (unchanged) {
                hadUnvaried = true
            } else {
                variants += Variant(sv.memberName ?: childPrefix, rebuilt, confirmed = propReader != null && sv.confirmed)
            }
        }
        return ParamVariants(variants, hadUnvaried)
    }

    @Suppress("ReturnCount")
    private fun containerLeafVariants(
        type: JavaType,
        current: Any?,
        depth: Int,
        prefix: String?,
    ): ParamVariants {
        if (Map::class.java.isAssignableFrom(type.rawClass) && current is Map<*, *> && current.isNotEmpty()) {
            return mapLeafVariants(type, current, depth, prefix)
        }
        val innerType = DeclaredTypeVariants.containerInnerType(type)
        val firstElement = firstElementOf(current)
        if (innerType != null && firstElement != null) {
            val sub = leafVariants(innerType, firstElement, depth + 1, prefix)
            val wrapped = sub.variants.mapNotNull { sv ->
                val container = DeclaredTypeVariants.wrapContainer(type, Sample(sv.value, trusted = true))?.value
                    ?: return@mapNotNull null
                Variant(sv.memberName, container, confirmed = sv.confirmed)
            }
            if (wrapped.isNotEmpty() || sub.hadUnvaried) {
                return ParamVariants(wrapped, sub.hadUnvaried || wrapped.size != sub.variants.size)
            }
        }
        val fallback = StateSnapshotProbe.distinctForJavaType(type, current, depth)
            ?.takeIf { !StateSnapshotProbe.valuesEqual(it, current) }
            ?: return ParamVariants(emptyList(), hadUnvaried = true)
        return ParamVariants(listOf(Variant(prefix, fallback, confirmed = true)), hadUnvaried = false)
    }

    private fun mapLeafVariants(
        type: JavaType,
        current: Map<*, *>,
        depth: Int,
        prefix: String?,
    ): ParamVariants {
        val entry = current.entries.first()
        val keyPrefix = if (prefix != null) "$prefix.key" else "key"
        val keyPart = mapSideVariants(type.keyType, entry.key, depth, keyPrefix) { altKey ->
            buildSingleEntryMap(type, altKey, entry.value)
        }
        val valPart = mapSideVariants(type.contentType, entry.value, depth, prefix) { altVal ->
            buildSingleEntryMap(type, entry.key, altVal)
        }
        return ParamVariants(keyPart.variants + valPart.variants, keyPart.hadUnvaried || valPart.hadUnvaried)
    }

    private fun mapSideVariants(
        sideType: JavaType?,
        currentSide: Any?,
        depth: Int,
        prefix: String?,
        wrap: (Any) -> Any?,
    ): ParamVariants {
        if (sideType == null || currentSide == null) return ParamVariants(emptyList(), hadUnvaried = true)
        val sub = leafVariants(sideType, currentSide, depth + 1, prefix)
        var hadUnvaried = sub.hadUnvaried || sub.variants.isEmpty()
        val variants = mutableListOf<Variant>()
        sub.variants.forEach { sideVariant ->
            val map = wrap(sideVariant.value)
            if (map == null) {
                hadUnvaried = true
            } else {
                variants += Variant(sideVariant.memberName ?: prefix, map, sideVariant.confirmed)
            }
        }
        return ParamVariants(variants, hadUnvaried)
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildSingleEntryMap(type: JavaType, key: Any?, value: Any?): Any? {
        val map = DeclaredTypeSamples.emptyContainer(type) as? MutableMap<Any?, Any?> ?: return null
        return ProbeContainers.tryMutate {
            map[key] = value
            map
        }
    }

    private fun firstElementOf(current: Any?): Any? = when {
        current == null -> null
        current is Optional<*> -> if (current.isPresent) current.get() else null
        current is AtomicReference<*> -> current.get()
        current is Iterable<*> -> current.firstOrNull()
        current is Map<*, *> -> current.entries.firstOrNull()?.value
        current.javaClass.isArray -> if (JvmArray.getLength(current) > 0) JvmArray.get(current, 0) else null
        else -> null
    }

    fun publicKotlinCtor(raw: Class<*>): KFunction<Any>? {
        if (!raw.isAnnotationPresent(Metadata::class.java) || UnheldStateMembers.isPlatform(raw)) return null
        return attempt { raw.kotlin.primaryConstructor }?.takeIf {
            it.visibility == KVisibility.PUBLIC && it.parameters.isNotEmpty()
        }
    }
}
