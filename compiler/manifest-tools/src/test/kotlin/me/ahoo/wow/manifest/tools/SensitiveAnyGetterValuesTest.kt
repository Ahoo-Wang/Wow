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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.AnyGetterValues
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A sensitive value type, written as its string. */
@JvmInline
@Sensitive(SensitivityLevel.CONFIDENTIAL)
value class ExtraIban(val value: String)

/** A class that holds a sensitive property. */
data class ExtraCard(val holder: String, @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val number: String)

/** A class that holds the sensitive class one level down. */
data class ExtraWallet(val name: String, val card: ExtraCard)

/** A class that holds the sensitive class in a list, beside one that holds nothing sensitive. */
data class SensitiveExtraPurse(val label: ExtraPlain, val cards: List<ExtraCard>)

/** A recursive type that holds a sensitive value type and itself. */
data class ExtraTree(val iban: ExtraIban, val children: List<ExtraTree>)

/** A class that holds nothing sensitive. */
data class ExtraPlain(val name: String, val count: Int)

/** A state whose any-getter is a property's getter, its map's values a sensitive value type. */
class IbanExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraIban> = mapOf("card" to ExtraIban("DE-1"))
}

/** A state whose any-getter and any-setter are a property's field, its map's values a class with a sensitive property. */
class CardExtras(val sku: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, ExtraCard> = linkedMapOf()
}

/** A state whose any-getter is a method of no property, its map's values lists of a class with a sensitive property. */
class CardListExtras(val sku: String) {
    @JsonAnyGetter
    fun entries(): Map<String, List<ExtraCard>> = emptyMap()
}

/** A state whose any-getter's map holds the sensitive class one level down. */
class WalletExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraWallet> = emptyMap()
}

/** A state whose any-getter's map holds, or holds null for, a class with the sensitive class in a list. */
class SensitivePurseExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, SensitiveExtraPurse?> = emptyMap()
}

/** A state whose any-getter's map holds a recursive type that holds a sensitive value type. */
class TreeExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, ExtraTree> = emptyMap()
}

/** A state whose any-getter's map is keyed by a sensitive value type: each key is written as a property's name. */
class IbanKeyedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<ExtraIban, String> = emptyMap()
}

/** An open class whose own any-getter's map holds a sensitive value type. */
class IbanBag(val label: String) {
    @get:JsonAnyGetter
    val more: Map<String, ExtraIban> = emptyMap()
}

/** A state whose any-getter's map holds an open class whose any-getter holds a sensitive value. */
class BagExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, IbanBag> = emptyMap()
}

/** A state whose any-getter's map holds strings. */
class StringExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, String> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/** A state whose any-getter's map holds any value. */
class AnyExtras(val sku: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf()
}

/** A state whose any-getter's map holds a class with nothing sensitive, in lists. */
class PlainExtras(val sku: String) {
    @JsonAnyGetter
    fun entries(): Map<String, List<ExtraPlain>> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

/**
 * A sensitive value among the values of an any-getter's map, at any depth, fails the generation (#7771): Wow's JSON
 * writes the entries beside the class's properties, under keys the schema does not declare, which a read leaves alone
 * as values of unknown kind, so every read would answer and publish the value raw. A map of values that hold nothing
 * sensitive is described as it was, open.
 */
class SensitiveAnyGetterValuesTest {
    private fun refusal(type: Class<*>): String = assertThrows<IllegalStateException> {
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
    }.message.orEmpty()

    private fun open(type: Class<*>) {
        val manifest = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
        defOf(manifest, type)["additionalProperties"].assert().isEqualTo(true)
    }

    @Test
    fun `a sensitive value type as the values of a getter any-getter fails, naming the class, the any-getter and the type`() {
        refusal(IbanExtras::class.java).assert().isEqualTo(
            "Sensitive values among the entries of an any-getter: ${IbanExtras::class.java.name}'s any-getter " +
                "extras holds the @Sensitive value type ${ExtraIban::class.java.name}. " +
                AnyGetterValues.REMEDY,
        )
    }

    @Test
    fun `a class with a sensitive property as the values of a field any-getter fails, naming the property`() {
        refusal(CardExtras::class.java).assert().isEqualTo(
            "Sensitive values among the entries of an any-getter: ${CardExtras::class.java.name}'s any-getter " +
                "extras holds the @Sensitive value ${ExtraCard::class.java.name}.number. " + AnyGetterValues.REMEDY,
        )
    }

    @Test
    fun `lists of a class with a sensitive property as the values of a method any-getter fail`() {
        refusal(CardListExtras::class.java).assert()
            .contains("${CardListExtras::class.java.name}'s any-getter entries holds the @Sensitive value ")
            .contains("${ExtraCard::class.java.name}.number")
    }

    @Test
    fun `a sensitive property one level down fails`() {
        refusal(WalletExtras::class.java).assert()
            .contains("${WalletExtras::class.java.name}'s any-getter extras holds the @Sensitive value ")
            .contains("${ExtraWallet::class.java.name}.card.number")
    }

    @Test
    fun `a sensitive property of a class the values hold in a list fails, named by its path from the values`() {
        refusal(SensitivePurseExtras::class.java).assert().isEqualTo(
            "Sensitive values among the entries of an any-getter: ${SensitivePurseExtras::class.java.name}'s any-getter " +
                "extras holds the @Sensitive value ${SensitiveExtraPurse::class.java.name}.cards.number. " +
                AnyGetterValues.REMEDY,
        )
    }

    @Test
    fun `a recursive type that holds a sensitive value type fails`() {
        refusal(TreeExtras::class.java).assert()
            .contains("${TreeExtras::class.java.name}'s any-getter extras holds the @Sensitive value ")
            .contains("${ExtraTree::class.java.name}.iban")
    }

    @Test
    fun `a sensitive value type as the map's keys fails, each key being written as a property's name`() {
        refusal(IbanKeyedExtras::class.java).assert().contains(
            "${IbanKeyedExtras::class.java.name}'s any-getter extras holds the @Sensitive value type " +
                ExtraIban::class.java.name,
        )
    }

    @Test
    fun `an open class among the values whose own any-getter holds a sensitive value fails, naming that class`() {
        refusal(BagExtras::class.java).assert().contains(
            "${IbanBag::class.java.name}'s any-getter more holds the @Sensitive value type " +
                ExtraIban::class.java.name,
        )
    }

    @Test
    fun `Java any-getters whose values hold a sensitive value fail, on a field, a getter and a method`() {
        refusal(JavaCardExtrasByField::class.java).assert().contains(
            "${JavaCardExtrasByField::class.java.name}'s any-getter extras holds the @Sensitive value " +
                "${JavaSecretCard::class.java.name}.number",
        )
        refusal(JavaCardExtrasByGetter::class.java).assert().contains(
            "${JavaCardExtrasByGetter::class.java.name}'s any-getter extras holds the @Sensitive value " +
                "${JavaSecretCard::class.java.name}.number",
        )
        refusal(JavaIbanExtrasByMethod::class.java).assert().contains(
            "${JavaIbanExtrasByMethod::class.java.name}'s any-getter entries holds the @Sensitive value type " +
                ExtraIban::class.java.name,
        )
    }

    @Test
    fun `a map of strings, of any value, or of a class with nothing sensitive stays open`() {
        open(StringExtras::class.java)
        open(AnyExtras::class.java)
        open(PlainExtras::class.java)
        open(JavaExtrasByField::class.java)
    }
}
