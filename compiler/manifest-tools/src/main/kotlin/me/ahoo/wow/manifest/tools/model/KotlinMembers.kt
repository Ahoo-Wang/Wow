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

package me.ahoo.wow.manifest.tools.model

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.kotlinProperty

/**
 * The Kotlin property behind a schema property's member: a field's, or a getter's (a computed property, which has
 * no field). Its type says what the JVM type does not: whether the value is nullable, and the nullability of its
 * type arguments. Null for a member of a Java class, or one Kotlin reflection cannot read.
 */
internal object KotlinMembers {
    fun typeOf(member: MemberScope<*, *>): KType? = propertyOf(member)?.returnType

    /** The property behind [member], a field or a getter: the generator offers no other member. */
    fun propertyOf(member: MemberScope<*, *>): KProperty<*>? = propertyOf(member.rawMember)

    /** The property behind [member], a field or a getter of a Kotlin class, as a schema's or an unwrapped member's. */
    fun propertyOf(member: Member): KProperty<*>? = runCatching {
        if (member is Field) {
            member.takeIf { it.declaringClass.isKotlin() }?.kotlinProperty
        } else {
            val getter = member as Method
            getter.declaringClass.takeIf { it.isKotlin() }?.kotlin?.memberProperties?.firstOrNull { it.javaGetter == getter }
        }
    }.getOrNull()

    /**
     * The type of the property behind [member] as [owner] holds it, which may inherit it: the arguments [owner] binds
     * its supertypes' parameters to in their place, each with its own nullability. As its declaring class types it
     * where [owner] does not inherit it as a property of Kotlin's (a private one of a superclass, a Java class over a
     * Kotlin one); null for no member, or one no Kotlin property is behind.
     */
    fun boundTypeOf(owner: Class<*>, member: Member?): KType? {
        if (member == null) return null
        val property = propertyOf(member) ?: return null
        val inherited = member.declaringClass != owner && property.visibility != KVisibility.PRIVATE
        val held = if (inherited && owner.isKotlin()) {
            runCatching { owner.kotlin.memberProperties.firstOrNull { it.name == property.name } }.getOrNull()
        } else {
            null
        }
        return (held ?: property).returnType
    }

    /**
     * All distinct getters and Java record component accessors of [member]'s property: a Kotlin field's `javaGetter`
     * (which knows a mangled name such as `getPhone-eZjBDos`); for a Java record component, both its canonical
     * component accessor (`phone`) and any JavaBean getter (`getPhone`/`isPhone`) the record also declares (for
     * example, when implementing a bean-style interface); for a non-record Java field, its bean getter; for a getter
     * member, itself. Empty for a field with none.
     */
    fun gettersOf(member: MemberScope<*, *>): List<Method> = if (member is FieldScope) {
        val kotlinGetter = propertyOf(member)?.javaGetter
        if (kotlinGetter != null) {
            listOf(kotlinGetter)
        } else {
            val recordAccessor = recordAccessorOf(member.declaringType.erasedType, member.declaredName)
            listOfNotNull(recordAccessor, member.findGetter()?.rawMember).distinct()
        }
    } else {
        listOf((member as MethodScope).rawMember)
    }

    /**
     * The canonical accessor method of the Java record component named [name] on [type]; null when [type] is not a
     * record or declares no component of that name.
     */
    fun recordAccessorOf(type: Class<*>, name: String): Method? =
        if (type.isRecord) type.recordComponents.firstOrNull { it.name == name }?.accessor else null

    /**
     * The backing field and canonical accessor of the Java record component that [member] belongs to (either the
     * component's field or its accessor method); empty when [member] is not a component of a Java record.
     */
    fun recordComponentElementsOf(member: Member): List<AnnotatedElement> {
        val owner = member.declaringClass
        if (!owner.isRecord) return emptyList()
        val component = owner.recordComponents.firstOrNull {
            it.accessor == member || (member is Field && it.name == member.name)
        } ?: return emptyList()
        return listOf(owner.getDeclaredField(component.name), component.accessor)
    }

    /**
     * Merges annotations read from a Java record component's backing [field] and its canonical [accessor]: each
     * annotation `javac` copied equally onto both sites is kept once, while distinct or explicitly duplicated
     * annotations remain intact.
     */
    fun <T : Annotation> mergeRecordAnnotations(field: List<T>, accessor: List<T>): List<T> {
        val remaining = field.toMutableList()
        return field + accessor.filter { !remaining.remove(it) }
    }

    /**
     * The name of [member]'s property as its source declares it: the field's, a computed Kotlin property's (`total`,
     * not its getter `getTotal`), and a Java getter's own name.
     */
    fun nameOf(member: MemberScope<*, *>): String =
        if (member is FieldScope) member.declaredName else propertyOf(member)?.name ?: member.declaredName

    /** Whether a value declared as [type] takes null: marked so, or a platform type, which may hold it. */
    fun takesNull(type: KType): Boolean = type.isMarkedNullable || isPlatform(type)

    /**
     * Whether [type] is a platform type: one Kotlin infers from a Java declaration of no nullability (`String!`), which
     * may hold `null`. Kotlin reflection tells it by its rendering alone, a `!` after the type.
     */
    private fun isPlatform(type: KType): Boolean = type.toString().endsWith("!")

    private fun Class<*>.isKotlin(): Boolean = isAnnotationPresent(Metadata::class.java)
}
