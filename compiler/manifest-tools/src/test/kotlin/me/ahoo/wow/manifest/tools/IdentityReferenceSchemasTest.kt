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
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonIdentityReference
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test

/**
 * Jackson object identity (`@JsonIdentityInfo` and `@JsonIdentityReference(alwaysAsId = true)`, #7937): Wow's JSON
 * writes the id alone (always, or on repeated references), which a standalone document cannot read back and whose
 * generated object schema does not match what is written. Schema generation refuses both class-level and
 * property-level object identity until explicitly declared in `wow { schemaOverrides }`.
 */
class IdentityReferenceSchemasTest {
    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    data class ReferencedCustomer(val id: Int, val name: String)

    class ReferencedState(@JsonIdentityReference(alwaysAsId = true) val customer: ReferencedCustomer)

    data class TouchCustomer(val customer: ReferencedCustomer)

    data class PlainCustomer(val id: Int, val name: String)

    @Target(
        AnnotationTarget.PROPERTY,
        AnnotationTarget.FIELD,
        AnnotationTarget.VALUE_PARAMETER,
        AnnotationTarget.FUNCTION,
    )
    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonIdentityReference(alwaysAsId = true)
    annotation class AlwaysAsId

    @Target(AnnotationTarget.CLASS)
    @Retention(AnnotationRetention.RUNTIME)
    @JacksonAnnotationsInside
    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class)
    annotation class BundledIdentity

    @BundledIdentity
    data class BundledCustomer(val id: Int)

    open class BaseIdentified {
        @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class)
        open class Parent(val id: Int)

        class Child(id: Int, val name: String) : Parent(id)
    }

    class GetterAsIdState(
        @get:JsonIdentityReference(alwaysAsId = true) val customer: ReferencedCustomer,
    )

    class FieldAsIdState(
        @field:JsonIdentityReference(alwaysAsId = true) val customer: ReferencedCustomer,
    )

    class ParamAsIdState(
        @param:JsonIdentityReference(alwaysAsId = true) val customer: ReferencedCustomer,
    )

    class BundledAsIdState(
        @AlwaysAsId val customer: ReferencedCustomer,
    )

    class PropertyIdentityState(
        @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
        val customer: PlainCustomer,
    )

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class)
    interface IdentifiedInterface {
        val id: Int
    }

    class InterfaceImpl(override val id: Int) : IdentifiedInterface

    class ComputedAsIdState(val id: String) {
        @get:JsonIdentityReference(alwaysAsId = true)
        val customer: ReferencedCustomer get() = ReferencedCustomer(1, id)
    }

    class ListAsIdState(
        @JsonIdentityReference(alwaysAsId = true) val customer: List<ReferencedCustomer>,
    )

    @JsonIdentityInfo(generator = ObjectIdGenerators.None::class)
    data class DisabledIdentityCustomer(val id: Int, val name: String)

    class NonIdentityState(
        val disabled: DisabledIdentityCustomer,
        @JsonIdentityReference(alwaysAsId = false) val plain: PlainCustomer,
    )

    @Test
    fun `property marked JsonIdentityReference alwaysAsId is refused and StateJson cannot read it back (#7937)`() {
        val written = StateJson.mapper.writeValueAsString(ReferencedState(ReferencedCustomer(5, "n")))
        written.assert().isEqualTo("""{"customer":5}""")
        assertThrownBy<tools.jackson.core.JacksonException> {
            StateJson.mapper.readValue("""{"customer":5}""", ReferencedState::class.java)
        }

        val key = "${ReferencedState::class.java.name}#customer"
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader).complete(stateFragment(ReferencedState::class.java))
        }.message()
            .contains(key)
            .contains("object identity")
            .contains("""schemaOverrides.put("$key"""")
    }

    @Test
    fun `class carrying JsonIdentityInfo directly, via bundle, or inherited is refused (#7937)`() {
        listOf(
            TouchCustomer::class.java to ReferencedCustomer::class.java.name,
            BundledCustomer::class.java to BundledCustomer::class.java.name,
            BaseIdentified.Child::class.java to BaseIdentified.Child::class.java.name,
            InterfaceImpl::class.java to InterfaceImpl::class.java.name,
        ).forEach { (root, refusedClass) ->
            assertThrownBy<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(stateFragment(root))
            }.message()
                .contains(refusedClass)
                .contains("object identity")
                .contains("""schemaOverrides.put("$refusedClass"""")
        }
    }

    @Test
    fun `property-level JsonIdentityInfo and JsonIdentityReference on getter, field, param, or bundle are refused`() {
        listOf(
            GetterAsIdState::class.java,
            FieldAsIdState::class.java,
            ParamAsIdState::class.java,
            BundledAsIdState::class.java,
            PropertyIdentityState::class.java,
            ComputedAsIdState::class.java,
            ListAsIdState::class.java,
        ).forEach { stateType ->
            val key = "${stateType.name}#customer"
            assertThrownBy<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(stateFragment(stateType))
            }.message()
                .contains(key)
                .contains("object identity")
                .contains("""schemaOverrides.put("$key"""")
        }
    }

    @Test
    fun `ObjectIdGenerators None and JsonIdentityReference alwaysAsId false are not refused`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(stateFragment(NonIdentityState::class.java))
        val state = SchemaIntrospectorFixtures.defOf(completed, NonIdentityState::class.java)
        val props = state["properties"] as Map<*, *>
        props.keys.assert().containsExactlyInAnyOrder("disabled", "plain")
    }

    @Test
    fun `explicit schemaOverrides allow an overridden property or class while still refusing unoverridden alwaysAsId`() {
        val propertyKey = "${ReferencedState::class.java.name}#customer"
        val classKey = ReferencedCustomer::class.java.name
        val intSchema = """{"type":"integer","format":"int32"}"""
        val objSchema = """{"type":"object","properties":{"id":{"type":"integer","format":"int32"}}}"""

        // A write-only response with a declared property override stands; a state whose alwaysAsId property cannot
        // read back is refused even with a declared override (#10389).
        val responseFragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "show",
                            route = RouteManifest("GET", "/show"),
                            response = mapOf("\$ref" to schemaRef(ReferencedState::class.java.name)),
                        ),
                    ),
                ),
            ),
        )
        val propCompleted = SchemaIntrospector(javaClass.classLoader, mapOf(propertyKey to intSchema))
            .complete(responseFragment)
        val propSchema = SchemaIntrospectorFixtures.defOf(
            propCompleted,
            ReferencedState::class.java
        )["properties"] as Map<*, *>
        (propSchema["customer"] as Map<*, *>)["type"].assert().isEqualTo("integer")

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(propertyKey to intSchema))
                .complete(stateFragment(ReferencedState::class.java))
        }.message().contains(
            "Declared types whose JSON Wow's JSON cannot write and read back",
            ReferencedState::class.java.name,
        )

        val classCompleted = SchemaIntrospector(javaClass.classLoader, mapOf(classKey to objSchema))
            .complete(stateFragment(TouchCustomer::class.java))
        val touchProps = SchemaIntrospectorFixtures.defOf(
            classCompleted,
            TouchCustomer::class.java
        )["properties"] as Map<*, *>
        val customerProp = touchProps["customer"] as Map<*, *>
        val customer = (customerProp["\$ref"] as? String)?.let {
            classCompleted.defs.getValue(me.ahoo.wow.manifest.Manifest.schemaKey(it)) as Map<*, *>
        } ?: customerProp
        (customer["properties"] as Map<*, *>).keys.assert().containsExactly("id")

        // Overriding ReferencedCustomer alone does not describe ReferencedState#customer, which writes an id alone.
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(classKey to objSchema))
                .complete(stateFragment(ReferencedState::class.java))
        }.message().contains(propertyKey)
    }
}
