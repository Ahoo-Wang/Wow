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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonGetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.commandFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.InternalSerializedProperties
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.annotation.JsonNaming
import java.util.Optional
import java.beans.Transient as BeansTransient

private typealias AllocationAlias = InternalSerializedPropertiesTest.NestedAllocation

/**
 * #10571: Manifest generation inspects what Jackson actually writes and reads from [WrittenModels] and warns when a
 * Kotlin `internal` property or `internal set` leaks its `$<module>`-mangled JVM accessor name onto the wire, without
 * false positives on author-written `$` names (`Shape$Pin`, Java `$` members, explicit `@get:JsonProperty`).
 */
@Suppress("ConstructorParameterNaming", "VariableNaming")
class InternalSerializedPropertiesTest {
    @JacksonAnnotationsInside
    @JsonProperty("bundled")
    annotation class BundledName

    @JsonIgnoreType
    class IgnoredPayload {
        internal var hidden: Int = 0
    }

    @JvmInline
    value class Money(internal val cents: Long)

    class SingleValue(internal val raw: String) {
        @JsonValue
        fun asText(): String = raw
    }

    class PropertyJsonValue(@get:JsonValue val raw: String) {
        internal var extra: Int = 0
    }

    enum class Status {
        ACTIVE,
        ;

        internal val rank: Int = 1
    }

    class NestedAllocation {
        internal var ratio: Int = 0
    }

    class UnwrappedNested {
        internal var unwrappedLimit: Int = 0
    }

    class AnyGetterNested {
        internal var mapEntryFlag: Int = 0
    }

    class InvoiceState(val id: String = "1") {
        internal var invoiceAmountLimit: Int = 0
        internal val internalTag: String = "x"
        internal val issuer: String = "acme"
        internal val computedValue: Int get() = invoiceAmountLimit + 1
        internal var amount: Money = Money(0)
        var allocations: List<AllocationAlias> = emptyList()
        var byKey: Map<String, NestedAllocation> = emptyMap()
        var primary: Optional<NestedAllocation> = Optional.empty()

        @JsonUnwrapped
        var wrapped: UnwrappedNested = UnwrappedNested()
    }

    class IsBooleanHolder(val id: String = "1") {
        internal var isActive: Boolean = false
    }

    class OpenInvoice(val id: String = "1") {
        internal val commandSecret: String = ""
        internal var privateSetVar: Int = 0
            private set
    }

    class InternalSetterOnlyHolder(val id: String = "1") {
        @get:JsonIgnore
        var setterOnly: Int = 0
            internal set

        @get:JsonIgnore
        internal var amountOnly: Money = Money(0)
    }

    data class InvoiceOpened(val id: String = "1") {
        internal val eventFlag: Boolean = false
    }

    open class BaseState {
        internal var inheritedLimit: Int = 0

        @get:JsonProperty
        internal val emptyName: String = ""

        @JsonIgnore
        internal var fieldOnlyIgnored: Int = 0

        @JsonProperty("stable")
        internal var fieldOnlyNamed: Int = 0
    }

    @JsonIgnoreProperties("listedOnly")
    class InheritedState(val id: String = "1") : BaseState() {
        internal var listedOnly: Int = 0
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy::class)
    class SnakeCaseState(val id: String = "1") {
        internal var maxCreditLimit: Int = 0
    }

    class PartialAccessorCommand(val id: String = "1") {
        // Jackson merges getter + setter sharing `halfNamed$module`, so either @get: or @set: renames both cleanly.
        @get:JsonProperty("halfNamed")
        internal var halfNamed: Int = 0

        @set:JsonProperty("halfSetter")
        internal var halfSetter: Int = 0

        @get:JsonGetter
        @set:JsonSetter
        internal var emptyGetterSetter: Int = 0

        @get:BeansTransient(false)
        internal val notTransient: Int = 0
    }

    class AnyGetterCommand(val id: String = "1") {
        private val extraEntries = linkedMapOf<String, AnyGetterNested>()

        @JsonAnyGetter
        fun extras(): Map<String, AnyGetterNested> = extraEntries

        @JsonAnySetter
        fun putExtra(key: String, value: AnyGetterNested) {
            extraEntries[key] = value
        }
    }

    @Suppress("InternalSerializedProperty")
    class PreviouslySuppressedState(val id: String = "1") {
        @Suppress("InternalSerializedProperty")
        internal var stillWarns: Int = 0
    }

    class CleanState(val id: String = "1") {
        var safePrivateSet: Int = 0
            private set
        var safeInternalSet: Int = 0
            internal set
        internal var valueClassProp: Money = Money(0)
        val publicVal: String = "ok"

        @JvmField
        internal var jvmFieldVar: Int = 0

        @get:JsonIgnore
        internal val ignoredVal: Int = 0

        @get:JsonProperty("namedVar")
        @set:JsonProperty("namedVar")
        internal var explicitlyNamedVar: Int = 0

        @get:JsonProperty("namedVal")
        internal val explicitlyNamedVal: Int = 0

        @get:JsonGetter("getterNamed")
        @set:JsonSetter("getterNamed")
        internal var getterSetterNamed: Int = 0

        @get:BundledName
        internal val bundledVal: Int = 0

        @get:JvmName("getJvmRenamed")
        @set:JvmName("setJvmRenamed")
        internal var jvmRenamed: Int = 0

        var money: Money = Money(0)
        var single: SingleValue = SingleValue("a")
        var propJsonValue: PropertyJsonValue = PropertyJsonValue("b")
        var status: Status = Status.ACTIVE
    }

    class CleanIgnoredVarsCommand(val id: String = "1") {
        @Suppress("UnusedPrivateProperty")
        private var totallyPrivate: Int = 0

        @get:JsonIgnore
        @set:JsonIgnore
        internal var ignoredAccessors: Int = 0

        @get:BeansTransient
        @set:BeansTransient
        internal var beansTransient: Int = 0

        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var syntheticVar: Int = 0

        var ignoredType: IgnoredPayload? = null
    }

    open class ProtectedSetState(val id: String = "1") {
        var protectedSet: Int = 0
            protected set
    }

    // #10571 trap fixtures: author-written `$` names, WRAPPER_OBJECT `Shape$Pin`, and Java `$` members.
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    sealed interface Shape {
        data class Pin(val label: String) : Shape
    }

    class AuthorDollarNamesState(val id: String = "1") {
        val `Shape$Pin`: String = "public-dollar"

        @get:JsonProperty("Shape\$Pin1")
        val renamedPublic: String = "renamed-public"

        @get:JsonProperty("Shape\$Pin2")
        internal val renamedInternalVal: String = "renamed-internal-val"

        @get:JsonProperty("Shape\$Pin3")
        @set:JsonProperty("Shape\$Pin3")
        internal var renamedInternalVar: String = "renamed-internal-var"

        @set:JsonProperty("Shape\$Pin4")
        internal var setterRenamedDollarVar: String = "setter-renamed-dollar"

        @get:JvmName("getShape\$Pin5")
        internal val jvmNamedDollarVal: String = "jvm-named-dollar"

        val shape: Shape = Shape.Pin("p")
        val javaBean: JavaDollarNamedBean = JavaDollarNamedBean()
    }

    class MangledDollarInternalState(val id: String = "1") {
        internal val `Shape$Pin`: String = "mangled-dollar"
    }

    private fun introspectWarnings(fragment: Manifest): List<String> {
        val warnings = mutableListOf<String>()
        SchemaIntrospector(
            javaClass.classLoader,
            models = WrittenModels(),
            warn = warnings::add,
        ).complete(fragment)
        return warnings
    }

    @Test
    fun `warns on internal var, val, computed val, typealias, and nested classes on states`() {
        val warnings = introspectWarnings(stateFragment(InvoiceState::class.java))
        warnings.assert().anyMatch {
            it.contains("InvoiceState#invoiceAmountLimit") &&
                it.contains("invoiceAmountLimit$") &&
                it.contains("@get:JsonProperty(\"invoiceAmountLimit\") @set:JsonProperty(\"invoiceAmountLimit\")") &&
                !it.contains("InternalSerializedProperty")
        }
        warnings.assert().anyMatch {
            it.contains("InvoiceState#internalTag (internal val)") && it.contains("internalTag$")
        }
        warnings.assert().anyMatch {
            it.contains("InvoiceState#issuer (internal val)") && it.contains("issuer$")
        }
        warnings.assert().anyMatch {
            it.contains("InvoiceState#computedValue (internal val)") && it.contains("computedValue$")
        }
        // jackson-module-kotlin strips `-<hash>$<module>` from value-class accessors, so `amount` is written cleanly.
        StateJson.mapper.writeValueAsString(InvoiceState()).assert()
            .contains("\"amount\":0")
            .doesNotContain("amount$")
        warnings.assert().noneMatch { it.contains("InvoiceState#amount") }
        warnings.assert().anyMatch {
            it.contains("NestedAllocation#ratio") && it.contains("ratio$")
        }
        warnings.assert().anyMatch {
            it.contains("UnwrappedNested#unwrappedLimit") && it.contains("unwrappedLimit$")
        }

        val isBoolean = InternalSerializedProperties.found(listOf(IsBooleanHolder::class.java))
        isBoolean.assert().hasSize(1)
        isBoolean.single().let {
            it.property.assert().isEqualTo("isActive")
            it.getterMangled.assert().isTrue()
            it.setterMangled.assert().isTrue()
        }
    }

    @Test
    fun `warns on internal properties and internal setters on commands, events, and any-getter values`() {
        val commandWarnings = introspectWarnings(commandFragment(OpenInvoice::class.java))
        commandWarnings.assert().anyMatch {
            it.contains("OpenInvoice#commandSecret (internal val)") && it.contains("commandSecret$")
        }
        commandWarnings.assert().anyMatch {
            it.contains("OpenInvoice#privateSetVar (internal var)") && it.contains("privateSetVar$")
        }

        // An unbacked/getter-ignored `internal set` (including value-class setters) leaks `$<module>` and warns.
        val setterWarnings = mutableListOf<String>()
        InternalSerializedProperties.warn(listOf(InternalSetterOnlyHolder::class.java), warn = setterWarnings::add)
        setterWarnings.assert().hasSize(2)
        setterWarnings.assert().anyMatch {
            it.contains("InternalSetterOnlyHolder#setterOnly has an internal setter") && it.contains("setterOnly$")
        }
        setterWarnings.assert().anyMatch {
            it.contains("InternalSetterOnlyHolder#amountOnly has an internal setter") && it.contains("amountOnly-")
        }

        val eventWarnings = introspectWarnings(eventFragment(InvoiceOpened::class.java))
        eventWarnings.assert().anyMatch {
            it.contains("InvoiceOpened#eventFlag (internal val)") && it.contains("eventFlag$")
        }

        val anyGetterWarnings = introspectWarnings(commandFragment(AnyGetterCommand::class.java))
        anyGetterWarnings.assert().anyMatch {
            it.contains("AnyGetterNested#mapEntryFlag") && it.contains("mapEntryFlag$")
        }
    }

    @Test
    fun `warns on inherited internal var, field-only Jackson annotations, SnakeCase naming, and empty accessor names`() {
        val inherited = InternalSerializedProperties.found(listOf(InheritedState::class.java))
        inherited.map { it.property }.assert()
            .contains("inheritedLimit", "emptyName", "fieldOnlyIgnored", "fieldOnlyNamed", "listedOnly")
        StateJson.mapper.writeValueAsString(InheritedState()).assert().contains("listedOnly$")

        val snakeWarnings = introspectWarnings(stateFragment(SnakeCaseState::class.java))
        snakeWarnings.assert().anyMatch {
            it.contains("SnakeCaseState#maxCreditLimit") && it.contains("max_credit_limit$")
        }

        // Jackson merges getter+setter sharing an internalName, so naming either accessor produces clean wire JSON.
        val sample = PartialAccessorCommand().apply {
            halfNamed = 7
            halfSetter = 9
        }
        val written = StateJson.mapper.writeValueAsString(sample)
        written.assert().contains("\"halfNamed\":7", "\"halfSetter\":9")
            .doesNotContain("halfNamed$", "halfSetter$")
        val readBack = StateJson.mapper.readValue(written, PartialAccessorCommand::class.java)
        readBack.halfNamed.assert().isEqualTo(7)
        readBack.halfSetter.assert().isEqualTo(9)

        val partial = InternalSerializedProperties.found(listOf(PartialAccessorCommand::class.java))
        partial.map { it.property }.assert().containsExactlyInAnyOrder("emptyGetterSetter", "notTransient")
        partial.first { it.property == "emptyGetterSetter" }.let {
            it.getterMangled.assert().isTrue()
            it.setterMangled.assert().isTrue()
        }
        partial.first { it.property == "notTransient" }.let {
            it.getterMangled.assert().isTrue()
            it.setterMangled.assert().isFalse()
        }
    }

    @Test
    fun `does not silence warnings with removed @Suppress(InternalSerializedProperty)`() {
        val warnings = introspectWarnings(stateFragment(PreviouslySuppressedState::class.java))
        warnings.assert().anyMatch {
            it.contains("PreviouslySuppressedState#stillWarns") && it.contains("stillWarns$")
        }
    }

    @Test
    fun `does not warn on safe visibilities, JvmField, accessor-ignored, explicitly named, JvmName, or value types`() {
        // A backed `var ... internal set` (like JobState) and an internal value-class property serialize cleanly.
        val cleanJson = StateJson.mapper.writeValueAsString(CleanState().apply { safeInternalSet = 4 })
        cleanJson.assert()
            .contains("\"safeInternalSet\":4", "\"valueClassProp\":0")
            .doesNotContain("safeInternalSet$", "valueClassProp$")
        StateJson.mapper.readValue(cleanJson, CleanState::class.java).safeInternalSet.assert().isEqualTo(4)

        introspectWarnings(stateFragment(CleanState::class.java)).assert().isEmpty()
        introspectWarnings(commandFragment(CleanIgnoredVarsCommand::class.java)).assert().isEmpty()
        introspectWarnings(stateFragment(ProtectedSetState::class.java)).assert().isEmpty()
    }

    @Test
    fun `does not warn on author-written dollar names, WRAPPER_OBJECT Shape$Pin, or Java dollar fields`() {
        val warnings = introspectWarnings(stateFragment(AuthorDollarNamesState::class.java))
        warnings.assert().isEmpty()

        // By contrast, an unannotated internal property whose Kotlin name contains `$` still leaks `$<module>` and warns.
        StateJson.mapper.writeValueAsString(MangledDollarInternalState()).assert().contains("\"shape\$Pin$")
        val mangledWarnings = introspectWarnings(stateFragment(MangledDollarInternalState::class.java))
        mangledWarnings.assert().hasSize(1)
        mangledWarnings.single().assert()
            .contains("MangledDollarInternalState#Shape\$Pin")
            .contains("shape\$Pin$")
    }
}
