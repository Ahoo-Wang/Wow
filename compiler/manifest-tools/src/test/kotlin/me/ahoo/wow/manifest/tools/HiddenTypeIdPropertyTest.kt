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
import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonManagedReference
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
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.module.kotlin.KotlinInvalidNullException

/**
 * A polymorphic member whose type id is an existing property (or property) that is not `visible = true` is consumed by
 * Jackson's type deserializer before the branch's creator runs (#9193): with a default the branch reads back the
 * default, and without one reading fails. The build refuses it on states, events and commands, naming `visible = true`.
 */
class HiddenTypeIdPropertyTest {
    data class PlainState(val id: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = WithDefault::class, name = "rounded"))
    open class DefaultBase

    class WithDefault(val kind: String = "unset", val amount: Double = 0.0) : DefaultBase()

    class HolderOfDefault(val item: DefaultBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = Bare::class, name = "bare"))
    open class BareBase

    class Bare(val kind: String, val amount: Double) : BareBase()

    class HolderOfBare(val item: BareBase)

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    @JsonSubTypes(JsonSubTypes.Type(value = VisibleBranch::class, name = "seen"))
    open class VisibleBase

    class VisibleBranch(val kind: String, val amount: Double) : VisibleBase()

    class HolderOfVisible(val item: VisibleBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = FixedKindBranch::class, name = "fixed"))
    open class FixedBase {
        open val kind: String = "fixed"
    }

    class FixedKindBranch(val amount: Double) : FixedBase() {
        override val kind: String = "fixed"
    }

    class HolderOfFixed(val item: FixedBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = PropertyBranch::class, name = "prop"))
    open class PropertyBase

    class PropertyBranch(val kind: String = "unset", val amount: Double = 0.0) : PropertyBase()

    class HolderOfProperty(val item: PropertyBase)

    /** Polymorphic branches that unwrap a type holding the hidden type id property (#9193). */
    data class KindTag(val kind: String = "unset")

    class FixedKindTag {
        val kind: String get() = "fixed-tag"
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = UnwrappedKindBranch::class, name = "wrapped"))
    open class UnwrappedBase

    class UnwrappedKindBranch(
        @field:JsonUnwrapped val tag: KindTag,
        val amount: Double = 0.0,
    ) : UnwrappedBase()

    class HolderOfUnwrapped(val item: UnwrappedBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = UnwrappedFixedBranch::class, name = "fixed-tag"))
    open class UnwrappedFixedBase

    class UnwrappedFixedBranch(
        @field:JsonUnwrapped val tag: FixedKindTag = FixedKindTag(),
        val amount: Double = 0.0,
    ) : UnwrappedFixedBase() {
        private val extra = LinkedHashMap<String, String>()

        @JsonAnyGetter
        fun extra(): Map<String, String> = extra

        @JsonAnySetter
        fun putExtra(key: String, value: String) {
            extra[key] = value
        }
    }

    class HolderOfUnwrappedFixed(val item: UnwrappedFixedBase)

    /** Branch with a write-only property beside its hidden type id. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = WriteOnlySiblingBranch::class, name = "wo"))
    open class WriteOnlySiblingBase

    class WriteOnlySiblingBranch(val kind: String = "unset") : WriteOnlySiblingBase() {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var secret: String = "s"
    }

    class HolderOfWriteOnlySibling(val item: WriteOnlySiblingBase)

    /** Polymorphic property whose branch is a platform class (`kotlin.Pair`). */
    class HolderOfPlatformBranch(
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "first")
        @JsonSubTypes(JsonSubTypes.Type(value = Pair::class, name = "pair"))
        val item: Any,
    )

    /** Unwrapped inner objects with custom reader, platform type, and final field. */
    @JsonDeserialize(using = CustomKindTagDeserializer::class)
    data class CustomKindTag(val kind: String = "custom")

    class CustomKindTagDeserializer : ValueDeserializer<CustomKindTag>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomKindTag = CustomKindTag("custom")
    }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    class FinalFieldTag {
        @JvmField
        val kind: String = "final-tag"
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = UnwrappedCustomBranch::class, name = "custom"),
        JsonSubTypes.Type(value = UnwrappedFinalFieldBranch::class, name = "final-tag"),
    )
    open class UnwrappedSafeBase

    class UnwrappedCustomBranch(
        @field:JsonUnwrapped val tag: CustomKindTag = CustomKindTag(),
        val amount: Double = 0.0,
    ) : UnwrappedSafeBase()

    class UnwrappedFinalFieldBranch(
        @field:JsonUnwrapped val tag: FinalFieldTag = FinalFieldTag(),
        val amount: Double = 0.0,
    ) : UnwrappedSafeBase()

    class HolderOfUnwrappedSafe(val item: UnwrappedSafeBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "first")
    @JsonSubTypes(JsonSubTypes.Type(value = UnwrappedPlatformBranch::class, name = "p"))
    open class UnwrappedPlatformBase

    class UnwrappedPlatformBranch(
        @field:JsonUnwrapped val pair: Pair<String, String> = "p" to "v",
        val amount: Double = 0.0,
    ) : UnwrappedPlatformBase()

    class HolderOfUnwrappedPlatform(val item: UnwrappedPlatformBase)

    /** Forward `@JsonManagedReference` hidden type id is NOT exempt on snapshot (only `@JsonBackReference` is, #9180). */
    class RefChild(val name: String = "c") {
        @JsonBackReference
        var parent: Any? = null
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = BackRefBranch::class, name = "ref"),
        JsonSubTypes.Type(value = UnwrappedBackRefBranch::class, name = "uref"),
    )
    open class BackRefBase

    class BackRefBranch(val amount: Double = 0.0) : BackRefBase() {
        @JsonManagedReference
        var kind: RefChild? = null
    }

    class BackRefTag {
        @JsonManagedReference
        var kind: RefChild? = null
    }

    class UnwrappedBackRefBranch(
        @field:JsonUnwrapped val tag: BackRefTag = BackRefTag(),
        val amount: Double = 0.0,
    ) : BackRefBase()

    class HolderOfBackRef(val item: BackRefBase)

    /** Branch with a custom deserializer (`readsProperties == false`). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = CustomReadBranch::class, name = "custom"))
    open class CustomReadBase

    @JsonDeserialize(using = CustomReadBranchDeserializer::class)
    class CustomReadBranch(val kind: String = "custom", val amount: Double = 0.0) : CustomReadBase()

    class CustomReadBranchDeserializer : ValueDeserializer<CustomReadBranch>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomReadBranch {
            val tree = ctxt.readTree(p)
            return CustomReadBranch("custom", tree.get("amount").asDouble())
        }
    }

    class HolderOfCustomRead(val item: CustomReadBase)

    /** Field-read branches: a final field is ignored on write-back, a mutable field is lost. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = FinalFieldBranch::class, name = "final-field"))
    open class FinalFieldBase

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    class FinalFieldBranch : FinalFieldBase() {
        @JvmField
        val kind: String = "final-field"

        @JvmField
        var amount: Double = 0.0
    }

    class HolderOfFinalField(val item: FinalFieldBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = MutableFieldBranch::class, name = "mut-field"))
    open class MutableFieldBase

    class MutableFieldBranch : MutableFieldBase() {
        @JvmField
        var kind: String = "unset"

        @JvmField
        var amount: Double = 0.0
    }

    class HolderOfMutableField(val item: MutableFieldBase)

    private fun fragment(
        state: Class<*> = PlainState::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Note", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Noted", schema = schemaRef(it.name)) },
                    ),
                ),
            ),
        ),
    )

    private fun complete(
        state: Class<*> = PlainState::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
    ): Manifest = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
        .complete(fragment(state, command, event))

    @Test
    fun `state and event holding EXISTING_PROPERTY type id read by creator with default are refused`() {
        val writtenState = StateJson.mapper.writeValueAsString(HolderOfDefault(WithDefault("rounded", 12.5)))
        val backState = StateJson.mapper.readValue(writtenState, HolderOfDefault::class.java)
        (backState.item as WithDefault).kind.assert().isEqualTo("unset")

        val stateError = assertThrows<IllegalStateException> { complete(state = HolderOfDefault::class.java) }
        stateError.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out",
            "item<WithDefault>.kind",
            "a constructor parameter of ${WithDefault::class.java.name}",
            "visible = true",
        )

        val writtenEvent = WowJson.mapper.writeValueAsString(HolderOfDefault(WithDefault("rounded", 12.5)))
        val backEvent = WowJson.mapper.readValue(writtenEvent, HolderOfDefault::class.java)
        (backEvent.item as WithDefault).kind.assert().isEqualTo("unset")

        val eventError = assertThrows<IllegalStateException> { complete(event = HolderOfDefault::class.java) }
        eventError.message.assert().contains(
            "Events whose classes read a value Wow's JSON leaves out",
            "item<WithDefault>.kind",
            "a constructor parameter of ${WithDefault::class.java.name}",
            "visible = true",
        )

        val commandError = assertThrows<IllegalStateException> { complete(command = HolderOfDefault::class.java) }
        commandError.message.assert().contains(
            "Commands whose classes read a value the body a node writes leaves out",
            "item<WithDefault>.kind",
            "visible = true",
        )
    }

    @Test
    fun `state and event holding EXISTING_PROPERTY type id read by creator with no default are refused`() {
        val writtenState = StateJson.mapper.writeValueAsString(HolderOfBare(Bare("bare", 2.5)))
        assertThrows<KotlinInvalidNullException> {
            StateJson.mapper.readValue(writtenState, HolderOfBare::class.java)
        }

        val stateError = assertThrows<IllegalStateException> { complete(state = HolderOfBare::class.java) }
        stateError.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out",
            "item<Bare>.kind",
            "visible = true",
        )

        val writtenEvent = WowJson.mapper.writeValueAsString(HolderOfBare(Bare("bare", 2.5)))
        assertThrows<KotlinInvalidNullException> {
            WowJson.mapper.readValue(writtenEvent, HolderOfBare::class.java)
        }

        val eventError = assertThrows<IllegalStateException> { complete(event = HolderOfBare::class.java) }
        eventError.message.assert().contains(
            "Events whose classes read a value Wow's JSON leaves out",
            "item<Bare>.kind",
            "visible = true",
        )
    }

    @Test
    fun `EXISTING_PROPERTY with visible = true or non-read fixed kind property is accepted`() {
        val writtenVisible = StateJson.mapper.writeValueAsString(HolderOfVisible(VisibleBranch("seen", 5.0)))
        val backVisible = StateJson.mapper.readValue(writtenVisible, HolderOfVisible::class.java)
        (backVisible.item as VisibleBranch).kind.assert().isEqualTo("seen")

        complete(state = HolderOfVisible::class.java, event = HolderOfVisible::class.java).defs.assert().isNotEmpty()
        complete(state = HolderOfFixed::class.java, event = HolderOfFixed::class.java).defs.assert().isNotEmpty()
    }

    @Test
    fun `PROPERTY type id with visible = false read by branch creator is also refused`() {
        val stateError = assertThrows<IllegalStateException> { complete(state = HolderOfProperty::class.java) }
        val message = stateError.message.orEmpty()
        message.assert().contains("item<PropertyBranch>")
        if (message.startsWith("States whose classes read a value")) {
            message.assert().contains("item<PropertyBranch>.kind", "visible = true")
        }
    }

    @Test
    fun `unwrapped hidden type id read by inner class is refused while unwrapped fixed kind and custom reader pass`() {
        val wrappedError = assertThrows<IllegalStateException> { complete(state = HolderOfUnwrapped::class.java) }
        wrappedError.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out",
            "item<UnwrappedKindBranch>.kind",
            "a constructor parameter of ${KindTag::class.java.name}",
            "visible = true",
        )

        complete(state = HolderOfUnwrappedFixed::class.java).defs.assert().isNotEmpty()
        complete(state = HolderOfCustomRead::class.java).defs.assert().isNotEmpty()
    }

    @Test
    fun `field-read hidden type id refuses mutable field and accepts final field`() {
        val mutableError = assertThrows<IllegalStateException> { complete(state = HolderOfMutableField::class.java) }
        mutableError.message.assert().contains(
            "States whose classes read a value Wow's JSON leaves out",
            "item<MutableFieldBranch>.kind",
            "visible = true",
        )

        complete(state = HolderOfFinalField::class.java).defs.assert().isNotEmpty()
    }

    @Test
    fun `platform, unwrapped custom, unwrapped final-field, write-only sibling, and back-ref branches behave consistently`() {
        val models = WrittenModels()
        UnwrittenReads.problems("platform", HolderOfPlatformBranch::class.java, UnwrittenReads.Writer.SNAPSHOT, models)
            .assert().isEmpty()
        UnwrittenReads.problems(
            "unwrapped-safe",
            HolderOfUnwrappedSafe::class.java,
            UnwrittenReads.Writer.SNAPSHOT,
            models,
        ).assert().isEmpty()
        UnwrittenReads.problems(
            "unwrapped-platform",
            HolderOfUnwrappedPlatform::class.java,
            UnwrittenReads.Writer.SNAPSHOT,
            models,
        ).assert().isEmpty()
        UnwrittenReads.problems("back-ref", HolderOfBackRef::class.java, UnwrittenReads.Writer.SNAPSHOT, models)
            .map { it.what }
            .assert()
            .containsExactlyInAnyOrder(
                "item<BackRefBranch>.kind, a field of ${BackRefBranch::class.java.name} " +
                    "(consumed by @JsonTypeInfo as its type id; set visible = true on @JsonTypeInfo)",
                "item<UnwrappedBackRefBranch>.kind, a field of ${BackRefTag::class.java.name} " +
                    "(consumed by @JsonTypeInfo as its type id; set visible = true on @JsonTypeInfo)",
            )

        val siblingProblems = UnwrittenReads.problems(
            "wo-sibling",
            HolderOfWriteOnlySibling::class.java,
            UnwrittenReads.Writer.SNAPSHOT,
            models,
        ).map { it.what }
        siblingProblems.any { it.contains("item<WriteOnlySiblingBranch>.kind") && it.contains("visible = true") }
            .assert().isTrue()
    }
}
