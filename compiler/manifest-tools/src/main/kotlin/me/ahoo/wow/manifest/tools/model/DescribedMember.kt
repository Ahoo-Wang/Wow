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

import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.jvm.javaGetter

/**
 * The member a schema describes a property by, whichever generator writes the schema: the field that holds it, or the
 * getter of a computed one. [described] is the class whose schema is written, which may inherit the member, and
 * [schemaName] the property's name in it. What the shared rules ask of a property (its words, its default, its query
 * keywords, whether it is required) they ask of this.
 */
internal class DescribedMember(
    val described: Class<*>,
    val member: Member,
    val schemaName: String,
    beanGetterOf: () -> Method?,
) {
    /** The class that declares the member. */
    val declaring: Class<*> get() = member.declaringClass

    /** The field that holds the property; null for a computed one. */
    val field: Field? get() = member as? Field

    /** The class the JVM holds the value as, a type parameter as its bound. */
    val type: Class<*> get() = (member as? Field)?.type ?: (member as Method).returnType

    /** The Kotlin property behind the member; null for a member of a Java class. */
    val property: KProperty<*>? by lazy { KotlinMembers.propertyOf(member) }

    /** The property's Kotlin type, which tells the nullability of the value and of its type arguments. */
    val kotlinType: KType? get() = property?.returnType

    /** The JavaBean getter of a field (`getX`, `isX`), which may sit in a class that inherits it; null for a getter. */
    val beanGetter: Method? by lazy { if (member is Field) beanGetterOf() else null }

    /**
     * All distinct getters and Java record component accessors of the property: a Kotlin field's `javaGetter`
     * (which knows a mangled name such as `getPhone-eZjBDos`); for a Java record component, both its canonical
     * component accessor (`phone`) and any JavaBean getter (`getPhone`/`isPhone`) the record also declares (for
     * example, when implementing a bean-style interface); for a non-record Java field, its bean getter; for a getter
     * member, itself. Empty for a field with none.
     */
    val getters: List<Method> by lazy {
        val held = field ?: return@lazy listOf(member as Method)
        property?.javaGetter?.let(::listOf)
            ?: listOfNotNull(KotlinMembers.recordAccessorOf(declaring, held.name), beanGetter).distinct()
    }

    /**
     * The name of the property as its source declares it: the field's, a computed Kotlin property's (`total`, not its
     * getter `getTotal`), and a Java getter's own name.
     */
    val name: String get() = if (member is Field) member.name else property?.name ?: member.name

    companion object {
        /** The property of [described] named [schemaName] that [member] holds, its getter found in the hierarchy. */
        fun of(described: Class<*>, member: Member, schemaName: String): DescribedMember =
            DescribedMember(described, member, schemaName) { beanGetterOf(described, member.name) }

        /** The public getter of the field [name] by its JavaBean names, in [type] or the nearest supertype with one. */
        private fun beanGetterOf(type: Class<*>, name: String): Method? {
            val names = beanGetterNames(name)
            return (sequenceOf(type) + OverriddenMembers.supertypes(type).asSequence())
                .flatMap { it.declaredMethods.asSequence() }
                .firstOrNull {
                    it.name in names && it.parameterCount == 0 && !it.isSynthetic &&
                        Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers)
                }
        }

        private fun beanGetterNames(name: String): Set<String> = buildSet {
            val capitalised = name.replaceFirstChar { it.uppercaseChar() }
            add("get$capitalised")
            add("is$capitalised")
            if (name.getOrNull(1)?.isUpperCase() == true) {
                add("get$name")
                add("is$name")
            }
            if (name.startsWith("is") && name.getOrNull(2)?.isUpperCase() == true) add(name)
        }
    }
}
