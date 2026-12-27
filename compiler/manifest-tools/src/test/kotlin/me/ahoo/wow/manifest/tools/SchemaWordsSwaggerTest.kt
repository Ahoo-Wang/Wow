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

import com.fasterxml.jackson.annotation.JsonValue
import io.swagger.v3.oas.annotations.media.Schema
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test

/**
 * Swagger's `@Schema` as a second source of a schema's two words (#7261): its `title` and its `description`, where
 * Wow's own annotation is absent or blank, and nothing else of it.
 */
class SchemaWordsSwaggerTest {
    interface Coded {
        @get:Schema(title = "Code", description = "On the member it overrides.")
        val code: String
    }

    @Schema(title = "Order", description = "An order, by swagger.")
    class Swagger(
        override val code: String,
        @setparam:Schema(title = "Setter's parameter", description = "On the setter's parameter.")
        var onSetparam: String,
        @get:Schema(title = "Getter", description = "On the getter.") val onGetter: String,
        @field:Schema(title = "Field", description = "On the field.") val onField: String,
        @Schema(title = "Bare", description = "On the constructor's parameter.") val bare: String,
        @param:Schema(title = "Param", description = "On the parameter.") val onParam: String,
        @set:Schema(title = "Setter", description = "On the setter.") var onSetter: String,
        @Summary("Wow")
        @Description("Wow's.")
        @get:Schema(title = "Swagger", description = "Swagger's.")
        val both: String,
        @Summary(" ") @Description(" ") @get:Schema(title = "Swagger", description = "Swagger's.") val blankWow: String,
        @Summary("Wow") @get:Schema(title = "Swagger", description = "Swagger's.") val summarized: String,
        @Description("Wow's.") @get:Schema(title = "Swagger", description = "Swagger's.") val described: String,
        @get:Schema(title = " ", description = "") val blank: String,
        @get:Schema(title = "  Trimmed  ", description = "  Trimmed.  ") val untrimmed: String,
        val java: JavaSwaggerWords,
        val component: JavaSwaggerWords.Component,
    ) : Coded {
        @Schema(title = "Body", description = "In the body.")
        var body: String? = null

        @get:Schema(title = "Computed", description = "Without a field.")
        val computed: Int get() = 1
    }

    private fun properties(schema: Any?): Map<*, *> = (schema as Map<*, *>)["properties"] as Map<*, *>

    private fun words(schema: Any?): Pair<Any?, Any?> = (schema as Map<*, *>).let { it["title"] to it["description"] }

    private fun completeManifest(state: Class<*>, loader: ClassLoader = javaClass.classLoader) =
        SchemaIntrospector(loader).complete(stateFragment(state))

    private fun complete(state: Class<*>, loader: ClassLoader = javaClass.classLoader): Map<String, Any?> =
        defOf(completeManifest(state, loader), state)

    private val swaggerManifest by lazy { completeManifest(Swagger::class.java) }

    private val swagger: Map<String, Any?> by lazy { defOf(swaggerManifest, Swagger::class.java) }

    private fun property(name: String): Map<*, *> = properties(swagger)[name] as Map<*, *>

    @Test
    fun `a property's swagger title and description should be its words wherever Kotlin puts the annotation`() {
        words(property("onGetter")).assert().isEqualTo("Getter" to "On the getter.")
        words(property("onField")).assert().isEqualTo("Field" to "On the field.")
        // A bare @Schema on a constructor property is its parameter's, as is @param:Schema.
        words(property("bare")).assert().isEqualTo("Bare" to "On the constructor's parameter.")
        words(property("onParam")).assert().isEqualTo("Param" to "On the parameter.")
        // A bare @Schema on a body property is its field's; a computed property has a getter alone.
        words(property("body")).assert().isEqualTo("Body" to "In the body.")
        words(property("computed")).assert().isEqualTo("Computed" to "Without a field.")
        // A setter's is not read: it documents what is written into the property, not the property.
        words(property("onSetter")).assert().isEqualTo(null to null)
        words(property("onSetparam")).assert().isEqualTo(null to null)
        // A member the property overrides passes its words down when the property declares none (#8677).
        words(property("code")).assert().isEqualTo("Code" to "On the member it overrides.")
    }

    @Test
    fun `Wow's own annotation should win on the same property, word by word, and a blank value be no value`() {
        words(property("both")).assert().isEqualTo("Wow" to "Wow's.")
        words(property("blankWow")).assert().isEqualTo("Swagger" to "Swagger's.")
        words(property("summarized")).assert().isEqualTo("Wow" to "Swagger's.")
        words(property("described")).assert().isEqualTo("Swagger" to "Wow's.")
        property("blank").assert().isEqualTo(mapOf("type" to "string"))
        words(property("untrimmed")).assert().isEqualTo("Trimmed" to "Trimmed.")
    }

    @Test
    fun `a Java field's, getter's and record component's swagger words should be read`() {
        val java = properties(defOf(swaggerManifest, JavaSwaggerWords::class.java))
        words(java["onField"]).assert().isEqualTo("Field" to "On the Java field.")
        words(java["onGetter"]).assert().isEqualTo("Getter" to "On the Java getter.")
        words(java["both"]).assert().isEqualTo("Wow's" to "Only the description is swagger's.")
        val component = defOf(swaggerManifest, JavaSwaggerWords.Component::class.java)
        words(properties(component)["value"]).assert().isEqualTo("Component" to "On the record component.")
    }

    @Schema(title = "Swagger", description = "Swagger's.")
    @Summary("Wow")
    @Description("Wow's.")
    class Both(val value: String)

    @Schema(title = "Swagger", description = "Swagger's.")
    @Summary(" ")
    class BlankWow(val value: String)

    @Schema(title = "Parent", description = "The parent's.")
    open class Parent(val value: String)

    class Child(value: String) : Parent(value)

    class Types(val both: Both, val blankWow: BlankWow, val parent: Parent, val child: Child)

    @Test
    fun `a class's swagger words should be its type's, behind Wow's own and not inherited by a subclass`() {
        words(swagger).assert().isEqualTo("Order" to "An order, by swagger.")
        words(defOf(swaggerManifest, JavaSwaggerWords::class.java)).assert()
            .isEqualTo("Java words" to "A Java class with swagger's words.")
        val types = completeManifest(Types::class.java)
        words(defOf(types, Both::class.java)).assert().isEqualTo("Wow" to "Wow's.")
        words(defOf(types, BlankWow::class.java)).assert().isEqualTo("Swagger" to "Swagger's.")
        words(defOf(types, Parent::class.java)).assert().isEqualTo("Parent" to "The parent's.")
        // @Schema is @Inherited: a subclass carries it by reflection, and its schema is not described by it.
        Child::class.java.getAnnotation(Schema::class.java).assert().isNotNull()
        words(defOf(types, Child::class.java)).assert().isEqualTo(null to null)
    }

    class Shaped(
        @get:Schema(
            title = "Hidden",
            description = "Shaped by nothing of swagger's.",
            hidden = true,
            name = "renamed",
            requiredMode = Schema.RequiredMode.REQUIRED,
            nullable = true,
            type = "integer",
            format = "int64",
            minLength = 3,
            maxLength = 5,
            pattern = "^x",
            defaultValue = "x",
            example = "xyz",
            deprecated = true,
            allowableValues = ["a", "b"],
            accessMode = Schema.AccessMode.READ_ONLY,
        )
        val optional: String = "",
        @get:Schema(requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true) val required: String,
    )

    class Plain(val optional: String = "", val required: String)

    @Test
    fun `nothing of a swagger schema but its two words should change a schema`() {
        val shaped = complete(Shaped::class.java)
        val plain = complete(Plain::class.java)
        properties(shaped)["optional"].assert().isEqualTo(
            mapOf("type" to "string", "title" to "Hidden", "description" to "Shaped by nothing of swagger's."),
        )
        // Its name, requiredness, nullability and every other keyword are what the class without it has.
        properties(shaped)["required"].assert().isEqualTo(properties(plain)["required"])
        shaped["required"].assert().isEqualTo(plain["required"]).isEqualTo(listOf("required"))
        properties(shaped).keys.assert().isEqualTo(properties(plain).keys)
    }

    /**
     * A class loader that has no swagger: it defines the classes of this test itself, so that their annotations are
     * resolved where `io.swagger` is not found, as in a build without it; every other class is its parent's.
     */
    private class WithoutSwagger(parent: ClassLoader) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> = when {
            name.startsWith("io.swagger.") -> throw ClassNotFoundException(name)
            name.startsWith(SchemaWordsSwaggerTest::class.java.name) || name.startsWith(JavaSwaggerWords::class.java.name) ->
                findLoadedClass(name) ?: parent.getResourceAsStream(name.replace('.', '/') + ".class")!!
                    .use { it.readBytes() }.let { defineClass(name, it, 0, it.size) }

            else -> super.loadClass(name, resolve)
        }
    }

    @Test
    fun `a class carrying swagger's annotation should be read as without it where swagger is absent`() {
        val loader = WithoutSwagger(javaClass.classLoader)
        val state = loader.loadClass(Swagger::class.java.name)
        state.classLoader.assert().isSameAs(loader)
        state.annotations.map { it.annotationClass.java.name }.assert().doesNotContain(Schema::class.java.name)
        val schema = complete(state, loader)
        words(schema).assert().isEqualTo(null to null)
        val properties = properties(schema)
        words(properties["onGetter"]).assert().isEqualTo(null to null)
        words(properties["code"]).assert().isEqualTo(null to null)
        // Wow's own words are read as ever.
        words(properties["both"]).assert().isEqualTo("Wow" to "Wow's.")
        words(properties["summarized"]).assert().isEqualTo("Wow" to null)
        properties.keys.assert().isEqualTo(properties(swagger).keys)
    }

    @Description("Order lifecycle status.")
    enum class OrderStatus {
        @Description("Draft order")
        DRAFT,

        @Schema(description = "Active order")
        ACTIVE,

        @Summary("Closed order")
        CLOSED,

        CANCELLED,
    }

    enum class NumericCode(@get:JsonValue val code: Int) {
        @Description("Low priority")
        LOW(1),

        @Description("High priority")
        HIGH(2),
    }

    enum class SingleKind {
        @Description("Only kind")
        ONLY,
    }

    class EnumHolder(
        @get:Schema(description = "Property-level order status.")
        val status: OrderStatus,
        @Description("Optional previous status.")
        val previousStatus: OrderStatus?,
        val priority: NumericCode,
        val single: SingleKind,
    )

    @Test
    fun `enum constant descriptions should be emitted even when a property declares Schema description`() {
        val manifest = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(EnumHolder::class.java))
        val holder = defOf(manifest, EnumHolder::class.java)
        val statusProp = properties(holder)["status"] as Map<*, *>
        statusProp["description"].assert().isEqualTo("Property-level order status.")
        val enumDef = defOf(manifest, OrderStatus::class.java)
        enumDef["x-wow-enum-descriptions"].assert().isEqualTo(
            mapOf(
                "DRAFT" to "Draft order",
                "ACTIVE" to "Active order",
                "CLOSED" to "Closed order",
            ),
        )
        defOf(manifest, NumericCode::class.java)["x-wow-enum-descriptions"].assert().isEqualTo(
            mapOf("1" to "Low priority", "2" to "High priority"),
        )
        defOf(manifest, SingleKind::class.java)["x-wow-enum-descriptions"].assert().isEqualTo(
            mapOf("ONLY" to "Only kind"),
        )
    }
}
