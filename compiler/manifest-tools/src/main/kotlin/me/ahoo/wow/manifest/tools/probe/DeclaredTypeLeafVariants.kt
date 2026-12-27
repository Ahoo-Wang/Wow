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
 * Single-leaf variant generator for [DeclaredTypeFidelity] (#10389): recurses into containers, references, arrays,
 * and public Kotlin constructors so each variant changes exactly one leaf value at a time.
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
        val innerType = containerInnerType(type)
        val firstElement = firstElementOf(current)
        if (innerType != null && firstElement != null) {
            val sub = leafVariants(innerType, firstElement, depth + 1, prefix)
            val wrapped = sub.variants.mapNotNull { sv ->
                val container = wrapVariantContainer(type, current, sv.value) ?: return@mapNotNull null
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

    private fun containerInnerType(type: JavaType): JavaType? {
        val raw = type.rawClass
        return when {
            raw == Optional::class.java || raw == AtomicReference::class.java -> type.referencedType
            raw.isArray || Map::class.java.isAssignableFrom(raw) -> type.contentType
            Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java ->
                type.contentType ?: type.findTypeParameters(Iterable::class.java).firstOrNull()
            else -> null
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

    @Suppress("UNCHECKED_CAST")
    private fun wrapVariantContainer(containerType: JavaType, current: Any?, element: Any): Any? {
        if (Map::class.java.isAssignableFrom(containerType.rawClass) && current is Map<*, *> && current.isNotEmpty()) {
            val map = DeclaredTypeSamples.emptyContainer(containerType) as? MutableMap<Any?, Any?> ?: return null
            val key = current.entries.first().key
            return attempt { map[key] = element }?.let { map }
        }
        return DeclaredTypeVariants.wrapContainer(containerType, Sample(element, trusted = true))?.value
    }

    fun publicKotlinCtor(raw: Class<*>): KFunction<Any>? {
        if (!raw.isAnnotationPresent(Metadata::class.java) || UnheldStateMembers.isPlatform(raw)) return null
        return attempt { raw.kotlin.primaryConstructor }?.takeIf {
            it.visibility == KVisibility.PUBLIC && it.parameters.isNotEmpty()
        }
    }
}
