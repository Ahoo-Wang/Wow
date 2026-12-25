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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.NOT_OVERRIDABLE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.readsBack
import org.junit.jupiter.api.DynamicTest

/**
 * A [value] whose class holds a value class [of], and what the build is to make of it (#11049): refused [because] of it
 * at [place], or, with no such, built. The two are held to what Wow's JSON does of the value: a row that is refused does
 * not read back and one that builds does, so no refusal is wider than its reason. [isRead] says that one refused reads
 * back all the same: a creator of its author's is not asked, or a type id of its own stands here and not in a property,
 * and nothing would tell, or a body that takes no unknown property does not read it; null, that it may or may not, from
 * one run to the next.
 *
 * One refused is refused on each of [payloads], whether or not a schema is declared of the value class or of its
 * property, and builds on any other. One that builds, or builds there, does so once each of [declared], names of
 * classes or of their properties, has a schema.
 */
internal class ValueClassRow private constructor(
    private val value: Any,
    private val of: Class<*>?,
    private val because: String?,
    private val payloads: List<ValueClassPayload>,
    private val place: String,
    private val declared: List<String>,
    private val isRead: Boolean?,
) {
    private val type = value.javaClass
    private val schemas = (declared + listOfNotNull(of?.name)).associateWith { ANY_OBJECT }

    fun tests(): List<DynamicTest> = ValueClassPayload.entries.map { payload ->
        DynamicTest.dynamicTest("${type.simpleName}, ${payload.name.lowercase()}") {
            if (because != null && payload in payloads) {
                listOf(emptyMap(), schemas, mapOf(place to ANY_OBJECT)).forEach { overrides ->
                    outcomeOf(type, payload, overrides).orEmpty().assert().describedAs("$overrides")
                        .contains(place, checkNotNull(of).name, because, NOT_OVERRIDABLE)
                }
            } else {
                outcomeOf(type, payload, schemas).assert().describedAs("refused").isNull()
            }
        }
    } + listOfNotNull(isRead).map { expected ->
        DynamicTest.dynamicTest("${type.simpleName}, ${if (expected) "" else "not "}read back") {
            readsBack(value).assert().isEqualTo(expected)
        }
    }

    companion object {
        /** All but what a caller reads, by no rule of Wow's. */
        val READ = ValueClassPayload.entries - ValueClassPayload.RESPONSE

        fun refused(
            value: Any,
            of: Class<*>,
            because: String,
            payloads: List<ValueClassPayload> = ValueClassPayload.entries,
            place: String = "${value.javaClass.name}#v",
            isRead: Boolean? = false,
            declared: List<Class<*>> = emptyList(),
        ) = ValueClassRow(value, of, because, payloads, place, declared.map { it.name }, isRead)

        fun kept(value: Any, vararg declared: Class<*>, places: List<String> = emptyList()) =
            ValueClassRow(value, null, null, emptyList(), "", declared.map { it.name } + places, isRead = true)
    }
}
