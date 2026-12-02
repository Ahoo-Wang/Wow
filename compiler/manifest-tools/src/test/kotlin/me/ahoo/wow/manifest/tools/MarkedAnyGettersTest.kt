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
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A state whose any-getter is a property's getter, the property's field marked sensitive. */
class SensitiveExtras(val sku: String) {
    @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
    @get:JsonAnyGetter
    val extras: Map<String, String> = mapOf("card" to "c-1")
}

/** A state whose any-getter and any-setter are a property's field, its getter carrying a query alias. */
class AliasedExtras(val sku: String) {
    @get:QueryAlias("state.more")
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/** An annotation that carries `@Sensitive`, a sensitivity wherever it is used. */
@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@Sensitive(SensitivityLevel.CONFIDENTIAL)
annotation class ExtrasSecret

/** A state whose any-getter and any-setter are a property's field, which carries an annotation carrying `@Sensitive`. */
class BundledSecretExtras(val sku: String) {
    @ExtrasSecret
    @JsonAnyGetter
    @JsonAnySetter
    val extras: MutableMap<String, Any?> = linkedMapOf("card" to "c-1")
}

/**
 * A query mark on the member Jackson takes as a class's any-getter, or on the property whose place its entries take,
 * fails the generation (#7761): Wow's JSON writes the entries under keys the schema does not declare, beside the
 * class's properties, so no read would mask them and no query would name them by the mark.
 */
class MarkedAnyGettersTest {
    private fun refusal(type: Class<*>): String = assertThrows<IllegalStateException> {
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(type))
    }.message.orEmpty()

    @Test
    fun `a sensitive mark on the field of a property whose getter is the any-getter fails, naming it`() {
        refusal(SensitiveExtras::class.java).assert().isEqualTo(
            "Query marks on the any-getter of ${SensitiveExtras::class.java.name}: @Sensitive on extras. " +
                OpenClasses.MARKS_REMEDY,
        )
    }

    @Test
    fun `a query alias on the getter of a property whose field is the any-getter fails, naming it`() {
        refusal(AliasedExtras::class.java).assert().isEqualTo(
            "Query marks on the any-getter of ${AliasedExtras::class.java.name}: @QueryAlias on extras. " +
                OpenClasses.MARKS_REMEDY,
        )
    }

    @Test
    fun `an annotation carrying a sensitive mark on the any-getter's field fails, naming it`() {
        refusal(BundledSecretExtras::class.java).assert().isEqualTo(
            "Query marks on the any-getter of ${BundledSecretExtras::class.java.name}: @ExtrasSecret on extras. " +
                OpenClasses.MARKS_REMEDY,
        )
    }

    @Test
    fun `a sensitive mark on an any-getter method of no property fails, naming it`() {
        refusal(JavaSecretExtras::class.java).assert().isEqualTo(
            "Query marks on the any-getter of ${JavaSecretExtras::class.java.name}: @Sensitive on entries. " +
                OpenClasses.MARKS_REMEDY,
        )
    }
}
