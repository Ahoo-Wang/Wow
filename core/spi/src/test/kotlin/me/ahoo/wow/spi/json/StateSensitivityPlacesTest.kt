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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Where a state's class may declare a sensitive value beside a Kotlin property of its own: getters as a Java class has
 * them, members a supertype declares, a platform's containers, and types that hold themselves by other names.
 */
class StateSensitivityPlacesTest {
    /** The state every other one here is compared with. */
    class Displayed(
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: String,
    )

    /** A getter that is no Kotlin property's, as a Java class writes it: the field of its name carries the rule. */
    class ByJavaGetter {
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        private val phone: String = "13812345678"

        fun getPhone(): String = phone
    }

    /** A getter without the `get`, which Jackson takes for its annotation. */
    class ByFluentGetter {
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        private val phone: String = "13812345678"

        @JsonProperty("phone")
        fun phone(): String = phone
    }

    open class Reachable {
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
        private val phone: String = "13812345678"

        open fun getPhone(): String = phone
    }

    /** Overrides a getter whose own class carries the rule on its field. */
    class ByOverriddenGetter : Reachable() {
        override fun getPhone(): String = "10086"
    }

    interface MarkedReachable {
        @get:StateSensitivityTest.PhoneMark
        val phone: String
    }

    interface StillReachable : MarkedReachable

    /** Implements a property an interface above its own declares, by an annotation class that carries the rule. */
    class ByMarkedInterface(override val phone: String) : StillReachable

    /** Beside a value of the platform's that holds none. */
    class BesideInstant(
        val at: Instant,
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4)) val phone: String,
    )

    class Lists(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: List<String>)

    class Sequences(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Sequence<String>)

    object LastTwo : MaskStrategy {
        override fun mask(value: SensitiveValue): String = "**"
    }

    class ByOwnStrategy(
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(strategy = LastTwo::class)) val phone: String,
    )

    open class Secured {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = ""
    }

    class Vault(val name: String) : Secured()

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(Branch::class, name = "branch"), JsonSubTypes.Type(Leaf::class, name = "leaf"))
    sealed interface Node

    data class Branch(val left: Node, val right: Node) : Node

    data class Leaf(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String) : Node

    class Rooted(val root: Node)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(Fork::class, name = "fork"), JsonSubTypes.Type(Tip::class, name = "tip"))
    sealed interface Listed

    data class Fork(val next: List<Listed>) : Listed

    data class Tip(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String) : Listed

    class ListedRoot(val root: Listed)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(Mail::class, name = "mail"), JsonSubTypes.Type(Phone::class, name = "phone"))
    sealed interface Contact

    data class Mail(@field:Sensitive(SensitivityLevel.CONFIDENTIAL) val address: String) : Contact

    data class Phone(@field:Sensitive(SensitivityLevel.DISPLAY) val address: String) : Contact

    class Reached(val by: Contact)

    private inline fun <reified T> text(): String =
        StateSensitivity.textOf(StatePlaces(StateJson.mapper).of(T::class.java))

    @Test
    fun `a rule behind a getter that is no Kotlin property's, or on what one overrides, is the property's`() {
        val declared = text<Displayed>()
        declared.assert().isEqualTo("0: 6:.phone>1\n16:display keep 3 4")
        text<ByJavaGetter>().assert().isEqualTo(declared)
        text<ByFluentGetter>().assert().isEqualTo(declared)
        text<ByOverriddenGetter>().assert().isEqualTo(declared)
        text<ByMarkedInterface>().assert().isEqualTo(declared)
        text<BesideInstant>().assert().isEqualTo(declared)
    }

    @Test
    fun `a sequence is written as a list is, and its rule is each element's`() {
        text<Sequences>().assert().isEqualTo(text<Lists>()).contains("2:[]")
    }

    @Test
    fun `a mask strategy of the service's own is told by its class`() {
        text<ByOwnStrategy>().assert().contains("display strategy ${LastTwo::class.java.name}")
            .isNotEqualTo(text<Displayed>())
    }

    @Test
    fun `a write-only property a superclass declares is left out of what its subclass writes`() {
        text<Vault>().assert().isEqualTo("0: 4:.pin>1\n9:writeOnly")
    }

    @Test
    fun `a polymorphic type that holds itself is told once, below the name or in the array its type id is written by`() {
        text<Rooted>().assert().contains(".root", ".branch", ".left", ".right", ".leaf", ".secret")
        val listed = text<ListedRoot>()
        listed.assert().contains(".root", "2:[]", ".next", ".secret").doesNotContain("fork", "tip")
        text<ListedRoot>().assert().isEqualTo(listed)
    }

    @Test
    fun `a value two alternatives mask otherwise is told by the rules of both`() {
        text<Reached>().assert().contains("confidential keep 0 0|display keep 0 0")
    }

    @Test
    fun `a value a read answers as null is told by its level alone`() {
        StateSensitivity.redacted("display").assert().isEqualTo("display redact")
            .isNotEqualTo(StateSensitivity.ruleOf("display"))
    }
}
