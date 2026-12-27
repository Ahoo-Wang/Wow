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
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeCollector.Target
import tools.jackson.core.JacksonException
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
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper

/**
 * Failure classification decision table for [DeclaredTypeProbe] (#10389), in the order its `handleFailure` applies it.
 * The first rule that names an outcome decides:
 * 1. A [StackOverflowError] is refused.
 * 2. [isHardRefuse]: a [NotImplementedError] or [InvalidDefinitionException] anywhere in the causes is refused, even
 *    when a sibling property raised it.
 * 3. For a declared property or any-setter entry, the failing property is the first name in [JacksonException.getPath]
 *    ([failingTopProperty]; parser failures such as a refused number coercion carry a path too):
 *    - another property: warned, as a sibling failure says nothing about the target;
 *    - none ([isPathlessOwnerFailure]: malformed JSON, or the owner's own creator): a declared property whose value
 *      holds synthetic text is retried with domain-shaped text first, and a retry that passes or is refused decides.
 *      Otherwise it is warned when the owner holds synthetic text (or this already is a retry), else the next rules
 *      apply;
 *    - the target: the next rules apply.
 * 4. [isMissingReaderFailure], reading only and not for an any-setter entry: a [MismatchedInputException] other than an
 *    [InvalidFormatException] is refused when both the target's `instanceType` and its `wireType` (for a property, its
 *    reader on the owner) resolve to no reader or to Jackson's own bean or abstract one.
 * 5. A synthetic rejection is retried with domain-shaped text (any-setter entries and retries are not), and a retry
 *    that passes or is refused decides; otherwise it is warned. It needs both:
 *    - synthetic text the failed codec saw ([hasSyntheticTextForCodec]), which a retry always counts as: reading a map
 *      with Jackson's own [MapDeserializer], the entry keys count only when a custom key reader failed on the key;
 *    - a failed write, or a custom reader ([isCustomReader]), checked in this order: a [ValueInstantiationException] is
 *      custom; a plain shape mismatch on a foreign type is not, unless a union's own custom reader reported it on the
 *      union; a validating value class, an any-setter entry, a key reader that failed on the key, and a content reader
 *      are; else what `instanceType` or `wireType` resolves to must be custom, looking into containers and references.
 *      A [StdConvertingDeserializer] is custom unless its built-in delegate rejected the written JSON shape.
 * 6. Anything else is refused for a trusted sample and warned for an untrusted one.
 *
 * A map key failure ends its path at the map property (`[rates]`), while Jackson adds the entry key around a value
 * failure (`[rates, key, ...]`), which is how rule 5 tells them apart.
 */
internal object DeclaredTypeFailures {
    fun isHardRefuse(failure: Throwable): Boolean =
        hasCause(failure) { it is NotImplementedError || it is InvalidDefinitionException }

    /** The outermost property name on the owner where [failure] occurred, skipping [DeclaredTypeProbe.UnionBox]. */
    private fun failingTopProperty(failure: Throwable): String? =
        ownerPaths(failure).firstNotNullOfOrNull { path -> path.firstNotNullOfOrNull { it.propertyName } }

    /**
     * Why [failure] says nothing about the target property ([targetNames]) of [owner]: a sibling failed, or no property
     * is named and synthetic text may be to blame. A failure while [retrying] with a guessed text never decides either.
     */
    fun ownerFailureReason(failure: Throwable, targetNames: Set<String>, owner: Any, retrying: Boolean): String? {
        val failingProp = failingTopProperty(failure)
        if (failingProp != null) {
            if (failingProp in targetNames) return null
            return "a sibling property ($failingProp) failed during owner round trip " +
                "(${UnprobedClasses.summary(failure)})"
        }
        val undecided = isPathlessOwnerFailure(failure) &&
            (retrying || DeclaredTypeVariants.valueContainsSyntheticText(owner))
        if (!undecided) return null
        return "owner round trip failed without a target property path (${UnprobedClasses.summary(failure)})"
    }

    @Suppress("LongParameterList", "ReturnCount")
    fun isCustomReader(
        target: Target.Type,
        reader: JsonMapper,
        propWireName: String?,
        propType: JavaType?,
        propMember: AnnotatedMember?,
        isAnyEntry: Boolean,
        failure: Throwable,
    ): Boolean {
        val targetType = propType ?: target.instanceType
        if (hasCause(failure) { it is ValueInstantiationException }) return true
        if (isForeignShapeMismatch(failure, targetType)) {
            return propType == null && isUnionReaderMismatch(failure, target.wireType, reader)
        }
        if (targetType.rawClass.isValueClass() && !isPlainShapeMismatch(failure) && failure !is InvalidFormatException) {
            return true
        }
        if (isAnyEntry) return true
        if (hasCustomKeyReader(reader, propMember) && !isMapValueFailure(failure, propWireName)) return true
        if (hasCustomContentReader(reader, propMember)) return true
        return readTypes(target).any { type ->
            isCustomDeserializer(resolveDeserializer(type, reader, propWireName), propType ?: type, reader, failure)
        }
    }

    fun isMissingReaderFailure(
        failure: Throwable,
        target: Target.Type,
        reader: JsonMapper,
        propWireName: String?,
        isAnyEntry: Boolean,
    ): Boolean {
        if (failure is NotImplementedError || failure is InvalidDefinitionException) return true
        if (failure is InvalidFormatException || failure is ValueInstantiationException) return false
        if (failure !is MismatchedInputException || isAnyEntry) return false
        return readTypes(target).all { type ->
            val deserializer = resolveDeserializer(type, reader, propWireName)
            deserializer == null || deserializer is AbstractDeserializer || deserializer is BeanDeserializerBase
        }
    }

    /**
     * The types whose reader may have read [target]: a union's own reader reads a leaf that resets it with
     * `@JsonDeserialize(using = ValueDeserializer.None::class)`, while a type id hands over to the leaf's reader.
     */
    private fun readTypes(target: Target.Type): List<JavaType> = listOf(target.instanceType, target.wireType).distinct()

    /**
     * Whether [value] holds synthetic probe text visible to the codec that failed: for a standard [MapDeserializer],
     * ignores the synthetic map key `"__wow_probe__"` unless a custom key reader may have rejected it.
     */
    @Suppress("LongParameterList")
    fun hasSyntheticTextForCodec(
        value: Any?,
        instanceType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
        propMember: AnnotatedMember?,
        writing: Boolean,
        failure: Throwable,
    ): Boolean {
        val mapRead = !writing && value is Map<*, *> && propWireName != null
        if (mapRead && (!hasCustomKeyReader(reader, propMember) || isMapValueFailure(failure, propWireName))) {
            val deserializer = resolveDeserializer(instanceType, reader, propWireName)
            if (deserializer is MapDeserializer && isPlatformDeserializer(deserializer)) {
                return value.values.any { DeclaredTypeVariants.valueContainsSyntheticText(it) }
            }
        }
        return DeclaredTypeVariants.valueContainsSyntheticText(value)
    }

    private fun hasCustomKeyReader(reader: JsonMapper, propMember: AnnotatedMember?): Boolean {
        if (propMember == null) return false
        val config = reader.deserializationConfig()
        return attempt { config.annotationIntrospector.findKeyDeserializer(config, propMember) } != null
    }

    private fun hasCustomContentReader(reader: JsonMapper, propMember: AnnotatedMember?): Boolean {
        if (propMember == null) return false
        val config = reader.deserializationConfig()
        val intro = config.annotationIntrospector
        return attempt {
            intro.findContentDeserializer(config, propMember) != null ||
                intro.findDeserializationContentConverter(config, propMember) != null
        } == true
    }

    private fun resolveDeserializer(
        instanceType: JavaType,
        reader: JsonMapper,
        propWireName: String?,
    ): ValueDeserializer<*>? {
        val root = unwrap(
            attempt { reader._deserializationContext().findContextualValueDeserializer(instanceType, null) },
        )
        if (propWireName == null) return root
        val bean = root as? BeanDeserializerBase ?: return null
        val prop = (bean.properties().asSequence() + bean.creatorProperties().asSequence())
            .firstOrNull { it.name == propWireName }
        return unwrap(prop?.valueDeserializer)
    }

    private fun unwrap(deserializer: ValueDeserializer<*>?): ValueDeserializer<*>? =
        generateSequence(deserializer) { cur ->
            (cur as? DelegatingDeserializer)?.takeIf(::isPlatformDeserializer)?.delegatee
        }.take(8).lastOrNull()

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

    /** Whether a union's own custom reader rejected the value: it reports the mismatch on the union, not the leaf. */
    private fun isUnionReaderMismatch(failure: Throwable, wireType: JavaType, reader: JsonMapper): Boolean =
        failure is MismatchedInputException &&
            failure.targetType == wireType.rawClass &&
            isCustomDeserializer(resolveDeserializer(wireType, reader, null), wireType, reader, failure)

    /** A plain shape mismatch on a type other than [targetType] or its element/key/referenced types. */
    private fun isForeignShapeMismatch(failure: Throwable, targetType: JavaType): Boolean {
        if (!isPlainShapeMismatch(failure)) return false
        val failedType = (failure as MismatchedInputException).targetType ?: return false
        val ownTypes = listOfNotNull(
            targetType.rawClass,
            targetType.contentType?.rawClass,
            targetType.keyType?.rawClass,
            targetType.referencedType?.rawClass,
        )
        return ownTypes.none { it == failedType || it.isAssignableFrom(failedType) }
    }

    private fun isPlatformDeserializer(deserializer: ValueDeserializer<*>): Boolean {
        val name = deserializer.javaClass.name
        return name.startsWith("tools.jackson.") || name.startsWith("me.ahoo.wow.spi.json.")
    }

    /** Whether [failure] is on an entry's value of the map property [propWireName], not on its key (see rule 5). */
    private fun isMapValueFailure(failure: Throwable, propWireName: String?): Boolean {
        val path = ownerPaths(failure).firstOrNull { it.isNotEmpty() } ?: return false
        return path.size >= 2 && path.first().propertyName == propWireName
    }

    /** Each [JacksonException] path in [failure]'s causes, outermost first, without [DeclaredTypeProbe.UnionBox]. */
    private fun ownerPaths(failure: Throwable): Sequence<List<JacksonException.Reference>> =
        causes(failure).filterIsInstance<JacksonException>().map { ex ->
            ex.path.filterNot {
                it.from() is DeclaredTypeProbe.UnionBox<*> || it.from() == DeclaredTypeProbe.UnionBox::class.java
            }
        }

    private fun hasCause(failure: Throwable, match: (Throwable) -> Boolean): Boolean =
        causes(failure).any(match)

    private fun causes(failure: Throwable): Sequence<Throwable> =
        generateSequence(failure) { it.cause }.take(16)

    /** True when [failure] is a pathless [JacksonException] or creator error whose source may be a sibling member. */
    fun isPathlessOwnerFailure(failure: Throwable): Boolean =
        failingTopProperty(failure) == null && hasCause(failure) { it is JacksonException }
}
