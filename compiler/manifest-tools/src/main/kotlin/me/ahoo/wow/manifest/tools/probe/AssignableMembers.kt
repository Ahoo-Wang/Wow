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
import java.lang.reflect.Member
import java.lang.reflect.Modifier
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaSetter

/** A member a sourcing function can assign: [accessors] are its field, getter and setter. */
internal class Assignable(
    val declaring: Class<*>,
    val name: String,
    val valueType: Class<*>,
    val accessors: List<Member>,
    val transientField: Boolean = false,
    val snapshotSlot: StateSnapshotProbe.Slot? = null,
    val roundTripSlot: StateRoundTripProbe.Slot? = null,
)

/** The members of a class that a sourcing function can assign, which [UnheldStateMembers] asks of a state's objects. */
internal object AssignableMembers {
    /**
     * [ownerType]'s members assignable after construction, its own and its supertypes', each level read as it is
     * written with type parameters resolved against [ownerType]. A Kotlin property a subclass overrides is not one:
     * its accessors dispatch to the override, so nothing assigns its field.
     */
    fun of(ownerType: JavaType): List<Assignable> {
        val overridden = HashSet<String>()
        return generateSequence(ownerType.rawClass) { it.superclass }
            .takeWhile { !UnheldStateMembers.isPlatform(it) }
            .flatMap { level ->
                if (level.isAnnotationPresent(Metadata::class.java)) {
                    val own = kotlinAssignable(ownerType, level, overridden).toList()
                    overridden += level.kotlin.declaredMemberProperties.map { it.name }
                    own.asSequence()
                } else {
                    javaAssignable(ownerType, level)
                }
            }.toList()
    }

    private fun kotlinAssignable(ownerType: JavaType, level: Class<*>, overridden: Set<String>): Sequence<Assignable> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        return level.kotlin.declaredMemberProperties.asSequence()
            .filterIsInstance<KMutableProperty<*>>()
            .filter { it.visibility == KVisibility.PRIVATE || it.name !in overridden }
            .mapNotNull { property ->
                val field = attempt { property.javaField } ?: return@mapNotNull null
                val getter = attempt { property.javaGetter }
                val accessors = listOfNotNull(field, getter, attempt { property.javaSetter })
                // A `@JvmField` property has no getter; `@Transient` makes its field transient.
                val jvmFieldTransient = getter == null && Modifier.isTransient(field.modifiers)
                val valueType = StateSnapshotProbe.resolveKType(property.returnType, levelBindings)?.rawClass
                    ?: field.type
                val mutableProperty = property as? KMutableProperty1<*, *>
                val snapshotSlot = mutableProperty?.let { StateSnapshotProbe.kotlinSlot(ownerType, level, it, field) }
                val roundTripSlot = mutableProperty?.let { StateRoundTripProbe.kotlinSlot(ownerType, level, it, field) }
                Assignable(level, property.name, valueType, accessors, jvmFieldTransient, snapshotSlot, roundTripSlot)
            }
    }

    private fun javaAssignable(ownerType: JavaType, level: Class<*>): Sequence<Assignable> {
        val levelBindings = StateSnapshotProbe.bindingsOf(ownerType, level)
        return level.declaredFields.asSequence()
            .filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) }
            .map {
                val valueType = StateJson.mapper.typeFactory.resolveMemberType(it.genericType, levelBindings).rawClass
                Assignable(
                    level,
                    it.name,
                    valueType,
                    listOf(it),
                    snapshotSlot = StateSnapshotProbe.javaSlot(ownerType, level, it),
                    roundTripSlot = StateRoundTripProbe.javaSlot(ownerType, level, it),
                )
            }
    }
}
