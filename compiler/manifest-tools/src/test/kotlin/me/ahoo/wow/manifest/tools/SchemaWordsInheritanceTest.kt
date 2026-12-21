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

import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Schema
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test

/**
 * Property-level `@Summary`, `@Description`, and Swagger `@Schema` inheritance across interfaces and superclasses
 * (#8677): nearest declaration wins, concrete class over direct interface over superinterface, keyword by keyword,
 * including inherited `final` superclass properties whose contract interface carries documentation.
 */
class SchemaWordsInheritanceTest {
    private fun complete(state: Class<*>): Map<String, Any?> =
        defOf(SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state)), state)

    private fun properties(schema: Any?): Map<*, *> = (schema as Map<*, *>)["properties"] as Map<*, *>

    private fun property(state: Class<*>, name: String): Map<*, *> = properties(complete(state))[name] as Map<*, *>

    private fun words(schema: Any?): Pair<Any?, Any?> = (schema as Map<*, *>).let { it["title"] to it["description"] }

    interface DirectInterface {
        @Summary("SKU")
        @Description("The stock keeping unit.")
        val sku: String

        @get:Schema(title = "Barcode", description = "EAN-13 barcode.")
        val barcode: String

        @Summary("Mixed title")
        @get:Schema(title = "Ignored swagger title", description = "Swagger description.")
        val mixed: String
    }

    class DirectImpl(
        override val sku: String,
        override val barcode: String,
        override val mixed: String,
    ) : DirectInterface

    @Test
    fun `a property should inherit Summary, Description and Swagger Schema from a direct interface`() {
        words(property(DirectImpl::class.java, "sku")).assert().isEqualTo("SKU" to "The stock keeping unit.")
        words(property(DirectImpl::class.java, "barcode")).assert().isEqualTo("Barcode" to "EAN-13 barcode.")
        words(property(DirectImpl::class.java, "mixed")).assert().isEqualTo("Mixed title" to "Swagger description.")
    }

    interface GrandInterface {
        @Summary("Grand code")
        @Description("From grand interface.")
        val code: String

        @Summary("Grand label")
        @Description("Label from grand interface.")
        val label: String

        @Summary("Grand note")
        @Description("Note from grand interface.")
        val note: String
    }

    interface MidInterface : GrandInterface {
        @get:Schema(title = "Mid code")
        override val code: String

        @Summary("Mid label")
        @Description("Label from mid interface.")
        override val label: String
    }

    class MultiLevelImpl(
        override val code: String,
        override val label: String,
        override val note: String,
    ) : MidInterface

    @Test
    fun `multi-level interface inheritance should resolve nearest interface first and fall back per keyword`() {
        // Direct interface @Schema title beats superinterface @Summary, while description falls back to superinterface.
        words(property(MultiLevelImpl::class.java, "code")).assert()
            .isEqualTo("Mid code" to "From grand interface.")
        words(property(MultiLevelImpl::class.java, "label")).assert()
            .isEqualTo("Mid label" to "Label from mid interface.")
        words(property(MultiLevelImpl::class.java, "note")).assert()
            .isEqualTo("Grand note" to "Note from grand interface.")
    }

    interface DiamondTop {
        @Summary("Top value")
        @Description("From diamond top.")
        val value: String
    }

    interface DiamondLeft : DiamondTop {
        @Summary("Left value")
        override val value: String
    }

    interface DiamondRight : DiamondTop {
        @Summary("Right value")
        @Description("From diamond right.")
        override val value: String
    }

    class DiamondImpl(override val value: String) : DiamondLeft, DiamondRight

    @Test
    fun `diamond interface inheritance should visit each supertype once in deterministic declaration order`() {
        // Left is declared ahead of Right; Left sets title and Right provides description before DiamondTop.
        words(property(DiamondImpl::class.java, "value")).assert().isEqualTo("Left value" to "From diamond right.")
    }

    class PrecedenceImpl(
        @Summary("Concrete SKU")
        @Description("Concrete description.")
        override val sku: String,
        @get:Schema(title = "Concrete barcode")
        override val barcode: String,
        @Summary(" ")
        @Description("Concrete mixed description.")
        override val mixed: String,
    ) : DirectInterface

    @Test
    fun `concrete class annotations should take precedence over interface annotations word by word`() {
        words(property(PrecedenceImpl::class.java, "sku")).assert()
            .isEqualTo("Concrete SKU" to "Concrete description.")
        // Concrete @Schema title wins over interface @Schema title; description falls back to interface.
        words(property(PrecedenceImpl::class.java, "barcode")).assert()
            .isEqualTo("Concrete barcode" to "EAN-13 barcode.")
        // Blank @Summary on concrete falls back to interface @Summary; concrete @Description wins.
        words(property(PrecedenceImpl::class.java, "mixed")).assert()
            .isEqualTo("Mixed title" to "Concrete mixed description.")
    }

    class ConcreteSwaggerBeatsInterfaceWow(
        @get:Schema(title = "Concrete swagger SKU")
        override val sku: String,
        @Schema(description = "Concrete constructor swagger.")
        override val barcode: String,
        override val mixed: String,
    ) : DirectInterface

    @Test
    fun `concrete class Swagger Schema should beat interface Wow Summary and Description`() {
        words(property(ConcreteSwaggerBeatsInterfaceWow::class.java, "sku")).assert()
            .isEqualTo("Concrete swagger SKU" to "The stock keeping unit.")
        words(property(ConcreteSwaggerBeatsInterfaceWow::class.java, "barcode")).assert()
            .isEqualTo("Barcode" to "Concrete constructor swagger.")
    }

    // The exact #8677 TreeState.children scenario: final superclass property documented on a domain interface.
    interface TreeContract<T> {
        @Summary("Tree ID")
        val id: String

        @Summary("Tree nodes")
        @Description("Default tree nodes description.")
        val children: Set<T>
    }

    abstract class FinalTreeBase<T> : TreeContract<T> {
        final override var children: Set<T> = emptySet()
            protected set
    }

    interface CategoryContract : TreeContract<String> {
        @Summary("Category nodes")
        @Description("Flat ordered category nodes.")
        override val children: Set<String>
    }

    class CategoryTreeState(override val id: String) : FinalTreeBase<String>(), CategoryContract

    interface SwaggerCategoryContract : TreeContract<String> {
        @get:Schema(title = "Swagger categories")
        override val children: Set<String>
    }

    class SwaggerCategoryTreeState(override val id: String) : FinalTreeBase<String>(), SwaggerCategoryContract

    @Test
    fun `an inherited final superclass property should inherit words from a domain interface implemented by the concrete class`() {
        val children = property(CategoryTreeState::class.java, "children")
        words(children).assert().isEqualTo("Category nodes" to "Flat ordered category nodes.")
        // Container item schema must not inherit the container property's words.
        words(children["items"]).assert().isEqualTo(null to null)
        words(property(CategoryTreeState::class.java, "id")).assert().isEqualTo("Tree ID" to null)

        // Direct interface @get:Schema title wins; absent description falls back to TreeContract.
        val swaggerChildren = property(SwaggerCategoryTreeState::class.java, "children")
        words(swaggerChildren).assert().isEqualTo("Swagger categories" to "Default tree nodes description.")
        words(swaggerChildren["items"]).assert().isEqualTo(null to null)
    }

    open class WordedSuperclass(
        @Schema(title = "Constructor title", description = "On superclass primary constructor.")
        open val ctorProp: String,
    ) {
        @JvmField
        @Summary("JvmField summary")
        val jvmFieldProp: String = ""

        @field:Summary("Field summary")
        @field:Description("On superclass backing field.")
        open val fieldProp: String = ""

        @Summary("Private base")
        @Suppress("UnusedPrivateProperty")
        private val shadowed: String = ""
    }

    class WordedSubclass(
        override val ctorProp: String,
        override val fieldProp: String,
        val shadowed: String,
    ) : WordedSuperclass(ctorProp)

    @Test
    fun `a subclass should inherit words from non-private superclass properties and ignore unrelated private ones`() {
        words(property(WordedSubclass::class.java, "ctorProp")).assert()
            .isEqualTo("Constructor title" to "On superclass primary constructor.")
        words(property(WordedSubclass::class.java, "fieldProp")).assert()
            .isEqualTo("Field summary" to "On superclass backing field.")
        words(property(WordedSubclass::class.java, "jvmFieldProp")).assert()
            .isEqualTo("JvmField summary" to null)
        words(property(WordedSubclass::class.java, "shadowed")).assert().isEqualTo(null to null)
    }

    interface ComputedContract {
        @Summary("Total")
        @Description("Computed total.")
        val total: Long

        @Summary("Defaulted")
        @get:Schema(description = "From interface default getter.")
        val defaulted: String get() = "ok"
    }

    class ComputedImpl : ComputedContract {
        override val total: Long get() = 42L
    }

    @Test
    fun `computed properties and interface default getters should inherit words from interfaces`() {
        words(property(ComputedImpl::class.java, "total")).assert().isEqualTo("Total" to "Computed total.")
        words(property(ComputedImpl::class.java, "defaulted")).assert()
            .isEqualTo("Defaulted" to "From interface default getter.")
    }

    interface GenericHolder<T> {
        @Summary("Held item")
        @Description("Generic description.")
        val item: T
    }

    abstract class StringHolder : GenericHolder<String> {
        @get:Schema(description = "Bridged string description.")
        abstract override val item: String
    }

    class ConcreteStringHolder(override val item: String) : StringHolder()

    @Test
    fun `a generic override should read the concrete getter rather than its JVM bridge and inherit from generic supertypes`() {
        words(property(ConcreteStringHolder::class.java, "item")).assert()
            .isEqualTo("Held item" to "Bridged string description.")
    }

    interface KotlinContract {
        @Summary("Kotlin title")
        @Description("Declared on Kotlin interface.")
        val title: String

        @Summary("Kotlin active")
        @Description("Boolean property on Kotlin interface.")
        val isActive: Boolean
    }

    /** Read under the names its getters write, so that its snapshot reads back (#9143). */
    class KotlinImplementingJava(
        @param:JsonProperty("code") private val rawCode: String = "",
        @param:JsonProperty("isActive") private val rawActive: Boolean = false,
    ) : JavaWordedContracts.DirectCoded {
        override fun getCode(): String = rawCode

        override fun isActive(): Boolean = rawActive
    }

    @Test
    fun `Java interfaces, Java superclasses and Kotlin interfaces implemented by Java should inherit words`() {
        // DirectCoded overrides title only; description falls back to BaseCoded. Static field `code` is ignored.
        words(property(KotlinImplementingJava::class.java, "code")).assert()
            .isEqualTo("Direct code" to "Declared on Java superinterface.")
        words(property(KotlinImplementingJava::class.java, "isActive")).assert()
            .isEqualTo("Active" to "Declared on Java boolean getter.")
        // Field-backed Java class implementing DirectCoded must also ignore the static interface field `code`.
        words(property(JavaWordedContracts.JavaImplementingDirectCoded::class.java, "code")).assert()
            .isEqualTo("Direct code" to "Declared on Java superinterface.")
        words(property(JavaWordedContracts.JavaImplementingDirectCoded::class.java, "active")).assert()
            .isEqualTo("Active" to "Declared on Java boolean getter.")

        // Java subclass overriding getter on inherited field wins for title while inheriting field description.
        words(property(JavaWordedContracts.SubItem::class.java, "label")).assert()
            .isEqualTo("Sub getter label" to "Declared on Java superclass field.")

        // Java subclass declaring its own backing field and overriding getter inherits superclass backing field words.
        words(property(JavaWordedContracts.RedeclaredFieldSubItem::class.java, "label")).assert()
            .isEqualTo("Base label" to "Declared on Java superclass field.")

        // Java class implementing a Kotlin interface inherits @Summary/@Description including boolean isActive().
        words(property(JavaWordedContracts.JavaImplementingKotlin::class.java, "title")).assert()
            .isEqualTo("Kotlin title" to "Declared on Kotlin interface.")
        words(property(JavaWordedContracts.JavaImplementingKotlin::class.java, "active")).assert()
            .isEqualTo("Kotlin active" to "Boolean property on Kotlin interface.")

        // Java record implementing an interface inherits @Schema from the interface accessor method.
        words(property(JavaWordedContracts.WeightedRecord::class.java, "weight")).assert()
            .isEqualTo("Weight" to "Weight in grams.")
    }
}
