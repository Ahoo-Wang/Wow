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
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.StateSnapshotProbe
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.type.TypeBindings
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.util.AbstractQueue
import java.util.AbstractSequentialList
import java.util.ArrayDeque
import java.util.Date
import java.util.Deque
import java.util.EnumMap
import java.util.EnumSet
import java.util.LinkedList
import java.util.NavigableMap
import java.util.Optional
import java.util.PriorityQueue
import java.util.Queue
import java.util.SortedSet
import java.util.TreeMap
import java.util.TreeSet
import java.util.UUID
import java.util.concurrent.BlockingDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.ConcurrentNavigableMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.LinkedBlockingDeque
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

class StateSnapshotProbeTest {
    enum class Color { RED, BLUE }
    enum class SingleChoice { ONLY }
    interface MarkerFace
    abstract class AbstractHolder {
        var count: Int = 0
    }

    class SecondaryOnlyVal {
        val label: String

        constructor(label: String) {
            this.label = label
        }
    }

    class EmptyCtorVal

    data class WithNullableUnbuildable(val tag: String, val runner: Runnable?)

    data class WithRequiredUnbuildable(val runner: Runnable)

    class EmptyJsonObject(x: Int = 0) {
        @JsonIgnore
        val hidden: Int = x
    }

    class NonDataValue(val code: String = "a")

    data class PrimitiveCtorValues(
        val b: Boolean,
        val l: Long,
        val d: Double,
        val f: Float,
        val s: Short,
        val by: Byte,
    )

    class StringValuedNonData(val raw: String = "a") {
        @JsonValue
        fun asText(): String = raw
    }

    class AllScalars {
        var str: String = "init"
        var strNull: String? = null
        var anyVal: Any = "init"
        var boolPrim: Boolean = false
        var boolBoxNull: Boolean? = null
        var boolBoxTrue: Boolean? = true
        var intPrim: Int = 1
        var intBoxNull: Int? = null
        var intBoxVal: Int? = 2
        var longPrim: Long = 1L
        var longBoxNull: Long? = null
        var longBoxVal: Long? = 2L
        var doublePrim: Double = 1.0
        var doubleBoxNull: Double? = null
        var doubleBoxVal: Double? = 2.0
        var floatPrim: Float = 1.0f
        var floatBoxNull: Float? = null
        var floatBoxVal: Float? = 2.0f
        var shortPrim: Short = 1
        var shortBoxNull: Short? = null
        var shortBoxVal: Short? = 2
        var bytePrim: Byte = 1
        var byteBoxNull: Byte? = null
        var byteBoxVal: Byte? = 2
        var charPrimA: Char = 'a'
        var charPrimX: Char = 'x'
        var charBoxA: Char? = 'a'
        var charBoxNull: Char? = null
        var bigDecNull: BigDecimal? = null
        var bigDecVal: BigDecimal? = BigDecimal.TEN
        var bigIntNull: BigInteger? = null
        var bigIntVal: BigInteger? = BigInteger.TEN
        var uuidFirst: UUID = UUID(0L, 1L)
        var uuidNull: UUID? = null
        var instantFirst: Instant = Instant.ofEpochSecond(1)
        var instantNull: Instant? = null
        var localDateFirst: LocalDate = LocalDate.ofEpochDay(1)
        var localDateNull: LocalDate? = null
        var localDateTimeNull: LocalDateTime? = null
        var offsetDateTimeNull: OffsetDateTime? = null
        var zonedDateTimeNull: ZonedDateTime? = null
        var durationNull: Duration? = null
        var durationVal: Duration? = Duration.ofSeconds(5)
        var color: Color = Color.RED
    }

    class SameAsProbeScalars {
        var fixedDateTime: LocalDateTime = LocalDateTime.of(2025, 1, 2, 3, 4)
        var onlyEnum: SingleChoice = SingleChoice.ONLY
        var anySame: Any = "-wow-probe"
        var intPrim: Int = 0
    }

    class KotlinContainersHeld {
        var listInt: List<Int> = emptyList()
        var collectionStr: Collection<String> = emptyList()
        var setStr: Set<String> = emptySet()
        var mapStrInt: Map<String, Int> = emptyMap()
        var mapAnyStr: Map<Any, String> = emptyMap()
        var mapIntInt: Map<Int, Int> = emptyMap()
        var optStr: Optional<String> = Optional.empty()
        var arrStr: Array<String> = emptyArray()
        var nonData: NonDataValue = NonDataValue("init")
        var withNullableUnbuildable: WithNullableUnbuildable = WithNullableUnbuildable("init", null)
        var primitiveCtor: PrimitiveCtorValues = PrimitiveCtorValues(false, 0L, 0.0, 0.0f, 0, 0)
        var stringValued: StringValuedNonData = StringValuedNonData("init")
    }

    class KotlinContainersEdge {
        var id: String = "i"

        @JsonIgnore
        var iterableStr: Iterable<String> = emptyList()

        @JsonIgnore
        var starList: List<*> = emptyList<Any>()

        @JsonIgnore
        var ifaceList: List<Runnable> = emptyList()

        @JsonIgnore
        var deepList: List<List<List<List<List<List<String>>>>>> = emptyList()

        @JsonIgnore
        var starMap: Map<*, *> = emptyMap<Any, Any>()

        @JsonIgnore
        var ifaceKeyMap: Map<Runnable, Runnable> = emptyMap()

        @JsonIgnore
        var optPresent: Optional<String> = Optional.of("orig")

        @JsonIgnore
        var optEmpty: Optional<String> = Optional.empty()

        @JsonIgnore
        var listEmpty: List<String> = emptyList()

        @JsonIgnore
        var listOrig: List<String> = listOf("orig")

        @JsonIgnore
        var setEmpty: Set<String> = emptySet()

        @JsonIgnore
        var setOrig: Set<String> = setOf("orig")

        @JsonIgnore
        var mapEmpty: Map<String, Int> = emptyMap()

        @JsonIgnore
        var mapOtherKey: Map<String, Int> = mapOf("other" to 7)

        @JsonIgnore
        var mapSameKeyDiffVal: Map<String, Int> = mapOf("__wow_probe__" to 999)

        @JsonIgnore
        var arrEmpty: Array<String> = emptyArray()

        @JsonIgnore
        var arrOrig: Array<String> = arrayOf("orig")

        @JsonIgnore
        var anyInt: Any = 1

        @JsonIgnore
        var anyOpt: Any = Optional.of("orig")

        @JsonIgnore
        var anyArr: Any = arrayOf("orig")

        @JsonIgnore
        var anyList: Any = listOf("orig")

        @JsonIgnore
        var anySet: Any = setOf("orig")

        @JsonIgnore
        var anyMap: Any = mapOf("k" to 1)

        @JsonIgnore
        var nonDataLost: NonDataValue = NonDataValue("orig")

        var emptyJson: EmptyJsonObject = EmptyJsonObject(1)

        @JsonIgnore
        var ifaceVal: Runnable? = null

        @JsonIgnore
        var abstractVal: AbstractHolder? = null

        @JsonIgnore
        var secondaryVal: SecondaryOnlyVal? = null

        @JsonIgnore
        var emptyCtorVal: EmptyCtorVal? = null

        @JsonIgnore
        var reqUnbuildable: WithRequiredUnbuildable? = null

        @JsonIgnore
        var nullableStr: String? = null
    }

    class GenericMemberHolder<K, V> {
        @JsonIgnore
        var value: V? = null

        @JsonIgnore
        var entries: Map<K, V> = emptyMap()
    }

    class RequiredCtorState(
        val name: String,
        val optionalCount: Int = 1,
        val optionalRunner: Runnable?,
    ) {
        var held: Int = 0

        @JsonIgnore
        var ignored: Int = 0
    }

    class UnbuildableCtorState(val runner: Runnable) {
        var held: Int = 0
    }

    class MixedLateinitState {
        @Suppress("UNNECESSARY_LATEINIT")
        lateinit var preInit: String
        lateinit var uninitStr: String

        @JsonIgnore
        lateinit var uninitRunner: Runnable

        var tag: String = ""

        init {
            preInit = "ready"
        }
    }

    /** Secondary-only ctor with required non-null parameter: cannot be instantiated by [StateSnapshotProbe]. */
    class StaticFallbackState {
        val id: String

        @JsonIgnore
        var ignored: Int = 0

        @JvmField
        @Transient
        var trans: Int = 0

        var hidden: UnheldStateMembersTest.Hidden = UnheldStateMembersTest.Hidden()

        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        var readOnly: Int = 0

        private var unseen: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }

        fun unseenOf(): Int = unseen
    }

    @JsonIgnoreProperties(value = ["allowed"], allowGetters = true)
    class StaticAllowGettersState {
        val id: String
        var allowed: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }
    }

    @JsonIncludeProperties("id")
    class StaticExcludedState {
        val id: String
        var dropped: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }
    }

    class StaticBridgedState {
        val id: String
        private var backing: Int = 0

        var exposed: Int
            get() = backing
            set(value) {
                backing = value
            }

        @JsonIgnore
        var beside: Int = 0

        constructor(@JsonProperty("id") id: String) {
            this.id = id
        }
    }

    @JsonIgnoreProperties("seen")
    class IgnoredByInternalNameState(val id: String = "i") {
        @get:JvmName("getSeen")
        @set:JvmName("setSeen")
        var hiddenFlag: Boolean = false
    }

    @JsonIncludeProperties("id", "secret", "active")
    class IncludedNameEdgeState(val id: String = "i") {
        @JsonIgnore
        var secret: Int = 0

        @get:JvmName("getActive")
        @set:JvmName("setActive")
        @get:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        var flag: Boolean = false
    }

    @JsonIgnoreProperties(value = ["note"], allowGetters = true)
    class AllowGettersLateinitState(val id: String = "i") {
        lateinit var note: String
    }

    class GuardedInitBridgedState(val id: String = "i", status: String = "OPEN") {
        init {
            require(status in setOf("OPEN", "CLOSED"))
        }

        private var _status: String = status
        val status: String get() = _status
    }

    data class ComparableTag(val code: String) : Comparable<ComparableTag> {
        override fun compareTo(other: ComparableTag): Int = code.compareTo(other.code)
    }

    class NonComparableTag(val code: String)

    class ConcreteContainersHeld {
        var arrayList: ArrayList<String> = arrayListOf()
        var linkedList: LinkedList<String> = LinkedList()
        var hashSet: HashSet<String> = hashSetOf()
        var linkedHashSet: LinkedHashSet<String> = linkedSetOf()
        var treeSet: TreeSet<ComparableTag> = TreeSet()
        var arrayDeque: ArrayDeque<String> = ArrayDeque()
        var priorityQueue: PriorityQueue<String> = PriorityQueue()
        var hashMap: HashMap<String, Int> = hashMapOf()
        var linkedHashMap: LinkedHashMap<String, Int> = linkedMapOf()
        var treeMap: TreeMap<String, Int> = TreeMap()
        var concurrentHashMap: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
        var sortedSet: SortedSet<String> = TreeSet()
        var queue: Queue<String> = ArrayDeque()
        var deque: Deque<String> = ArrayDeque()
        var navigableMap: NavigableMap<String, Int> = TreeMap()
        var concurrentMap: ConcurrentMap<String, Int> = ConcurrentHashMap()
        var concurrentNavigableMap: ConcurrentNavigableMap<String, Int> = ConcurrentSkipListMap()
        var enumSet: EnumSet<Color> = EnumSet.noneOf(Color::class.java)
        var enumMap: EnumMap<Color, String> = EnumMap(Color::class.java)
        var intArray: IntArray = intArrayOf()
    }

    @Suppress("UnusedPrivateProperty")
    class ConcreteContainersUnseen {
        var id: String = "i"
        private var arrayList: ArrayList<String> = arrayListOf()
        private var linkedList: LinkedList<String> = LinkedList()
        private var hashSet: HashSet<String> = hashSetOf()
        private var treeSet: TreeSet<String> = TreeSet()
        private var arrayDeque: ArrayDeque<String> = ArrayDeque()
        private var arrayDequeOrig: ArrayDeque<String> = ArrayDeque(listOf("orig"))
        private var priorityQueue: PriorityQueue<String> = PriorityQueue()
        private var linkedHashMap: LinkedHashMap<String, Int> = linkedMapOf()
        private var treeMap: TreeMap<String, Int> = TreeMap()
        private var concurrentHashMap: ConcurrentHashMap<String, Int> = ConcurrentHashMap()
        private var sortedSet: SortedSet<String> = TreeSet()
        private var deque: Deque<String> = ArrayDeque()
        private var navigableMap: NavigableMap<String, Int> = TreeMap()
        private var nonComparableTreeSet: TreeSet<NonComparableTag> = TreeSet()
        private var nonComparableTreeMap: TreeMap<NonComparableTag, String> = TreeMap()
        private var noArglessList: StateRoundTripProbeTest.NoArglessList = StateRoundTripProbeTest.NoArglessList("x")
        private var noArglessMap: StateRoundTripProbeTest.NoArglessMap = StateRoundTripProbeTest.NoArglessMap("x")
        private var enumSet: EnumSet<Color> = EnumSet.noneOf(Color::class.java)
        private var enumMap: EnumMap<Color, String> = EnumMap(Color::class.java)
        private var runnableArray: Array<Runnable> = emptyArray()
        private var starArray: Array<*> = emptyArray<Any>()
    }

    class LateinitNoArgBeanState {
        lateinit var bean: JavaSnapshotProbeFixtures.PlainJavaValue
        var tag: String = ""
    }

    class GenericLateinitState<T : Any> {
        @JsonIgnore
        lateinit var item: T
        var tag: String = ""
    }

    class RequiredNoArgBeanCtor(val bean: JavaSnapshotProbeFixtures.PlainJavaValue) {
        var tag: String = ""
    }

    class NonEmptyReadableState(var tag: String = "init")

    @JsonIgnoreType
    data class SecretTag(val value: String = "s")

    class GenericBox<T>(val label: String = "b") {
        var payload: T? = null
        var items: List<T> = emptyList()
        var keyed: Map<T, T> = emptyMap()
    }

    class GenericRequiredCtorBox<T>(val item: T) {
        var held: Int = 0
    }

    class BoundGenericLateinit<T : Any> {
        lateinit var item: T
        var tag: String = ""
    }

    data class ChoiceAndName(val choice: SingleChoice, val name: String)

    data class GenericPair<A, B>(val first: A, val second: B)

    class CurrentAwareScalars {
        var fixedLocalDateTime: LocalDateTime = LocalDateTime.of(2025, 1, 2, 3, 4)
        var fixedOffsetDateTime: OffsetDateTime = OffsetDateTime.parse("2025-01-02T03:04:05Z")
        var fixedZonedDateTime: ZonedDateTime = ZonedDateTime.parse("2025-01-02T03:04:05Z")
        var fixedDate: Date = Date(1000L)
        var otherDate: Date = Date(5000L)
        var nullableOnlyEnum: SingleChoice? = SingleChoice.ONLY
        var choiceAndName: ChoiceAndName = ChoiceAndName(SingleChoice.ONLY, "-wow-probe")
        var genericPair: GenericPair<String, Int> = GenericPair("-wow-probe", 7)
    }

    class KotlinDurationHolder(
        var kotlinDur: KotlinDuration = 5.seconds,
        var kotlinDurNull: KotlinDuration? = null,
    )

    class SingleChoiceContainers {
        var id: String = "i"

        @JsonIgnore
        var choiceArray: Array<SingleChoice> = arrayOf(SingleChoice.ONLY)

        @JsonIgnore
        var choiceOpt: Optional<SingleChoice> = Optional.of(SingleChoice.ONLY)

        @JsonIgnore
        var choiceList: List<SingleChoice> = listOf(SingleChoice.ONLY)

        @JsonIgnore
        var choiceMap: Map<String, SingleChoice> = mapOf("__wow_probe__" to SingleChoice.ONLY)
    }

    private fun kotlinSlotOf(owner: Class<*>, propertyName: String): StateSnapshotProbe.Slot {
        val prop = owner.kotlin.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
            .first { it.name == propertyName }
        return StateSnapshotProbe.kotlinSlot(
            StateJson.mapper.constructType(owner),
            owner,
            prop,
            requireNotNull(prop.javaField),
        )
    }

    private fun javaSlotOf(owner: Class<*>, fieldName: String): StateSnapshotProbe.Slot =
        StateSnapshotProbe.javaSlot(StateJson.mapper.constructType(owner), owner, owner.getDeclaredField(fieldName))

    @Test
    fun `roundTrips covers every supported scalar type in primitive, boxed, null, and non-null forms`() {
        val props = AllScalars::class.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
        val ownerType = StateJson.mapper.constructType(AllScalars::class.java)
        props.forEach { prop ->
            val slot = StateSnapshotProbe.kotlinSlot(
                ownerType,
                AllScalars::class.java,
                prop,
                requireNotNull(prop.javaField),
            )
            StateSnapshotProbe.roundTrips(slot).assert().describedAs(prop.name).isEqualTo(true)
        }
    }

    @Test
    fun `roundTrips generates distinct values for date-time and Any while returning null for non-null single-constant enum`() {
        StateSnapshotProbe.roundTrips(kotlinSlotOf(SameAsProbeScalars::class.java, "fixedDateTime"))
            .assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(SameAsProbeScalars::class.java, "onlyEnum"))
            .assert().isNull()
        StateSnapshotProbe.roundTrips(kotlinSlotOf(SameAsProbeScalars::class.java, "anySame"))
            .assert().isEqualTo(true)
    }

    @Test
    fun `roundTrips verifies held Kotlin containers, arrays, optionals, and identity-equals objects`() {
        val props = KotlinContainersHeld::class.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
        val ownerType = StateJson.mapper.constructType(KotlinContainersHeld::class.java)
        props.forEach { prop ->
            val slot = StateSnapshotProbe.kotlinSlot(
                ownerType,
                KotlinContainersHeld::class.java,
                prop,
                requireNotNull(prop.javaField),
            )
            StateSnapshotProbe.roundTrips(slot).assert().describedAs(prop.name).isEqualTo(true)
        }
    }

    @Test
    fun `roundTrips detects lost mutations across Kotlin containers, arrays, optionals, and custom edge shapes`() {
        listOf(
            "iterableStr",
            "starList",
            "ifaceList",
            "deepList",
            "starMap",
            "ifaceKeyMap",
            "optPresent",
            "optEmpty",
            "listEmpty",
            "listOrig",
            "setEmpty",
            "setOrig",
            "mapEmpty",
            "mapOtherKey",
            "mapSameKeyDiffVal",
            "arrEmpty",
            "arrOrig",
            "anyInt",
            "anyOpt",
            "anyArr",
            "anyList",
            "anySet",
            "anyMap",
            "nonDataLost",
            "emptyJson",
            "nullableStr",
        ).forEach { name ->
            StateSnapshotProbe.roundTrips(kotlinSlotOf(KotlinContainersEdge::class.java, name))
                .assert().describedAs(name).isEqualTo(false)
        }
        listOf("ifaceVal", "abstractVal", "secondaryVal", "emptyCtorVal", "reqUnbuildable").forEach { name ->
            StateSnapshotProbe.roundTrips(kotlinSlotOf(KotlinContainersEdge::class.java, name))
                .assert().describedAs(name).isNull()
        }
    }

    @Test
    fun `roundTrips handles generic Kotlin type parameters gracefully`() {
        StateSnapshotProbe.roundTrips(kotlinSlotOf(GenericMemberHolder::class.java, "value"))
            .assert().isEqualTo(false)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(GenericMemberHolder::class.java, "entries"))
            .assert().isEqualTo(false)
    }

    @Test
    fun `roundTrips covers Java containers, arrays, raw types, wildcards, and depth limits`() {
        listOf(
            "stringArray",
            "intList",
            "stringCollection",
            "rawList",
            "objectList",
            "nestedList",
            "stringSet",
            "stringMap",
            "objectKeyMap",
            "intKeyMap",
            "rawMap",
            "optString",
        ).forEach { field ->
            StateSnapshotProbe.roundTrips(javaSlotOf(JavaSnapshotProbeFixtures.JavaContainers::class.java, field))
                .assert().describedAs(field).isEqualTo(true)
        }
        listOf(
            "ignoredArray",
            "ignoredSameLenArray",
            "interfaceArray",
            "iterableField",
            "interfaceList",
            "wildcardList",
            "deepList",
            "interfaceKeyMap",
            "plainBean",
        ).forEach { field ->
            StateSnapshotProbe.roundTrips(
                javaSlotOf(JavaSnapshotProbeFixtures.JavaIgnoredContainers::class.java, field),
            ).assert().describedAs(field).isEqualTo(false)
        }
        listOf("nullInterfaceArray", "nullPlainBean").forEach { field ->
            StateSnapshotProbe.roundTrips(
                javaSlotOf(JavaSnapshotProbeFixtures.JavaIgnoredContainers::class.java, field),
            ).assert().describedAs(field).isNull()
        }
    }

    @Test
    fun `roundTrips exercises instantiation fallbacks, uninstantiable types, and lateinit initialization`() {
        val dummySlot = kotlinSlotOf(AbstractHolder::class.java, "count")
        StateSnapshotProbe.roundTrips(dummySlot).assert().isNull()
        val intType = StateJson.mapper.constructType(Int::class.javaPrimitiveType!!)
        StateSnapshotProbe.roundTrips(
            StateSnapshotProbe.Slot(
                ownerType = StateJson.mapper.constructType(MarkerFace::class.java),
                valueType = intType,
                kotlinType = null,
                memberBindings = TypeBindings.emptyBindings(),
                nullable = false,
                read = { 0 },
                write = { _, _ -> },
            ),
        ).assert().isNull()
        StateSnapshotProbe.roundTrips(
            StateSnapshotProbe.Slot(
                ownerType = StateJson.mapper.constructType(Color::class.java),
                valueType = intType,
                kotlinType = null,
                memberBindings = TypeBindings.emptyBindings(),
                nullable = false,
                read = { 0 },
                write = { _, _ -> },
            ),
        ).assert().isNull()

        StateSnapshotProbe.roundTrips(kotlinSlotOf(RequiredCtorState::class.java, "held"))
            .assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(RequiredCtorState::class.java, "ignored"))
            .assert().isEqualTo(false)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(UnbuildableCtorState::class.java, "held"))
            .assert().isNull()
        StateSnapshotProbe.roundTrips(
            javaSlotOf(JavaSnapshotProbeFixtures.PrivateNoArgWithCreator::class.java, "tag"),
        ).assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(MixedLateinitState::class.java, "tag"))
            .assert().isEqualTo(true)
    }

    @Test
    fun `UnheldStateMembers falls back to static classification when probe cannot instantiate the state`() {
        val found = UnheldStateMembers.problems("s", StaticFallbackState::class.java, WrittenModels())
            .associate { it.name to it.why }
        found.assert().containsAllEntriesOf(
            mapOf(
                "ignored" to Why.IGNORED,
                "trans" to Why.TRANSIENT,
                "hidden" to Why.IGNORED_TYPE,
                "readOnly" to Why.UNREAD,
            ),
        )
        // No property of Jackson's reaches it: a snapshot loses it, though the probe cannot build the state (#9838).
        found["unseen"].assert().isEqualTo(Why.UNPROBED)

        // Its class's ignorals write it and do not read it back (#10025).
        UnheldStateMembers.problems("s", StaticAllowGettersState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("allowed" to Why.UNREAD))
        UnheldStateMembers.problems("s", StaticExcludedState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("dropped" to Why.EXCLUDED))
        UnheldStateMembers.problems("s", StaticBridgedState::class.java, WrittenModels())
            .assert().isEmpty()
    }

    @Test
    fun `UnheldStateMembers handles internal-name ignorals, inclusions, Java static fields, and direct any-getter names`() {
        UnheldStateMembers.problems("s", IgnoredByInternalNameState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("hiddenFlag" to Why.IGNORED))

        UnheldStateMembers.problems("s", IncludedNameEdgeState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().containsAllEntriesOf(mapOf("secret" to Why.IGNORED, "flag" to Why.UNREAD))

        UnheldStateMembers.problems(
            "s",
            JavaSnapshotProbeFixtures.JavaContainers::class.java,
            WrittenModels(),
        ).assert().isEmpty()

        UnheldStateMembers.problems(
            "s",
            JavaSnapshotProbeFixtures.UnpairedAnyGetterDirectName::class.java,
            WrittenModels(),
        ).associate { it.name to it.why }
            .assert().containsAllEntriesOf(mapOf("extras" to Why.UNREAD, "untouched" to Why.UNSEEN))

        UnheldStateMembers.problems(
            "s",
            JavaSnapshotProbeFixtures.SyntheticFieldHost.InnerJavaState::class.java,
            WrittenModels(),
        ).assert().isEmpty()
    }

    @Test
    fun `roundTrips refuses allowGetters lateinit while preserving guarded init bridged state (#9290)`() {
        StateSnapshotProbe.roundTrips(kotlinSlotOf(AllowGettersLateinitState::class.java, "note"))
            .assert().isEqualTo(false)
        UnheldStateMembers.problems("s", AllowGettersLateinitState::class.java, WrittenModels())
            .associate { it.name to it.why }
            .assert().isEqualTo(mapOf("note" to Why.UNREAD))

        StateSnapshotProbe.roundTrips(kotlinSlotOf(GuardedInitBridgedState::class.java, "_status"))
            .assert().isNull()
        UnheldStateMembers.problems("s", GuardedInitBridgedState::class.java, WrittenModels())
            .assert().isEmpty()
    }

    @Test
    fun `roundTrips supports concrete collections, queues, and maps without crashing on non-comparable TreeSet (#9292)`() {
        val heldProps = ConcreteContainersHeld::class.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
        val concreteOwnerType = StateJson.mapper.constructType(ConcreteContainersHeld::class.java)
        heldProps.forEach { prop ->
            val slot = StateSnapshotProbe.kotlinSlot(
                concreteOwnerType,
                ConcreteContainersHeld::class.java,
                prop,
                requireNotNull(prop.javaField),
            )
            StateSnapshotProbe.roundTrips(slot).assert().describedAs(prop.name).isEqualTo(true)
        }
        UnheldStateMembers.problems("s", ConcreteContainersHeld::class.java, WrittenModels())
            .assert().isEmpty()

        listOf(
            "arrayList",
            "linkedList",
            "hashSet",
            "treeSet",
            "arrayDeque",
            "arrayDequeOrig",
            "priorityQueue",
            "linkedHashMap",
            "treeMap",
            "concurrentHashMap",
            "sortedSet",
            "deque",
            "navigableMap",
            "starArray",
            "enumSet",
            "enumMap",
        ).forEach { name ->
            StateSnapshotProbe.roundTrips(kotlinSlotOf(ConcreteContainersUnseen::class.java, name))
                .assert().describedAs(name).isEqualTo(false)
        }
        listOf(
            "nonComparableTreeSet",
            "nonComparableTreeMap",
            "noArglessList",
            "noArglessMap",
            "runnableArray",
        ).forEach { name ->
            StateSnapshotProbe.roundTrips(kotlinSlotOf(ConcreteContainersUnseen::class.java, name))
                .assert().describedAs(name).isNull()
        }
    }

    @Test
    fun `newEmptyContainer resolves abstract, enum-parameterized, and subinterface fallbacks and rejects raw enum containers (#9292, #9405)`() {
        StateSnapshotProbe.newEmptyContainer(ConcurrentNavigableMap::class.java)
            .assert().isInstanceOf(ConcurrentSkipListMap::class.java)
        StateSnapshotProbe.newEmptyContainer(AbstractSequentialList::class.java)
            .assert().isInstanceOf(LinkedList::class.java)
        StateSnapshotProbe.newEmptyContainer(AbstractQueue::class.java)
            .assert().isInstanceOf(PriorityQueue::class.java)
        StateSnapshotProbe.newEmptyContainer(BlockingDeque::class.java)
            .assert().isInstanceOf(LinkedBlockingDeque::class.java)
        StateSnapshotProbe.newEmptyContainer(EnumSet::class.java).assert().isNull()
        StateSnapshotProbe.newEmptyContainer(EnumMap::class.java).assert().isNull()

        val tf = StateJson.mapper.typeFactory
        val colorEnumMap = tf.constructMapType(EnumMap::class.java, Color::class.java, String::class.java)
        val colorEnumSet = tf.constructCollectionType(EnumSet::class.java, Color::class.java)
        StateSnapshotProbe.newEmptyContainer(colorEnumMap).assert().isInstanceOf(EnumMap::class.java)
        StateSnapshotProbe.newEmptyContainer(colorEnumSet).assert().isInstanceOf(EnumSet::class.java)
        StateSnapshotProbe.newEmptyContainer(StateJson.mapper.constructType(EnumMap::class.java)).assert().isNull()
        StateSnapshotProbe.newEmptyContainer(StateJson.mapper.constructType(EnumSet::class.java)).assert().isNull()
        StateSnapshotProbe.newEmptyContainer(StateJson.mapper.constructType(ArrayList::class.java))
            .assert().isInstanceOf(ArrayList::class.java)
    }

    @Test
    fun `roundTrips handles non-uninitialized read-back errors, no-arg bean ctor and lateinit fallbacks (#9290)`() {
        var reads = 0
        val throwingReadSlot = StateSnapshotProbe.Slot(
            ownerType = StateJson.mapper.constructType(NonEmptyReadableState::class.java),
            valueType = StateJson.mapper.constructType(String::class.java),
            kotlinType = null,
            memberBindings = TypeBindings.emptyBindings(),
            nullable = false,
            read = { target ->
                reads++
                if (reads > 1) {
                    val cause = IllegalStateException("synthetic getter failure on reloaded instance")
                    throw InvocationTargetException(cause)
                }
                (target as NonEmptyReadableState).tag
            },
            write = { target, value -> (target as NonEmptyReadableState).tag = value as String },
        )
        StateSnapshotProbe.roundTrips(throwingReadSlot).assert().isNull()

        StateSnapshotProbe.roundTrips(kotlinSlotOf(LateinitNoArgBeanState::class.java, "tag"))
            .assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(GenericLateinitState::class.java, "tag"))
            .assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(RequiredNoArgBeanCtor::class.java, "tag"))
            .assert().isEqualTo(true)
    }

    private fun genericSlotOf(
        ownerType: tools.jackson.databind.JavaType,
        propertyName: String,
    ): StateSnapshotProbe.Slot {
        val owner = ownerType.rawClass
        val prop = owner.kotlin.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
            .first { it.name == propertyName }
        return StateSnapshotProbe.kotlinSlot(ownerType, owner, prop, prop.javaField!!)
    }

    @Test
    fun `roundTrips preserves bound generic JavaType arguments for Kotlin and Java holders (#9319)`() {
        val tf = StateJson.mapper.typeFactory
        val ignoredBoxType = tf.constructParametricType(GenericBox::class.java, SecretTag::class.java)
        StateSnapshotProbe.roundTrips(genericSlotOf(ignoredBoxType, "payload")).assert().isEqualTo(false)

        val stringBoxType = tf.constructParametricType(GenericBox::class.java, String::class.java)
        StateSnapshotProbe.roundTrips(genericSlotOf(stringBoxType, "payload")).assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(genericSlotOf(stringBoxType, "items")).assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(genericSlotOf(stringBoxType, "keyed")).assert().isEqualTo(true)

        val intBoxType = tf.constructParametricType(GenericBox::class.java, Int::class.javaObjectType)
        StateSnapshotProbe.roundTrips(genericSlotOf(intBoxType, "keyed")).assert().isEqualTo(true)

        val genericCtorType = tf.constructParametricType(GenericRequiredCtorBox::class.java, String::class.java)
        StateSnapshotProbe.roundTrips(genericSlotOf(genericCtorType, "held")).assert().isEqualTo(true)

        val genericLateinitType = tf.constructParametricType(BoundGenericLateinit::class.java, String::class.java)
        StateSnapshotProbe.roundTrips(genericSlotOf(genericLateinitType, "tag")).assert().isEqualTo(true)

        val javaIgnoredBox = tf.constructParametricType(
            JavaSnapshotProbeFixtures.JavaGenericBox::class.java,
            SecretTag::class.java,
        )
        StateSnapshotProbe.roundTrips(
            StateSnapshotProbe.javaSlot(
                javaIgnoredBox,
                JavaSnapshotProbeFixtures.JavaGenericBox::class.java,
                JavaSnapshotProbeFixtures.JavaGenericBox::class.java.getDeclaredField("payload"),
            ),
        ).assert().isEqualTo(false)
    }

    @Test
    fun `roundTrips propagates current across date-time, custom, nullable enum, and single-choice containers (#9319)`() {
        val currentAwareType = StateJson.mapper.constructType(CurrentAwareScalars::class.java)
        CurrentAwareScalars::class.declaredMemberProperties
            .filterIsInstance<KMutableProperty1<*, *>>()
            .forEach { prop ->
                val slot = StateSnapshotProbe.kotlinSlot(
                    currentAwareType,
                    CurrentAwareScalars::class.java,
                    prop,
                    prop.javaField!!,
                )
                StateSnapshotProbe.roundTrips(slot).assert().describedAs(prop.name).isEqualTo(true)
            }
        StateSnapshotProbe.roundTrips(kotlinSlotOf(KotlinDurationHolder::class.java, "kotlinDur"))
            .assert().isEqualTo(true)
        StateSnapshotProbe.roundTrips(kotlinSlotOf(KotlinDurationHolder::class.java, "kotlinDurNull"))
            .assert().isEqualTo(true)

        listOf("choiceArray", "choiceOpt", "choiceList", "choiceMap").forEach { name ->
            StateSnapshotProbe.roundTrips(kotlinSlotOf(SingleChoiceContainers::class.java, name))
                .assert().describedAs("kotlin:$name").isEqualTo(false)
            val javaSlot = javaSlotOf(JavaSnapshotProbeFixtures.JavaSingleChoiceContainers::class.java, name)
            StateSnapshotProbe.roundTrips(javaSlot)
                .assert().describedAs("java:$name").isEqualTo(false)
        }

        val strType = StateJson.mapper.constructType(String::class.java)
        val anyType = StateJson.mapper.constructType(Any::class.java)
        val intType = StateJson.mapper.constructType(Int::class.javaObjectType)
        val runnableType = StateJson.mapper.constructType(Runnable::class.java)
        StateSnapshotProbe.mapKeyFor(null).assert().isEqualTo("__wow_probe__")
        StateSnapshotProbe.mapKeyFor(strType).assert().isEqualTo("__wow_probe__")
        StateSnapshotProbe.mapKeyFor(anyType).assert().isEqualTo("__wow_probe__")
        StateSnapshotProbe.mapKeyFor(intType).assert().isEqualTo(7)
        StateSnapshotProbe.mapKeyFor(runnableType).assert().isEqualTo("__wow_probe__")
    }
}
