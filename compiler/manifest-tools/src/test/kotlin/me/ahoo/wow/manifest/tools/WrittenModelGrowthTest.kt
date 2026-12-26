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
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.ser.std.ToStringSerializer
import kotlin.reflect.full.memberProperties

/** A type id, and subclasses whose property writes the type by a serializer of its own: a value's, its elements'. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
@JsonSubTypes(
    JsonSubTypes.Type(WgTypedLeaf::class, name = "leaf"),
    JsonSubTypes.Type(WgTypedList::class, name = "list"),
)
abstract class WgTyped<T>

class WgTypedLeaf<T>(
    @get:JsonSerialize(using = ToStringSerializer::class)
    @param:JsonDeserialize(using = WgTypedReader::class)
    val next: WgTyped<List<T>>?,
) : WgTyped<T>() {
    override fun toString(): String = "leaf"
}

class WgTypedList<T>(
    @get:JsonSerialize(contentUsing = ToStringSerializer::class)
    @param:JsonDeserialize(contentUsing = WgTypedReader::class)
    val next: List<WgTyped<List<T>>>,
) : WgTyped<T>() {
    override fun toString(): String = "list"
}

class WgTypedReader : ValueDeserializer<WgTyped<*>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WgTyped<*> = WgTypedLeaf<String>(null)
}

class WgHoldsTyped(val typed: WgTyped<String>)

/** A value read by a deserializer of its property's own, which [self]'s writer leaves out: there it is only read. */
class WgLoop<T>(
    val value: T?,
    @get:JsonSerialize(using = ToStringSerializer::class)
    @param:JsonDeserialize(using = WgLoopReader::class)
    val next: WgLoop<List<T>>?,
    @get:JsonIgnoreProperties("next")
    val self: WgLoop<T>?,
) {
    override fun toString(): String = "loop"
}

class WgLoopReader : ValueDeserializer<WgLoop<*>>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WgLoop<*> = WgLoop<String>(null, null, null)
}

/**
 * An interface read `as` a class through which it grows, held where its property reads it `as` another, which is read
 * as itself, not as the `as` it would take from the interface.
 */
@JsonDeserialize(`as` = WgGrowing::class)
interface WgShape<T>

class WgGrowing<T>(val next: WgShape<List<T>>?) : WgShape<T>

@JsonDeserialize(`as` = WgSafe::class)
class WgSafe<T>(val value: T?) : WgShape<T>

class WgHoldsSafe(@field:JsonDeserialize(`as` = WgSafe::class) val shape: WgShape<String>)

/** An abstract class whose own getter grows it, read `as` a class that ignores that getter. */
@JsonDeserialize(`as` = WgQuietLeaf::class)
abstract class WgQuiet<T> {
    open val next: WgQuiet<List<T>>?
        get() = null
}

class WgQuietLeaf<T>(val value: T?) : WgQuiet<T>() {
    @get:JsonIgnore
    override val next: WgQuiet<List<T>>?
        get() = null
}

class WgHoldsQuiet(val quiet: WgQuiet<String>)

/** An interface read `as` a class, held where a deserializer of the property's own reads it, or each element. */
class WgUsing(
    @field:JsonDeserialize(using = WgHeldReader::class) val held: WoHeld,
    @field:JsonDeserialize(contentUsing = WgHeldReader::class) val each: List<WoHeld>,
)

class WgHeldReader : ValueDeserializer<WoHeld>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WoHeld = WoCard("read", "whole").also {
        p.skipChildren()
    }
}

/** A property whose serializer, made for the property, builds a type Jackson's stack ends in. */
class WgContextual(@get:JsonSerialize(using = WgContextualWriter::class) val held: String)

class WgContextualWriter : ValueSerializer<Any>() {
    override fun serialize(value: Any, gen: JsonGenerator, ctxt: SerializationContext) {
        gen.writeString(value.toString())
    }

    override fun createContextual(ctxt: SerializationContext, property: BeanProperty?): ValueSerializer<*> =
        also { ctxt.findValueSerializer(WmDeep::class.java) }
}

/**
 * Where the walk would go on without end, or refused a value Jackson writes and reads: a type its property writes by a
 * serializer of its own beside a type id, a value only read by a deserializer of its property's own, an abstract type
 * whose class read elsewhere grows, and a serializer that builds a type Jackson's stack ends in as it is made. Each
 * where the walk would not end runs on a small stack, on which it ends sooner.
 */
class WrittenModelGrowthTest {
    private fun nodeOf(type: Class<*>, name: String): WrittenNode =
        WrittenModel.of(type).let { it.objectOf(it.root)!!.property(name)!!.node }

    @Test
    fun `a typed value its property writes by a serializer of its own is that serializer's value in each branch`() {
        val model = onSmallStack { WrittenModel.of(WgHoldsTyped::class.java) }
        val typed = model.objectOf(model.root)!!.property("typed")!!.node as WrittenNode.Union
        fun assertWrittenAsText(node: WrittenNode, at: String) {
            val union = node as WrittenNode.Union
            union.typeId!!.inclusion.assert().describedAs(at).isEqualTo(WrittenNode.TypeIdInclusion.WRAPPER_ARRAY)
            val text = ToStringSerializer::class.java.name
            union.branches.map { it.name to (it.node as WrittenNode.Scalar).serializer }.assert().describedAs(at)
                .containsExactly("leaf" to text, "list" to text)
        }
        val (leaf, list) = typed.branches.map { model.objectOf(it.node)!!.property("next")!!.node }
        assertWrittenAsText(leaf, "WgTypedLeaf.next")
        assertWrittenAsText((list as WrittenNode.Array).element, "WgTypedList.next")
        // Jackson writes the type id and the text in an array, as it writes one beside a value no object holds.
        val value = WgHoldsTyped(WgTypedLeaf(WgTypedList<List<String>>(listOf(WgTypedLeaf(null)))))
        StateJson.mapper.writeValueAsString(value).assert()
            .isEqualTo("""{"typed":{"@type":"leaf","next":["list","list"]}}""")
        WrittenModelJson(model).apply { check(StateJson.mapper.valueToTree(value)) }.problems.assert().isEmpty()
    }

    @Test
    fun `a value only read by a deserializer of its property's own is walked no further, as Jackson reads it whole`() {
        val model = onSmallStack { WrittenModel.of(WgLoop::class.java) }
        val self = model.objectOf(model.objectOf(model.root)!!.property("self")!!.node)!!
        val next = self.property("next")!!
        listOf(next.written, next.read).assert().containsExactly(false, WrittenNode.Read.CREATOR)
        (next.node as WrittenNode.Declared).why.assert().isEqualTo("a deserializer of its property's own")
        val value = WgLoop("v", WgLoop<List<String>>(null, null, null), WgLoop("w", null, null))
        StateJson.mapper.writeValueAsString(value).assert()
            .isEqualTo("""{"value":"v","next":"loop","self":{"value":"w","self":null}}""")
    }

    @Test
    fun `an abstract type is each class it is read as at its position, though one it is read as elsewhere grows`() {
        GrowingTypesTest.growingTypes().run { isGrowing(WgShape::class.java) to isGrowing(WgQuiet::class.java) }
            .assert().isEqualTo(true to true)
        // The property's `as` reads it as a class that does not grow.
        val safe = nodeOf(WgHoldsSafe::class.java, "shape") as WrittenNode.Union
        safe.readAs.assert().isTrue()
        safe.branches.single().node.type.rawClass.assert().isEqualTo(WgSafe::class.java)
        StateJson.mapper.readValue("""{"shape":{"value":"v"}}""", WgHoldsSafe::class.java).shape.assert()
            .isInstanceOf(WgSafe::class.java)
        // Read as a class that ignores the getter through which the abstract class grows.
        val model = WrittenModel.of(WgHoldsQuiet::class.java)
        val quiet = model.objectOf(model.root)!!.property("quiet")!!.node as WrittenNode.Union
        val leaf = model.objectOf(quiet.branches.single().node)!!
        leaf.properties.map { it.name }.assert().containsExactly("value")
        StateJson.mapper.writeValueAsString(WgHoldsQuiet(WgQuietLeaf("v"))).assert()
            .isEqualTo("""{"quiet":{"value":"v"}}""")
    }

    @Test
    fun `an abstract type its property reads by a deserializer of its own is read as no class`() {
        val using = WrittenModel.of(WgUsing::class.java).let { it.objectOf(it.root)!! }
        listOf(using.property("held")!!.node, (using.property("each")!!.node as WrittenNode.Array).element).forEach {
            (it as WrittenNode.Unknown).reason.assert().isEqualTo("an abstract type no subtype of which is named")
        }
        val json = """{"held":{"holder":"h"},"each":[{"holder":"h"}]}"""
        val read = StateJson.mapper.readValue(json, WgUsing::class.java)
        listOf(read.held, read.each.single()).map { it.holder }.assert().containsExactly("read", "read")
    }

    @Test
    fun `a property whose serializer Jackson's stack ends in as it is made is unknown, the walk ended`() {
        onSmallStack(WgContextual::class.java, WmDeep::class.java) {
            WrittenModel.of(WgContextual::class.java)
        }.root.let { (it as WrittenNode.Unknown).reason }
            .assert().isEqualTo("the writer's stack ends as it builds a serializer of it")
    }

    @Test
    fun `a creator parameter of an ignored type, which the reader reads, grows its class`() {
        val root = onSmallStack(GtCreatesIgnoredType::class.java, GtIgnoredKind::class.java) {
            WrittenModel.of(GtCreatesIgnoredType::class.java)
        }.root
        (root as WrittenNode.Unknown).reason.assert().isEqualTo("a type whose arguments grow at each level")
        // Jackson's reader keeps the parameter, and its stack ends as it builds a reader of each level of it.
        val reader = StateJson.mapper.rebuild().build()
        onSmallStack(GtCreatesIgnoredType::class.java, GtIgnoredKind::class.java) {
            runCatching { reader.readValue("""{"value":"v"}""", GtCreatesIgnoredType::class.java) }.exceptionOrNull()
        }.assert().isInstanceOf(StackOverflowError::class.java)
    }
}

/**
 * [block] on a thread of a small stack, for a walk Jackson's stack ends in: Jackson holds each level it built until
 * then, and on the platform's stack (2 MB on macOS) one overflow held most of this module's test heap.
 *
 * Warms `kotlin-reflect`'s package scope and any [warm] class descriptors on the caller's full-sized stack first so a
 * `StackOverflowError` on the small stack never interrupts `LockBasedStorageManager` while computing a lazy value and
 * leaves it stuck in `COMPUTING` state for later tests in the same JVM (#8276).
 */
internal fun <T> onSmallStack(vararg warm: Class<*>, block: () -> T): T {
    WrittenModelGrowthTest::class.memberProperties
    warm.forEach { type -> runCatching { type.kotlin.memberProperties } }
    var answer: Result<T>? = null
    Thread(null, { answer = runCatching(block) }, "small-stack", SMALL_STACK).apply {
        start()
        join()
    }
    return checkNotNull(answer).getOrThrow()
}

/** Enough for any walk of these rows but those that overflow, which end sooner on it. */
private const val SMALL_STACK = 512L * 1024
