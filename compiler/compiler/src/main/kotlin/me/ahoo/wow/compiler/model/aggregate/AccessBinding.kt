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

package me.ahoo.wow.compiler.model.aggregate

import com.google.devtools.ksp.symbol.KSFile
import me.ahoo.wow.compiler.model.KotlinNames
import me.ahoo.wow.manifest.QueryFieldNames

/**
 * An access attribute of an aggregate, a state member marked `@Access`: the generated model reads it in
 * `access(<State>Access.<constant>) { state -> … }`. [member] is the member's name and [property] whether it is a
 * property, read without a call; [name] the attribute's published name; [valueType] the Kotlin class of each value
 * (`kotlin.String`, an enum's qualified name); [type] its Manifest type (`STRING`, `INTEGER`, `BOOLEAN`); [multiple]
 * whether it holds several values and [nullable] whether a single one may be absent; [internalValue] whether the class
 * of its values is internal, so its reference is. A member whose values are a value class wrapping one of those
 * (`@JvmInline value class DepartmentId(val value: String)`) publishes the wrapped value, which [unwrap], the value
 * class's property, reads. [originFiles] lists the source files of any type aliases, value classes, or enums referenced
 * by the attribute's type so KSP regenerates `<State>Access` when any of them changes.
 */
internal data class AccessBinding(
    val member: String,
    val property: Boolean,
    val name: String,
    val valueType: String,
    val type: String,
    val multiple: Boolean,
    val internalValue: Boolean = false,
    val nullable: Boolean = false,
    val unwrap: String? = null,
    val originFiles: List<KSFile> = emptyList(),
) {
    /** The constant of `<State>Access` that holds its reference: [name] in upper snake case, as a query field's. */
    val constant: String get() = QueryFieldNames.upperSnake(name)

    /** How the generated model reads the attribute's value from `state`: the member, its value classes unwrapped. */
    val read: String
        get() {
            val member = KotlinNames.quoted(member).let { if (property) "state.$it" else "state.$it()" }
            val unwrap = unwrap?.let(KotlinNames::quoted)
            return when {
                unwrap == null -> member
                multiple -> "$member.map { it.$unwrap }"
                nullable -> "$member?.$unwrap"
                else -> "$member.$unwrap"
            }
        }
}
