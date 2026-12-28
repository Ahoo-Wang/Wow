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

import com.fasterxml.jackson.annotation.JsonCreator
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.KeyDeserializer
import tools.jackson.databind.PropertyMetadata
import tools.jackson.databind.PropertyName
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.deser.ContextualKeyDeserializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper
import java.io.StringWriter
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * Verifies that a readable map key declaring `@JsonKey` round-trips consistently through Jackson's key serializer and
 * key deserializer (#11159).
 *
 * Jackson serializes a `@JsonKey` map key via its `@JsonKey` member, but deserializes it via `@JsonDeserialize(keyUsing)`
 * or a single-String creator / primary constructor. When the two disagree (for example a transforming `@JsonKey`
 * function paired with an implicit single-String primary constructor, or a throwing / mismatched creator), the key
 * silently corrupts or fails on read/replay.
 *
 * A normalizing `@JsonCreator` beside a public constructor that still admits non-canonical values is refused on
 * purpose, because instances constructed via that constructor replay with a different value; normalize or validate in
 * the constructor (or make the constructor private behind the normalizing `@JsonCreator` factory). Because probing
 * relies on synthetic text samples, a transform triggered only by one application-specific text (for example
 * `removePrefix("cust-")`) is not detected.
 */
@Suppress("TooManyFunctions")
internal object JsonKeyProbe {
    private sealed interface KeyCodec<out T> {
        data object None : KeyCodec<Nothing>
        data class Resolved<T>(val codec: T) : KeyCodec<T>
        data class Unresolved(val reason: String) : KeyCodec<Nothing>
    }

    private class Context(
        val wireKeyType: JavaType,
        val reader: JsonMapper,
        val propKeySer: ValueSerializer<*>?,
        val propKeyDeser: KeyDeserializer?,
        val keyPath: String,
        val warn: (String) -> Unit,
    )

    private sealed interface SampleVerdict {
        data object Passed : SampleVerdict
        data class Refused(val message: String) : SampleVerdict
        data class SyntheticRejected(val reason: String) : SampleVerdict
        data class WriteFailed(val reason: String, val trusted: Boolean) : SampleVerdict
    }

    /**
     * Returns a refusal message when [map]'s key declares `@JsonKey` and its key writer and reader disagree at [path],
     * or `null` when it has no `@JsonKey`, is read by a whole-map custom reader, or round-trips. Reports via [warn]
     * when a `@JsonKey` type cannot be sampled, cannot contextualize a property key codec, or an explicit key reader
     * rejects every synthetic probe text.
     */
    @Suppress("ReturnCount")
    fun mismatch(
        map: Node.Map,
        property: Node.Property?,
        reader: JsonMapper,
        path: String,
        warn: (String) -> Unit,
    ): String? {
        val keyType = map.key.type
        val rawKey = keyType.rawClass
        if (!hasJsonKey(rawKey)) return null
        val isDirectMap = property?.node === map
        if (hasCustomMapReader(reader, map.type, property, isDirectMap)) return null
        val directProperty = property.takeIf { isDirectMap }
        val keyPath = "$path{key} (${rawKey.name})"
        val propSer = when (val resolved = directProperty?.let { propertyKeySerializerOf(map.type, it) }) {
            is KeyCodec.Unresolved -> {
                warn(warning(rawKey.name, resolved.reason))
                return null
            }
            is KeyCodec.Resolved -> resolved.codec
            else -> null
        }
        val propDeser = when (val resolved = directProperty?.let { propertyKeyDeserializerOf(reader, map.type, it) }) {
            is KeyCodec.Unresolved -> {
                warn(warning(rawKey.name, resolved.reason))
                return null
            }
            is KeyCodec.Resolved -> resolved.codec
            else -> null
        }
        val ctx = Context(keyType, reader, propSer, propDeser, keyPath, warn)
        if (rawKey.isEnum) return probeEnum(rawKey, ctx)
        if (rawKey.isInterface || Modifier.isAbstract(rawKey.modifiers)) return probeAbstract(keyType, ctx)
        return probeConcrete(keyType, ctx)
    }

    private fun hasJsonKey(rawKey: Class<*>): Boolean =
        ValueMember.jsonKeyOf(rawKey) != null ||
            attempt { DescribedClass(rawKey, StateJson.mapper).writing.findJsonKeyAccessor() } != null

    /**
     * Whether [mapType] itself or [property] replaces deserialization of this map: class-level `using`/`converter` on
     * [mapType], property-level `using`/`converter`, or `contentUsing`/`contentConverter` on an enclosing container
     * holding the map (not on the map itself, where `contentUsing` only customizes map values).
     */
    private fun hasCustomMapReader(
        reader: JsonMapper,
        mapType: JavaType,
        property: Node.Property?,
        isDirectMap: Boolean,
    ): Boolean {
        val deserConfig = reader.deserializationConfig()
        val introspector = reader._deserializationContext().annotationIntrospector
        val classReader = attempt {
            val annotated = deserConfig.classIntrospectorInstance().introspectClassAnnotations(mapType)
            introspector.findDeserializer(deserConfig, annotated) != null ||
                introspector.findDeserializationConverter(deserConfig, annotated) != null
        } == true
        if (classReader) return true
        return property?.members.orEmpty().any { member ->
            attempt {
                introspector.findDeserializer(deserConfig, member) != null ||
                    introspector.findDeserializationConverter(deserConfig, member) != null ||
                    !isDirectMap && (
                        introspector.findContentDeserializer(deserConfig, member) != null ||
                            introspector.findDeserializationContentConverter(deserConfig, member) != null
                        )
            } == true
        }
    }

    private fun propertyKeySerializerOf(mapType: JavaType, property: Node.Property): KeyCodec<ValueSerializer<*>> {
        val ctxt = StateJson.mapper._serializationContext()
        val config = ctxt.config
        val introspector = ctxt.annotationIntrospector
        val members = (property.members + listOfNotNull(property.accessor)).distinct()
        val hit = members.firstNotNullOfOrNull { member ->
            attempt { introspector.findKeySerializer(config, member) }?.let { member to it }
        } ?: return KeyCodec.None
        val beanProp = MergedBeanProperty(PropertyName.construct(property.name), mapType, hit.first, members)
        return UnprobedClasses.runProbe(StateJson.mapper::clearCaches) {
            val ser = ctxt.serializerInstance(hit.first, hit.second)
            ctxt.handleSecondaryContextualization(ser, beanProp)
        }.fold(
            onSuccess = { ser ->
                if (ser != null) KeyCodec.Resolved(ser) else KeyCodec.Unresolved("key serializer could not be built")
            },
            onFailure = { err ->
                KeyCodec.Unresolved(
                    "property key serializer could not be contextualized (${UnprobedClasses.summary(err)})"
                )
            },
        )
    }

    private fun propertyKeyDeserializerOf(
        reader: JsonMapper,
        mapType: JavaType,
        property: Node.Property,
    ): KeyCodec<KeyDeserializer> {
        val ctxt = reader._deserializationContext()
        val config = ctxt.config
        val introspector = ctxt.annotationIntrospector
        val members = (property.members + listOfNotNull(property.accessor)).distinct()
        val hit = members.firstNotNullOfOrNull { member ->
            attempt { introspector.findKeyDeserializer(config, member) }?.let { member to it }
        } ?: return KeyCodec.None
        val beanProp = MergedBeanProperty(PropertyName.construct(property.name), mapType, hit.first, members)
        return UnprobedClasses.runProbe(reader::clearCaches) {
            val deser = ctxt.keyDeserializerInstance(hit.first, hit.second)
            if (deser is ContextualKeyDeserializer) deser.createContextual(ctxt, beanProp) else deser
        }.fold(
            onSuccess = { deser ->
                if (deser != null) {
                    KeyCodec.Resolved(deser)
                } else {
                    KeyCodec.Unresolved("key deserializer could not be built")
                }
            },
            onFailure = { err ->
                KeyCodec.Unresolved(
                    "property key deserializer could not be contextualized (${UnprobedClasses.summary(err)})"
                )
            },
        )
    }

    private class MergedBeanProperty(
        name: PropertyName,
        type: JavaType,
        primary: AnnotatedMember,
        private val allMembers: List<AnnotatedMember>,
    ) : BeanProperty.Std(name, type, null, primary, PropertyMetadata.STD_OPTIONAL) {
        override fun <A : Annotation> getAnnotation(acls: Class<A>): A? =
            super.getAnnotation(acls) ?: allMembers.firstNotNullOfOrNull { it.getAnnotation(acls) }
    }

    private fun probeAbstract(keyType: JavaType, ctx: Context): String? {
        val leaves = DeclaredTypeVariants.allSamples(keyType)
        for (named in leaves) {
            val leafName = named.instanceType.rawClass.name
            if (named.sample == null) {
                ctx.warn(warning(leafName, named.unbuiltReason ?: UnprobedClasses.unbuiltReason(named.instanceType)))
                continue
            }
            probeConcrete(named.instanceType, ctx, fallback = named.sample)?.let { return it }
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun probeEnum(rawKey: Class<*>, ctx: Context): String? {
        val constants = rawKey.enumConstants.orEmpty()
        for (constant in constants) {
            val name = (constant as Enum<*>).name
            val written = writeKey(constant, ctx.wireKeyType, ctx.propKeySer).getOrElse { error ->
                return "${ctx.keyPath}: @JsonKey map key failed to serialize (${UnprobedClasses.summary(error)})"
            }
            val readBack = readKey(written, ctx.wireKeyType, ctx.reader, ctx.propKeyDeser).getOrElse { error ->
                return "${ctx.keyPath}: @JsonKey map key written as '$written' cannot be read back " +
                    "(${UnprobedClasses.summary(error)})"
            }
            if (readBack !== constant) {
                val got = (readBack as? Enum<*>)?.name ?: readBack?.javaClass?.name ?: "null"
                return "${ctx.keyPath}: @JsonKey map key written as '$written' reads back as $got instead of $name"
            }
        }
        return null
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun probeConcrete(
        instanceType: JavaType,
        ctx: Context,
        fallback: Sample? = null,
    ): String? {
        val battery = JsonKeySamples.sampleBattery(instanceType, fallback)
        if (battery.samples.isEmpty()) {
            ctx.warn(warning(instanceType.rawClass.name, UnprobedClasses.unbuiltReason(instanceType)))
            return null
        }
        val explicitReader = hasExplicitKeyReader(ctx.wireKeyType, ctx.reader, ctx.propKeyDeser)
        var passed = 0
        var wroteAny = false
        var lastRejection: String? = null
        var trustedWriteFailure: String? = null
        var untrustedWriteFailure: String? = null
        for (sample in battery.samples) {
            when (val verdict = probeOneSample(sample, instanceType, explicitReader, ctx)) {
                is SampleVerdict.Passed -> {
                    passed++
                    wroteAny = true
                }
                is SampleVerdict.Refused -> return verdict.message
                is SampleVerdict.SyntheticRejected -> {
                    wroteAny = true
                    lastRejection = verdict.reason
                }
                is SampleVerdict.WriteFailed -> {
                    if (verdict.trusted) trustedWriteFailure = verdict.reason else untrustedWriteFailure = verdict.reason
                }
            }
        }
        if (passed > 0) {
            if (battery.partialTextFallback) {
                ctx.warn(
                    warning(
                        instanceType.rawClass.name,
                        "only a single fallback sample could be built; text-dependent @JsonKey transforms were not " +
                            "fully probed",
                    ),
                )
            }
            return null
        }
        if (!wroteAny && trustedWriteFailure != null) {
            return "${ctx.keyPath}: $trustedWriteFailure"
        }
        (lastRejection ?: untrustedWriteFailure)?.let {
            ctx.warn(warning(instanceType.rawClass.name, it))
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun hasExplicitKeyReader(
        wireKeyType: JavaType,
        reader: JsonMapper,
        propKeyDeser: KeyDeserializer?,
    ): Boolean {
        if (propKeyDeser != null) return true
        val raw = wireKeyType.rawClass
        val deserConfig = reader.deserializationConfig()
        val introspector = reader._deserializationContext().annotationIntrospector
        val classKeyDeser = attempt {
            val annotated = deserConfig.classIntrospectorInstance().introspectClassAnnotations(wireKeyType)
            introspector.findKeyDeserializer(deserConfig, annotated) != null
        } == true
        if (classKeyDeser) return true
        val hasAnnotatedCreator = raw.declaredConstructors.any(::isSingleStringCreator) ||
            raw.declaredMethods.any { Modifier.isStatic(it.modifiers) && isSingleStringCreator(it) }
        if (hasAnnotatedCreator) return true
        // Jackson prefers an unannotated single-String constructor over unannotated valueOf/fromString.
        return !hasSingleStringConstructor(raw) && hasStaticStringFactory(raw)
    }

    private fun hasSingleStringConstructor(raw: Class<*>): Boolean = raw.declaredConstructors.any { ctor ->
        ctor.parameterCount == 1 &&
            ctor.parameterTypes[0] == String::class.java &&
            ctor.getAnnotation(JsonCreator::class.java)?.mode != JsonCreator.Mode.DISABLED
    }

    private fun hasStaticStringFactory(raw: Class<*>): Boolean = raw.declaredMethods.any { m ->
        Modifier.isStatic(m.modifiers) &&
            Modifier.isPublic(m.modifiers) &&
            m.parameterCount == 1 &&
            m.parameterTypes[0] == String::class.java &&
            raw.isAssignableFrom(m.returnType) &&
            (m.name == "valueOf" || m.name == "fromString")
    }

    private fun isSingleStringCreator(exec: Executable): Boolean {
        val ann = exec.getAnnotation(JsonCreator::class.java) ?: return false
        return ann.mode != JsonCreator.Mode.DISABLED &&
            ann.mode != JsonCreator.Mode.PROPERTIES &&
            exec.parameterCount == 1 &&
            exec.parameterTypes[0] == String::class.java
    }

    @Suppress("ReturnCount")
    private fun probeOneSample(
        sample: Sample,
        instanceType: JavaType,
        explicitReader: Boolean,
        ctx: Context,
    ): SampleVerdict {
        val original = sample.value
        val written = writeKey(original, ctx.wireKeyType, ctx.propKeySer).getOrElse { error ->
            return SampleVerdict.WriteFailed(
                reason = "@JsonKey map key failed to serialize (${UnprobedClasses.summary(error)})",
                trusted = sample.trusted,
            )
        }
        val readBack = readKey(written, ctx.wireKeyType, ctx.reader, ctx.propKeyDeser).getOrElse { error ->
            val reason = "@JsonKey sample key written as '$written' cannot be read back " +
                "(${UnprobedClasses.summary(error)})"
            return when {
                !sample.trusted -> SampleVerdict.SyntheticRejected(reason)
                explicitReader -> SampleVerdict.SyntheticRejected("$reason on synthetic probe sample")
                else -> SampleVerdict.Refused("${ctx.keyPath}: $reason")
            }
        } ?: return SampleVerdict.Refused(
            "${ctx.keyPath}: @JsonKey sample key written as '$written' reads back as null",
        )
        val rewritten = writeKey(readBack, ctx.wireKeyType, ctx.propKeySer).getOrElse { error ->
            return SampleVerdict.Refused(
                "${ctx.keyPath}: @JsonKey sample key read back from '$written' failed to re-serialize " +
                    "(${UnprobedClasses.summary(error)})",
            )
        }
        if (rewritten != written) {
            return SampleVerdict.Refused(
                "${ctx.keyPath}: @JsonKey sample key written as '$written' reads back and re-writes as '$rewritten'",
            )
        }
        if (!sample.trusted) return SampleVerdict.Passed
        val mismatch = verifyValuePreservation(original, readBack, written, instanceType, ctx)
        return if (mismatch != null) SampleVerdict.Refused(mismatch) else SampleVerdict.Passed
    }

    @Suppress("ReturnCount")
    private fun verifyValuePreservation(
        original: Any,
        readBack: Any,
        written: String,
        instanceType: JavaType,
        ctx: Context,
    ): String? {
        if (readBack.javaClass != original.javaClass) {
            return "${ctx.keyPath}: @JsonKey sample key written as '$written' reads back as " +
                "${readBack.javaClass.name} instead of ${original.javaClass.name}"
        }
        val raw = original.javaClass
        if (JsonKeySamples.overridesEquals(raw) && attempt { original == readBack } == true) return null
        val fields = JsonKeySamples.instanceFieldsOf(raw)
        if (fields.isEmpty()) return null
        val changedFields = fields.filter { field ->
            !ProbeValueEquality.valuesEqual(
                JsonKeySamples.readField(field, readBack),
                JsonKeySamples.readField(field, original),
            )
        }
        if (changedFields.isEmpty()) return null
        if (fields.size == 1) {
            return "${ctx.keyPath}: @JsonKey sample key written as '$written' reads back with a different value"
        }
        return verifyMultiFieldChanges(original, written, instanceType, fields, changedFields, ctx)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun verifyMultiFieldChanges(
        original: Any,
        written: String,
        instanceType: JavaType,
        fields: List<Field>,
        changedFields: List<Field>,
        ctx: Context,
    ): String? {
        var unvariedFields = false
        for (field in changedFields) {
            val varied = JsonKeySamples.replaceSingleField(instanceType, original, field, fields)
            val variedWritten = varied?.let { writeKey(it, ctx.wireKeyType, ctx.propKeySer).getOrNull() }
            if (variedWritten == null) {
                unvariedFields = true
                continue
            }
            if (variedWritten != written) {
                return "${ctx.keyPath}: @JsonKey sample key written as '$written' reads back without preserving " +
                    "key field '${field.name}'"
            }
        }
        val alt = JsonKeySamples.distinctAltSample(instanceType, original, fields)
        val altWritten = alt?.let { writeKey(it, ctx.wireKeyType, ctx.propKeySer).getOrNull() }
        if (altWritten == written) {
            return "${ctx.keyPath}: @JsonKey produces the same wire key '$written' for distinct instances"
        }
        if (unvariedFields) {
            ctx.warn(
                warning(
                    instanceType.rawClass.name,
                    "changed field(s) could not be varied to verify whether @JsonKey preserves them",
                ),
            )
        }
        return null
    }

    private fun writeKey(
        value: Any,
        keyType: JavaType,
        propKeySer: ValueSerializer<*>?,
    ): Result<String> = UnprobedClasses.runProbe(StateJson.mapper::clearCaches) {
        if (propKeySer != null) {
            val out = StringWriter()
            val ctxt = StateJson.mapper._serializationContext()
            StateJson.mapper.createGenerator(out).use { gen ->
                gen.writeStartObject()
                @Suppress("UNCHECKED_CAST")
                (propKeySer as ValueSerializer<Any>).serialize(value, gen, ctxt)
                gen.writeNull()
                gen.writeEndObject()
            }
            StateJson.mapper.readTree(out.toString()).propertyNames().single()
        } else {
            val mapType = StateJson.mapper.typeFactory.constructMapType(
                Map::class.java,
                keyType,
                StateJson.mapper.constructType(String::class.java),
            )
            val json = StateJson.mapper.writerFor(mapType).writeValueAsString(mapOf(value to "v"))
            StateJson.mapper.readTree(json).propertyNames().single()
        }
    }

    private fun readKey(
        wireKey: String,
        keyType: JavaType,
        reader: JsonMapper,
        propKeyDeser: KeyDeserializer?,
    ): Result<Any?> = UnprobedClasses.runProbe(reader::clearCaches) {
        if (propKeyDeser != null) {
            propKeyDeser.deserializeKey(wireKey, reader._deserializationContext())
        } else {
            val mapType = reader.typeFactory.constructMapType(
                Map::class.java,
                keyType,
                reader.constructType(String::class.java),
            )
            val json = StateJson.mapper.writeValueAsString(mapOf(wireKey to "v"))
            val map = reader.readerFor(mapType).readValue<Map<Any?, String>>(json)
            map.keys.singleOrNull()
        }
    }

    private fun warning(className: String, reason: String): String =
        "The build could not probe @JsonKey map key $className by a JSON round trip: $reason. " +
            "Verify that Wow's JSON can read back what @JsonKey writes."
}
