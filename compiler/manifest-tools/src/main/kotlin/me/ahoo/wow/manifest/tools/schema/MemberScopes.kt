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
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import java.lang.reflect.Method
import kotlin.reflect.KProperty
import kotlin.reflect.KType

/**
 * The member of victools' generator as the rules both generators share read it ([DescribedMember]): of the class being
 * described, which may inherit it, under the name the schema gives its property.
 */
internal fun MemberScope<*, *>.described(): DescribedMember =
    DescribedMember(declarationDetails.schemaTargetType.erasedType, rawMember, name) {
        (this as? FieldScope)?.findGetter()?.rawMember
    }

/** The Kotlin type of the property behind [member] ([DescribedMember.kotlinType]). */
internal fun KotlinMembers.typeOf(member: MemberScope<*, *>): KType? = propertyOf(member)?.returnType

/** The property behind [member], a field or a getter: the generator offers no other member. */
internal fun KotlinMembers.propertyOf(member: MemberScope<*, *>): KProperty<*>? = propertyOf(member.rawMember)

/** All distinct getters of [member]'s property ([DescribedMember.getters]). */
internal fun KotlinMembers.gettersOf(member: MemberScope<*, *>): List<Method> = member.described().getters

/** The name of [member]'s property as its source declares it ([DescribedMember.name]). */
internal fun KotlinMembers.nameOf(member: MemberScope<*, *>): String = member.described().name
