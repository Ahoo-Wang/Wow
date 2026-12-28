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
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.Nulls
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode.NullHandling
import me.ahoo.wow.manifest.tools.model.WrittenNode.Suppressed
import me.ahoo.wow.manifest.tools.probe.StateRoundTripProbe
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DatabindException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.util.ArrayDeque
import java.util.Date
import java.util.Deque
import java.util.EnumMap
import java.util.EnumSet
import java.util.LinkedList
import java.util.NavigableMap
import java.util.NavigableSet
import java.util.Optional
import java.util.OptionalDouble
import java.util.OptionalInt
import java.util.OptionalLong
import java.util.PriorityQueue
import java.util.Queue
import java.util.SortedMap
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.properties.Delegates
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.jvm.javaField
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

/**
 * Direct behavioral specs for [StateRoundTripProbe]: every absent, empty, and default candidate type, null handling
 * fallback, array and atomic equality, Kotlin/Java instantiation fallbacks, sample generation, and lateinit handling.
 */
class StateRoundTripProbeTest {
    enum class Mode { FAST, SLOW }

    enum class EmptyEnum

    interface Uninstantiable

    abstract class AbstractState {
        var banner: String? = "WELCOME"
    }

    class ChildBean(val label: String)

    class AbsentCandidates {
        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optInt: OptionalInt = OptionalInt.of(7)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optLong: OptionalLong = OptionalLong.of(7L)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var optDouble: OptionalDouble = OptionalDouble.of(2.5)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var atomicRef: AtomicReference<String?> = AtomicReference("init")

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var harmlessAtomic: AtomicReference<String?> = AtomicReference(null)

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var nullableOpt: Optional<String>? = Optional.of("x")

        @JsonInclude(JsonInclude.Include.NON_ABSENT)
        var plainNullable: String? = "x"
    }

    class EmptyCandidates {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutList: MutableList<String> = mutableListOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var coll: Collection<String> = listOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var iter: Iterable<String> = listOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var setVal: Set<String> = setOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutSet: MutableSet<String> = linkedSetOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mapVal: Map<String, String> = mapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var mutMap: MutableMap<String, String> = linkedMapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var arr: Array<String> = arrayOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var harmlessArr: Array<String> = emptyArray()

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var intNullable: Int? = 5

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var optNonEmpty: Optional<String> = Optional.of("x")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var nullDefaultString: String? = null
    }

    class DefaultCandidates {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var flag: Boolean = true

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableFlag: Boolean? = true

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var byteVal: Byte = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableByte: Byte? = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var shortVal: Short = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableShort: Short? = 2

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var longVal: Long = 2L

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableLong: Long? = 2L

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var floatVal: Float = 1.5f

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableFloat: Float? = 1.5f

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var doubleVal: Double = 1.5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableDouble: Double? = 1.5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var charVal: Char = 'x'

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableChar: Char? = 'x'

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var strDefault: String = "init"

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var bigInt: BigInteger = BigInteger.TEN

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var bigDec: BigDecimal = BigDecimal.TEN

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var dur: Duration = Duration.ofSeconds(5)

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var nullableInt: Int? = 5

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var uuidVal: UUID = UUID(1L, 2L)
    }

    class RichCtorState(
        val id: String,
        val mode: Mode,
        val tags: List<String>,
        val child: ChildBean,
        val nullableMissing: Uninstantiable?,
        val opt: String = "opt",
    ) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class UninstantiableRequiredCtor(val missing: Uninstantiable) {
        @JsonSetter(nulls = Nulls.AS_EMPTY)
        var banner: String? = "WELCOME"
    }

    class EmptyEnumRequiredCtor(val empty: EmptyEnum) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class SelfRequiredCtor(val self: SelfRequiredCtor) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class GenericRequiredCtor<T>(val item: T) {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"
    }

    class SecondaryOnlyState {
        val id: String

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"

        constructor(id: String) {
            this.id = id
        }
    }

    class MixedLateinitState {
        lateinit var already: String
        lateinit var uninit: String

        @JsonIgnore
        lateinit var uninitMissing: Uninstantiable

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var banner: String? = "WELCOME"

        init {
            if (true) already = "preset"
        }
    }

    class CreatorNullHandlingState(
        @param:JsonSetter(nulls = Nulls.SKIP)
        var skipped: String? = "WELCOME",
        @param:JsonSetter(nulls = Nulls.AS_EMPTY)
        var emptied: String? = null,
    )

    class RequiredCtorNonEmpty(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String,
    )

    class RequiredCtorNonDefault(
        val id: String,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: Int,
    )

    class LateinitNonEmpty(val id: String = "i") {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        lateinit var note: String
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    class ClassLevelNonEmptyHarmlessList(
        val id: String,
        var tags: List<String> = emptyList(),
    )

    class CustomSetterRejectingEmpty(val id: String = "i") {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = "init"
            set(value) {
                require(value.isNotEmpty())
                field = value
            }
    }

    class ConcreteEmptyCandidates {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var arrayList: ArrayList<String> = arrayListOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var linkedList: LinkedList<String> = LinkedList(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var hashSet: HashSet<String> = hashSetOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var linkedHashSet: LinkedHashSet<String> = linkedSetOf("a")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var treeSet: TreeSet<String> = TreeSet(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var arrayDeque: ArrayDeque<String> = ArrayDeque(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var priorityQueue: PriorityQueue<String> = PriorityQueue(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var hashMap: HashMap<String, String> = hashMapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var linkedHashMap: LinkedHashMap<String, String> = linkedMapOf("k" to "v")

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var treeMap: TreeMap<String, String> = TreeMap(mapOf("k" to "v"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var concurrentMap: ConcurrentHashMap<String, String> = ConcurrentHashMap(mapOf("k" to "v"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var sortedSet: SortedSet<String> = TreeSet(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var navigableSet: NavigableSet<String> = TreeSet(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var queue: Queue<String> = ArrayDeque(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var deque: Deque<String> = ArrayDeque(listOf("a"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var sortedMap: SortedMap<String, String> = TreeMap(mapOf("k" to "v"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var navigableMap: NavigableMap<String, String> = TreeMap(mapOf("k" to "v"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var concurrentMapIface: ConcurrentMap<String, String> = ConcurrentHashMap(mapOf("k" to "v"))

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var nullableArrayList: ArrayList<String>? = null
    }

    class HarmlessIdentityEqualsCollections {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var arrayDeque: ArrayDeque<String> = ArrayDeque()

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var priorityQueue: PriorityQueue<String> = PriorityQueue()
    }

    @JvmInline
    value class RetryLimit(val value: Int)

    @JvmInline
    value class PositiveRetryLimit(val value: Int) {
        init {
            require(value > 0) { "must be positive" }
        }
    }

    @JvmInline
    value class BannerText(val value: String)

    @JvmInline
    value class NullableBanner(val value: String?)

    @JvmInline
    value class GenericBoxVal<T>(val value: T)

    @JvmInline
    value class Depth1(val v: String)

    @JvmInline
    value class Depth2(val v: Depth1)

    @JvmInline
    value class Depth3(val v: Depth2)

    @JvmInline
    value class Depth4(val v: Depth3)

    @JvmInline
    value class Depth5(val v: Depth4)

    class DeepValueClassState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var deep: Depth5 = Depth5(Depth4(Depth3(Depth2(Depth1("x")))))
    }

    open class GenericValueClassHolder<T>(initial: T) {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var wrapped: GenericBoxVal<T> = GenericBoxVal(initial)
    }

    class SubGenericValueClass : GenericValueClassHolder<String>("WELCOME")

    open class GenericContainerHolder<T>(initial: T) {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var items: T = initial
    }

    class SubGenericListNulls : GenericContainerHolder<List<String?>>(emptyList())

    class NonValueJavaFieldState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var bean: JavaSnapshotProbeFixtures.PlainJavaValue = JavaSnapshotProbeFixtures.PlainJavaValue()
    }

    class ValueClassAndDelegatedCandidates {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var retries: RetryLimit = RetryLimit(3)

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var positiveRetries: PositiveRetryLimit = PositiveRetryLimit(3)

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var banner: BannerText = BannerText("WELCOME")

        @JsonInclude(JsonInclude.Include.NON_NULL)
        var nullableBanner: NullableBanner = NullableBanner("WELCOME")

        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var at: Date = Date(1000L)

        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var delegatedBanner: String by Delegates.observable("WELCOME") { _, _, _ -> }

        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var delegatedRetries: Int by Delegates.observable(3) { _, _, _ -> }
    }

    class KotlinDurationNonDefault {
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        var timeout: KotlinDuration = 5.seconds
    }

    open class BaseNonEmpty<T>(initial: T) {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var item: T = initial
    }

    class SubNonEmptyString : BaseNonEmpty<String>("WELCOME")

    open class BaseValueMap<V> : HashMap<String, V>()

    class NullableValueMap : BaseValueMap<String?>()

    class NonNullValueMap : BaseValueMap<String>()

    class ContentProbeCandidates {
        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var nullableMap: Map<String, String?> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var nonNullMap: Map<String, String> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var nonEmptyMap: Map<String, String> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_DEFAULT)
        var nonDefaultMap: Map<String, Int> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_DEFAULT)
        var valueClassMap: Map<String, RetryLimit> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var concurrentNullableMap: ConcurrentHashMap<String, String?> = ConcurrentHashMap()

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var customNullableMap: NullableValueMap = NullableValueMap()

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var customNonNullMap: NonNullValueMap = NonNullValueMap()

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var enumMap: EnumMap<Mode, String?> = EnumMap(Mode::class.java)

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var nonNullEnumMap: EnumMap<Mode, String> = EnumMap(Mode::class.java)

        @JsonSetter(contentNulls = Nulls.SKIP)
        var enumMapNullSkip: EnumMap<Mode, String?> = EnumMap(Mode::class.java)

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var enumMapNullAsEmpty: EnumMap<Mode, String?> = EnumMap(Mode::class.java)

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nonNullEnumMapSkip: EnumMap<Mode, String> = EnumMap(Mode::class.java)

        @JsonSetter(contentNulls = Nulls.SKIP)
        var enumSet: EnumSet<Mode> = EnumSet.noneOf(Mode::class.java)

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var nonEmptyEnumMapDefault: EnumMap<Mode, String> = EnumMap<Mode, String>(Mode::class.java).apply {
            put(Mode.FAST, "preset")
        }

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var emptyEnumMapDefault: EnumMap<Mode, String> = EnumMap(Mode::class.java)

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var nonEmptyEnumSetDefault: EnumSet<Mode> = EnumSet.of(Mode.FAST)

        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var emptyEnumSetDefault: EnumSet<Mode> = EnumSet.noneOf(Mode::class.java)

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nullableIterableSkip: Iterable<String?> = emptyList()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var starArraySkip: Array<*> = emptyArray<Any>()

        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var listNonEmpty: List<String> = emptyList()

        @JsonInclude(content = JsonInclude.Include.NON_ABSENT)
        var optValueMap: Map<String, Optional<String>> = emptyMap()

        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var optNonEmpty: Optional<String> = Optional.of("init")

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var atomicNonNull: AtomicReference<String?> = AtomicReference("init")

        @JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var atomicNonEmpty: AtomicReference<String> = AtomicReference("init")

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nullableListSkip: List<String?> = emptyList()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var nullableListAsEmpty: List<String?> = emptyList()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nonNullListSkip: List<String> = emptyList()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var nonNullListAsEmpty: List<String> = emptyList()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nullableMapSkip: Map<String, String?> = emptyMap()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var nullableMapAsEmpty: Map<String, String?> = emptyMap()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var nonNullMapSkip: Map<String, String> = emptyMap()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var nullableArrayAsEmpty: Array<String?> = emptyArray()

        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var nonNullArrayAsEmpty: Array<String> = emptyArray()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var intArraySkip: IntArray = intArrayOf()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var dequeNullSkip: ArrayDeque<String?> = ArrayDeque()

        @JsonSetter(contentNulls = Nulls.SKIP)
        var scalarField: String = "x"
    }

    class UninstantiableContentNulls(val missing: Uninstantiable) {
        @JsonSetter(contentNulls = Nulls.AS_EMPTY)
        var items: List<String?> = emptyList()
    }

    class NoArglessMap(val tag: String) : LinkedHashMap<String, String?>()

    class NoArglessNonNullMap(val tag: String) : LinkedHashMap<String, String>()

    class NoArglessList(val tag: String) : ArrayList<String?>()

    class UnconstructibleContainersState {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var labels: NoArglessMap = NoArglessMap("init")

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var nonNullLabels: NoArglessNonNullMap = NoArglessNonNullMap("init")

        @JsonInclude(content = JsonInclude.Include.NON_NULL)
        var suppressedLabels: NoArglessMap = NoArglessMap("init")

        @JsonSetter(contentNulls = Nulls.SKIP)
        var items: NoArglessList = NoArglessList("init")
    }

    class EnumMapContentNullsSkipState {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var labels: EnumMap<Mode, String?> = EnumMap(Mode::class.java)
    }

    class TreeMapContentNullsSkipState {
        @JsonSetter(contentNulls = Nulls.SKIP)
        var labels: TreeMap<Mode, String?> = TreeMap()
    }

    /** Fails with a non-MismatchedInput DatabindException when `note` was omitted by `@JsonInclude`. */
    class DatabindFailingDeserializer : ValueDeserializer<DatabindFailingState>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): DatabindFailingState {
            val tree = p.readValueAsTree<ObjectNode>()
            if (!tree.has("note")) {
                throw DatabindException.from(p, "note was omitted by @JsonInclude")
            }
            return DatabindFailingState().apply { note = tree.get("note").asString() }
        }
    }

    @JsonDeserialize(using = DatabindFailingDeserializer::class)
    class DatabindFailingState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = "init"
    }

    /** Throws a non-Jackson RuntimeException during readValue when `note` was omitted. */
    class UnexpectedFailureDeserializer : ValueDeserializer<UnexpectedFailureState>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnexpectedFailureState {
            val tree = p.readValueAsTree<ObjectNode>()
            if (!tree.has("note")) {
                error("unexpected non-Jackson read failure")
            }
            return UnexpectedFailureState().apply { note = tree.get("note").asString() }
        }
    }

    @JsonDeserialize(using = UnexpectedFailureDeserializer::class)
    class UnexpectedFailureState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = "init"
    }

    /** Fails with a non-MismatchedInput DatabindException wrapping another JacksonException when `note` was omitted. */
    class NestedJacksonFailureDeserializer : ValueDeserializer<NestedJacksonFailureState>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): NestedJacksonFailureState {
            val tree = p.readValueAsTree<ObjectNode>()
            if (!tree.has("note")) {
                throw DatabindException.from(p, "outer", DatabindException.from(p, "inner"))
            }
            return NestedJacksonFailureState().apply { note = tree.get("note").asString() }
        }
    }

    @JsonDeserialize(using = NestedJacksonFailureDeserializer::class)
    class NestedJacksonFailureState {
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = "init"
    }

    class NullableParamNonEmptyState(val id: String, note: String?) {
        @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
        var note: String = requireNotNull(note)
    }

    class GuardedMapContentState(val id: String = "i", labels: Map<String, String> = mapOf("k" to "v")) {
        init {
            require(labels.isNotEmpty())
        }

        @get:JsonInclude(content = JsonInclude.Include.NON_EMPTY)
        var labels: Map<String, String> = labels
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    sealed interface WrapperArrayProbeShape {
        class OmittedNote(val id: String, note: String?) : WrapperArrayProbeShape {
            @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
            var note: String = requireNotNull(note)
        }
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface WrapperObjectProbeShape {
        class OmittedNote(val id: String, note: String?) : WrapperObjectProbeShape {
            @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
            var note: String = requireNotNull(note)
        }
    }

    class GuardedCreatorCandidateState(val id: String = "i", status: String = "OPEN") {
        init {
            require(status.isNotEmpty())
        }

        var status: String = status
    }

    private inline fun <reified T : Any> slot(property: KMutableProperty1<T, *>): StateRoundTripProbe.Slot {
        val owner = T::class.java
        val declaring = property.javaField!!.declaringClass
        return StateRoundTripProbe.kotlinSlot(
            StateJson.mapper.constructType(owner),
            declaring,
            property,
            property.javaField!!,
        )
    }

    @Test
    fun `absent candidates detect Optional primitives, AtomicReference, nullable Optional, and plain nullable`() {
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optInt), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optLong), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::optDouble), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::atomicRef), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(AbsentCandidates::harmlessAtomic),
            Suppressed.ABSENT
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::nullableOpt), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.ABSENT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.NEVER).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(AbsentCandidates::plainNullable), Suppressed.CUSTOM).assert().isFalse()
    }

    @Test
    fun `empty candidates detect lists, collections, iterables, sets, maps, arrays, and nullables`() {
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutList), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::coll), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::iter), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::setVal), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutSet), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mapVal), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::mutMap), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::arr), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::harmlessArr), Suppressed.EMPTY).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::intNullable), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(EmptyCandidates::optNonEmpty), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(EmptyCandidates::nullDefaultString),
            Suppressed.EMPTY
        ).assert().isTrue()
    }

    @Test
    fun `default candidates detect all primitive, BigInteger, BigDecimal, Duration, and nullable defaults`() {
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::flag), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableFlag), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::byteVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableByte), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::shortVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableShort),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::longVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableLong), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::floatVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableFloat),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::doubleVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(DefaultCandidates::nullableDouble),
            Suppressed.DEFAULT
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::charVal), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableChar), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::strDefault), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::bigInt), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::bigDec), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::dur), Suppressed.DEFAULT).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::nullableInt), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(DefaultCandidates::uuidVal), Suppressed.DEFAULT).assert().isFalse()
    }

    @Test
    fun `instantiation covers rich Kotlin ctors, Java private no-arg fallback, lateinit, and uninstantiable types`() {
        StateRoundTripProbe.losesSuppressed(slot(RichCtorState::banner), Suppressed.NULL).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(MixedLateinitState::banner), Suppressed.NULL).assert().isTrue()

        val javaBanner = JavaPartialIncludeState.PrivateNoArgWithCreator::class.java.getDeclaredField("banner")
        val javaOwner = JavaPartialIncludeState.PrivateNoArgWithCreator::class.java
        val javaSlot = StateRoundTripProbe.javaSlot(
            StateJson.mapper.constructType(javaOwner),
            javaOwner,
            javaBanner,
        )
        StateRoundTripProbe.losesSuppressed(javaSlot, Suppressed.NULL).assert().isTrue()

        val stringType = StateJson.mapper.constructType(String::class.java)
        StateRoundTripProbe.losesSuppressed(slot(AbstractState::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            StateRoundTripProbe.Slot(
                StateJson.mapper.constructType(Uninstantiable::class.java),
                stringType,
                null,
                true,
                { null },
                { null },
            ),
            Suppressed.NULL,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            StateRoundTripProbe.Slot(
                StateJson.mapper.constructType(Mode::class.java),
                stringType,
                null,
                true,
                { null },
                { null },
            ),
            Suppressed.NULL,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(SecondaryOnlyState::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(EmptyEnumRequiredCtor::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(SelfRequiredCtor::banner), Suppressed.NULL).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(GenericRequiredCtor<String>::banner), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            slot(UninstantiableRequiredCtor::banner),
            Suppressed.NULL
        ).assert().isFalse()

        val uninstSlot = slot(UninstantiableRequiredCtor::banner)
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.SET).assert().isFalse()
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.SKIP).assert().isFalse()
        StateRoundTripProbe.losesNull(uninstSlot, NullHandling.AS_EMPTY).assert().isTrue()
        StateRoundTripProbe.losesNull(
            uninstSlot,
            NullHandling.AS_EMPTY,
            fallbackWhenUninstantiable = false,
        ).assert().isFalse()
    }

    @Test
    fun `readValue and lateinit reload failures are caught without falsely refusing harmless shapes (#9290)`() {
        StateRoundTripProbe.losesSuppressed(slot(RequiredCtorNonEmpty::note), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(RequiredCtorNonDefault::retries), Suppressed.DEFAULT).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(LateinitNonEmpty::note), Suppressed.EMPTY).assert().isTrue()

        StateRoundTripProbe.losesSuppressed(
            slot(ClassLevelNonEmptyHarmlessList::tags),
            Suppressed.EMPTY,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            slot(CustomSetterRejectingEmpty::note),
            Suppressed.EMPTY,
        ).assert().isFalse()
    }

    @Test
    fun `concrete collection and map types are probed without false refusal on identity-equals queues (#9292)`() {
        listOf(
            slot(ConcreteEmptyCandidates::arrayList),
            slot(ConcreteEmptyCandidates::linkedList),
            slot(ConcreteEmptyCandidates::hashSet),
            slot(ConcreteEmptyCandidates::linkedHashSet),
            slot(ConcreteEmptyCandidates::treeSet),
            slot(ConcreteEmptyCandidates::arrayDeque),
            slot(ConcreteEmptyCandidates::priorityQueue),
            slot(ConcreteEmptyCandidates::hashMap),
            slot(ConcreteEmptyCandidates::linkedHashMap),
            slot(ConcreteEmptyCandidates::treeMap),
            slot(ConcreteEmptyCandidates::concurrentMap),
            slot(ConcreteEmptyCandidates::sortedSet),
            slot(ConcreteEmptyCandidates::navigableSet),
            slot(ConcreteEmptyCandidates::queue),
            slot(ConcreteEmptyCandidates::deque),
            slot(ConcreteEmptyCandidates::sortedMap),
            slot(ConcreteEmptyCandidates::navigableMap),
            slot(ConcreteEmptyCandidates::concurrentMapIface),
            slot(ConcreteEmptyCandidates::nullableArrayList),
        ).forEach { candidateSlot ->
            StateRoundTripProbe.losesSuppressed(candidateSlot, Suppressed.EMPTY)
                .assert().describedAs(candidateSlot.valueType.rawClass.simpleName).isTrue()
        }

        StateRoundTripProbe.losesSuppressed(
            slot(HarmlessIdentityEqualsCollections::arrayDeque),
            Suppressed.EMPTY,
        ).assert().isFalse()
        StateRoundTripProbe.losesSuppressed(
            slot(HarmlessIdentityEqualsCollections::priorityQueue),
            Suppressed.EMPTY,
        ).assert().isFalse()
    }

    @Test
    fun `creator parameter null handling is modelled as SKIP or AS_EMPTY`() {
        val model = WrittenModel.of(CreatorNullHandlingState::class.java)
        val obj = model.objectOf(model.root)!!
        obj.property("skipped")!!.nullHandling.assert().isEqualTo(NullHandling.SKIP)
        obj.property("emptied")!!.nullHandling.assert().isEqualTo(NullHandling.AS_EMPTY)
    }

    @Test
    fun `value classes, Kotlin Duration, Date, delegated vars, and generic subclasses are probed safely (#9319)`() {
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::retries), Suppressed.DEFAULT)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::positiveRetries), Suppressed.DEFAULT)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::banner), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::nullableBanner), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(KotlinDurationNonDefault::timeout), Suppressed.DEFAULT)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::at), Suppressed.DEFAULT)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ValueClassAndDelegatedCandidates::delegatedBanner), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(
            slot(ValueClassAndDelegatedCandidates::delegatedRetries),
            Suppressed.DEFAULT,
        ).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(SubNonEmptyString::item), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(BaseNonEmpty<String>::item), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(SubGenericValueClass::wrapped), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(GenericValueClassHolder<String>::wrapped), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(DeepValueClassState::deep), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(NonValueJavaFieldState::bean), Suppressed.EMPTY)
            .assert().isFalse()
        val rawValueClassSlot = StateRoundTripProbe.Slot(
            ownerType = StateJson.mapper.constructType(SubGenericValueClass::class.java),
            valueType = StateJson.mapper.constructType(GenericBoxVal::class.java),
            kotlinType = null,
            nullable = false,
            read = { null },
            make = { null },
        )
        StateRoundTripProbe.losesSuppressed(rawValueClassSlot, Suppressed.EMPTY).assert().isFalse()
    }

    @Test
    fun `content-level inclusion respects Kotlin element nullability and container semantics (#9320)`() {
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nullableMap), Suppressed.NULL)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nullableMap), Suppressed.NEVER)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nullableMap), Suppressed.CUSTOM)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nonNullMap), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nonEmptyMap), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nonDefaultMap), Suppressed.DEFAULT)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::valueClassMap), Suppressed.DEFAULT)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::concurrentNullableMap), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::customNullableMap), Suppressed.NULL)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::customNonNullMap), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::enumMap), Suppressed.NULL)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::nonNullEnumMap), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(ContentProbeCandidates::nonEmptyEnumMapDefault), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ContentProbeCandidates::emptyEnumMapDefault), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesSuppressed(slot(ContentProbeCandidates::nonEmptyEnumSetDefault), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(ContentProbeCandidates::emptyEnumSetDefault), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::listNonEmpty), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::optValueMap), Suppressed.ABSENT)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::optNonEmpty), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::atomicNonNull), Suppressed.NULL)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::atomicNonEmpty), Suppressed.EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(slot(ContentProbeCandidates::scalarField), Suppressed.NULL)
            .assert().isFalse()
    }

    @Test
    fun `contentNulls respects Kotlin element nullability, uninstantiable fallback, and Java platform types (#9320)`() {
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableListSkip), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableListSkip), NullHandling.SET)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableListAsEmpty), NullHandling.AS_EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nonNullListSkip), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nonNullListAsEmpty), NullHandling.AS_EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableMapSkip), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableMapAsEmpty), NullHandling.AS_EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nonNullMapSkip), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableArrayAsEmpty), NullHandling.AS_EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nonNullArrayAsEmpty), NullHandling.AS_EMPTY)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::intArraySkip), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::dequeNullSkip), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::enumSet), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nullableIterableSkip), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::starArraySkip), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(SubGenericListNulls::items), NullHandling.SKIP)
            .assert().isTrue()
        val genericProp = GenericContainerHolder::class.members
            .filterIsInstance<KMutableProperty1<*, *>>()
            .first { it.name == "items" }
        val genericListSlot = StateRoundTripProbe.kotlinSlot(
            StateJson.mapper.constructType(SubGenericListNulls::class.java),
            GenericContainerHolder::class.java,
            genericProp,
            genericProp.javaField!!,
        )
        StateRoundTripProbe.losesContentNull(genericListSlot, NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::optNonEmpty), NullHandling.SKIP)
            .assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::scalarField), NullHandling.SKIP)
            .assert().isFalse()

        val uninstContentSlot = slot(UninstantiableContentNulls::items)
        StateRoundTripProbe.losesContentNull(uninstContentSlot, NullHandling.AS_EMPTY).assert().isTrue()
        StateRoundTripProbe.losesContentNull(uninstContentSlot, NullHandling.SKIP).assert().isFalse()
        StateRoundTripProbe.losesContentNull(
            uninstContentSlot,
            NullHandling.AS_EMPTY,
            fallbackWhenUninstantiable = false,
        ).assert().isFalse()
    }

    @Test
    fun `Java platform container fields probe content suppression and contentNulls (#9320)`() {
        val javaOwner = JavaSnapshotProbeFixtures.JavaContentNullsState::class.java
        val javaOwnerType = StateJson.mapper.constructType(javaOwner)
        val labelsField = javaOwner.getDeclaredField("labels")
        val itemsField = javaOwner.getDeclaredField("items")
        val arrayField = javaOwner.getDeclaredField("arrayItems")
        val rawIterableField = javaOwner.getDeclaredField("rawIterable")
        val enumSetField = javaOwner.getDeclaredField("enumSet")
        StateRoundTripProbe.losesContentSuppressed(
            StateRoundTripProbe.javaSlot(javaOwnerType, javaOwner, labelsField),
            Suppressed.NULL,
        ).assert().isTrue()
        StateRoundTripProbe.losesContentNull(
            StateRoundTripProbe.javaSlot(javaOwnerType, javaOwner, itemsField),
            NullHandling.SKIP,
        ).assert().isTrue()
        StateRoundTripProbe.losesContentNull(
            StateRoundTripProbe.javaSlot(javaOwnerType, javaOwner, arrayField),
            NullHandling.AS_EMPTY,
        ).assert().isTrue()
        StateRoundTripProbe.losesContentNull(
            StateRoundTripProbe.javaSlot(javaOwnerType, javaOwner, rawIterableField),
            NullHandling.SKIP,
        ).assert().isTrue()
        StateRoundTripProbe.losesContentNull(
            StateRoundTripProbe.javaSlot(javaOwnerType, javaOwner, enumSetField),
            NullHandling.SKIP,
        ).assert().isFalse()
    }

    @Test
    fun `EnumMap contentNulls and unconstructible containers fail closed without false refusals (#9405)`() {
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::enumMapNullSkip), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::enumMapNullAsEmpty), NullHandling.AS_EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(slot(ContentProbeCandidates::nonNullEnumMapSkip), NullHandling.SKIP)
            .assert().isFalse()

        StateRoundTripProbe.losesContentNull(slot(UnconstructibleContainersState::labels), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentNull(
            slot(UnconstructibleContainersState::labels),
            NullHandling.SKIP,
            fallbackWhenUninstantiable = false,
        ).assert().isFalse()
        StateRoundTripProbe.losesContentNull(slot(UnconstructibleContainersState::items), NullHandling.SKIP)
            .assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(
            slot(UnconstructibleContainersState::suppressedLabels),
            Suppressed.NULL,
        ).assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(
            slot(UnconstructibleContainersState::suppressedLabels),
            Suppressed.NULL,
            fallbackWhenUninstantiable = false,
        ).assert().isFalse()
        StateRoundTripProbe.losesContentSuppressed(
            slot(UnconstructibleContainersState::nonNullLabels),
            Suppressed.NULL,
        ).assert().isFalse()

        val state = EnumMapContentNullsSkipState().apply { labels[Mode.FAST] = null }
        val json = StateJson.mapper.writeValueAsString(state)
        StateJson.mapper.readValue(json, EnumMapContentNullsSkipState::class.java).labels.assert().isEmpty()

        fun completeState(type: Class<*>) = runCatching {
            SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(
                Manifest(
                    contexts = listOf(
                        ContextManifest(
                            "shop",
                            aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(type.name)))),
                        ),
                    ),
                ),
            )
        }
        completeState(EnumMapContentNullsSkipState::class.java).exceptionOrNull().assert().isNotNull()
        completeState(TreeMapContentNullsSkipState::class.java).exceptionOrNull().assert().isNotNull()
    }

    @Test
    fun `lostInRoundTrip treats non-MismatchedInput JacksonException as loss, preserves ValueInstantiationException, and surfaces unexpected errors (#11565)`() {
        StateRoundTripProbe.losesSuppressed(slot(DatabindFailingState::note), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(NestedJacksonFailureState::note), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(NullableParamNonEmptyState::note), Suppressed.EMPTY).assert().isTrue()
        StateRoundTripProbe.losesContentSuppressed(slot(GuardedMapContentState::labels), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(WrapperArrayProbeShape.OmittedNote::note), Suppressed.EMPTY)
            .assert().isTrue()
        StateRoundTripProbe.losesSuppressed(slot(WrapperObjectProbeShape.OmittedNote::note), Suppressed.EMPTY)
            .assert().isTrue()

        val failingBaselineSlot = StateRoundTripProbe.Slot(
            ownerType = StateJson.mapper.constructType(DatabindFailingState::class.java),
            valueType = StateJson.mapper.constructType(String::class.java),
            kotlinType = null,
            nullable = false,
            read = { (it as DatabindFailingState).note },
            make = { value -> DatabindFailingState().apply { note = value as String } },
            baseline = { DatabindFailingState().apply { note = "" } },
        )
        StateRoundTripProbe.losesSuppressed(failingBaselineSlot, Suppressed.EMPTY).assert().isFalse()

        StateRoundTripProbe.losesSuppressed(slot(GuardedCreatorCandidateState::status), Suppressed.EMPTY)
            .assert().isFalse()

        assertThrows<IllegalStateException> {
            StateRoundTripProbe.losesSuppressed(slot(UnexpectedFailureState::note), Suppressed.EMPTY)
        }

        val stringType = StateJson.mapper.constructType(String::class.java)
        val uninitReadSlot = StateRoundTripProbe.Slot(
            ownerType = StateJson.mapper.constructType(LateinitNonEmpty::class.java),
            valueType = stringType,
            kotlinType = null,
            nullable = false,
            read = { (it as LateinitNonEmpty).note },
            make = { value -> LateinitNonEmpty().apply { note = value as String } },
            baseline = { LateinitNonEmpty().apply { note = "init" } },
        )
        StateRoundTripProbe.losesSuppressed(uninitReadSlot, Suppressed.EMPTY).assert().isTrue()

        val directThrowReadSlot = StateRoundTripProbe.Slot(
            ownerType = StateJson.mapper.constructType(AbsentCandidates::class.java),
            valueType = stringType,
            kotlinType = null,
            nullable = true,
            read = { error("unexpected read-back failure") },
            make = { value -> AbsentCandidates().apply { plainNullable = value as String? } },
        )
        assertThrows<IllegalStateException> {
            StateRoundTripProbe.losesSuppressed(directThrowReadSlot, Suppressed.NULL)
        }

        val wrappedThrowReadSlot = StateRoundTripProbe.Slot(
            ownerType = StateJson.mapper.constructType(AbsentCandidates::class.java),
            valueType = stringType,
            kotlinType = null,
            nullable = true,
            read = { throw InvocationTargetException(IllegalStateException("wrapped read-back failure")) },
            make = { value -> AbsentCandidates().apply { plainNullable = value as String? } },
        )
        assertThrows<InvocationTargetException> {
            StateRoundTripProbe.losesSuppressed(wrappedThrowReadSlot, Suppressed.NULL)
        }
    }
}
