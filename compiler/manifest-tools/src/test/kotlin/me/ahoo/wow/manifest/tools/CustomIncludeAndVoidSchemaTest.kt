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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.JsonView
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import com.github.victools.jsonschema.generator.OptionPreset
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.generator.SchemaVersion
import com.github.victools.jsonschema.generator.impl.TypeContextFactory
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.schema.Requiredness
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

enum class CiPartnerRole {
    UNKNOWN,
    BUYER,
    SELLER,
}

class CiUnknownRoleFilter {
    override fun equals(other: Any?): Boolean = other == CiPartnerRole.UNKNOWN

    override fun hashCode(): Int = CiPartnerRole.UNKNOWN.hashCode()
}

data class CiPartnerId(
    val id: String,
    @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CiUnknownRoleFilter::class)
    val role: CiPartnerRole = CiPartnerRole.UNKNOWN,
)

class CiOrderState(val id: String) {
    var partner: CiPartnerId = CiPartnerId("p-1")
    var primaryRole: CiPartnerRole = CiPartnerRole.BUYER

    @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CiUnknownRoleFilter::class)
    var fallbackRole: CiPartnerRole = CiPartnerRole.UNKNOWN

    @get:JsonInclude(JsonInclude.Include.NON_EMPTY)
    var tags: List<String> = emptyList()

    @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CiUnknownRoleFilter::class)
    val computedRole: CiPartnerRole
        get() = fallbackRole

    val alwaysWritten: String
        get() = id
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CiNonNullClassCommand(
    val id: String,
    val note: String? = null,
)

interface CiPaymentOrderEvent {
    val id: String
    val paidAt: Long?
}

data class CiPaymentOrderCreated(override val id: String) : CiPaymentOrderEvent {
    override val paidAt: Nothing?
        get() = null
}

data class CiNothingFieldEvent(
    val id: String,
    val paidAt: Nothing? = null,
)

class CiAnyGetterVoidResponse(val id: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Void?> = emptyMap()
}

class CiOverrideViewMarker

data class CiViewedPartner(
    val id: String,
    @field:JsonView(CiOverrideViewMarker::class)
    val role: CiPartnerRole = CiPartnerRole.UNKNOWN,
)

class CiOverrideOrderState(val id: String) {
    var partner: CiViewedPartner = CiViewedPartner("p-1")
    var primaryRole: CiPartnerRole = CiPartnerRole.BUYER
}

class CiSingleOverrideState(val id: String) {
    var partner: CiViewedPartner = CiViewedPartner("p-1")
}

class CiNestedOverrideState(val id: String) {
    var partner: CiViewedPartner = CiViewedPartner("p-1")
}

class CiSplitAccessorState(val id: String) {
    @get:JsonIgnore
    @set:JsonProperty("label")
    var label: String = ""

    @JsonProperty("label")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    fun getWireLabel(): String = label
}

class CiWriteOnlyBodyState(val id: String) {
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val internalToken: String = "tok"
}

class CiJsonValueBodyHolder(val id: String) {
    var bodyLabel: String = "default"

    val computedTag: String
        get() = bodyLabel

    @JsonValue
    fun asText(): String = "$id:$bodyLabel"
}

class CiIgnoredComputedState(val id: String) {
    @get:JsonIgnore
    val ignoredComputed: String
        get() = id
}

class CustomIncludeAndVoidSchemaTest {
    private fun complete(
        state: Class<*>,
        event: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
        defs: Map<String, Any?> = emptyMap(),
        classLoader: ClassLoader = javaClass.classLoader,
    ): Manifest = SchemaIntrospector(classLoader, overrides, WrittenModels()).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    "trade",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(schemaRef(state.name)),
                            events = listOfNotNull(event).map { EventManifest("Done", schema = schemaRef(it.name)) },
                        ),
                    ),
                ),
            ),
            defs = defs,
        ),
    )

    private fun defaultTypeContext() = TypeContextFactory.createDefaultTypeContext(
        SchemaGeneratorConfigBuilder(SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON).build(),
    )

    private fun fieldOf(owner: Class<*>, name: String): FieldScope {
        val context = defaultTypeContext()
        val members = context.resolveWithMembers(context.resolve(owner))
        val field = members.memberFields.single { it.name == name }
        val details = MemberScope.DeclarationDetails(context.resolve(owner), members)
        return context.createFieldScope(field, details)
    }

    private fun methodOf(owner: Class<*>, name: String): MethodScope {
        val context = defaultTypeContext()
        val members = context.resolveWithMembers(context.resolve(owner))
        val method = members.memberMethods.single { it.name == name }
        val details = MemberScope.DeclarationDetails(context.resolve(owner), members)
        return context.createMethodScope(method, details)
    }

    @Test
    fun `accepts @JsonInclude(CUSTOM), keeps suppressed properties optional, and preserves enum in $defs`() {
        val completed = complete(state = CiOrderState::class.java)
        SchemaReferences.check(completed, "trade.json")

        val roleKey = "trade.CiPartnerRole"
        val roleRef = schemaRef(roleKey)
        completed.defs.containsKey(roleKey).assert().isTrue()

        val stateSchema = SchemaIntrospectorFixtures.defOf(completed, CiOrderState::class.java)
        // fallbackRole (@JsonInclude(CUSTOM)), tags (@JsonInclude(NON_EMPTY)), and computedRole (@JsonInclude(CUSTOM))
        // are omitted by Jackson on the wire and must not be marked required; alwaysWritten stays required.
        (stateSchema["required"] as List<*>).assert()
            .containsExactlyInAnyOrder("id", "partner", "primaryRole", "alwaysWritten")
        val stateProps = stateSchema["properties"] as Map<*, *>
        stateProps["primaryRole"].assert().isEqualTo(mapOf("\$ref" to roleRef))
        stateProps["fallbackRole"].assert().isEqualTo(mapOf("\$ref" to roleRef))
        stateProps["computedRole"].assert().isEqualTo(mapOf("\$ref" to roleRef, "readOnly" to true))

        val partnerSchema = stateProps["partner"] as Map<*, *>
        (partnerSchema["required"] as List<*>).assert().containsExactly("id")
        val partnerProps = partnerSchema["properties"] as Map<*, *>
        partnerProps["role"].assert().isEqualTo(mapOf("\$ref" to roleRef))
    }

    @Test
    fun `keeps non-null creator parameter without default required even with class-level @JsonInclude(NON_NULL)`() {
        val completed = complete(state = CiNonNullClassCommand::class.java)
        val schema = SchemaIntrospectorFixtures.defOf(completed, CiNonNullClassCommand::class.java)
        (schema["required"] as List<*>).assert().containsExactly("id")
    }

    @Test
    fun `refuses Kotlin nullable Nothing and java lang Void with a clear diagnostic and allows explicit schemaOverrides`() {
        val getterError = assertThrows<IllegalStateException> {
            complete(state = CiNonNullClassCommand::class.java, event = CiPaymentOrderCreated::class.java)
        }
        getterError.message.orEmpty().assert()
            .contains("paidAt")
            .contains("java.lang.Void")
            .contains("Nothing?")
            .contains("nullable supertype")

        val fieldError = assertThrows<IllegalStateException> {
            complete(state = CiNonNullClassCommand::class.java, event = CiNothingFieldEvent::class.java)
        }
        fieldError.message.orEmpty().assert()
            .contains("paidAt")
            .contains("java.lang.Void")
            .contains("Nothing?")

        val directError = assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(CiPaymentOrderCreated::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = WrittenModels(),
            )
        }
        directError.message.orEmpty().assert()
            .contains("java.lang.Void")
            .contains("Nothing?")

        val anyGetterError = assertThrows<IllegalStateException> {
            complete(state = CiAnyGetterVoidResponse::class.java)
        }
        anyGetterError.message.orEmpty().assert()
            .contains("java.lang.Void")
            .contains("Nothing?")

        // Explicit property-level override still works as an escape hatch.
        val overridden = complete(
            state = CiNonNullClassCommand::class.java,
            event = CiPaymentOrderCreated::class.java,
            overrides = mapOf("${CiPaymentOrderCreated::class.java.name}#paidAt" to """{"type":"null"}"""),
        )
        val eventProps = SchemaIntrospectorFixtures.defOf(overridden, CiPaymentOrderCreated::class.java)["properties"]
            as Map<*, *>
        eventProps["paidAt"].assert().isEqualTo(mapOf("type" to "null", "readOnly" to true))
    }

    @Test
    fun `property-level schemaOverrides with $ref preserves target in $defs without inlining single remaining use`() {
        val roleKey = "trade.CiPartnerRole"
        val roleRef = schemaRef(roleKey)
        val rawRoleRef = schemaRef(CiPartnerRole::class.java.name)
        val overrides = mapOf("${CiViewedPartner::class.java.name}#role" to """{"${'$'}ref":"$rawRoleRef"}""")

        // Case 1: role has 1 natural reference (CiOverrideOrderState.primaryRole) + 1 override $ref.
        val completed = complete(state = CiOverrideOrderState::class.java, overrides = overrides)
        SchemaReferences.check(completed, "trade.json")
        completed.defs.containsKey(roleKey).assert().isTrue()
        val stateProps = SchemaIntrospectorFixtures.defOf(completed, CiOverrideOrderState::class.java)["properties"]
            as Map<*, *>
        stateProps["primaryRole"].assert().isEqualTo(mapOf("\$ref" to roleRef))
        val partnerProps = (stateProps["partner"] as Map<*, *>)["properties"] as Map<*, *>
        partnerProps["role"].assert().isEqualTo(mapOf("\$ref" to roleRef))

        // Case 2: role has 0 natural references and is only referenced via the property-level override $ref.
        val singleOnly = complete(state = CiSingleOverrideState::class.java, overrides = overrides)
        SchemaReferences.check(singleOnly, "trade.json")
        singleOnly.defs.containsKey(roleKey).assert().isTrue()

        // Case 3: nested $ref inside anyOf in property-level override also keeps target in $defs.
        val nullableOverrides = mapOf(
            "${CiViewedPartner::class.java.name}#role" to """{"anyOf":[{"type":"null"},{"${'$'}ref":"$rawRoleRef"}]}""",
        )
        val nested = complete(state = CiNestedOverrideState::class.java, overrides = nullableOverrides)
        SchemaReferences.check(nested, "trade.json")
        nested.defs.containsKey(roleKey).assert().isTrue()

        // Case 4: override $ref targeting a key already present in fragment.defs reuses it without class loading.
        val existingRoleDef = mapOf("type" to "string", "enum" to listOf("BUYER", "SELLER"))
        val existingOverrides = mapOf(
            "${CiViewedPartner::class.java.name}#role" to """{"${'$'}ref":"#/${'$'}defs/CustomPartnerRole"}""",
        )
        val withExisting = complete(
            state = CiSingleOverrideState::class.java,
            overrides = existingOverrides,
            defs = mapOf("CustomPartnerRole" to existingRoleDef),
        )
        SchemaReferences.check(withExisting, "trade.json")
        withExisting.defs["CustomPartnerRole"].assert().isEqualTo(existingRoleDef)
        val existingStateSchema = SchemaIntrospectorFixtures.defOf(withExisting, CiSingleOverrideState::class.java)
        val existingStateProps = existingStateSchema["properties"] as Map<*, *>
        val existingPartnerProps = (existingStateProps["partner"] as Map<*, *>)["properties"] as Map<*, *>
        existingPartnerProps["role"].assert().isEqualTo(mapOf("\$ref" to "#/\$defs/CustomPartnerRole"))
    }

    @Test
    fun `override $ref targeting a class with nullable Nothing fails in SchemaOverrides with a clear Void diagnostic`() {
        val voidTargetRef = schemaRef(CiNothingFieldEvent::class.java.name)
        val overrides = mapOf("${CiViewedPartner::class.java.name}#role" to """{"${'$'}ref":"$voidTargetRef"}""")
        val error = assertThrows<IllegalStateException> {
            complete(state = CiSingleOverrideState::class.java, overrides = overrides)
        }
        error.message.orEmpty().assert()
            .contains("${CiNothingFieldEvent::class.java.name}#paidAt")
            .contains("java.lang.Void")
            .contains("Nothing?")
            .contains("nullable supertype")
            .contains("schemaOverrides.put")
    }

    @Test
    fun `override $ref whose target throws LinkageError during class loading does not fail introspection with LinkageError`() {
        val unlinkableKey = "me.ahoo.wow.manifest.tools.UnlinkableOverrideTarget"
        val unlinkableRef = schemaRef(unlinkableKey)
        val unlinkableLoader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name == unlinkableKey) throw NoClassDefFoundError(name)
                return super.loadClass(name, resolve)
            }
        }
        val completed = complete(
            state = CiSingleOverrideState::class.java,
            overrides = mapOf("${CiViewedPartner::class.java.name}#role" to """{"${'$'}ref":"$unlinkableRef"}"""),
            classLoader = unlinkableLoader,
        )
        completed.defs.containsKey(unlinkableKey).assert().isFalse()
        val stateProps = SchemaIntrospectorFixtures.defOf(completed, CiSingleOverrideState::class.java)["properties"]
            as Map<*, *>
        val partnerProps = (stateProps["partner"] as Map<*, *>)["properties"] as Map<*, *>
        partnerProps["role"].assert().isEqualTo(mapOf("\$ref" to unlinkableRef))
    }

    @Test
    fun `Requiredness respects split-accessor suppression and treats write-only, ignored, or non-object members as unsuppressed`() {
        val requiredness = Requiredness(WrittenModels())
        // Split field/getter wire name: @JsonInclude(NON_EMPTY) on the getter suppresses the wire property, keeping it optional.
        requiredness.required(fieldOf(CiSplitAccessorState::class.java, "label")).assert().isFalse()

        // A write-only class-body property no @JsonInclude stands on is in every command's body (required = true).
        requiredness.required(fieldOf(CiWriteOnlyBodyState::class.java, "internalToken")).assert().isTrue()

        // Non-object (@JsonValue) holder has no WrittenNode.Object, so class-body field and computed getter are unsuppressed.
        requiredness.required(fieldOf(CiJsonValueBodyHolder::class.java, "bodyLabel")).assert().isTrue()
        requiredness.required(methodOf(CiJsonValueBodyHolder::class.java, "getComputedTag")).assert().isTrue()

        // Non-null computed getter absent from WrittenModel properties falls back to unsuppressed (required = true).
        requiredness.required(methodOf(CiIgnoredComputedState::class.java, "getIgnoredComputed")).assert().isTrue()
    }
}
