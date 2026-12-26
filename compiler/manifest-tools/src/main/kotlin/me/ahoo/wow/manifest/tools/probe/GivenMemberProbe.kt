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
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import kotlin.reflect.KFunction
import kotlin.reflect.KParameter
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor

/**
 * Probes values passed at construction (Kotlin primary constructors, including superclass `val`s, and Java
 * parameterized constructors) across a real [me.ahoo.wow.spi.json.StateJson.mapper] round trip (#10024, #10175).
 */
internal object GivenMemberProbe {
    /**
     * Whether two instances of [type], built alike except for the value carried into [read], preserve that value across
     * a JSON round trip; `null` when the build cannot construct both or no parameter carries it.
     */
    fun roundTripsGiven(
        type: JavaType,
        name: String,
        read: (Any) -> Any?,
        matchByEffect: Boolean = false,
        allowFallbackConstant: Boolean = false,
    ): Boolean? = if (type.rawClass.isAnnotationPresent(Metadata::class.java)) {
        roundTripsKotlin(type, name, read, matchByEffect, allowFallbackConstant)
    } else {
        roundTripsJava(type, name, read, allowFallbackConstant)
    }

    /**
     * Builds a [StateRoundTripProbe.Slot] for an immutable member given at construction so partial `@JsonInclude` and
     * `@JsonSetter(nulls = ...)` checks can round-trip candidate values on Kotlin `val`s and Java `final` fields.
     */
    fun givenSlot(
        ownerType: JavaType,
        declaring: Class<*>,
        name: String,
        valueType: JavaType,
        kotlinType: KType?,
        nullable: Boolean,
        read: (Any) -> Any?,
    ): StateRoundTripProbe.Slot? {
        val (make, baseline) = if (ownerType.rawClass.isAnnotationPresent(Metadata::class.java)) {
            val kotlinMake = kotlinMaker(ownerType, declaring, name, read) ?: return null
            kotlinMake to { buildKotlin(ownerType) }
        } else {
            javaMakerAndBaseline(ownerType, name, read) ?: return null
        }
        return StateRoundTripProbe.Slot(ownerType, valueType, kotlinType, nullable, read, make, baseline)
    }

    private fun roundTripsKotlin(
        type: JavaType,
        name: String,
        read: (Any) -> Any?,
        matchByEffect: Boolean,
        allowFallbackConstant: Boolean,
    ): Boolean? {
        val ctor = attempt { type.rawClass.kotlin.primaryConstructor } ?: return null
        val fallback = allowFallbackConstant && ctor.visibility != KVisibility.PUBLIC
        val direct = ctor.parameters.firstOrNull { it.name == name }
        return when {
            direct != null -> roundTripsKotlinParam(type, direct, read, fallback)
            matchByEffect -> roundTripsKotlinByEffect(type, ctor, read, fallback)
            else -> null
        }
    }

    @Suppress("ReturnCount")
    private fun roundTripsKotlinByEffect(
        type: JavaType,
        ctor: KFunction<Any>,
        read: (Any) -> Any?,
        allowFallbackConstant: Boolean,
    ): Boolean? {
        val instance = buildKotlin(type) ?: return null
        val current = attempt { read(instance) }
        val unchanged = StateSnapshotProbe.snapshotOf(type, instance)
        for (parameter in ctor.parameters) {
            val paramName = parameter.name ?: continue
            val given = attempt { StateSnapshotProbe.distinctForKType(parameter.type, current, 0, type.bindings) }
                ?: continue
            val other = buildKotlin(type, mapOf(paramName to given)) ?: continue
            if (StateSnapshotProbe.valuesEqual(attempt { read(other) }, current)) continue
            val changed = StateSnapshotProbe.snapshotOf(type, other) ?: return null
            return attempt {
                StateSnapshotProbe.verdictOf(read, other, current, unchanged, changed, allowFallbackConstant)
            }
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun roundTripsKotlinParam(
        type: JavaType,
        parameter: KParameter,
        read: (Any) -> Any?,
        allowFallbackConstant: Boolean,
    ): Boolean? {
        val paramName = parameter.name ?: return null
        val instance = buildKotlin(type) ?: return null
        val current = attempt { read(instance) }
        val given = attempt { StateSnapshotProbe.distinctForKType(parameter.type, current, 0, type.bindings) }
            ?: return null
        val other = buildKotlin(type, mapOf(paramName to given)) ?: return null
        val changed = StateSnapshotProbe.snapshotOf(type, other) ?: return null
        return attempt {
            StateSnapshotProbe.verdictOf(
                read,
                other,
                current,
                StateSnapshotProbe.snapshotOf(type, instance),
                changed,
                allowFallbackConstant,
            )
        }
    }

    @Suppress("ReturnCount")
    private fun roundTripsJava(
        type: JavaType,
        name: String,
        read: (Any) -> Any?,
        allowFallbackConstant: Boolean,
    ): Boolean? {
        val base = javaBaseline(type) ?: return null
        val fallback = allowFallbackConstant && !Modifier.isPublic(base.ctor.modifiers)
        val current = attempt { read(base.instance) }
        val unchanged = StateSnapshotProbe.snapshotOf(type, base.instance)
        for (index in candidateJavaIndices(base.ctor, name)) {
            val given = distinctJavaArg(base.paramTypes[index], current, base.baseArgs[index]) ?: continue
            val other = invokeJava(base.ctor, base.baseArgs.copyOf().apply { this[index] = given }) ?: continue
            if (StateSnapshotProbe.valuesEqual(attempt { read(other) }, current)) continue
            val changed = StateSnapshotProbe.snapshotOf(type, other) ?: return null
            return attempt {
                StateSnapshotProbe.verdictOf(read, other, current, unchanged, changed, fallback)
            }
        }
        return null
    }

    private fun kotlinMaker(
        ownerType: JavaType,
        declaring: Class<*>,
        name: String,
        read: (Any) -> Any?,
    ): ((Any?) -> Any?)? {
        val ctor = attempt { ownerType.rawClass.kotlin.primaryConstructor } ?: return null
        val paramName = resolveKotlinParamName(ownerType, ctor, declaring, name, read) ?: return null
        return { candidate -> buildKotlin(ownerType, mapOf(paramName to candidate)) }
    }

    private fun resolveKotlinParamName(
        ownerType: JavaType,
        ctor: KFunction<Any>,
        declaring: Class<*>,
        name: String,
        read: (Any) -> Any?,
    ): String? {
        ctor.parameters.firstOrNull { it.name == name }?.name?.let { return it }
        if (declaring == ownerType.rawClass) return null
        val instance = buildKotlin(ownerType) ?: return null
        val current = attempt { read(instance) }
        for (parameter in ctor.parameters) {
            val candidateName = parameter.name ?: continue
            val given = attempt {
                StateSnapshotProbe.distinctForKType(parameter.type, current, 0, ownerType.bindings)
            } ?: continue
            val other = buildKotlin(ownerType, mapOf(candidateName to given)) ?: continue
            if (!StateSnapshotProbe.valuesEqual(attempt { read(other) }, current)) return candidateName
        }
        return null
    }

    private fun javaMakerAndBaseline(
        ownerType: JavaType,
        name: String,
        read: (Any) -> Any?,
    ): Pair<(Any?) -> Any?, () -> Any?>? {
        val base = javaBaseline(ownerType) ?: return null
        val current = attempt { read(base.instance) }
        val index = candidateJavaIndices(base.ctor, name).firstOrNull { i ->
            val given = distinctJavaArg(base.paramTypes[i], current, base.baseArgs[i]) ?: return@firstOrNull false
            val other = invokeJava(base.ctor, base.baseArgs.copyOf().apply { this[i] = given })
                ?: return@firstOrNull false
            !StateSnapshotProbe.valuesEqual(attempt { read(other) }, current)
        } ?: return null
        val make: (Any?) -> Any? = { candidate ->
            invokeJava(base.ctor, base.baseArgs.copyOf().apply { this[index] = candidate })
        }
        val baseline: () -> Any? = { invokeJava(base.ctor, base.baseArgs.copyOf()) }
        return make to baseline
    }

    private class JavaBaseline(
        val ctor: Constructor<*>,
        val baseArgs: Array<Any?>,
        val paramTypes: List<JavaType>,
        val instance: Any,
    )

    private fun javaBaseline(type: JavaType): JavaBaseline? {
        val tf = StateJson.mapper.typeFactory
        val ctors = type.rawClass.declaredConstructors
            .filter { !it.isSynthetic && it.parameterCount > 0 }
            .sortedWith(
                compareByDescending<Constructor<*>> { Modifier.isPublic(it.modifiers) }
                    .thenByDescending { it.parameterCount },
            )
        for (ctor in ctors) {
            val paramTypes = ctor.genericParameterTypes.map { tf.resolveMemberType(it, type.bindings) }
            val args = Array<Any?>(paramTypes.size) { index ->
                val pt = paramTypes[index]
                StateSnapshotProbe.distinctForJavaType(pt, null, 0)
                    ?: StateSnapshotProbe.instantiate(pt, 1)
                    ?: if (!pt.isPrimitive) null else return@Array null
            }
            if (args.indices.any { args[it] == null && paramTypes[it].isPrimitive }) continue
            val instance = invokeJava(ctor, args) ?: continue
            return JavaBaseline(ctor, args, paramTypes, instance)
        }
        return null
    }

    private fun candidateJavaIndices(ctor: Constructor<*>, name: String): List<Int> {
        val named = ctor.parameters.indexOfFirst { it.isNamePresent && it.name == name }
        return if (named >= 0) {
            listOf(named) + ctor.parameters.indices.filter { it != named }
        } else {
            ctor.parameters.indices.toList()
        }
    }

    private fun distinctJavaArg(paramType: JavaType, current: Any?, baseArg: Any?): Any? {
        val fromCurrent = StateSnapshotProbe.distinctForJavaType(paramType, current, 0)
        if (fromCurrent != null && !StateSnapshotProbe.valuesEqual(fromCurrent, baseArg)) return fromCurrent
        return StateSnapshotProbe.distinctForJavaType(paramType, baseArg, 0)
    }

    private fun invokeJava(ctor: Constructor<*>, args: Array<Any?>): Any? = attempt {
        ctor.isAccessible = true
        ctor.newInstance(*args)
    }

    private fun buildKotlin(type: JavaType, given: Map<String, Any?> = emptyMap()): Any? =
        StateSnapshotProbe.instantiateKotlin(type, 0, given)
            ?.also { StateSnapshotProbe.initializeLateinitVars(it, type, 0) }
}
