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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
}
