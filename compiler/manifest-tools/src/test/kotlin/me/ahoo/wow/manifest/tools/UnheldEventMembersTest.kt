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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers.Why
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import kotlin.properties.Delegates

/**
 * An event holds nothing its JSON does not hold (#9188): the committing node evolves from the decided event
 * object, while every replay reads the event back from the log, where an ignored member is not. Each refused row holds
 * a value that differs between the decided object and its decoded round trip; each accepted row round-trips identically
 * or derives its value without construction/assignment input.
 */
class UnheldEventMembersTest {
    data class PlainState(val id: String)

    /** The issue's event: an ignored constructor parameter with a default. */
    data class Opened(val level: Int, @JsonIgnore val tier: String = "default")

    data class FieldIgnoredVal(val level: Int, @field:JsonIgnore val tier: String = "default")

    class BodyVarIgnored(val level: Int) {
        @JsonIgnore
        var tier: String = "default"
    }

    class GetterIgnoredVar(val level: Int) {
        @get:JsonIgnore
        var tier: String = "default"
    }

    class SetterIgnoredVar(val level: Int) {
        @set:JsonIgnore
        var tier: String = "default"
    }

    class IgnoredLateinit(val level: Int) {
        @JsonIgnore
        lateinit var tier: String

        fun tierOrNull(): String? = if (this::tier.isInitialized) tier else null
    }

    class IgnoredDelegated(val level: Int) {
        @get:JsonIgnore
        var tier: Int by Delegates.observable(0) { _, _, _ -> }
    }

    @JsonIgnoreProperties("tier")
    data class ClassIgnoredVal(val level: Int, val tier: String = "default")

    @JsonIgnoreProperties("tier")
    open class IgnoringBase(val level: Int)

    class SupertypeIgnored(level: Int, val tier: String = "default") : IgnoringBase(level)

    class JvmFieldTransientVal(val level: Int, @JvmField @Transient val tier: String = "default")

    class JvmFieldTransientVar(val level: Int) {
        @JvmField
        @Transient
        var tier: String = "default"
    }

    /** Held objects: value object, unwrapped member, list element, polymorphic branch. */
    data class Detail(val code: String, @JsonIgnore val note: String = "default")

    data class HoldsDetail(val level: Int, val detail: Detail)

    data class UnwrapsDetail(val level: Int, @field:JsonUnwrapped val detail: Detail)

    data class ListsDetails(val level: Int, val details: List<Detail>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = GoldTier::class, name = "gold"))
    sealed interface Tier

    data class GoldTier(val points: Int, @JsonIgnore val source: String = "default") : Tier

    data class HoldsTier(val level: Int, val tier: Tier)

    /** Accepted: computed getter, `by lazy`, and non-constructor constant `val`. */
    data class DerivedEvent(val level: Int) {
        @get:JsonIgnore
        val computed: String get() = "L$level"

        @get:JsonIgnore
        val lazyLabel: String by lazy { "lazy-$level" }

        @JsonIgnore
        val derived: String = "const-$level"
    }

    /** Accepted: written and read back normally. */
    data class WrittenEvent(val level: Int, val tier: String = "default")

    /** Refused (#10389): read whole by a custom deserializer that drops its ignored constructor val. */
    @JsonDeserialize(using = WholeEventDeserializer::class)
    data class WholeEvent(val level: Int, @JsonIgnore val tier: String = "default")

    class WholeEventDeserializer : ValueDeserializer<WholeEvent>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): WholeEvent {
            val tree = ctxt.readTree(p)
            return WholeEvent(tree.get("level").asInt(), "custom")
        }
    }

    /** Accepted: read whole by a custom deserializer that preserves its constructor vals. */
    @JsonDeserialize(using = KeptWholeEventDeserializer::class)
    data class KeptWholeEvent(val level: Int, val tier: String = "default")

    class KeptWholeEventDeserializer : ValueDeserializer<KeptWholeEvent>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): KeptWholeEvent {
            val tree = ctxt.readTree(p)
            return KeptWholeEvent(tree.get("level").asInt(), tree.get("tier").asString())
        }
    }

    /** Warned: read whole by a custom deserializer in an event the probe cannot construct. */
    @JsonDeserialize(using = UnbuiltWholeEventDeserializer::class)
    class UnbuiltWholeEvent(val code: UpCode, @JsonIgnore val tier: String = "default")

    class UnbuiltWholeEventDeserializer : ValueDeserializer<UnbuiltWholeEvent>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): UnbuiltWholeEvent =
            UnbuiltWholeEvent(UpCode(ctxt.readTree(p).get("code").asString()))
    }

    /** Accepted: ignored mutable backing map held through `@JsonAnyGetter` and `@JsonAnySetter`. */
    class OpenAnyEvent(val level: Int) {
        @JsonIgnore
        private var extra = LinkedHashMap<String, Any?>()

        @JsonAnyGetter
        fun extra(): Map<String, Any?> = extra

        @JsonAnySetter
        fun putExtra(key: String, value: Any?) {
            extra[key] = value
        }
    }

    /** Refused: fieldless getter-only collection (`SETTERLESS`) does not bridge an unrelated ignored field. */
    class SetterlessNotBridgingEvent(val level: Int) {
        @JsonIgnore
        private val hiddenTags = mutableListOf<String>()

        val tags: MutableList<String>
            get() = hiddenTags

        @JsonIgnore
        var tier: String = "default"
    }

    /** Refused: field-ignored property whose getter/setter keep its name (`hasField == false`, name in carried). */
    class FieldIgnoredKeptAccessorEvent(val level: Int) {
        @field:JsonIgnore
        @get:JsonProperty("code")
        @set:JsonProperty("code")
        var code: String = "ok"

        @field:JsonIgnore
        @get:JsonProperty("active")
        @set:JsonProperty("active")
        var isActive: Boolean = false

        @JsonIgnore
        var tier: String = "default"
    }

    /** Subclass declares an ignored member with the same name as a superclass private member. */
    class SubIgnoredSameNameAsSuperPrivate(level: Int) : HiddenSuperBase(level) {
        @JsonIgnore
        var tier: String = "sub"
    }

    /** Accepted: superclass un-annotated private val shadowed by subclass `@JsonIgnore` computed getter (#9295). */
    class SubWithIgnoredComputedSameName(level: Int) : HiddenSuperBase(level) {
        @get:JsonIgnore
        val tier: String get() = "L$level"
    }

    /** Refused: conflicting access marks (field READ_ONLY + getter WRITE_ONLY) drop the property from Jackson. */
    class ConflictingAccessVar(val level: Int) {
        @field:JsonProperty(access = JsonProperty.Access.READ_ONLY)
        @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var tier: String = "default"
    }

    /** Refused: class-level `@JsonIgnoreProperties` matching `@JvmName`-renamed accessors. */
    @JsonIgnoreProperties("seen")
    class IgnoredByInternalNameEvent(val level: Int) {
        @get:JvmName("getSeen")
        @set:JvmName("setSeen")
        var hiddenFlag: Boolean = false
    }

    /** Refused: class-level `@JsonIgnoreProperties` matching a `@JsonProperty`-renamed wire name. */
    @JsonIgnoreProperties("wire_tier")
    class RenamedClassIgnoredEvent(val level: Int) {
        @JsonProperty("wire_tier")
        var tier: String = "default"
    }

    /** Refused: class-level `@JsonIgnoreProperties` on subclass blames only the subclass var, not hidden base val. */
    @JsonIgnoreProperties("tier")
    class SubClassIgnoredSameNameAsSuperPrivate(level: Int) : HiddenSuperBase(level) {
        var tier: String = "sub"
    }

    /** Accepted: ignored backing field bridged by a fieldless getter and setter. */
    class SetterBridgedEvent(val level: Int) {
        @JsonIgnore
        private var raw: Int = 0

        var encoded: String
            get() = raw.toString()
            set(value) {
                raw = value.toInt()
            }
    }

    /** Accepted: ignored backing field bridged by a fieldless getter and constructor parameter. */
    class CtorBridgedEvent(val level: Int, encoded: String) {
        @JsonIgnore
        private var raw: Int = encoded.toInt()

        val encoded: String
            get() = raw.toString()
    }

    /** Refused: has a written computed getter (not read), so it does not bridge the ignored member. */
    class ComputedPlusIgnoredEvent(val level: Int) {
        val summary: String get() = "L$level"

        @JsonIgnore
        var tier: String = "default"
    }

    /** Supertype private member hidden by a subclass property of the same name, plus an overridden open var. */
    open class HiddenSuperBase(val level: Int, private val tier: String = "base") {
        open var shared: String = "base"

        fun baseTier(): String = tier
    }

    class HiddenSuperSub(level: Int, val tier: String = "sub") : HiddenSuperBase(level) {
        override var shared: String = "sub"
    }

    /** Accepted: fieldless `var` (no backing field) and a platform object (`Pair`) held on the event. */
    class FieldlessVarAndPlatformEvent(val level: Int, val pair: Pair<String, String>) {
        @get:JsonIgnore
        var alias: Int
            get() = level
            set(_) = Unit
    }

    /** Refused: non-transient `@JvmField` with `@JsonIgnore` is refused as IGNORED, not TRANSIENT. */
    class JvmFieldIgnoredVar(val level: Int) {
        @JvmField
        @JsonIgnore
        var tier: String = "default"
    }

    private fun fragment(event: Class<*>? = null, command: Class<*>? = null) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "vault",
                        state = StateManifest(schemaRef(PlainState::class.java.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Open", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Opened", schema = schemaRef(it.name)) },
                    ),
                ),
            ),
        ),
    )

    private fun complete(event: Class<*>? = null, command: Class<*>? = null): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(fragment(event, command))
    }

    private fun roundTrip(value: Any): Any =
        WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(value), value.javaClass)

    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    fun `an event member that Wow's JSON does not write and read back should fail the generation`(
        name: String,
        event: Any,
        valueOf: (Any) -> Any?,
        site: String,
    ) {
        val refusal = complete(event = event.javaClass).exceptionOrNull()
        refusal.assert().describedAs(name).isInstanceOf(IllegalStateException::class.java)
        val found = UnheldEventMembers.problems("e", event.javaClass, WrittenModels())
        found.map { it.toString() }.assert().describedAs("$name: exact refused members").containsExactly(site)
        refusal!!.message.assert().isEqualTo(
            "Events whose classes hold a value given at construction or assigned after it that Wow's JSON does not " +
                "write and read back: shop.vault event Opened (${event.javaClass.name}): $site. " +
                "The committing node evolves from the decided event object, while every replay reads the event " +
                "back from the log, where such a member is not, so the same command can decide one way on the " +
                "committing node and another after a replay. Have Wow's JSON write it and read it back (remove what " +
                "ignores it or marks it read-only), or derive it from what is written: a computed getter, a by lazy " +
                "val, or a val with no such mark its class computes from its constructor's arguments.",
        )
        valueOf(roundTrip(event)).assert().describedAs("$name: decoded event loses decided value")
            .isNotEqualTo(valueOf(event))
    }

    @Test
    fun `derived computed getters, lazy properties, written members, custom readers, and commands should pass`() {
        complete(event = DerivedEvent::class.java).exceptionOrNull().assert().isNull()
        val derivedBack = roundTrip(DerivedEvent(3)) as DerivedEvent
        derivedBack.computed.assert().isEqualTo("L3")
        derivedBack.lazyLabel.assert().isEqualTo("lazy-3")
        derivedBack.derived.assert().isEqualTo("const-3")

        complete(event = WrittenEvent::class.java).exceptionOrNull().assert().isNull()
        (roundTrip(WrittenEvent(3, "gold")) as WrittenEvent).tier.assert().isEqualTo("gold")

        val wholeRefusal = complete(event = WholeEvent::class.java).exceptionOrNull()
        wholeRefusal.assert().isInstanceOf(IllegalStateException::class.java)
        wholeRefusal!!.message.assert().contains("${WholeEvent::class.java.name}#tier (${Why.IGNORED.text})")

        complete(event = KeptWholeEvent::class.java).exceptionOrNull().assert().isNull()
        (roundTrip(KeptWholeEvent(3, "gold")) as KeptWholeEvent).tier.assert().isEqualTo("gold")

        val warnings = mutableListOf<String>()
        UnheldEventMembers.problems("e", UnbuiltWholeEvent::class.java, WrittenModels(), warnings::add)
            .assert().isEmpty()
        warnings.assert().hasSize(1)
        warnings.single().assert().contains(UnbuiltWholeEvent::class.java.name, "code")

        complete(event = OpenAnyEvent::class.java).exceptionOrNull().assert().isNull()
        val openBack = roundTrip(OpenAnyEvent(2).apply { putExtra("k", "v") }) as OpenAnyEvent
        openBack.extra().assert().isEqualTo(mapOf("k" to "v"))

        complete(event = SetterBridgedEvent::class.java).exceptionOrNull().assert().isNull()
        val setterBack = roundTrip(SetterBridgedEvent(2).apply { encoded = "42" }) as SetterBridgedEvent
        setterBack.encoded.assert().isEqualTo("42")

        complete(event = CtorBridgedEvent::class.java).exceptionOrNull().assert().isNull()
        val ctorBack = roundTrip(CtorBridgedEvent(2, "99")) as CtorBridgedEvent
        ctorBack.encoded.assert().isEqualTo("99")

        complete(event = FieldlessVarAndPlatformEvent::class.java).exceptionOrNull().assert().isNull()
        val pairBack = roundTrip(FieldlessVarAndPlatformEvent(4, "a" to "b")) as FieldlessVarAndPlatformEvent
        pairBack.pair.assert().isEqualTo("a" to "b")

        complete(event = JavaUnheldEvent.NoArgFixed::class.java).exceptionOrNull().assert().isNull()
        val fixedBack = roundTrip(JavaUnheldEvent.NoArgFixed().apply { level = 7 }) as JavaUnheldEvent.NoArgFixed
        fixedBack.fixed.assert().isEqualTo("constant")

        complete(event = HiddenSuperSub::class.java).exceptionOrNull().assert().isNull()
        val hiddenBack = roundTrip(HiddenSuperSub(5, "custom").also { it.shared = "updated" }) as HiddenSuperSub
        hiddenBack.tier.assert().isEqualTo("custom")
        hiddenBack.shared.assert().isEqualTo("updated")
        hiddenBack.baseTier().assert().isEqualTo("base")

        // Base un-annotated private val shadowed by subclass @JsonIgnore computed getter round-trips losslessly (#9295).
        val shadowedJson = WowJson.mapper.writeValueAsString(SubWithIgnoredComputedSameName(5))
        shadowedJson.assert().isEqualTo("""{"level":5,"shared":"base"}""")
        val shadowedBack = WowJson.mapper.readValue(shadowedJson, SubWithIgnoredComputedSameName::class.java)
        shadowedBack.tier.assert().isEqualTo("L5")
        shadowedBack.shared.assert().isEqualTo("base")
        shadowedBack.baseTier().assert().isEqualTo("base")
        UnheldEventMembers.problems("e", SubWithIgnoredComputedSameName::class.java, WrittenModels()).assert().isEmpty()
        complete(event = SubWithIgnoredComputedSameName::class.java).exceptionOrNull().assert().isNull()

        // The same ignored member is still allowed on a command (not stored as an event).
        complete(command = Opened::class.java).exceptionOrNull().assert().isNull()

        // A @JvmField @Transient constructor val is still read by Jackson's creator, so UnwrittenReads refuses it.
        complete(event = JvmFieldTransientVal::class.java).exceptionOrNull()?.message.assert().contains(
            "Events whose classes read a value Wow's JSON leaves out",
            "tier, a constructor parameter of ${JvmFieldTransientVal::class.java.name}",
        )
    }

    companion object {
        private fun row(
            event: Any,
            member: String,
            why: Why,
            owner: Class<*> = event.javaClass,
            valueOf: (Any) -> Any?,
        ) = Arguments.of(event.javaClass.simpleName, event, valueOf, "${owner.name}#$member (${why.text})")

        @JvmStatic
        fun refused(): List<Arguments> = refusedDirect() + refusedInheritedAndHeld()

        private fun refusedDirect(): List<Arguments> = listOf(
            row(Opened(1, "gold"), "tier", Why.IGNORED) { (it as Opened).tier },
            row(FieldIgnoredVal(1, "gold"), "tier", Why.IGNORED) { (it as FieldIgnoredVal).tier },
            row(BodyVarIgnored(1).also { it.tier = "gold" }, "tier", Why.IGNORED) { (it as BodyVarIgnored).tier },
            row(GetterIgnoredVar(1).also { it.tier = "gold" }, "tier", Why.IGNORED) { (it as GetterIgnoredVar).tier },
            row(SetterIgnoredVar(1).also { it.tier = "gold" }, "tier", Why.IGNORED) { (it as SetterIgnoredVar).tier },
            row(IgnoredLateinit(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as IgnoredLateinit).tierOrNull()
            },
            row(IgnoredDelegated(1).also { it.tier = 9 }, "tier", Why.IGNORED) { (it as IgnoredDelegated).tier },
            row(ClassIgnoredVal(1, "gold"), "tier", Why.IGNORED) { (it as ClassIgnoredVal).tier },
            row(JvmFieldTransientVar(1).also { it.tier = "gold" }, "tier", Why.TRANSIENT) {
                (it as JvmFieldTransientVar).tier
            },
            row(JavaUnheldEvent(1, "gold"), "tier", Why.IGNORED) { (it as JavaUnheldEvent).tier },
            row(
                JavaUnheldEvent.NoArgMutable().apply {
                    level = 1
                    note = "changed"
                },
                "note",
                Why.IGNORED,
            ) { (it as JavaUnheldEvent.NoArgMutable).note },
            row(ComputedPlusIgnoredEvent(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as ComputedPlusIgnoredEvent).tier
            },
            row(SetterlessNotBridgingEvent(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as SetterlessNotBridgingEvent).tier
            },
            row(FieldIgnoredKeptAccessorEvent(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as FieldIgnoredKeptAccessorEvent).tier
            },
            row(JvmFieldIgnoredVar(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as JvmFieldIgnoredVar).tier
            },
        )

        private fun refusedInheritedAndHeld(): List<Arguments> = listOf(
            row(SupertypeIgnored(1, "gold"), "tier", Why.IGNORED) { (it as SupertypeIgnored).tier },
            row(SubIgnoredSameNameAsSuperPrivate(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as SubIgnoredSameNameAsSuperPrivate).tier
            },
            row(SubClassIgnoredSameNameAsSuperPrivate(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as SubClassIgnoredSameNameAsSuperPrivate).tier
            },
            row(ConflictingAccessVar(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as ConflictingAccessVar).tier
            },
            row(IgnoredByInternalNameEvent(1).also { it.hiddenFlag = true }, "hiddenFlag", Why.IGNORED) {
                (it as IgnoredByInternalNameEvent).hiddenFlag
            },
            row(RenamedClassIgnoredEvent(1).also { it.tier = "gold" }, "tier", Why.IGNORED) {
                (it as RenamedClassIgnoredEvent).tier
            },
            row(HoldsDetail(1, Detail("c", "gold")), "note", Why.IGNORED, Detail::class.java) {
                (it as HoldsDetail).detail.note
            },
            row(UnwrapsDetail(1, Detail("c", "gold")), "note", Why.IGNORED, Detail::class.java) {
                (it as UnwrapsDetail).detail.note
            },
            row(ListsDetails(1, listOf(Detail("c", "gold"))), "note", Why.IGNORED, Detail::class.java) {
                (it as ListsDetails).details.single().note
            },
            row(HoldsTier(1, GoldTier(5, "gold")), "source", Why.IGNORED, GoldTier::class.java) {
                ((it as HoldsTier).tier as GoldTier).source
            },
        )
    }
}
