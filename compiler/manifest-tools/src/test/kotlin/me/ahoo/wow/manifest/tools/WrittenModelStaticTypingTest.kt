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
import me.ahoo.wow.manifest.tools.model.DynamicTypingProbe
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.model.liftsStaticContent
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonGenerator
import tools.jackson.databind.DatabindException
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.ToStringSerializer
import java.util.Optional

/** [WoHeld] written as its declared type, by the property's `typing`: Jackson writes the interface's getters only. */
class WoStaticHolder(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: WoHeld)

/** The same for each element of a list, and for an `Optional`'s content. */
class WoStaticHolders(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: List<WoHeld>)

class WoStaticMaybe(@get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val held: Optional<WoHeld>)

/** The same by the holder class's own `typing`, for each of its properties. */
@JsonSerialize(typing = JsonSerialize.Typing.STATIC)
class WoStaticClass(val held: WoHeld)

@JsonSerialize(typing = JsonSerialize.Typing.STATIC)
class WoStaticClassMaybe(val held: Optional<WoHeld>)

/**
 * A list and an `Optional` of [WoHeld], each written as each value's class by one property and as its declared type by
 * the other: Jackson keeps one serializer of each type, built for whichever position it resolves first.
 */
class WoBothHolders(
    val plain: List<WoHeld>,
    @get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val static: List<WoHeld>,
)

class WoBothMaybe(
    val plain: Optional<WoHeld>,
    @get:JsonSerialize(typing = JsonSerialize.Typing.STATIC) val static: Optional<WoHeld>,
)

/** A list and an `Optional` of [WoHeld] written as each value's class by the property's own `typing`. */
class WoDynamicHolders(@get:JsonSerialize(typing = JsonSerialize.Typing.DYNAMIC) val held: List<WoHeld>)

class WoDynamicMaybe(@get:JsonSerialize(typing = JsonSerialize.Typing.DYNAMIC) val held: Optional<WoHeld>)

/**
 * A list of [WoHeld] whose holder class's `typing` is `DYNAMIC`: its property has no serialization type, and its list,
 * built static under `USE_STATIC_TYPING`, keeps its content static on Jackson 3.2 too (no `typing` of the property's).
 */
@JsonSerialize(typing = JsonSerialize.Typing.DYNAMIC)
class WoDynamicClassHolders(val held: List<WoHeld>)

/** A serializer that writes nothing: a Jackson that does not answer the static-typing probe. */
class WoRefusingProbe : ValueSerializer<Any>() {
    override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
        ctxt.reportMappingProblem("refused")
    }
}

/**
 * Where a value is written as its declared type, not as its own class, as Jackson decides it at each position: by a
 * property's or its class's `typing`, an `as`, the mapper's `USE_STATIC_TYPING`, and where the two Jacksons Wow runs on
 * differ, as the one at hand writes ([liftsStaticContent]).
 */
class WrittenModelStaticTypingTest {
    /**
     * [node] is [WoHeld]'s object, its getters written, the class it is read as read: `number` read and written
     * nowhere.
     */
    private fun assertLosesNumber(model: WrittenModel, node: WrittenNode, holder: String) {
        val held = checkNotNull(model.objectOf(node)) { "$holder: $node" }
        held.type.rawClass.assert().describedAs(holder).isEqualTo(WoHeld::class.java)
        held.property("holder")!!.let { it.written to it.read }.assert().describedAs(holder)
            .isEqualTo(true to WrittenNode.Read.CREATOR)
        held.property("number")!!.let { it.written to it.read }.assert().describedAs(holder)
            .isEqualTo(false to WrittenNode.Read.CREATOR)
    }

    @Test
    fun `an abstract type written as its declared type is that type's object, read as its reader reads it`() {
        fun heldOf(model: WrittenModel) = model.objectOf(model.root)!!.property("held")!!.node
        listOf(WoStaticHolder::class.java, WoStaticClass::class.java).forEach { holder ->
            WrittenModel.of(holder).let { assertLosesNumber(it, heldOf(it), holder.name) }
        }
        WrittenModel.of(WoStaticHolders::class.java).let {
            assertLosesNumber(it, (heldOf(it) as WrittenNode.Array).element, "WoStaticHolders")
        }
        WrittenModel.of(WoStaticMaybe::class.java).let {
            assertLosesNumber(it, (heldOf(it) as WrittenNode.Reference).content, "WoStaticMaybe")
        }
        // Class-level static typing on a reference depends on Jackson's serializer cache order (#8096 item 7).
        WrittenModel.of(WoStaticClassMaybe::class.java).let {
            (heldOf(it) as WrittenNode.Unknown).reason.assert().contains("serialization order")
        }
        // A writer that writes every property as its declared type.
        val static = StateJson.mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()
        WrittenModel.of(WoHolder::class.java, static, StateJson.mapper).let {
            assertLosesNumber(it, heldOf(it), "WoHolder, USE_STATIC_TYPING")
        }
        // Jackson writes the interface's getters only, and its reader needs what they leave out.
        StateJson.mapper.writeValueAsString(WoStaticHolder(WoCard("h", "n"))).assert()
            .isEqualTo("""{"held":{"holder":"h"}}""")
        assertThrows<DatabindException> {
            StateJson.mapper.readValue("""{"held":{"holder":"h"}}""", WoStaticHolder::class.java)
        }
    }

    @Test
    fun `whether DYNAMIC typing lifts a container's static content is asked of Jackson, its declared type if unsaid`() {
        // The Jackson the tests run on (3.1 in test, 3.2 in testOnSpringdocJackson) answers as it writes.
        val static = StateJson.mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()
        val written = static.writeValueAsString(WoDynamicHolders(listOf(WoCard("h", "n"))))
        liftsStaticContent(JsonMapper.builder().enable(MapperFeature.USE_STATIC_TYPING).build()).assert()
            .isEqualTo(written == """{"held":[{"holder":"h","number":"n"}]}""")
        // One that writes the probe otherwise, or not at all: the content is its declared type's.
        listOf<ValueSerializer<Any>>(ToStringSerializer.instance, WoRefusingProbe()).forEach { serializer ->
            val module = SimpleModule().addSerializer(DynamicTypingProbe::class.java, serializer)
            liftsStaticContent(JsonMapper.builder().addModule(module).build()).assert().describedAs("$serializer")
                .isFalse()
        }
    }

    @Test
    fun `each position is written as its declared type or as each value's class as Jackson decides it there`() {
        // Jackson keeps one serializer of a container or reference type, static or not, built for the position it
        // resolves first; the walk's own lookups build one for a position Jackson resolves only as it writes a value.
        fun assertReadAsCard(node: WrittenNode, at: String) {
            val union = node as WrittenNode.Union
            union.readAs.assert().describedAs(at).isTrue()
            union.branches.single().node.type.rawClass.assert().describedAs(at).isEqualTo(WoCard::class.java)
        }
        fun propertyOf(model: WrittenModel, name: String) = model.objectOf(model.root)!!.property(name)!!.node
        WrittenModel.of(WoBothHolders::class.java, StateJson.mapper.rebuild().build()).let {
            assertReadAsCard((propertyOf(it, "plain") as WrittenNode.Array).element, "WoBothHolders.plain")
            assertLosesNumber(it, (propertyOf(it, "static") as WrittenNode.Array).element, "WoBothHolders.static")
        }
        WrittenModel.of(WoBothMaybe::class.java, StateJson.mapper.rebuild().build()).let {
            assertReadAsCard((propertyOf(it, "plain") as WrittenNode.Reference).content, "WoBothMaybe.plain")
            assertLosesNumber(it, (propertyOf(it, "static") as WrittenNode.Reference).content, "WoBothMaybe.static")
        }
        // A list of WoHeld the walk looked up first as a map's value, written as each value's class.
        val shared = StateJson.mapper.rebuild().build()
        WrittenModel.of(WoMapAs::class.java, shared)
        WrittenModel.of(WoStaticHolders::class.java, shared).let {
            val element = (propertyOf(it, "held") as WrittenNode.Array).element
            assertLosesNumber(it, element, "WoStaticHolders after WoMapAs")
        }
        // Under USE_STATIC_TYPING, a property's DYNAMIC typing leaves its Optional's content dynamic, and its list's
        // elements static on Jackson 3.1 (Boot's), each value's class on 3.2 (the one springdoc lifts an application
        // to): the model answers as the Jackson it runs on writes.
        val static = StateJson.mapper.rebuild().enable(MapperFeature.USE_STATIC_TYPING).build()
        val card = WoCard("h", "n")
        WrittenModel.of(WoDynamicHolders::class.java, static, StateJson.mapper).let {
            val element = (propertyOf(it, "held") as WrittenNode.Array).element
            val written = static.writeValueAsString(WoDynamicHolders(listOf(card)))
            if (written == """{"held":[{"holder":"h"}]}""") {
                assertLosesNumber(it, element, "WoDynamicHolders")
            } else {
                written.assert().isEqualTo("""{"held":[{"holder":"h","number":"n"}]}""")
                assertReadAsCard(element, "WoDynamicHolders")
            }
        }
        WrittenModel.of(WoDynamicClassHolders::class.java, static, StateJson.mapper).let {
            val element = (propertyOf(it, "held") as WrittenNode.Array).element
            assertLosesNumber(it, element, "WoDynamicClassHolders, USE_STATIC_TYPING")
        }
        WrittenModel.of(WoBothHolders::class.java, static, StateJson.mapper).let {
            assertLosesNumber(it, (propertyOf(it, "plain") as WrittenNode.Array).element, "WoBothHolders.plain, static")
        }
        WrittenModel.of(WoDynamicMaybe::class.java, static, StateJson.mapper).let {
            assertReadAsCard((propertyOf(it, "held") as WrittenNode.Reference).content, "WoDynamicMaybe")
        }
        // What Jackson writes of each.
        static.writeValueAsString(WoDynamicClassHolders(listOf(card))).assert()
            .isEqualTo("""{"held":[{"holder":"h"}]}""")
        static.writeValueAsString(WoBothHolders(listOf(card), listOf(card))).assert()
            .isEqualTo("""{"plain":[{"holder":"h"}],"static":[{"holder":"h"}]}""")
        static.writeValueAsString(WoDynamicMaybe(Optional.of(card))).assert()
            .isEqualTo("""{"held":{"holder":"h","number":"n"}}""")
        StateJson.mapper.rebuild().build().writeValueAsString(WoBothHolders(listOf(card), listOf(card))).assert()
            .isEqualTo("""{"plain":[{"holder":"h","number":"n"}],"static":[{"holder":"h"}]}""")
        StateJson.mapper.rebuild().build().writeValueAsString(WoBothMaybe(Optional.of(card), Optional.of(card)))
            .assert().isEqualTo("""{"plain":{"holder":"h","number":"n"},"static":{"holder":"h"}}""")
    }
}
