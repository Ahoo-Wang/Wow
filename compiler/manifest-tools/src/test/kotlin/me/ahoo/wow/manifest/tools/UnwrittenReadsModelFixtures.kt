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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import tools.jackson.databind.annotation.JsonDeserialize

// Fixtures of the model's rows (WrittenModelOpenTest, GrowingTypesTest). `Knock` reads a constructor parameter (`pin`)
// no getter writes, so a walk that reaches it says so.

/** A type whose arguments grow only through a private field Jackson never reads: not growing. */
class UrPrivatelyGrowing<T>(val value: String) {
    private val cache: MutableMap<String, UrPrivatelyGrowing<List<T>>> = mutableMapOf()

    fun cached(): Int = cache.size
}

/** A type whose arguments grow only through a getter marked `@JsonIgnore`: not growing, so its reads are checked. */
class UrIgnoredDeeper<T>(val value: T, @param:JsonProperty(access = WRITE_ONLY) val secret: String) {
    @get:JsonIgnore
    val deeper: UrIgnoredDeeper<List<T>>? get() = null
}

/** A non-final class whose serializer, built apart from its holder's, holds a final growing type. */
open class UrOpenMid(val deep: WmDeep<String>?)

class UrHoldsOpenMid(val mid: UrOpenMid)

/** A list read with the class each element is read as named on the property (`contentAs`). */
class UrContentAs(val sku: String, @field:JsonDeserialize(contentAs = UrPlainImpl::class) val items: List<UrPlain>)

/** A list read `as` a concrete list, whose elements' class is read `as` a class inheriting a write-only field. */
class UrListAs(val sku: String, @field:JsonDeserialize(`as` = ArrayList::class) val items: List<UrField>)

/** A sealed type with one leaf and no type id. */
sealed class UrSingle {
    class Only(val knock: UnwrittenReadsTest.Knock) : UrSingle()
}

class UrHoldsSingle(val held: UrSingle)
