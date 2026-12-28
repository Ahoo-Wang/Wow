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
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples.Sample
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible

/** Builds and mutates synthetic `@JsonKey` map-key instances for [JsonKeyProbe] round-trip verification. */
internal object JsonKeySamples {
    private const val MAX_TEXT_DEPTH = 3

    /** Diverse synthetic strings exercising case, whitespace, separators, non-ASCII, truncation, and domain formats. */
    private val TEXT_PROBE_BATTERY: List<String> = listOf(
        "WowProbe-1",
        "  WowProbe-2  ",
        "WowProbe-1234567890-abcdef",
        "WowProbe:1/a_é",
        "wowprobe1",
    ) + DeclaredTypeVariants.ALT_PROBE_STRINGS

    /**
     * Synthetic samples built for a concrete `@JsonKey` type. [partialTextFallback] is true when the key holds text
     * but could not be constructed across the text battery, leaving only a single fallback sample.
     */
    data class Battery(val samples: List<Sample>, val partialTextFallback: Boolean = false)

    private data class TextBuild(val sample: Sample, val usedText: Boolean)

    fun sampleBattery(type: JavaType, fallback: Sample?): Battery {
        val raw = type.rawClass
        val fromCtors = TEXT_PROBE_BATTERY.mapNotNull { text ->
            buildWithTextCtor(type, raw, text, depth = 0)?.takeIf { it.usedText }?.sample
        }
        if (fromCtors.isNotEmpty()) return Battery(fromCtors)
        val fromFactories = TEXT_PROBE_BATTERY.mapNotNull { text -> buildStaticStringFactory(raw, text) }
        if (fromFactories.isNotEmpty()) return Battery(fromFactories)
        val single = fallback ?: DeclaredTypeSamples.sample(type) ?: return Battery(emptyList())
        return Battery(listOf(single), partialTextFallback = holdsText(raw, depth = 0))
    }

    /** Rebuilds [original] changing only [field] to a distinct value while leaving every other field unchanged. */
    fun replaceSingleField(
        instanceType: JavaType,
        original: Any,
        field: Field,
        fields: List<Field>,
    ): Any? {
        val current = readField(field, original)
        val targetType = kotlinParamTypeOf(instanceType, field.name)
            ?: StateJson.mapper.typeFactory.resolveMemberType(field.genericType, instanceType.bindings)
        for (distinct in distinctValuesFor(targetType, current)) {
            val candidate = DeclaredTypeSamples.rebuildKotlinFrom(instanceType, original, field.name, distinct)
                ?: rebuildJavaFrom(original, field, distinct, fields)
                ?: continue
            val matches = candidate.javaClass == original.javaClass && fields.all { f ->
                val same = ProbeValueEquality.valuesEqual(readField(f, candidate), readField(f, original))
                if (f == field) !same else same
            }
            if (matches) return candidate
        }
        return null
    }

    /** Builds a distinct instance of [original]'s class whose fields all differ from [original]. */
    fun distinctAltSample(instanceType: JavaType, original: Any, fields: List<Field>): Any? {
        val raw = original.javaClass
        val candidate = buildInstance(instanceType, raw) { pt ->
            val alt = DeclaredTypeVariants.distinctCleanScalar(pt.rawClass, current = null, preferAlt = true)
            if (alt != null) Sample(alt, trusted = true) else sampleParam(pt)
        }?.value ?: return null
        return candidate.takeIf {
            it.javaClass == raw && fields.all { field ->
                !ProbeValueEquality.valuesEqual(readField(field, it), readField(field, original))
            }
        }
    }

    fun overridesEquals(raw: Class<*>): Boolean =
        attempt { raw.getMethod("equals", Any::class.java).declaringClass != Any::class.java } == true

    fun instanceFieldsOf(raw: Class<*>): List<Field> =
        generateSequence<Class<*>>(raw) { it.superclass }
            .takeWhile { type -> WrittenShapes.UNWALKED_PACKAGES.none { type.name.startsWith(it) } }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .toList()

    fun readField(field: Field, target: Any): Any? = attempt {
        field.isAccessible = true
        field.get(target)
    }

    private fun sampleParam(pt: JavaType): Sample? = DeclaredTypeSamples.sample(pt, depth = 1)

    private fun kotlinParamTypeOf(ownerType: JavaType, name: String): JavaType? {
        val raw = ownerType.rawClass
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val param = attempt { raw.kotlin.primaryConstructor }?.parameters?.firstOrNull { it.name == name }
            ?: return null
        return StateSnapshotProbe.resolveKType(param.type, ownerType.bindings)
    }

    private fun distinctValuesFor(targetType: JavaType, current: Any?): Sequence<Any> = sequence {
        val raw = targetType.rawClass
        DeclaredTypeVariants.distinctCleanScalar(raw, current, preferAlt = true)?.let { yield(it) }
        if (raw == String::class.java) {
            TEXT_PROBE_BATTERY.filter { !ProbeValueEquality.valuesEqual(it, current) }.forEach { yield(it) }
        } else if (WrittenShapes.UNWALKED_PACKAGES.none { raw.name.startsWith(it) }) {
            for (text in TEXT_PROBE_BATTERY) {
                val built = buildWithText(targetType, text, depth = 1)?.takeIf { it.usedText }?.sample?.value
                    ?: continue
                if (!ProbeValueEquality.valuesEqual(built, current)) yield(built)
            }
        }
    }

    private fun buildWithText(type: JavaType, text: String, depth: Int): TextBuild? {
        val raw = type.rawClass
        if (raw == String::class.java) return TextBuild(Sample(text, trusted = true), usedText = true)
        if (depth > MAX_TEXT_DEPTH || WrittenShapes.UNWALKED_PACKAGES.any { raw.name.startsWith(it) }) return null
        return buildWithTextCtor(type, raw, text, depth)?.takeIf { it.usedText }
            ?: buildStaticStringFactory(raw, text)?.let { TextBuild(it, usedText = true) }
    }

    private fun buildWithTextCtor(type: JavaType, raw: Class<*>, text: String, depth: Int): TextBuild? {
        var usedText = false
        val sample = buildInstance(type, raw) { pt ->
            val nested = buildWithText(pt, text, depth + 1)
            if (nested != null) {
                usedText = true
                nested.sample
            } else {
                sampleParam(pt)
            }
        } ?: return null
        return TextBuild(sample, usedText)
    }

    private fun buildStaticStringFactory(raw: Class<*>, text: String): Sample? {
        val candidates = raw.declaredMethods
            .filter { m ->
                Modifier.isStatic(m.modifiers) &&
                    Modifier.isPublic(m.modifiers) &&
                    m.parameterCount == 1 &&
                    m.parameterTypes[0] == String::class.java &&
                    raw.isAssignableFrom(m.returnType)
            }
            .sortedBy { factoryPriority(it) }
        for (method in candidates) {
            if (factoryPriority(method) == Int.MAX_VALUE) break
            val created = attempt { method.invoke(null, text) } ?: continue
            return Sample(created, trusted = true)
        }
        return null
    }

    private fun factoryPriority(method: Method): Int {
        val ann = method.getAnnotation(JsonCreator::class.java)
        return when {
            ann != null && ann.mode != JsonCreator.Mode.DISABLED && ann.mode != JsonCreator.Mode.PROPERTIES -> 0
            method.name == "valueOf" || method.name == "fromString" -> 1
            else -> Int.MAX_VALUE
        }
    }

    private fun holdsText(raw: Class<*>, depth: Int): Boolean {
        if (raw == String::class.java) return true
        if (depth >= MAX_TEXT_DEPTH || WrittenShapes.UNWALKED_PACKAGES.any { raw.name.startsWith(it) }) return false
        return instanceFieldsOf(raw).any { holdsText(it.type, depth + 1) }
    }

    private fun buildInstance(
        type: JavaType,
        raw: Class<*>,
        valueFor: (JavaType) -> Sample?,
    ): Sample? = if (raw.isAnnotationPresent(Metadata::class.java)) {
        buildKotlin(type, raw, valueFor)
    } else {
        buildJava(type, raw, valueFor)
    }

    private fun buildKotlin(
        type: JavaType,
        raw: Class<*>,
        valueFor: (JavaType) -> Sample?,
    ): Sample? {
        val ctor = attempt { raw.kotlin.primaryConstructor }?.takeIf { it.visibility == KVisibility.PUBLIC }
            ?: return null
        ctor.isAccessible = true
        val args = HashMap<KParameter, Any?>()
        var trusted = true
        for (param in ctor.parameters) {
            val resolved = StateSnapshotProbe.resolveKType(param.type, type.bindings) ?: return null
            val sampled = valueFor(resolved)
            if (sampled == null) {
                if (param.isOptional) continue
                if (!param.type.isMarkedNullable) return null
            } else {
                trusted = trusted && sampled.trusted
            }
            args[param] = sampled?.value
        }
        return attempt { ctor.callBy(args) }?.let { Sample(it, trusted) }
    }

    private fun buildJava(
        type: JavaType,
        raw: Class<*>,
        valueFor: (JavaType) -> Sample?,
    ): Sample? {
        val tf = StateJson.mapper.typeFactory
        return DeclaredTypeSamples.javaPublicCtors(raw).firstNotNullOfOrNull { ctor ->
            val paramTypes = ctor.genericParameterTypes.map { tf.resolveMemberType(it, type.bindings) }
            var trusted = true
            val args = paramTypes.map { pt ->
                val s = valueFor(pt) ?: return@firstNotNullOfOrNull null
                trusted = trusted && s.trusted
                s.value
            }
            attempt { ctor.newInstance(*args.toTypedArray()) }?.let {
                Sample(it, trusted && DeclaredTypeSamples.hasNoNullReferenceFields(it))
            }
        }
    }

    private fun rebuildJavaFrom(original: Any, field: Field, distinct: Any, fields: List<Field>): Any? {
        val raw = original.javaClass
        if (raw.isAnnotationPresent(Metadata::class.java)) return null
        val byName = fields.associateBy { it.name }
        val ctors = if (raw.isRecord) {
            listOfNotNull(attempt { raw.getDeclaredConstructor(*raw.recordComponents.map { it.type }.toTypedArray()) })
        } else {
            DeclaredTypeSamples.javaPublicCtors(raw)
        }
        return ctors.firstNotNullOfOrNull { ctor ->
            val names = ctor.parameters.takeIf { it.all { p -> p.isNamePresent } }?.map { it.name }
                ?: fields.takeIf { it.size == ctor.parameterCount }?.map { it.name }
                ?: return@firstNotNullOfOrNull null
            val args = names.map { name ->
                if (name == field.name) {
                    distinct
                } else {
                    readField(byName[name] ?: return@firstNotNullOfOrNull null, original)
                }
            }
            attempt { ctor.apply { isAccessible = true }.newInstance(*args.toTypedArray()) }
        }
    }
}
