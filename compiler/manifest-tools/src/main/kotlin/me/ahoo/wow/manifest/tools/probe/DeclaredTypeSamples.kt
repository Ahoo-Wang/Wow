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
import com.fasterxml.jackson.annotation.JsonSubTypes
import me.ahoo.wow.manifest.tools.model.WrittenHierarchies
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.introspect.AnnotatedMember
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import java.lang.reflect.Array as JvmArray

/**
 * Well-typed sample construction for [DeclaredTypeProbe] (#10389): prefers clean alphanumeric text and numeric values
 * above 16 (so radix mismatches fail loudly), tracks whether an instance came from a public API or a synthetic
 * non-public/null-field fallback, and populates declared properties to non-null, non-empty values before probing.
 */
internal object DeclaredTypeSamples {
    private const val MAX_SAMPLE_DEPTH = 4
    private const val PROBE_TEXT = "wowprobe1"
    private const val PROBE_TEXT_ALT = "wowprobe2"
    private const val PROBE_NUMBER = 23
    private const val PROBE_NUMBER_ALT = 24

    private val CLEAN_SCALARS: Map<Class<*>, Pair<Any, Any>> = mapOf(
        String::class.java to (PROBE_TEXT to PROBE_TEXT_ALT),
        Any::class.java to (PROBE_TEXT to PROBE_TEXT_ALT),
        Int::class.javaPrimitiveType!! to (PROBE_NUMBER to PROBE_NUMBER_ALT),
        Int::class.javaObjectType to (PROBE_NUMBER to PROBE_NUMBER_ALT),
        Long::class.javaPrimitiveType!! to (PROBE_NUMBER.toLong() to PROBE_NUMBER_ALT.toLong()),
        Long::class.javaObjectType to (PROBE_NUMBER.toLong() to PROBE_NUMBER_ALT.toLong()),
        Double::class.javaPrimitiveType!! to (PROBE_NUMBER.toDouble() to PROBE_NUMBER_ALT.toDouble()),
        Double::class.javaObjectType to (PROBE_NUMBER.toDouble() to PROBE_NUMBER_ALT.toDouble()),
        Float::class.javaPrimitiveType!! to (PROBE_NUMBER.toFloat() to PROBE_NUMBER_ALT.toFloat()),
        Float::class.javaObjectType to (PROBE_NUMBER.toFloat() to PROBE_NUMBER_ALT.toFloat()),
        Short::class.javaPrimitiveType!! to (PROBE_NUMBER.toShort() to PROBE_NUMBER_ALT.toShort()),
        Short::class.javaObjectType to (PROBE_NUMBER.toShort() to PROBE_NUMBER_ALT.toShort()),
        Byte::class.javaPrimitiveType!! to (PROBE_NUMBER.toByte() to PROBE_NUMBER_ALT.toByte()),
        Byte::class.javaObjectType to (PROBE_NUMBER.toByte() to PROBE_NUMBER_ALT.toByte()),
        BigDecimal::class.java to (BigDecimal(PROBE_NUMBER) to BigDecimal(PROBE_NUMBER_ALT)),
        BigInteger::class.java to (BigInteger.valueOf(PROBE_NUMBER.toLong()) to BigInteger.valueOf(PROBE_NUMBER_ALT.toLong())),
        Boolean::class.javaPrimitiveType!! to (true to false),
        Boolean::class.javaObjectType to (true to false),
        Char::class.javaPrimitiveType!! to ('a' to 'b'),
        Char::class.javaObjectType to ('a' to 'b'),
    )

    data class Sample(val value: Any, val trusted: Boolean)

    sealed interface PropertySample {
        data class Ready(
            val owner: Any,
            val expectedValue: Any?,
            val readProperty: (Any) -> Any?,
            val trusted: Boolean,
        ) : PropertySample

        data class Unbuilt(val reason: String) : PropertySample
    }

    @Suppress("ReturnCount")
    fun sample(
        type: JavaType,
        depth: Int = 0,
        propertyMember: AnnotatedMember? = null,
        requireNonEmpty: Boolean = false,
        extraSubTypes: List<Class<*>> = emptyList(),
    ): Sample? {
        if (depth > MAX_SAMPLE_DEPTH) return null
        val raw = type.rawClass
        sampleLeaf(raw)?.let { return Sample(it, trusted = true) }
        if (isContainerOrReference(raw)) {
            return sampleContainerOrReference(type, raw, depth, propertyMember, requireNonEmpty, extraSubTypes)
        }
        return if (raw.isInterface || Modifier.isAbstract(raw.modifiers)) {
            sampleSubtype(type, raw, depth, propertyMember, extraSubTypes)
        } else {
            sampleObject(type, raw, depth)
        }
    }

    /**
     * Builds an instance of [ownerType] whose property [internalName] holds a non-null (and for containers/references,
     * non-empty) sample of [propType] — mutating an assignable body `var` away from its default when possible —
     * returning [PropertySample.Unbuilt] when no such sample can be installed.
     */
    fun populateProperty(
        ownerType: JavaType,
        internalName: String,
        propType: JavaType,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>> = emptyList(),
    ): PropertySample {
        val reader = propertyReader(ownerType, internalName) ?: return PropertySample.Unbuilt(
            "the build could not read property $internalName on ${ownerType.rawClass.name}",
        )
        val base = sample(ownerType)
            ?: return populateViaRebuild(ownerType, internalName, propType, propMember, extraSubTypes, reader, true)
                ?: PropertySample.Unbuilt(UnprobedClasses.unbuiltReason(ownerType))
        val current = attempt { reader(base.value) }
        val assignable = AssignableMembers.of(ownerType).firstOrNull { it.name == internalName }
        if (assignable != null) {
            return populateAssignable(
                base,
                current,
                assignable,
                internalName,
                propType,
                propMember,
                extraSubTypes,
                reader,
            )
        }
        if (!isUnpopulated(current)) {
            return PropertySample.Ready(base.value, current, reader, base.trusted)
        }
        return populateViaRebuild(ownerType, internalName, propType, propMember, extraSubTypes, reader, base.trusted)
            ?: PropertySample.Unbuilt(
                "property $internalName (${propType.rawClass.name}) has no non-null, non-empty sample the build can make",
            )
    }

    @Suppress("LongParameterList")
    private fun populateAssignable(
        base: Sample,
        current: Any?,
        assignable: Assignable,
        internalName: String,
        propType: JavaType,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
        reader: (Any) -> Any?,
    ): PropertySample {
        val sampled = sampleDistinctFor(propType, current, propMember, extraSubTypes)
        val assigned = sampled?.let { assignProperty(assignable, base.value, it.value) }
        if (assigned != null) {
            val installed = attempt { reader(assigned) }
            if (!isUnpopulated(installed)) {
                return PropertySample.Ready(assigned, installed, reader, base.trusted && sampled.trusted)
            }
        }
        if (!isUnpopulated(current)) return PropertySample.Ready(base.value, current, reader, base.trusted)
        return PropertySample.Unbuilt(
            "property $internalName (${propType.rawClass.name}) has no non-null, non-empty sample the build can make",
        )
    }

    @Suppress("LongParameterList")
    private fun populateViaRebuild(
        ownerType: JavaType,
        internalName: String,
        propType: JavaType,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
        reader: (Any) -> Any?,
        baseTrusted: Boolean,
    ): PropertySample.Ready? {
        val propSample = sample(
            propType,
            depth = 1,
            propertyMember = propMember,
            requireNonEmpty = true,
            extraSubTypes = extraSubTypes,
        ) ?: return null
        val populated = rebuildKotlinWith(ownerType, internalName, propSample.value) ?: return null
        val installed = attempt { reader(populated) }
        if (isUnpopulated(installed)) return null
        return PropertySample.Ready(populated, installed, reader, baseTrusted && propSample.trusted)
    }

    private fun sampleDistinctFor(
        propType: JavaType,
        current: Any?,
        propMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
    ): Sample? {
        val candidate = sample(
            propType,
            depth = 1,
            propertyMember = propMember,
            requireNonEmpty = true,
            extraSubTypes = extraSubTypes,
        ) ?: return null
        if (!StateSnapshotProbe.valuesEqual(candidate.value, current)) return candidate
        val distinct = if (isContainerOrReference(propType.rawClass)) {
            null
        } else {
            distinctCleanScalar(propType.rawClass, current)
        }
        return distinct?.let { Sample(it, trusted = true) } ?: candidate
    }

    /** Separator-free scalar distinct from [current] (never emits hyphenated `"-wow-probe"` text). */
    fun distinctCleanScalar(raw: Class<*>, current: Any?): Any? {
        if (raw.isEnum) {
            return raw.enumConstants?.firstOrNull { !StateSnapshotProbe.valuesEqual(it, current) }
        }
        CLEAN_SCALARS[raw]?.let { (first, second) ->
            return if (StateSnapshotProbe.valuesEqual(first, current)) second else first
        }
        return attempt { ProbeScalars.distinct(raw, current) }
    }

    fun isUnpopulated(value: Any?): Boolean = when (value) {
        null -> true
        is Collection<*> -> value.isEmpty()
        is Map<*, *> -> value.isEmpty()
        is Optional<*> -> value.isEmpty
        is AtomicReference<*> -> value.get() == null
        else -> value.javaClass.isArray && JvmArray.getLength(value) == 0
    }

    private fun sampleLeaf(raw: Class<*>): Any? {
        if (raw.isEnum) return raw.enumConstants?.firstOrNull()
        return attempt { raw.kotlin.objectInstance }
            ?: CLEAN_SCALARS[raw]?.first
            ?: ProbeScalars.distinct(raw, null)
    }

    private fun isContainerOrReference(raw: Class<*>): Boolean =
        raw == Optional::class.java ||
            raw == AtomicReference::class.java ||
            raw.isArray ||
            Collection::class.java.isAssignableFrom(raw) ||
            raw == Iterable::class.java ||
            Map::class.java.isAssignableFrom(raw)

    @Suppress("LongParameterList")
    private fun sampleContainerOrReference(
        type: JavaType,
        raw: Class<*>,
        depth: Int,
        propertyMember: AnnotatedMember?,
        requireNonEmpty: Boolean,
        extraSubTypes: List<Class<*>>,
    ): Sample? = when {
        raw == Optional::class.java -> sampleReference(type, depth, propertyMember, requireNonEmpty, extraSubTypes) {
            Optional.ofNullable(it)
        }
        raw == AtomicReference::class.java ->
            sampleReference(type, depth, propertyMember, requireNonEmpty, extraSubTypes) {
                AtomicReference(it)
            }
        raw.isArray -> sampleArray(type, depth, propertyMember, requireNonEmpty, extraSubTypes)
        Collection::class.java.isAssignableFrom(raw) || raw == Iterable::class.java ->
            sampleCollection(type, depth, propertyMember, requireNonEmpty, extraSubTypes)
        else -> sampleMap(type, depth, propertyMember, requireNonEmpty, extraSubTypes)
    }

    @Suppress("LongParameterList")
    private fun sampleReference(
        type: JavaType,
        depth: Int,
        propertyMember: AnnotatedMember?,
        requireNonEmpty: Boolean,
        extraSubTypes: List<Class<*>>,
        wrap: (Any?) -> Any,
    ): Sample? {
        val content = type.referencedType?.let {
            sample(it, depth + 1, propertyMember, extraSubTypes = extraSubTypes)
        }
        if (requireNonEmpty && content == null) return null
        return Sample(wrap(content?.value), content?.trusted ?: true)
    }

    private fun sampleArray(
        type: JavaType,
        depth: Int,
        propertyMember: AnnotatedMember?,
        requireNonEmpty: Boolean,
        extraSubTypes: List<Class<*>>,
    ): Sample? {
        val component = type.rawClass.componentType
        val elem = type.contentType?.let { sample(it, depth + 1, propertyMember, extraSubTypes = extraSubTypes) }
        if (elem != null) {
            return attempt { JvmArray.newInstance(component, 1).also { JvmArray.set(it, 0, elem.value) } }
                ?.let { Sample(it, elem.trusted) }
        }
        if (requireNonEmpty) return null
        return attempt { JvmArray.newInstance(component, 0) }?.let { Sample(it, trusted = true) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun sampleCollection(
        type: JavaType,
        depth: Int,
        propertyMember: AnnotatedMember?,
        requireNonEmpty: Boolean,
        extraSubTypes: List<Class<*>>,
    ): Sample? {
        val container = emptyContainer(type) as? MutableCollection<Any?> ?: return null
        val elemType = type.contentType ?: type.findTypeParameters(Iterable::class.java).firstOrNull()
        val elem = elemType?.takeIf { !it.rawClass.isAssignableFrom(type.rawClass) }
            ?.let { sample(it, depth + 1, propertyMember, extraSubTypes = extraSubTypes) }
        if (elem != null && attempt { container.add(elem.value) } != null) {
            return Sample(container, elem.trusted)
        }
        return if (requireNonEmpty) null else Sample(container, trusted = true)
    }

    @Suppress("UNCHECKED_CAST")
    private fun sampleMap(
        type: JavaType,
        depth: Int,
        propertyMember: AnnotatedMember?,
        requireNonEmpty: Boolean,
        extraSubTypes: List<Class<*>>,
    ): Sample? {
        val container = emptyContainer(type) as? MutableMap<Any?, Any?> ?: return null
        val key = StateSnapshotProbe.mapKeyFor(type.keyType)
        val valType = type.contentType
        val value = valType?.takeIf { !it.rawClass.isAssignableFrom(type.rawClass) }
            ?.let { sample(it, depth + 1, propertyMember, extraSubTypes = extraSubTypes) }
        if (value != null && attempt { container[key] = value.value } != null) {
            return Sample(container, value.trusted)
        }
        return if (requireNonEmpty) null else Sample(container, trusted = true)
    }

    private fun emptyContainer(type: JavaType): Any? = StateSnapshotProbe.newEmptyContainer(type)
        ?: attempt { type.rawClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance() }

    private fun sampleSubtype(
        type: JavaType,
        raw: Class<*>,
        depth: Int,
        propertyMember: AnnotatedMember?,
        extraSubTypes: List<Class<*>>,
    ): Sample? {
        val listed = propertyMember?.getAnnotation(JsonSubTypes::class.java)?.value
            ?.map { it.value.java }
            .orEmpty()
        val hierarchies = WrittenHierarchies(
            StateJson.mapper._serializationContext(),
            StateJson.mapper._deserializationContext(),
        )
        val leaves = (extraSubTypes + listed + attempt { hierarchies.leavesOf(raw, null) }.orEmpty()).distinct()
        val fromLeaf = leaves.firstNotNullOfOrNull { leaf ->
            if (leaf == raw) return@firstNotNullOfOrNull null
            val specialized = attempt { StateJson.mapper.typeFactory.constructSpecializedType(type, leaf) }
                ?: StateJson.mapper.constructType(leaf)
            sample(specialized, depth + 1)
        }
        return fromLeaf ?: sampleStaticConstant(raw)
    }

    @Suppress("ReturnCount")
    private fun sampleObject(type: JavaType, raw: Class<*>, depth: Int): Sample? {
        sampleKotlin(type, raw, depth, publicOnly = true)?.let { return finishObject(it, type, depth) }
        sampleJavaNoArg(raw, publicOnly = true)?.let { return finishObject(it, type, depth) }
        sampleJavaParameterized(type, raw, depth)?.let { return finishObject(it, type, depth) }
        sampleCreatorFactory(type, raw, depth)?.let { return finishObject(it, type, depth) }
        sampleStaticConstant(raw)?.let { return it }
        sampleKotlin(type, raw, depth, publicOnly = false)?.let { return finishObject(it, type, depth) }
        sampleJavaNoArg(raw, publicOnly = false)?.let { return finishObject(it, type, depth) }
        if (!raw.isValueClass()) {
            UnprobedClasses.runProbe(StateJson.mapper::clearCaches) {
                StateJson.mapper.readerFor(type).readValue<Any>("{}")
            }.getOrNull()?.let {
                return finishObject(Sample(it, trusted = false), type, depth)
            }
        }
        return null
    }

    private fun finishObject(sample: Sample, type: JavaType, depth: Int): Sample {
        StateSnapshotProbe.initializeLateinitVars(sample.value, type, depth)
        return sample
    }

    private fun sampleKotlin(type: JavaType, raw: Class<*>, depth: Int, publicOnly: Boolean): Sample? {
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        val isPublic = ctor.visibility == KVisibility.PUBLIC
        if (publicOnly && !isPublic) return null
        return buildKotlinSample(type, ctor, depth, isPublic, emptyMap())
    }

    private fun buildKotlinSample(
        type: JavaType,
        ctor: KFunction<Any>,
        depth: Int,
        isPublic: Boolean,
        overrides: Map<String, Any?>,
    ): Sample? {
        ctor.isAccessible = true
        val populated = HashMap<KParameter, Any?>()
        val required = HashMap<KParameter, Any?>()
        val trusted = collectKotlinArgs(type, ctor.parameters, depth, isPublic, overrides, populated, required)
            ?: return null
        val created = attempt { ctor.callBy(populated) }
            ?: if (populated.size != required.size) attempt { ctor.callBy(required) } else null
        return created?.let { Sample(it, trusted) }
    }

    @Suppress("LongParameterList")
    private fun collectKotlinArgs(
        type: JavaType,
        parameters: List<KParameter>,
        depth: Int,
        isPublic: Boolean,
        overrides: Map<String, Any?>,
        populated: MutableMap<KParameter, Any?>,
        required: MutableMap<KParameter, Any?>,
    ): Boolean? {
        var trusted = isPublic
        for (param in parameters) {
            val name = param.name
            if (name != null && name in overrides) {
                populated[param] = overrides[name]
                required[param] = overrides[name]
                continue
            }
            val extra = subTypesOn(type.rawClass, param)
            val sampled = StateSnapshotProbe.resolveKType(param.type, type.bindings)
                ?.let { sample(it, depth + 1, extraSubTypes = extra) }
            if (param.isOptional) {
                if (sampled != null) {
                    populated[param] = sampled.value
                    trusted = trusted && sampled.trusted
                }
                continue
            }
            if (sampled == null && !param.type.isMarkedNullable) return null
            if (sampled != null) trusted = trusted && sampled.trusted
            populated[param] = sampled?.value
            required[param] = sampled?.value
        }
        return trusted
    }

    private fun subTypesOn(owner: Class<*>, param: KParameter): List<Class<*>> {
        val fromParam = subTypesFrom(param.annotations)
        val name = param.name ?: return fromParam
        val field = attempt { owner.getDeclaredField(name) }
        val fromField = field?.annotations?.toList()?.let(::subTypesFrom).orEmpty()
        val getter = attempt { owner.kotlin.memberProperties.firstOrNull { it.name == name }?.getter }
        val fromGetter = getter?.annotations?.let(::subTypesFrom).orEmpty()
        return (fromParam + fromField + fromGetter).distinct()
    }

    private fun subTypesFrom(annotations: List<Annotation>): List<Class<*>> {
        val subTypes = annotations.filterIsInstance<JsonSubTypes>().flatMap { it.value.map { t -> t.value.java } }
        val deserializeAs = annotations.filterIsInstance<JsonDeserialize>().flatMap { ann ->
            listOf(ann.`as`.java, ann.contentAs.java).filter { it != Void::class.java }
        }
        return subTypes + deserializeAs
    }

    private fun sampleJavaNoArg(raw: Class<*>, publicOnly: Boolean): Sample? {
        val ctor = attempt { raw.getDeclaredConstructor() } ?: return null
        val isPublic = Modifier.isPublic(ctor.modifiers)
        if (publicOnly && !isPublic) return null
        val instance = attempt {
            ctor.isAccessible = true
            ctor.newInstance()
        } ?: return null
        return Sample(instance, trusted = isPublic && hasNoNullReferenceFields(instance))
    }

    private fun sampleJavaParameterized(type: JavaType, raw: Class<*>, depth: Int): Sample? {
        if (raw.isAnnotationPresent(Metadata::class.java)) return null
        val tf = StateJson.mapper.typeFactory
        val ctors = raw.declaredConstructors
            .filter { !it.isSynthetic && Modifier.isPublic(it.modifiers) && it.parameterCount > 0 }
            .sortedByDescending { it.parameterCount }
        for (ctor in ctors) {
            val samples = ctor.genericParameterTypes.map { pt ->
                sample(tf.resolveMemberType(pt, type.bindings), depth + 1) ?: return@map null
            }
            if (samples.any { it == null }) continue
            val nonNull = samples.filterNotNull()
            val instance = attempt { ctor.newInstance(*nonNull.map { it.value }.toTypedArray()) } ?: continue
            return Sample(instance, trusted = nonNull.all { it.trusted } && hasNoNullReferenceFields(instance))
        }
        return null
    }

    private fun hasNoNullReferenceFields(instance: Any): Boolean =
        generateSequence<Class<*>>(instance.javaClass) { it.superclass }
            .takeWhile { !UnheldStateMembers.isPlatform(it) }
            .flatMap { it.declaredFields.asSequence() }
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && !it.type.isPrimitive }
            .all { field ->
                attempt {
                    field.isAccessible = true
                    field.get(instance) != null
                } == true
            }

    private fun sampleCreatorFactory(type: JavaType, raw: Class<*>, depth: Int): Sample? {
        val factory = raw.declaredMethods.firstOrNull { method ->
            Modifier.isPublic(method.modifiers) &&
                Modifier.isStatic(method.modifiers) &&
                raw.isAssignableFrom(method.returnType) &&
                method.getAnnotation(JsonCreator::class.java)?.mode != JsonCreator.Mode.DISABLED &&
                method.isAnnotationPresent(JsonCreator::class.java)
        } ?: return null
        val tf = StateJson.mapper.typeFactory
        val samples = factory.genericParameterTypes.map { pt ->
            sample(tf.resolveMemberType(pt, type.bindings), depth + 1) ?: return null
        }
        val created = attempt { factory.invoke(null, *samples.map { it.value }.toTypedArray()) } ?: return null
        return Sample(created, trusted = samples.all { it.trusted })
    }

    private fun sampleStaticConstant(raw: Class<*>): Sample? = raw.declaredFields.firstNotNullOfOrNull { field ->
        if (!Modifier.isPublic(field.modifiers) || !Modifier.isStatic(field.modifiers) || !Modifier.isFinal(field.modifiers)) {
            return@firstNotNullOfOrNull null
        }
        if (field.name == "INSTANCE" || !raw.isAssignableFrom(field.type)) return@firstNotNullOfOrNull null
        attempt { field.get(null) }?.let { Sample(it, trusted = true) }
    }

    fun propertyReader(ownerType: JavaType, internalName: String): ((Any) -> Any?)? {
        AssignableMembers.of(ownerType).firstOrNull { it.name == internalName }?.snapshotSlot?.let { return it.read }
        val raw = ownerType.rawClass
        val field = generateSequence<Class<*>>(raw) { it.superclass }
            .mapNotNull { level -> attempt { level.getDeclaredField(internalName) } }
            .firstOrNull()
        if (raw.isAnnotationPresent(Metadata::class.java)) {
            attempt { raw.kotlin.memberProperties.firstOrNull { it.name == internalName } }?.let { prop ->
                return { target ->
                    prop.isAccessible = true
                    attempt { prop.getter.call(target) } ?: field?.let { found ->
                        found.isAccessible = true
                        found.get(target)
                    }
                }
            }
        }
        return field?.let { found ->
            fun(target: Any): Any? {
                found.isAccessible = true
                return found.get(target)
            }
        }
    }

    fun installProperty(ownerType: JavaType, internalName: String, value: Any): Any? {
        val assignable = AssignableMembers.of(ownerType).firstOrNull { it.name == internalName }
        if (assignable != null) {
            val fresh = sample(ownerType)?.value
            if (fresh != null) {
                assignProperty(assignable, fresh, value)?.let { return it }
            }
        }
        return rebuildKotlinWith(ownerType, internalName, value)
    }

    private fun assignProperty(assignable: Assignable, owner: Any, value: Any): Any? =
        assignable.snapshotSlot?.let { slot -> attempt { slot.write(owner, value) }?.let { owner } }

    fun rebuildKotlinWith(ownerType: JavaType, internalName: String, value: Any): Any? {
        val raw = ownerType.rawClass
        if (!raw.isAnnotationPresent(Metadata::class.java)) return null
        val ctor = attempt { raw.kotlin.primaryConstructor } ?: return null
        if (ctor.parameters.none { it.name == internalName }) return null
        val isPublic = ctor.visibility == KVisibility.PUBLIC
        return buildKotlinSample(ownerType, ctor, 0, isPublic, mapOf(internalName to value))
            ?.let { finishObject(it, ownerType, 0).value }
    }
}
