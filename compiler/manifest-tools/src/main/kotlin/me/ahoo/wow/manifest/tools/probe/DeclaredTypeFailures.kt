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
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.AbstractDeserializer
import tools.jackson.databind.deser.bean.BeanDeserializerBase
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
 * Classifies round-trip probe failures for [DeclaredTypeProbe] (#10389): distinguishes structural/missing-reader
 * failures and built-in Jackson reader errors (always refused) from custom codec rejections of synthetic probe text.
 */
internal object DeclaredTypeFailures {
    fun isHardRefuse(failure: Throwable): Boolean =
        hasCause(failure) { it is NotImplementedError || it is InvalidDefinitionException }

    fun isCustomReader(
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
        propType: JavaType?,
        isAnyEntry: Boolean,
        failure: Throwable,
    ): Boolean {
        if (isAnyEntry) return true
        val deserializer = resolveDeserializer(wireType, reader, propWireName) ?: return false
        return isCustomDeserializer(deserializer, propType ?: wireType, reader, failure)
    }

    fun isMissingReaderFailure(
        failure: Throwable,
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
    ): Boolean {
        if (failure is NotImplementedError || failure is InvalidDefinitionException) return true
        if (failure is InvalidFormatException || failure is ValueInstantiationException) return false
        if (failure !is MismatchedInputException) return false
        val deserializer = resolveDeserializer(wireType, reader, propWireName)
        return deserializer == null || deserializer is AbstractDeserializer || deserializer is BeanDeserializerBase
    }

    private fun resolveDeserializer(
        wireType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
    ): ValueDeserializer<*>? {
        val root = attempt { reader._deserializationContext().findRootValueDeserializer(wireType) }
        if (propWireName == null) return root
        val prop = (root as? BeanDeserializerBase)?.properties()?.asSequence()
            ?.firstOrNull { it.name == propWireName }
        return prop?.valueDeserializer
    }

    private fun isCustomDeserializer(
        deserializer: ValueDeserializer<*>?,
        type: JavaType,
        reader: JsonMapper,
        failure: Throwable,
    ): Boolean = when (deserializer) {
        null, is AbstractDeserializer -> false
        is StdConvertingDeserializer<*> -> true
        is DelegatingDeserializer ->
            !isPlatformDeserializer(deserializer) ||
                isCustomDeserializer(deserializer.delegatee, type, reader, failure)
        is ContainerDeserializerBase<*> ->
            !isPlatformDeserializer(deserializer) ||
                isCustomDeserializer(deserializer.contentDeserializer, type.contentType ?: type, reader, failure)
        is ReferenceTypeDeserializer<*> -> isCustomReferenceDeserializer(deserializer, type, reader, failure)
        is BeanDeserializerBase ->
            attempt { deserializer.valueInstantiator?.canCreateFromString() } == true &&
                hasCause(failure) { it is ValueInstantiationException }
        else -> !isPlatformDeserializer(deserializer)
    }

    private fun isCustomReferenceDeserializer(
        deserializer: ReferenceTypeDeserializer<*>,
        type: JavaType,
        reader: JsonMapper,
        failure: Throwable,
    ): Boolean {
        if (!isPlatformDeserializer(deserializer)) return true
        val refType = type.referencedType ?: return false
        val inner = attempt { reader._deserializationContext().findRootValueDeserializer(refType) }
        return isCustomDeserializer(inner, refType, reader, failure)
    }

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
