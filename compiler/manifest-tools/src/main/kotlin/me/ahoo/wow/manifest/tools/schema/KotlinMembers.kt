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

package me.ahoo.wow.manifest.tools.schema

import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import kotlin.reflect.KProperty
import kotlin.reflect.KType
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
     * The getter of [member]'s property: a Kotlin field's, through Kotlin reflection, which knows a mangled name (a
     * property of a value class's type: `getPhone-eZjBDos`) where a bean name would find a supertype's getter or
     * none; a Java record component's canonical accessor (`phone`); a Java bean field's getter (`getPhone`); a
     * getter's own. Null for a field without a getter.
     */
    fun getterOf(member: MemberScope<*, *>): Method? = if (member is FieldScope) {
        propertyOf(member)?.javaGetter
            ?: member.declaringType.erasedType.takeIf(Class<*>::isRecord)
                ?.recordComponents?.firstOrNull { it.name == member.declaredName }?.accessor
            ?: member.findGetter()?.rawMember
    } else {
        (member as MethodScope).rawMember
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
