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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.members.ResolvedField
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY
import com.fasterxml.jackson.annotation.JsonProperty.Access.READ_WRITE
import com.fasterxml.jackson.annotation.JsonProperty.Access.WRITE_ONLY
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.OptionPreset
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.generator.SchemaVersion
import com.github.victools.jsonschema.generator.impl.TypeContextFactory
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.AnyGetterValues
import me.ahoo.wow.manifest.tools.schema.JacksonNames
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaOverrides
import me.ahoo.wow.manifest.tools.schema.WriteOnlyMarks
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.lang.reflect.Field
import java.util.function.Predicate

@JacksonAnnotationsInside
@JsonProperty(access = READ_ONLY)
@Target(AnnotationTarget.FIELD)
annotation class ReadOnlyBundle

class AccessReadFieldWriteGetterReadWriteSetter(val sku: String) {
    @field:JsonProperty(access = READ_ONLY)
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JsonProperty(access = READ_WRITE)
    var pin: String = ""
}

class AccessReadOnlyFieldReadWriteSetter(val sku: String) {
    @field:JsonProperty(access = READ_ONLY)
    @set:JsonProperty(access = READ_WRITE)
    var pin: String = ""
}

class AccessReadOnlyParam(
    val sku: String,
    @param:JsonProperty(access = READ_ONLY) val pin: String = "fixed",
)

class AccessReadOnlySetter(val sku: String) {
    @set:JsonProperty(access = READ_ONLY)
    var pin: String = "fixed"
}

class AccessReadOnlyBundledField(val sku: String) {
    @field:ReadOnlyBundle
    var pin: String = "fixed"
}

class AccessJvmNameSplitWriteOnly(val sku: String) {
    @get:JvmName("getPin")
    @set:JvmName("setPin")
    @field:JsonProperty(access = WRITE_ONLY)
    var secret: String = ""
}

class AccessJvmNameSplitIgnoredWriteOnly(val sku: String) {
    @get:JvmName("getPin")
    @get:JsonIgnore
    @set:JvmName("setPin")
    @field:JsonProperty(access = WRITE_ONLY)
    var secret: String = ""
}

class AccessJvmNameSplitWriteOnlyGetter(val sku: String) {
    @get:JvmName("getPin")
    @get:JsonProperty(access = WRITE_ONLY)
    @set:JvmName("setPin")
    @field:JsonProperty(access = WRITE_ONLY)
    var secret: String = ""
}

class AccessInternalWriteOnly(
    val sku: String,
    @param:JsonProperty(access = WRITE_ONLY) internal val pin: String = "",
)

class AccessComputedWriteOnlySetter(val sku: String) {
    private var backing: String = ""

    @get:JsonProperty(access = READ_WRITE)
    val pin: String
        get() = backing

    @JsonProperty(access = WRITE_ONLY)
    fun setPin(value: String) {
        backing = value
    }
}

class AccessComputedWriteOnlyCreator(
    val sku: String,
    @JsonProperty(access = WRITE_ONLY) pin: String,
) {
    private val backing: String = pin

    @get:JsonProperty(access = READ_WRITE)
    val pin: String
        get() = backing
}

@JsonIgnoreProperties(value = ["draft", "hidden", "internalOnly", "writeOnlyListed"], allowGetters = true)
class AccessAllowGettersState(val sku: String) {
    var draft: String = "fixed"

    @get:JsonIgnore
    var hidden: String = "ignored"

    @field:JsonProperty(access = WRITE_ONLY)
    @get:JsonProperty(access = WRITE_ONLY)
    var writeOnlyListed: String = "secret"

    @Suppress("unused")
    private val unlisted: String = "ignored"

    @Suppress("unused")
    private val internalOnly: String = "private"
}

/**
 * Verifies #7852: field `readOnly` follows Wow's JSON reading/writing rather than victools' annotation-only check,
 * and untaken `WRITE_ONLY` marks on split Kotlin getters and computed properties stop the generation.
 */
class ReadAndWriteOnlyAccessTest {
    /**
     * The schema of [type]'s property [name], [type] completed as a state; as a command where it holds a write-only
     * value, which a command's body carries and a state's snapshot does not (#9143); as an event where it holds a
     * member a sourcing function could assign that Wow's JSON does not read back, which a state's snapshot would not
     * hold (#9181).
     */
    private fun propertySchema(
        type: Class<*>,
        name: String,
        command: Boolean = false,
        event: Boolean = false,
    ): Map<*, *> {
        val fragment = when {
            command -> SchemaIntrospectorFixtures.commandFragment(type)
            event -> SchemaIntrospectorFixtures.eventFragment(type)
            else -> stateFragment(type)
        }
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        val properties = defOf(completed, type)["properties"] as Map<*, *>
        return properties[name] as Map<*, *>
    }

    @Test
    fun `conflicting READ_ONLY field with WRITE_ONLY getter and READ_WRITE setter is writeOnly only, never both`() {
        val body = """{"sku":"s","pin":"p"}"""
        val read = WowJson.mapper.readValue(body, AccessReadFieldWriteGetterReadWriteSetter::class.java)
        read.pin.assert().isEqualTo("p")
        WowJson.mapper.valueToTree<JsonNode>(read).has("pin").assert().isFalse()

        val schema = propertySchema(AccessReadFieldWriteGetterReadWriteSetter::class.java, "pin", command = true)
        schema["writeOnly"].assert().isEqualTo(true)
        schema.containsKey("readOnly").assert().isFalse()
    }

    @Test
    fun `READ_ONLY field with READ_WRITE setter is read and written so schema omits readOnly`() {
        val read = WowJson.mapper.readValue("""{"sku":"s","pin":"p"}""", AccessReadOnlyFieldReadWriteSetter::class.java)
        read.pin.assert().isEqualTo("p")
        WowJson.mapper.valueToTree<JsonNode>(read).get("pin").asString().assert().isEqualTo("p")

        val schema = propertySchema(AccessReadOnlyFieldReadWriteSetter::class.java, "pin")
        schema.containsKey("readOnly").assert().isFalse()
        schema.containsKey("writeOnly").assert().isFalse()
    }

    @Test
    fun `properties Jackson writes and does not read are marked readOnly regardless of mark site`() {
        listOf(
            AccessReadOnlyParam::class.java,
            AccessReadOnlySetter::class.java,
            AccessReadOnlyBundledField::class.java,
        ).forEach { type ->
            val read = WowJson.mapper.readValue("""{"sku":"s","pin":"incoming"}""", type)
            WowJson.mapper.valueToTree<JsonNode>(read).get("pin").asString().assert().describedAs(type.name)
                .isEqualTo("fixed")

            // A READ_ONLY var is one Wow's JSON does not read back, in no snapshot of a state nor in an event a replay
            // reads (#9181, #9839): held on a command, whose body is written from its object.
            val schema = propertySchema(type, "pin", command = type != AccessReadOnlyParam::class.java)
            schema["readOnly"].assert().describedAs(type.name).isEqualTo(true)
            schema.containsKey("writeOnly").assert().describedAs(type.name).isFalse()
        }
    }

    @Test
    fun `WRITE_ONLY field written under another wire name through a split Kotlin getter stops the generation`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(SchemaIntrospectorFixtures.commandFragment(AccessJvmNameSplitWriteOnly::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessJvmNameSplitWriteOnly::class.java.name}.secret",
            "while Wow's JSON writes it as 'pin'",
        )

        val ignoredSplit = propertySchema(AccessJvmNameSplitIgnoredWriteOnly::class.java, "secret", command = true)
        ignoredSplit["writeOnly"].assert().isEqualTo(true)
        ignoredSplit.containsKey("readOnly").assert().isFalse()

        val writeOnlySplit = propertySchema(AccessJvmNameSplitWriteOnlyGetter::class.java, "secret", command = true)
        writeOnlySplit["writeOnly"].assert().isEqualTo(true)
        writeOnlySplit.containsKey("readOnly").assert().isFalse()

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(SchemaIntrospectorFixtures.commandFragment(AccessInternalWriteOnly::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessInternalWriteOnly::class.java.name}.pin",
            "while Wow's JSON writes it as 'pin\$",
        )
    }

    @Test
    fun `untaken WRITE_ONLY marks on computed properties stop the generation`() {
        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(stateFragment(AccessComputedWriteOnlySetter::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessComputedWriteOnlySetter::class.java.name}.pin",
            "setPin",
        )

        assertThrownBy<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(stateFragment(AccessComputedWriteOnlyCreator::class.java))
        }.hasMessageContaining(
            "Write-only marks Wow's JSON does not take:",
            "${AccessComputedWriteOnlyCreator::class.java.name}.pin",
            "parameter 1 of the constructor",
        )
    }

    @Test
    fun `JacksonNames getWriteOnlyCheck ignores non-computed methods and non-field non-method members`() {
        val marks = WriteOnlyMarks()
        val anyGetters = AnyGetterValues(QueryFieldKeywords(emptySet()), SchemaOverrides(emptyMap(), WowJson.mapper))
        val jacksonNames = JacksonNames(anyGetters, marks, emptySet(), WrittenModels())
        SchemaGeneratorConfigBuilder(WowJson.mapper, SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
            .with(jacksonNames)
            .build()
        val writeOnlyCheck = JacksonNames::class.java
            .getDeclaredMethod("getWriteOnlyCheck", MemberScope::class.java)
            .apply { isAccessible = true }

        val context = TypeContextFactory.createDefaultTypeContext()
        val type = context.resolve(AccessComputedWriteOnlySetter::class.java)
        val members = context.resolveWithMembers(type)
        val details = MemberScope.DeclarationDetails(type, members)
        val setterMethod = members.memberMethods.first { it.name == "setPin" }
        val methodScope = context.createMethodScope(setterMethod, details)
        writeOnlyCheck.invoke(jacksonNames, methodScope).assert().isEqualTo(false)

        val field = members.memberFields.first { it.name == "sku" }
        val customMember = object : MemberScope<ResolvedField, Field>(field, details, null, context) {
            override fun withOverriddenType(overriddenType: ResolvedType): MemberScope<ResolvedField, Field> = this

            override fun withOverriddenName(overriddenName: String?): MemberScope<ResolvedField, Field> = this

            override fun doGetSchemaPropertyName(): String = field.name

            override fun <A : Annotation> getAnnotationConsideringFieldAndGetter(
                annotationClass: Class<A>,
                metaAnnotationPredicate: Predicate<Annotation>,
            ): A? = null

            override fun <A : Annotation> getContainerItemAnnotation(
                annotationClass: Class<A>,
                metaAnnotationPredicate: Predicate<Annotation>,
            ): A? = null

            override fun <A : Annotation> getContainerItemAnnotationConsideringFieldAndGetter(
                annotationClass: Class<A>,
                metaAnnotationPredicate: Predicate<Annotation>,
            ): A? = null

            override fun isFakeContainerItemScope(): Boolean = false
        }
        writeOnlyCheck.invoke(jacksonNames, customMember).assert().isEqualTo(false)
    }

    @Test
    fun `JsonIgnoreProperties allowGetters keeps written properties as readOnly and omits unwritten ones (#7717)`() {
        val read = WowJson.mapper.readValue("""{"sku":"s","draft":"incoming"}""", AccessAllowGettersState::class.java)
        val tree = WowJson.mapper.valueToTree<JsonNode>(read)
        tree.get("draft").asString().assert().isEqualTo("fixed")
        tree.has("hidden").assert().isFalse()
        tree.has("internalOnly").assert().isFalse()

        // Its ignored vars are refused on states (#9181) and events (#9188): held on a command.
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.commandFragment(AccessAllowGettersState::class.java))
        val properties = defOf(completed, AccessAllowGettersState::class.java)["properties"] as Map<*, *>
        properties.containsKey("draft").assert().isTrue()
        properties.containsKey("hidden").assert().isFalse()
        properties.containsKey("writeOnlyListed").assert().isFalse()
        properties.containsKey("unlisted").assert().isFalse()
        properties.containsKey("internalOnly").assert().isFalse()

        val draft = properties["draft"] as Map<*, *>
        draft["readOnly"].assert().isEqualTo(true)
        draft.containsKey("writeOnly").assert().isFalse()
    }
}
