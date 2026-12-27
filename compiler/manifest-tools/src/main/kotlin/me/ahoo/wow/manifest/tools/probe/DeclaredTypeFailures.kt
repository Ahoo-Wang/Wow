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
import me.ahoo.wow.manifest.tools.model.isValueClass
import tools.jackson.databind.DatabindException
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.jdk.MapDeserializer
import tools.jackson.databind.deser.std.ContainerDeserializerBase
import tools.jackson.databind.deser.std.DelegatingDeserializer
import tools.jackson.databind.deser.std.ReferenceTypeDeserializer
import tools.jackson.databind.deser.std.StdConvertingDeserializer
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.exc.ValueInstantiationException
import tools.jackson.databind.json.JsonMapper

/**
 * Failure classification decision table for [DeclaredTypeProbe] (#10389):
 * 1. Identify a failing sibling property from [DatabindException.getPath] so sibling failures warn instead of blaming
 *    the target property.
 * 2. Always refuse structural/missing-reader failures and Jackson default-reader shape mismatches (including a
 *    [StdConvertingDeserializer]'s built-in delegate rejecting the written JSON shape).
 * 3. Treat domain creator/constructor [ValueInstantiationException]s and custom deserializers/converters (unwrapping
 *    [TypeWrappedDeserializer] and platform [DelegatingDeserializer]s) as custom codecs eligible for synthetic retry.
 */
internal object DeclaredTypeFailures {
    fun isHardRefuse(failure: Throwable): Boolean =
        hasCause(failure) { it is NotImplementedError || it is InvalidDefinitionException }

    /** The outermost property name on the owner where [failure] occurred, skipping [DeclaredTypeProbe.UnionBox]. */
    fun failingTopProperty(failure: Throwable): String? {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 16) {
            if (current is DatabindException) {
                val prop = current.path
                    .filterNot {
                        it.from() is DeclaredTypeProbe.UnionBox<*> || it.from() == DeclaredTypeProbe.UnionBox::class.java
                    }
                    .firstNotNullOfOrNull { it.propertyName }
                if (prop != null) return prop
            }
            current = current.cause
            depth++
        }
        return null
    }

    @Suppress("LongParameterList", "ReturnCount")
    fun isCustomReader(
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
        propType: JavaType?,
        isAnyEntry: Boolean,
        failure: Throwable,
    ): Boolean {
        val targetType = propType ?: wireType
        if (hasCause(failure) { it is ValueInstantiationException }) return true
        if (isForeignShapeMismatch(failure, targetType)) return false
        if (targetType.rawClass.isValueClass() && !isPlainShapeMismatch(failure) && failure !is InvalidFormatException) {
            return true
        }
        if (isAnyEntry) return true
        val deserializer = resolveDeserializer(wireType, reader, propWireName) ?: return false
        return isCustomDeserializer(deserializer, targetType, reader, failure)
    }

    fun isMissingReaderFailure(
        failure: Throwable,
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
        isAnyEntry: Boolean,
    ): Boolean {
        if (failure is NotImplementedError || failure is InvalidDefinitionException) return true
        if (failure is InvalidFormatException || failure is ValueInstantiationException) return false
        if (failure !is MismatchedInputException || isAnyEntry) return false
        val deserializer = unwrap(resolveDeserializer(wireType, reader, propWireName))
        return deserializer == null || deserializer is AbstractDeserializer || deserializer is BeanDeserializerBase
    }

    /**
     * Whether [value] holds synthetic probe text visible to the codec that failed: for a standard [MapDeserializer]
     * whose custom reader is only on its values (`contentUsing`), ignores the synthetic map key `"__wow_probe__"`.
     */
    fun hasSyntheticTextForCodec(
        value: Any?,
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
        writing: Boolean,
    ): Boolean {
        if (!writing && value is Map<*, *> && propWireName != null) {
            val deserializer = resolveDeserializer(wireType, reader, propWireName)
            if (deserializer is MapDeserializer && isPlatformDeserializer(deserializer)) {
                return value.values.any { DeclaredTypeVariants.valueContainsSyntheticText(it) }
            }
        }
        return DeclaredTypeVariants.valueContainsSyntheticText(value)
    }

    private fun resolveDeserializer(
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
    ): ValueDeserializer<*>? {
        val root = unwrap(attempt { reader._deserializationContext().findContextualValueDeserializer(wireType, null) })
        if (propWireName == null) return root
        val bean = root as? BeanDeserializerBase ?: return null
        val prop = (bean.properties().asSequence() + bean.creatorProperties().asSequence())
            .firstOrNull { it.name == propWireName }
        return unwrap(prop?.valueDeserializer)
    }

    private fun unwrap(deserializer: ValueDeserializer<*>?): ValueDeserializer<*>? {
        var current = deserializer
        var depth = 0
        while (current != null && depth < 8) {
            current = if (current is DelegatingDeserializer && isPlatformDeserializer(current)) {
                current.delegatee
            } else {
                return current
            }
            depth++
        }
        return current
    }

    private fun isCustomDeserializer(
        deserializer: ValueDeserializer<*>?,
        type: JavaType,
        reader: JsonMapper,
        failure: Throwable,
    ): Boolean {
        val unwrapped = unwrap(deserializer)
        return when (unwrapped) {
            null, is AbstractDeserializer, is BeanDeserializerBase -> false
            is StdConvertingDeserializer<*> -> isCustomConverterFailure(unwrapped, type, reader, failure)
            is ContainerDeserializerBase<*> ->
                !isPlatformDeserializer(unwrapped) ||
                    isCustomDeserializer(unwrapped.contentDeserializer, type.contentType ?: type, reader, failure)
            is ReferenceTypeDeserializer<*> -> isCustomReferenceDeserializer(unwrapped, type, reader, failure)
            else -> !isPlatformDeserializer(unwrapped)
        }
    }

    private fun isCustomConverterFailure(
        converterDeser: StdConvertingDeserializer<*>,
        type: JavaType,
        reader: JsonMapper,
        failure: Throwable,
    ): Boolean {
        if (isPlainShapeMismatch(failure)) {
            val delegateCustom = isCustomDeserializer(converterDeser.delegatee, type, reader, failure)
            if (!delegateCustom) return false
        }
        return true
    }

    private fun isCustomReferenceDeserializer(
        deserializer: ReferenceTypeDeserializer<*>,
        type: JavaType,
        reader: JsonMapper,
        failure: Throwable,
    ): Boolean {
        if (!isPlatformDeserializer(deserializer)) return true
        val refType = type.referencedType ?: return false
        val inner = attempt { reader._deserializationContext().findContextualValueDeserializer(refType, null) }
        return isCustomDeserializer(inner, refType, reader, failure)
    }

    /** Plain Jackson shape mismatch (e.g. string where object expected), not a domain validation or format error. */
    private fun isPlainShapeMismatch(failure: Throwable): Boolean =
        failure is MismatchedInputException &&
            failure !is InvalidFormatException &&
            failure.cause == null

    /** A plain shape mismatch on a delegate/target type other than [targetType] (e.g. converter or ctxt.readValue). */
    private fun isForeignShapeMismatch(failure: Throwable, targetType: JavaType): Boolean =
        isPlainShapeMismatch(failure) &&
            (failure as MismatchedInputException).targetType?.let { it != targetType.rawClass } == true

    private fun isPlatformDeserializer(deserializer: ValueDeserializer<*>): Boolean {
        val name = deserializer.javaClass.name
        return name.startsWith("tools.jackson.") || name.startsWith("me.ahoo.wow.spi.json.")
    }

    private fun hasCause(failure: Throwable, match: (Throwable) -> Boolean): Boolean {
        var current: Throwable? = failure
        var depth = 0
        while (current != null && depth < 16) {
            if (match(current)) return true
            current = current.cause
            depth++
        }
        return false
    }
}
