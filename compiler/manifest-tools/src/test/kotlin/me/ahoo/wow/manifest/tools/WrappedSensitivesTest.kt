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

import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A value type that wraps a sensitive one: by its value, through a container its member is typed by, or at a level of
 * its own, which may tighten the wrapped one's and never loosen it; and a class that merely implements `Iterable`,
 * which Jackson writes as a bean, not as its elements.
 */
class WrappedSensitivesTest {
    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    value class Code(val value: String)

    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY)
    value class LooserClass(val code: Code)

    @JvmInline
    value class LooserMember(@get:Sensitive(SensitivityLevel.DISPLAY) val code: Code)

    data class LooserJsonValue(@JsonValue @get:Sensitive(SensitivityLevel.DISPLAY) val code: Code)

    data class LooserClassState(val value: LooserClass)

    data class LooserMemberState(val value: LooserMember)

    data class LooserJsonValueState(val value: LooserJsonValue)

    /** The wrapped level repeated with a mask of its own. */
    @JvmInline
    @Sensitive(SensitivityLevel.CONFIDENTIAL, mask = Mask(keepSuffix = 2))
    value class MaskedCode(val code: Code)

    data class MaskedCodeState(val value: MaskedCode)

    /**
     * A value type written as a container of a sensitive one: a value class's property, a `@JsonValue` member, a Java
     * `@JsonValue` method ([JavaCodeList], of [JavaCode]s, sensitive by their `@JsonValue` field).
     */
    @JvmInline
    value class Codes(val items: List<Code>)

    data class TaggedCodes(@JsonValue val items: Map<String, Code>)

    data class ContainerMembers(val codes: Codes, val tagged: TaggedCodes, val javaCodes: JavaCodeList)

    /** A type written as its own kind, through its `@JsonValue` member: its sensitivity is its own, none here. */
    data class Node(@JsonValue val children: List<Node>)

    data class Tree(val root: Node)

    /** Classes that implement `Iterable` and have a property: Jackson writes each as a bean, by its property. */
    class PhoneBook(val entries: List<Code>) : Iterable<Code> by entries

    class Bag<T>(val items: List<T>) : Iterable<T> by items

    data class Books(val book: PhoneBook, val bag: Bag<Code>, val other: PhoneBook, val otherBag: Bag<Code>)

    /** A collection that holds itself, written by a `@JsonValue` member: the walk through its elements ends. */
    class Chain : ArrayList<Chain>()

    data class Linked(@JsonValue val chain: Chain)

    data class LinkedState(val linked: Linked)

    private val overrides = mapOf(
        Code::class.java.name to """{"type":"string"}""",
        LooserJsonValue::class.java.name to """{"type":"string"}""",
        TaggedCodes::class.java.name to """{"type":"object","additionalProperties":{"type":"string"}}""",
        Node::class.java.name to """{"type":"array"}""",
        JavaCode::class.java.name to """{"type":"string"}""",
        JavaCodeList::class.java.name to """{"type":"array","items":{"type":"string"}}""",
        Linked::class.java.name to """{"type":"array"}""",
    )

    private fun complete(fragment: Manifest): Manifest = SchemaIntrospector(javaClass.classLoader, overrides)
        .complete(fragment)

    @Suppress("UNCHECKED_CAST")
    private fun propertiesOf(defs: Map<String, Any?>, type: String): Map<String, Map<String, Any?>> =
        SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), type)["properties"] as Map<String, Map<String, Any?>>

    private fun propertiesOf(type: Class<*>): Map<String, Map<String, Any?>> =
        propertiesOf(complete(stateFragment(type)).defs, type.name)

    private fun level(level: String) = mapOf("level" to level)

    @Test
    fun `a value type that loosens the level of the sensitive type it wraps should fail the generation`() {
        listOf(
            LooserClassState::class.java to LooserClass::class.java.name,
            LooserMemberState::class.java to "${LooserMember::class.java.name}.code",
            LooserJsonValueState::class.java to "${LooserJsonValue::class.java.name}.code",
        ).forEach { (state, declarer) ->
            assertThrows<IllegalStateException> { complete(stateFragment(state)) }.message.assert()
                .describedAs(declarer)
                .contains("@Sensitive on $declarer loosens", Code::class.java.name, "CONFIDENTIAL to DISPLAY")
        }
    }

    @Test
    fun `a value type that repeats the level of the sensitive type it wraps should mark it with its own mask`() {
        val value = propertiesOf(MaskedCodeState::class.java)["value"]!!
        value["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        value["x-wow-mask"].assert().isEqualTo(mapOf("keepPrefix" to 0, "keepSuffix" to 2))
    }

    @Test
    fun `a value type written as a container of a sensitive type should be sensitive as the container is`() {
        val properties = propertiesOf(ContainerMembers::class.java)
        properties["codes"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["tagged"]!!["x-wow-sensitive"].assert().isEqualTo(level("confidential"))
        properties["javaCodes"]!!["x-wow-sensitive"].assert().isEqualTo(level("display"))
    }

    @Test
    fun `a type written through its own kind should end the walk, sensitive by nothing`() {
        propertiesOf(Tree::class.java)["root"]!!.containsKey("x-wow-sensitive").assert().isFalse()
    }

    @Test
    fun `a class implementing Iterable should be written as a bean and marked by its own property, not as its elements`() {
        StateJson.mapper.writeValueAsString(PhoneBook(listOf(Code("c-1")))).assert()
            .isEqualTo("""{"entries":["c-1"]}""")
        val defs = complete(stateFragment(Books::class.java)).defs
        val books = propertiesOf(defs, Books::class.java.name)
        listOf("book", "bag").forEach { name ->
            books[name]!!.containsKey("x-wow-sensitive").assert().describedAs(name).isFalse()
        }
        propertiesOf(defs, PhoneBook::class.java.name)["entries"]!!["x-wow-sensitive"].assert()
            .isEqualTo(level("confidential"))
        propertiesOf(defs, "${Bag::class.java.name}(${Code::class.java.name})")["items"]!!["x-wow-sensitive"].assert()
            .isEqualTo(level("confidential"))
    }

    @Test
    fun `a collection that holds itself should end the walk through its elements`() {
        propertiesOf(LinkedState::class.java)["linked"]!!.containsKey("x-wow-sensitive").assert().isFalse()
    }
}
