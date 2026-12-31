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

package me.ahoo.wow.spi.json

import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException

/** What a store says of stored JSON, a schedule's rule, that a later version of Wow wrote and this one cannot read. */
@InternalWowApi
object UnreadableJson {
    /**
     * The field and the value, for a WARN log, of the stored JSON at [prefix] that [failure] says this version cannot
     * read: a later version's type (`<prefix>.type`), an unknown value of an enumeration (`<prefix>.misfire`), or the
     * exception's simple name. It never quotes any other stored text, which may be the domain's data.
     */
    fun forWarning(failure: JacksonException, prefix: String): Pair<String, String> = when (failure) {
        is InvalidTypeIdException -> "$prefix.type" to failure.typeId.toString()
        is InvalidFormatException -> {
            val path = failure.path.joinToString(".") { it.propertyName ?: "${it.index}" }
            val field = if (path.isEmpty()) prefix else "$prefix.$path"
            val value = if (failure.targetType?.isEnum == true) "${failure.value}" else failure.javaClass.simpleName
            field to value
        }
        else -> prefix to failure.javaClass.simpleName
    }
}
