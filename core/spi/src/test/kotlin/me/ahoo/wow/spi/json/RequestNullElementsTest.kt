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

import com.fasterxml.jackson.annotation.JsonAnySetter
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import java.util.Optional

/**
 * Where a request's body may give a `null` for an element or a value its class says is never null, and where it is
 * refused: what `reference/json-values.md` tells authors to check themselves. Jackson and its Kotlin module decide it;
 * a shape that moves from one side to the other changes that page.
 */
class RequestNullElementsTest {
    data class ListHolder(val items: List<String>)

    data class MapHolder(val labels: Map<String, String>)

    data class NestedHolder(val rows: List<List<String>>)

    data class Page<T>(val items: List<T>)

    data class PageHolder(val page: Page<String>)

    data class BoundBox<T : Any>(val value: T)

    data class HoldsBoundBox(val box: BoundBox<String>)

    data class OpenBox<T>(val value: T)

    data class HoldsOpenBox(val box: OpenBox<String>)

    data class NullableInnerList(val rows: List<List<String>?>)

    data class NullableInnerMap(val groups: Map<String, List<String>?>)

    data class OptionalListHolder(val items: Optional<List<String>>)

    @JvmInline
    value class ValueTags(val items: List<String>)

    data class ValueTagsHolder(val tags: ValueTags)

    @JvmInline
    value class ValueLabels(val labels: Map<String, String>)

    data class ValueLabelsHolder(val tags: ValueLabels)

    class TagList : ArrayList<String>()

    data class SubclassListHolder(val tags: TagList)

    class BodyVarListHolder {
        var items: List<String> = emptyList()
    }

    class BodyVarMapHolder {
        var labels: Map<String, String> = emptyMap()
    }

    class AnySetterMapHolder {
        @JsonAnySetter
        val extra: MutableMap<String, String> = linkedMapOf()
    }

    class AnySetterFunctionHolder {
        val extra: MutableMap<String, String?> = linkedMapOf()

        @JsonAnySetter
        fun put(key: String, value: String?) {
            extra[key] = value
        }
    }

    private val failures = JsonReadFailures(WowJson.mapper)

    private fun <T : Any> read(type: Class<T>, body: String): T =
        failures.requestReader.forType(type).readValue(body)

    /** What a client is told of [body], which does not read as [type]. */
    private fun refusal(type: Class<*>, body: String): JsonReadFailure {
        val failure = assertThrows<JacksonException> { read(type, body) }
        return checkNotNull(failures.of(WowJson.mapper.readTree(body), type, failure))
    }

    @Test
    fun `a null in a constructor parameter's own collection or map should be refused`() {
        listOf(
            ListHolder::class.java to """{"items":["a",null]}""",
            MapHolder::class.java to """{"labels":{"k":null}}""",
            NestedHolder::class.java to """{"rows":[["a"],[null]]}""",
            PageHolder::class.java to """{"page":{"items":[null]}}""",
        ).forEach { (type, body) ->
            runCatching { read(type, body) }.exceptionOrNull().assert().describedAs(type.simpleName)
                .isInstanceOf(JacksonException::class.java)
        }
    }

    @Test
    fun `a null of a type parameter bounded by Any should be refused, told at the object that holds it`() {
        val violation = refusal(HoldsBoundBox::class.java, """{"box":{"value":null}}""")
        // Kotlin's own check of the constructor's parameter fails, not Jackson's of the property: it names the object.
        violation.path.assert().isEqualTo("box")
        violation.reason.assert().isEqualTo(JsonReadFailure.Reason.INVALID_FORMAT)
        violation.message.assert().isEqualTo("Not a valid value of its type, given an object.")
    }

    @Test
    fun `a null of an open type parameter should be read, whatever its argument`() {
        val box: OpenBox<*> = read(HoldsOpenBox::class.java, """{"box":{"value":null}}""").box
        box.value.assert().isNull()
    }

    @Test
    fun `a null should be read in each shape the documentation tells authors to check`() {
        fun first(items: Collection<*>): Any? = items.first()
        first(read(NullableInnerList::class.java, """{"rows":[[null]]}""").rows.single().orEmpty()).assert().isNull()
        first(read(NullableInnerMap::class.java, """{"groups":{"k":[null]}}""").groups.getValue("k").orEmpty())
            .assert().isNull()
        first(read(OptionalListHolder::class.java, """{"items":[null]}""").items.get()).assert().isNull()
        first(read(ValueTagsHolder::class.java, """{"tags":[null]}""").tags.items).assert().isNull()
        first(read(ValueLabelsHolder::class.java, """{"tags":{"k":null}}""").tags.labels.values).assert().isNull()
        first(read(SubclassListHolder::class.java, """{"tags":[null]}""").tags).assert().isNull()
        first(read(BodyVarListHolder::class.java, """{"items":[null]}""").items).assert().isNull()
        first(read(BodyVarMapHolder::class.java, """{"labels":{"k":null}}""").labels.values).assert().isNull()
    }

    @Test
    fun `a null entry should reach an any-setter, whatever the map it fills says of its values`() {
        val filled: Map<String, *> = read(AnySetterMapHolder::class.java, """{"k":null}""").extra
        filled.containsKey("k").assert().isTrue()
        filled["k"].assert().isNull()
        val put = read(AnySetterFunctionHolder::class.java, """{"k":null}""").extra
        put.containsKey("k").assert().isTrue()
        put["k"].assert().isNull()
    }
}
