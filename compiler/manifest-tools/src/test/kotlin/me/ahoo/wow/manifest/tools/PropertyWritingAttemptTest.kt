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

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeLeafVariants
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeSamples
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeVariants
import me.ahoo.wow.manifest.tools.probe.ProbeContainers
import me.ahoo.wow.manifest.tools.probe.UnheldCollections
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonTypeIdResolver
import tools.jackson.databind.jsontype.impl.TypeIdResolverBase
import java.io.IOException
import java.lang.reflect.InaccessibleObjectException
import java.lang.reflect.InvocationTargetException
import java.util.SortedMap
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.ArrayBlockingQueue
import kotlin.reflect.full.IllegalCallableAccessException

/**
 * Verifies that [attempt] and [ProbeContainers.tryMutate] return null only for expected Jackson, reflection, or
 * container-rejection failures, and let unexpected failures propagate loudly (#11565).
 */
class PropertyWritingAttemptTest {
    class NonComparableElement(val label: String)

    class RejectingMap : HashMap<String, String>() {
        override fun put(key: String, value: String): String =
            throw UnsupportedOperationException("rejecting map")
    }

    class ReadOnlyMap(private val delegate: Map<String, String> = emptyMap()) : Map<String, String> by delegate

    class StateWithReadOnlyMap(val id: String = "i") {
        @Suppress("unused")
        private val entries: ReadOnlyMap = ReadOnlyMap()
    }

    class StateWithFullBlockingQueue(val id: String = "i") {
        val recent: ArrayBlockingQueue<String> = ArrayBlockingQueue<String>(1).apply { add("x") }
    }

    class NullAnySetterFieldOwner {
        @field:JsonAnySetter
        val extras: Map<String, String>? = null
    }

    class RejectingAnySetterFieldOwner {
        @field:JsonAnySetter
        val extras: MutableMap<String, String> = RejectingMap()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface WrapperArrayShape {
        data class Note(val text: String, val tags: MutableList<String> = mutableListOf()) : WrapperArrayShape
    }

    class WrapperArrayHolder(val main: WrapperArrayShape)

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    class ArrayShapedWithCollection(
        val id: String = "i",
        val label: String = "x",
        val tags: MutableList<String> = mutableListOf(),
    )

    class ValueDereferencingIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = value.javaClass.simpleName

        override fun idFromValueAndType(ctxt: DatabindContext, value: Any, suggestedType: Class<*>): String =
            idFromValue(ctxt, value)

        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.CUSTOM
    }

    class CheckNotNullIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = value.javaClass.simpleName

        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, suggestedType: Class<*>): String =
            idFromValue(ctxt, checkNotNull(value) { "value required" })

        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.CUSTOM
    }

    class ClassDrivenMismatchIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = "visa-card"

        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, suggestedType: Class<*>): String =
            "visa-card"

        override fun typeFromId(context: DatabindContext, id: String): JavaType =
            context.constructType(MismatchedResolverPayment.Card::class.java)

        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.NAME
    }

    /** Names a class without a value, and leaves `typeFromId` as [TypeIdResolverBase] has it: it throws. */
    class WriteOnlyIds : TypeIdResolverBase() {
        override fun idFromValue(ctxt: DatabindContext, value: Any): String = "card-id"

        override fun idFromValueAndType(ctxt: DatabindContext, value: Any?, suggestedType: Class<*>): String =
            "card-id"

        override fun getMechanism(): JsonTypeInfo.Id = JsonTypeInfo.Id.CUSTOM
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonTypeIdResolver(ValueDereferencingIds::class)
    @JsonSubTypes(JsonSubTypes.Type(CustomResolvedLeaf::class))
    sealed interface CustomResolvedShape

    class CustomResolvedLeaf(val text: String = "ok") : CustomResolvedShape

    class CustomResolvedHolder(val shape: CustomResolvedShape)

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonTypeIdResolver(CheckNotNullIds::class)
    @JsonSubTypes(JsonSubTypes.Type(CheckNotNullLeaf::class))
    sealed interface CheckNotNullShape

    class CheckNotNullLeaf(val text: String = "ok") : CheckNotNullShape

    class CheckNotNullHolder(val shape: CheckNotNullShape)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonTypeIdResolver(ClassDrivenMismatchIds::class)
    sealed interface MismatchedResolverPayment {
        data class Card(val number: String = "4242") : MismatchedResolverPayment
    }

    class MismatchedResolverHolder(val payment: MismatchedResolverPayment)

    @JsonTypeInfo(use = JsonTypeInfo.Id.CUSTOM, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonTypeIdResolver(WriteOnlyIds::class)
    @JsonSubTypes(JsonSubTypes.Type(WriteOnlyCard::class))
    sealed interface WriteOnlyPayment

    class WriteOnlyCard(val number: String = "4242") : WriteOnlyPayment

    class WriteOnlyHolder(val payment: WriteOnlyPayment)

    private fun raise(error: Throwable): Nothing = throw error

    private fun completeState(type: Class<*>) = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
        .complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(type.name)))),
                    ),
                ),
            ),
        )

    @Test
    fun `attempt returns null for expected Jackson and reflection refusals`() {
        attempt { StateJson.mapper.readValue("{", Any::class.java) }.assert().isNull()
        listOf(
            NoSuchMethodException("missing"),
            InvocationTargetException(IllegalStateException("inner")),
            InaccessibleObjectException("closed module"),
            IllegalCallableAccessException(IllegalAccessException("private")),
            IllegalArgumentException("conflicting accessors"),
            UnsupportedOperationException("file facade"),
            SecurityException("denied"),
            UninitializedPropertyAccessException("lateinit"),
        ).forEach { expected ->
            attempt<String> { raise(expected) }.assert().describedAs(expected.javaClass.simpleName).isNull()
        }
        attempt { "ok" }.assert().isEqualTo("ok")
    }

    @Test
    fun `attempt propagates unexpected failures loudly`() {
        assertThrows<IllegalStateException> { attempt { raise(IllegalStateException("unexpected state")) } }
        assertThrows<NullPointerException> { attempt { raise(NullPointerException("unexpected npe")) } }
        assertThrows<ClassCastException> { attempt { raise(ClassCastException("unexpected cast")) } }
        assertThrows<IOException> { attempt { raise(IOException("unexpected io")) } }
        assertThrows<AssertionError> { attempt { raise(AssertionError("unexpected error")) } }
    }

    @Test
    fun `ProbeContainers tryMutate returns null only for JDK container rejection exceptions`() {
        listOf(
            UnsupportedOperationException("unmodifiable"),
            ClassCastException("non-comparable"),
            NullPointerException("null element"),
            IllegalArgumentException("disallowed"),
            IllegalStateException("queue full"),
        ).forEach { expected ->
            ProbeContainers.tryMutate<String> { raise(expected) }
                .assert().describedAs(expected.javaClass.simpleName).isNull()
        }
        ProbeContainers.tryMutate { "inserted" }.assert().isEqualTo("inserted")

        assertThrows<IndexOutOfBoundsException> {
            ProbeContainers.tryMutate { raise(IndexOutOfBoundsException("unexpected index")) }
        }
        assertThrows<IOException> {
            ProbeContainers.tryMutate { raise(IOException("unexpected io")) }
        }
    }

    @Test
    fun `probe container callers handle rejecting, full, read-only, wrapper-array, and custom-resolver shapes`() {
        val tf = StateJson.mapper.typeFactory
        val treeSetType = tf.constructCollectionType(TreeSet::class.java, NonComparableElement::class.java)
        DeclaredTypeSamples.sample(treeSetType, requireNonEmpty = true).assert().isNull()
        DeclaredTypeSamples.sample(tf.constructType(RejectingMap::class.java), requireNonEmpty = true)
            .assert().isNull()

        val sortedMapType = tf.constructMapType(
            SortedMap::class.java,
            NonComparableElement::class.java,
            Int::class.javaObjectType,
        )
        val nonEmptySorted = TreeMap<NonComparableElement, Int>(compareBy { it.label }).apply {
            put(NonComparableElement("a"), 1)
        }
        DeclaredTypeLeafVariants.leafVariants(sortedMapType, nonEmptySorted, depth = 0, prefix = "prices")
            .hadUnvaried.assert().isTrue()

        val entry = DeclaredTypeSamples.Sample("v", trusted = true)
        DeclaredTypeVariants.installAnyEntry(
            tf.constructType(NullAnySetterFieldOwner::class.java),
            "k",
            entry,
        ).assert().isNull()
        DeclaredTypeVariants.installAnyEntry(
            tf.constructType(RejectingAnySetterFieldOwner::class.java),
            "k",
            entry,
        ).assert().isNull()

        val warnings = ArrayList<String>()
        UnheldCollections.of(WrittenModel.of(StateWithReadOnlyMap::class.java), warnings::add).assert().isEmpty()
        warnings.assert().isNotEmpty()

        UnheldCollections.of(WrittenModel.of(StateWithFullBlockingQueue::class.java)) {}.assert().isEmpty()
        UnheldCollections.of(WrittenModel.of(ArrayShapedWithCollection::class.java)) {}.assert().isEmpty()

        completeState(WrapperArrayHolder::class.java)

        val npeResolved = WrittenModel.of(CustomResolvedHolder::class.java)
        val npeUnion = npeResolved.objectOf(npeResolved.root)!!.property("shape")!!.node as WrittenNode.Union
        npeUnion.branches.single().name.assert().isNull()

        val iseResolved = WrittenModel.of(CheckNotNullHolder::class.java)
        val iseUnion = iseResolved.objectOf(iseResolved.root)!!.property("shape")!!.node as WrittenNode.Union
        iseUnion.branches.single().name.assert().isNull()

        assertThrows<IllegalStateException> {
            completeState(MismatchedResolverHolder::class.java)
        }.message.assert().contains("visa-card")
    }

    @Test
    fun `a write-only custom resolver names its branch, and reads it back as no class`() {
        val model = WrittenModel.of(WriteOnlyHolder::class.java)
        val union = model.objectOf(model.root)!!.property("payment")!!.node as WrittenNode.Union
        val branch = union.branches.single()
        branch.name.assert().isEqualTo("card-id")
        branch.readAs.assert().isNull()
    }
}
