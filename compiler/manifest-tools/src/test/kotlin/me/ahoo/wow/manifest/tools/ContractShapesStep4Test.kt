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
import com.fasterxml.jackson.annotation.JsonBackReference
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonFilter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonManagedReference
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.JsonView
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonPOJOBuilder
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdScalarDeserializer
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsontype.TypeDeserializer
import tools.jackson.databind.util.StdConverter

// Fixtures for D504 Step 4 (#7850, #7959, #7862 item 7, #7812).

class S4State(val id: String)

// #7850 item 1: getter-only collection marked WRITE_ONLY (Kotlin).
class S4WriteOnlyTagsEvent(val id: String) {
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    val tags: MutableList<String> = mutableListOf()
}

// #7850 item 2: write-only property inside @JsonUnwrapped.
class S4UnwrappedPin(val label: String, @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String)

class S4UnwrappedPinEvent(val id: String, @field:JsonUnwrapped val inner: S4UnwrappedPin)

// #7850 item 3: @JsonInclude(CUSTOM, valueFilter = ...) always excluding.
class S4AlwaysExclude {
    override fun equals(other: Any?): Boolean = other != null

    override fun hashCode(): Int = 0
}

class S4CustomIncludeEvent(
    val id: String,
    @get:JsonInclude(value = JsonInclude.Include.CUSTOM, valueFilter = S4AlwaysExclude::class)
    var pin: String = "",
)

// #7850 item 4: holder property @JsonIgnoreProperties(allowSetters = true).
class S4Card(val last4: String, val pin: String)

class S4HolderIgnoredPinEvent(
    val id: String,
    @field:JsonIgnoreProperties(value = ["pin"], allowSetters = true)
    var card: S4Card,
)

// #7850 item 5: state with @JsonSerialize(as = View::class) where View lacks a property.
interface S4StateView {
    val id: String
}

@JsonSerialize(`as` = S4StateView::class)
class S4ViewState(override val id: String, val hidden: String) : S4StateView

// #7850 false refusal & #7862 item 7: @JsonIncludeProperties excludes a WRITE_ONLY property (plain & builder).
@JsonIncludeProperties("sku")
class S4IncludeOnlyEvent(
    val sku: String,
    @get:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = ""
)

@JsonIncludeProperties("sku")
@JsonDeserialize(builder = S4IncludeOnlyBuilt.Builder::class)
class S4IncludeOnlyBuilt(val sku: String, val pin: String) {
    @JsonIncludeProperties("sku")
    @JsonPOJOBuilder(withPrefix = "")
    class Builder {
        private var sku: String = ""
        private var pin: String = ""

        fun sku(v: String) = apply { sku = v }

        fun pin(v: String) = apply { pin = v }

        fun build() = S4IncludeOnlyBuilt(sku, pin)
    }
}

// #7959 row 1: delegating creator over String written as an object.
class S4DelegatingOnly
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val s: String)

class S4DelegatingValued
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(@JsonValue val s: String)

// #7959 row 2: enum with class-level @JsonFormat(shape = OBJECT).
@JsonFormat(shape = JsonFormat.Shape.OBJECT)
enum class S4ObjectEnum(val code: Int) {
    ONE(1),
    TWO(2),
}

class S4HoldsObjectEnum(val level: S4ObjectEnum)

// #7959 row 3: @JsonAnyGetter without @JsonAnySetter (backing property & computed), vs paired & custom reader.
class S4UnpairedAnyGetterProp(val id: String, @get:JsonAnyGetter val extra: Map<String, Int>)

class S4UnpairedAnyGetterComputed(val id: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Int> = emptyMap()
}

class S4PairedAnyGetter(val id: String) {
    private val map = linkedMapOf<String, Any?>()

    @JsonAnyGetter
    fun extra(): Map<String, Any?> = map

    @JsonAnySetter
    fun put(key: String, value: Any?) {
        map[key] = value
    }
}

class S4CustomAnyGetterDeserializer : ValueDeserializer<S4CustomReadAnyGetter>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4CustomReadAnyGetter =
        S4CustomReadAnyGetter(ctxt.readTree(p).path("id").asString("ok"))
}

@JsonDeserialize(using = S4CustomAnyGetterDeserializer::class)
class S4CustomReadAnyGetter(val id: String) {
    @JsonAnyGetter
    fun extra(): Map<String, Int> = emptyMap()
}

// D504 Q1/Q2 shapes: view, filter, managed/back reference, query-protocol CUSTOM exemption.
class S4ViewMarker

class S4ViewedPayload(@JsonView(S4ViewMarker::class) val a: String)

@JsonFilter("s4")
class S4FilteredPayload(val a: String)

class S4BackChild(@JsonBackReference val parent: S4ManagedParent?)

class S4ManagedParent(@JsonManagedReference val child: S4BackChild?)

class S4QueryCommand(val query: AggregationQuery)

// #7812: parity fixtures (sensitive leaf, class-level sensitive, write-only, appended, external type id, containers, tree).
class S4SensitiveState(val id: String, @Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String)

@Sensitive(SensitivityLevel.CONFIDENTIAL)
class S4SensitiveToken(val raw: String)

class S4HoldsSensitiveToken(val token: S4SensitiveToken)

class S4WriteOnlyCommand(
    val id: String,
    @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) var pin: String = "",
)

@JsonAppend(attrs = [JsonAppend.Attr(value = "tenant")])
class S4AppendedBean(val id: String)

@JsonSubTypes(JsonSubTypes.Type(S4ExtSub::class, name = "sub"))
sealed interface S4ExtBase

class S4ExtSub(val v: String) : S4ExtBase

class S4HoldsExternal(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    val payload: S4ExtBase,
)

class S4ContainersAndTree(
    val items: List<String>,
    val labels: Map<String, Int>,
    val raw: JsonNode,
    val count: Int,
)

@JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
class S4IdentityBean(val id: String)

@JsonFormat(shape = JsonFormat.Shape.ARRAY)
class S4ArrayBean(val a: String, val b: Int)

class S4FreeShapeCommand(val anyValue: Any, val chars: CharSequence)

// #10531: duplicate polymorphic subtype type ids (sealed + @JsonSubTypes + SIMPLE_NAME + custom reader exemptions).
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface S4DupSealedBase

@JsonTypeName("card")
data class S4DupSealedCardA(val last4: String) : S4DupSealedBase

@JsonTypeName("card")
data class S4DupSealedCardB(val number: String) : S4DupSealedBase

data class S4HoldsDupSealed(val payment: S4DupSealedBase)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes(
    JsonSubTypes.Type(S4DupListedCardA::class, name = "card"),
    JsonSubTypes.Type(S4DupListedCardB::class, name = "card"),
)
interface S4DupListedBase

data class S4DupListedCardA(val last4: String) : S4DupListedBase

data class S4DupListedCardB(val number: String) : S4DupListedBase

data class S4HoldsDupListed(val payment: S4DupListedBase)

@JsonTypeInfo(use = JsonTypeInfo.Id.SIMPLE_NAME, property = "type")
sealed interface S4DupSimpleNameBase

object S4SimpleOuterA {
    data class SameName(val a: String) : S4DupSimpleNameBase
}

object S4SimpleOuterB {
    data class SameName(val b: String) : S4DupSimpleNameBase
}

data class S4HoldsDupSimpleName(val payment: S4DupSimpleNameBase)

interface S4PropListedBase

data class S4PropListedA(val a: String) : S4PropListedBase

data class S4PropListedB(val b: String) : S4PropListedBase

data class S4HoldsPropDupListed(
    @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @field:JsonSubTypes(
        JsonSubTypes.Type(S4PropListedA::class, name = "same"),
        JsonSubTypes.Type(S4PropListedB::class, name = "same"),
    )
    val payment: S4PropListedBase,
)

class S4CustomDupHolderDeserializer : ValueDeserializer<S4CustomDupHolder>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4CustomDupHolder {
        val pay = ctxt.readTree(p).path("payment")
        val payment: S4DupSealedBase = if (pay.has("number")) {
            S4DupSealedCardB(pay.path("number").stringValue(""))
        } else {
            S4DupSealedCardA(pay.path("last4").stringValue(""))
        }
        return S4CustomDupHolder(payment)
    }
}

@JsonDeserialize(using = S4CustomDupHolderDeserializer::class)
class S4CustomDupHolder(val payment: S4DupSealedBase)

class S4CustomDupPropDeserializer : ValueDeserializer<S4DupSealedBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4DupSealedBase {
        p.skipChildren()
        return S4DupSealedCardA("4242")
    }
}

data class S4CustomDupPropHolder(
    @param:JsonDeserialize(using = S4CustomDupPropDeserializer::class)
    val payment: S4DupSealedBase,
)

data class S4CustomDupContentPropHolder(
    @param:JsonDeserialize(contentUsing = S4CustomDupPropDeserializer::class)
    val payments: List<S4DupSealedBase>,
)

class S4CustomTypedDupPropDeserializer : ValueDeserializer<S4DupSealedBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4DupSealedBase {
        val tree = ctxt.readTree(p)
        return if (tree.has("number")) {
            S4DupSealedCardB(tree.path("number").stringValue(""))
        } else {
            S4DupSealedCardA(tree.path("last4").stringValue(""))
        }
    }

    override fun deserializeWithType(
        p: JsonParser,
        ctxt: DeserializationContext,
        typeDeserializer: TypeDeserializer,
    ): Any = deserialize(p, ctxt)
}

data class S4CustomTypedDupPropHolder(
    @param:JsonDeserialize(using = S4CustomTypedDupPropDeserializer::class)
    val payment: S4DupSealedBase,
)

class S4CustomDupBaseDeserializer : ValueDeserializer<S4CustomDupBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4CustomDupBase {
        val tree = ctxt.readTree(p)
        return if (tree.has("number")) {
            S4CustomDupBaseB(tree.path("number").stringValue(""))
        } else {
            S4CustomDupBaseA(tree.path("last4").stringValue(""))
        }
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonDeserialize(using = S4CustomDupBaseDeserializer::class)
sealed interface S4CustomDupBase

@JsonTypeName("card")
data class S4CustomDupBaseA(val last4: String) : S4CustomDupBase

@JsonTypeName("card")
data class S4CustomDupBaseB(val number: String) : S4CustomDupBase

data class S4HoldsCustomDupBase(val payment: S4CustomDupBase)

class S4ResetDupBaseDeserializer : ValueDeserializer<S4ResetDupBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4ResetDupBase {
        p.skipChildren()
        return S4ResetDupBaseA("4242")
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonDeserialize(using = S4ResetDupBaseDeserializer::class)
sealed interface S4ResetDupBase

@JsonTypeName("card")
@JsonDeserialize
data class S4ResetDupBaseA(val last4: String) : S4ResetDupBase

@JsonTypeName("card")
@JsonDeserialize
data class S4ResetDupBaseB(val number: String) : S4ResetDupBase

data class S4HoldsResetDupBase(val payment: S4ResetDupBase)

class S4ResetBadValue(private val text: String) {
    @JsonValue
    fun json(): Map<String, String> = mapOf("t" to text)

    companion object {
        @JvmStatic
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        fun of(text: String): S4ResetBadValue = S4ResetBadValue(text)
    }
}

class S4ResetBadBaseDeserializer : ValueDeserializer<S4ResetBadBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4ResetBadBase {
        p.skipChildren()
        return S4ResetBadSub(S4ResetBadValue("ok"))
    }
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonDeserialize(using = S4ResetBadBaseDeserializer::class)
sealed interface S4ResetBadBase

@JsonTypeName("only")
@JsonDeserialize
data class S4ResetBadSub(val bad: S4ResetBadValue) : S4ResetBadBase

data class S4HoldsResetBadBase(val value: S4ResetBadBase)

class S4TypedDupBaseDeserializer : ValueDeserializer<S4TypedDupBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4TypedDupBase {
        val tree = ctxt.readTree(p)
        return if (tree.has("number")) {
            S4TypedDupBaseB(tree.path("number").stringValue(""))
        } else {
            S4TypedDupBaseA(tree.path("last4").stringValue(""))
        }
    }

    override fun deserializeWithType(
        p: JsonParser,
        ctxt: DeserializationContext,
        typeDeserializer: TypeDeserializer,
    ): Any = deserialize(p, ctxt)
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonDeserialize(using = S4TypedDupBaseDeserializer::class)
sealed interface S4TypedDupBase

@JsonTypeName("card")
@JsonDeserialize
data class S4TypedDupBaseA(val last4: String) : S4TypedDupBase

@JsonTypeName("card")
@JsonDeserialize
data class S4TypedDupBaseB(val number: String) : S4TypedDupBase

data class S4HoldsTypedDupBase(val payment: S4TypedDupBase)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface S4IntermediateDupBase

@JsonTypeName("card")
sealed interface S4IntermediateDupCards : S4IntermediateDupBase

@JsonTypeName("card")
data class S4IntermediateDupCardA(val last4: String) : S4IntermediateDupCards

data class S4IntermediateDupCash(val amount: Int) : S4IntermediateDupBase

data class S4HoldsIntermediateDup(val payment: S4IntermediateDupBase)

// R1-1: colliding subtypes with different custom readers, different converters, or base+override mismatch.
class S4DiffCustomADes : ValueDeserializer<S4DiffCustomA>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4DiffCustomA =
        S4DiffCustomA(ctxt.readTree(p).path("a").stringValue(""))
}

class S4DiffCustomBDes : ValueDeserializer<S4DiffCustomB>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4DiffCustomB =
        S4DiffCustomB(ctxt.readTree(p).path("b").stringValue(""))
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface S4DiffCustomBase

@JsonTypeName("card")
@JsonDeserialize(using = S4DiffCustomADes::class)
data class S4DiffCustomA(val a: String) : S4DiffCustomBase

@JsonTypeName("card")
@JsonDeserialize(using = S4DiffCustomBDes::class)
data class S4DiffCustomB(val b: String) : S4DiffCustomBase

data class S4HoldsDiffCustom(val payment: S4DiffCustomBase)

class S4DiffConvAIn : StdConverter<Map<String, Any?>, S4DiffConvA>() {
    override fun convert(value: Map<String, Any?>): S4DiffConvA = S4DiffConvA(value["a"]?.toString().orEmpty())
}

class S4DiffConvBIn : StdConverter<Map<String, Any?>, S4DiffConvB>() {
    override fun convert(value: Map<String, Any?>): S4DiffConvB = S4DiffConvB(value["b"]?.toString().orEmpty())
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
sealed interface S4DiffConvBase

@JsonTypeName("card")
@JsonDeserialize(converter = S4DiffConvAIn::class)
data class S4DiffConvA(val a: String) : S4DiffConvBase

@JsonTypeName("card")
@JsonDeserialize(converter = S4DiffConvBIn::class)
data class S4DiffConvB(val b: String) : S4DiffConvBase

data class S4HoldsDiffConv(val payment: S4DiffConvBase)

class S4MixedBaseDes : ValueDeserializer<S4MixedCustomBase>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4MixedCustomBase =
        S4MixedInherit(ctxt.readTree(p).path("a").stringValue(""))
}

class S4MixedOverrideDes : ValueDeserializer<S4MixedOverride>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4MixedOverride =
        S4MixedOverride(ctxt.readTree(p).path("b").stringValue(""))
}

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonDeserialize(using = S4MixedBaseDes::class)
sealed interface S4MixedCustomBase

@JsonTypeName("card")
data class S4MixedInherit(val a: String) : S4MixedCustomBase

@JsonTypeName("card")
@JsonDeserialize(using = S4MixedOverrideDes::class)
data class S4MixedOverride(val b: String) : S4MixedCustomBase

data class S4HoldsMixedCustom(val payment: S4MixedCustomBase)

// R1-2: property-level read converter over a container of the union vs from a different shape (Map).
class S4IdentityPayListConverter : StdConverter<List<S4DupSealedBase>, List<S4DupSealedBase>>() {
    override fun convert(value: List<S4DupSealedBase>): List<S4DupSealedBase> = value
}

data class S4HoldsConvertedPayList(
    @param:JsonDeserialize(converter = S4IdentityPayListConverter::class)
    val payments: List<S4DupSealedBase>,
)

class S4MapToPayConverter : StdConverter<Map<String, Any?>, S4DupSealedBase>() {
    override fun convert(value: Map<String, Any?>): S4DupSealedBase = if (value.containsKey("number")) {
        S4DupSealedCardB(value["number"]?.toString().orEmpty())
    } else {
        S4DupSealedCardA(value["last4"]?.toString().orEmpty())
    }
}

data class S4HoldsConvertedPayFromMap(
    @param:JsonDeserialize(converter = S4MapToPayConverter::class)
    val payment: S4DupSealedBase,
)

// R1-5: StdScalarDeserializer subclass inherits Jackson's deserializeWithType (still dispatches by type id).
class S4ScalarDupPropDeserializer : StdScalarDeserializer<S4DupSealedBase>(S4DupSealedBase::class.java) {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): S4DupSealedBase {
        p.skipChildren()
        return S4DupSealedCardA("4242")
    }
}

data class S4ScalarDupPropHolder(
    @param:JsonDeserialize(using = S4ScalarDupPropDeserializer::class)
    val payment: S4DupSealedBase,
)

class S4ComputedDupSealed(val id: String) {
    val payment: S4DupSealedBase get() = S4DupSealedCardA("4242")
}

@JsonTypeInfo(use = JsonTypeInfo.Id.DEDUCTION)
sealed interface S4DeducedBase

data class S4DeducedA(val a: String) : S4DeducedBase

data class S4DeducedB(val b: Int) : S4DeducedBase

data class S4HoldsDeduced(val value: S4DeducedBase)

class ContractShapesStep4Test {
    private fun fragment(
        state: Class<*> = S4State::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "stock",
                        state = StateManifest(schemaRef(state.name)),
                        commands = listOfNotNull(command).map { CommandManifest("Do", schema = schemaRef(it.name)) },
                        events = listOfNotNull(event).map { EventManifest("Done", schema = schemaRef(it.name)) },
                    ),
                ),
                routes = listOfNotNull(response).map {
                    ServiceRouteManifest(
                        name = "show",
                        route = RouteManifest("GET", "/show"),
                        response = mapOf("\$ref" to schemaRef(it.name)),
                    )
                },
            ),
        ),
    )

    private fun complete(
        state: Class<*> = S4State::class.java,
        command: Class<*>? = null,
        event: Class<*>? = null,
        response: Class<*>? = null,
        overrides: Map<String, String> = emptyMap(),
    ): Manifest = try {
        SchemaIntrospector(javaClass.classLoader, overrides, WrittenModels())
            .complete(fragment(state, command, event, response))
    } finally {
        mappers.forEach { it.clearCaches() }
    }

    @Test
    fun `refuses unsupported #7850 shapes and a lossy @JsonInclude(CUSTOM), and accepts @JsonIncludeProperties false refusals`() {
        // 1. Getter-only collection marked WRITE_ONLY
        assertThrows<IllegalStateException> { complete(event = S4WriteOnlyTagsEvent::class.java) }
            .message.orEmpty().assert().contains("tags")
        // 2. Write-only property inside @JsonUnwrapped
        assertThrows<IllegalStateException> { complete(event = S4UnwrappedPinEvent::class.java) }
            .message.orEmpty().assert().contains("pin")
        // 3. @JsonInclude(CUSTOM) whose filter leaves out every value, which then reads back as the default. One that
        // leaves out the default alone is accepted and kept optional (CustomIncludeAndVoidSchemaTest).
        assertThrows<IllegalStateException> { complete(event = S4CustomIncludeEvent::class.java) }
            .message.orEmpty().assert()
            .contains("${S4CustomIncludeEvent::class.java.name}#pin", S4AlwaysExclude::class.java.name)
        // 4. Holder property @JsonIgnoreProperties(allowSetters = true)
        assertThrows<IllegalStateException> { complete(event = S4HolderIgnoredPinEvent::class.java) }
            .message.orEmpty().assert().contains("card.pin")
        // 5. State with @JsonSerialize(as = View::class) where View lacks a property
        assertThrows<IllegalStateException> { complete(state = S4ViewState::class.java) }
            .message.orEmpty().assert().contains("hidden")

        // False refusals (#7850 + #7862 item 7): @JsonIncludeProperties excludes WRITE_ONLY on plain & builder classes
        // from UnwrittenReads; on events, #10175 refuses the excluded constructor val `pin` as unheld on replay.
        UnwrittenReads.problems("e", S4IncludeOnlyEvent::class.java, UnwrittenReads.Writer.WOW_JSON, WrittenModels())
            .assert().isEmpty()
        UnwrittenReads.problems("e", S4IncludeOnlyBuilt::class.java, UnwrittenReads.Writer.WOW_JSON, WrittenModels())
            .assert().isEmpty()
        complete(command = S4IncludeOnlyEvent::class.java)
        complete(command = S4IncludeOnlyBuilt::class.java)
        assertThrows<IllegalStateException> { complete(event = S4IncludeOnlyEvent::class.java) }
            .message.orEmpty().assert().contains("pin")
        assertThrows<IllegalStateException> { complete(event = S4IncludeOnlyBuilt::class.java) }
            .message.orEmpty().assert().contains("pin")
    }

    private fun assertRoundTripRefused(type: Class<*>, overrides: Map<String, String> = emptyMap()) {
        assertThrows<IllegalStateException> { complete(state = type, overrides = overrides) }
        assertThrows<IllegalStateException> { complete(event = type, overrides = overrides) }
        assertThrows<IllegalStateException> { complete(command = type, overrides = overrides) }
    }

    @Test
    fun `refuses all three #7959 round-trip shapes on states, events, and commands while exempting write-only responses`() {
        // Row 1: delegating creator written as object — refused even with schemaOverrides on state/event/command
        val delegatingOverride =
            mapOf(S4DelegatingOnly::class.java.name to """{"type":"object","properties":{"s":{"type":"string"}}}""")
        assertRoundTripRefused(S4DelegatingOnly::class.java, delegatingOverride)
        complete(response = S4DelegatingOnly::class.java)
        complete(
            state = S4DelegatingValued::class.java,
            overrides = mapOf(S4DelegatingValued::class.java.name to """{"type":"string"}"""),
        )

        // Row 2: enum with class-level @JsonFormat(shape = OBJECT) — refused even with schemaOverrides on round-tripped payloads
        val enumOverride =
            mapOf(
                S4ObjectEnum::class.java.name to
                    """{"type":"object","properties":{"code":{"type":"integer","format":"int32"}}}""",
            )
        assertRoundTripRefused(S4HoldsObjectEnum::class.java, enumOverride)
        complete(response = S4HoldsObjectEnum::class.java, overrides = enumOverride)

        // Row 3: @JsonAnyGetter without @JsonAnySetter — refused on state/event/command (both backing prop and computed)
        assertRoundTripRefused(S4UnpairedAnyGetterProp::class.java)
        assertRoundTripRefused(S4UnpairedAnyGetterComputed::class.java)
        complete(
            state = S4PairedAnyGetter::class.java,
            event = S4PairedAnyGetter::class.java,
            command = S4PairedAnyGetter::class.java,
        )
        complete(response = S4UnpairedAnyGetterProp::class.java)
        complete(response = S4UnpairedAnyGetterComputed::class.java)
        complete(state = S4CustomReadAnyGetter::class.java, event = S4CustomReadAnyGetter::class.java)
    }

    @Test
    fun `refuses duplicate polymorphic subtype type ids on states, events, and commands while exempting custom readers and responses`() {
        val sealedOverrides = mapOf(S4DupSealedBase::class.java.name to """{"type":"object"}""")
        listOf(
            S4HoldsDupSealed::class.java to Pair(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name),
            S4HoldsDupListed::class.java to Pair(S4DupListedCardA::class.java.name, S4DupListedCardB::class.java.name),
        ).forEach { (holder, subtypes) ->
            listOf(
                { complete(state = holder) },
                { complete(event = holder) },
                { complete(command = holder) },
            ).forEach { run ->
                assertThrows<IllegalStateException> { run() }.message.orEmpty().assert()
                    .contains(subtypes.first, subtypes.second, "'card'", "give each subtype a name of its own")
            }
        }
        // Schema overrides do not bypass duplicate subtype type id refusal.
        assertThrows<IllegalStateException> {
            complete(state = S4HoldsDupSealed::class.java, overrides = sealedOverrides)
        }.message.orEmpty().assert().contains(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name)

        // Property-level @JsonSubTypes duplicate name is refused too.
        assertThrows<IllegalStateException> { complete(command = S4HoldsPropDupListed::class.java) }
            .message.orEmpty().assert()
            .contains(S4PropListedA::class.java.name, S4PropListedB::class.java.name, "'same'")

        // SIMPLE_NAME collision (with schemaOverride bypassing PolymorphicTypes's NAME/CLASS check).
        val simpleOverride = mapOf(S4DupSimpleNameBase::class.java.name to """{"type":"object"}""")
        assertThrows<IllegalStateException> {
            complete(event = S4HoldsDupSimpleName::class.java, overrides = simpleOverride)
        }.message.orEmpty().assert().contains(
            S4SimpleOuterA.SameName::class.java.name,
            S4SimpleOuterB.SameName::class.java.name,
            "'SameName'",
            "give each subtype a name of its own",
        )

        // Write-only service route responses are exempt.
        complete(response = S4HoldsDupSealed::class.java)
        complete(response = S4HoldsDupListed::class.java)
    }

    @Test
    fun `refuses duplicate type ids under non-type-id custom readers, reset base readers, and intermediate sealed types`() {
        // Property-level @JsonDeserialize(using/contentUsing) without deserializeWithType still dispatches by type id.
        assertThrows<IllegalStateException> { complete(event = S4CustomDupPropHolder::class.java) }
            .message.orEmpty().assert()
            .contains(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name, "'card'")
        assertThrows<IllegalStateException> { complete(event = S4CustomDupContentPropHolder::class.java) }
            .message.orEmpty().assert()
            .contains(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name, "'card'")

        // Base custom reader reset on subtypes still checks duplicates and subtype round-trip rules.
        assertThrows<IllegalStateException> { complete(event = S4HoldsResetDupBase::class.java) }
            .message.orEmpty().assert()
            .contains(S4ResetDupBaseA::class.java.name, S4ResetDupBaseB::class.java.name, "'card'")
        assertThrows<IllegalStateException> {
            complete(
                event = S4HoldsResetBadBase::class.java,
                overrides = mapOf(S4ResetBadValue::class.java.name to """{"type":"object"}"""),
            )
        }.message.orEmpty().assert().contains(S4ResetBadValue::class.java.name, "cannot read back")

        // Intermediate sealed type sharing a type id with its leaf is refused too.
        assertThrows<IllegalStateException> { complete(event = S4HoldsIntermediateDup::class.java) }
            .message.orEmpty().assert().contains(
                S4IntermediateDupCardA::class.java.name,
                S4IntermediateDupCards::class.java.name,
                "'card'",
                "give each subtype a name of its own",
            )
    }

    @Test
    fun `refuses duplicate type ids across distinct subtype custom readers, container converters, and StdScalarDeserializer`() {
        assertThrows<IllegalStateException> { complete(event = S4HoldsDiffCustom::class.java) }
            .message.orEmpty().assert()
            .contains(S4DiffCustomA::class.java.name, S4DiffCustomB::class.java.name, "'card'")
        assertThrows<IllegalStateException> { complete(event = S4HoldsDiffConv::class.java) }
            .message.orEmpty().assert()
            .contains(S4DiffConvA::class.java.name, S4DiffConvB::class.java.name, "'card'")
        assertThrows<IllegalStateException> { complete(event = S4HoldsMixedCustom::class.java) }
            .message.orEmpty().assert()
            .contains(S4MixedInherit::class.java.name, S4MixedOverride::class.java.name, "'card'")
        assertThrows<IllegalStateException> { complete(event = S4HoldsConvertedPayList::class.java) }
            .message.orEmpty().assert()
            .contains(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name, "'card'")
        assertThrows<IllegalStateException> { complete(event = S4ScalarDupPropHolder::class.java) }
            .message.orEmpty().assert()
            .contains(S4DupSealedCardA::class.java.name, S4DupSealedCardB::class.java.name, "'card'")
    }

    @Test
    fun `exempts custom readers, computed properties, route requests, and non-name type ids from duplicate subtype checks`() {
        WrittenModelRefusals.requireSupported(
            all = emptyList(),
            statesAndEvents = emptyList(),
            commands = emptyList(),
            requests = listOf(S4HoldsDupSealed::class.java),
            declared = emptySet(),
            models = WrittenModels(),
        )

        // Enclosing custom reader, deserializeWithType reader (property or base), inherited base reader, and computed properties.
        complete(
            state = S4CustomDupHolder::class.java,
            event = S4CustomDupHolder::class.java,
            command = S4CustomDupHolder::class.java,
        )
        complete(
            state = S4CustomTypedDupPropHolder::class.java,
            event = S4CustomTypedDupPropHolder::class.java,
            command = S4CustomTypedDupPropHolder::class.java,
        )
        complete(
            state = S4HoldsCustomDupBase::class.java,
            event = S4HoldsCustomDupBase::class.java,
            command = S4HoldsCustomDupBase::class.java,
        )
        complete(
            state = S4HoldsTypedDupBase::class.java,
            event = S4HoldsTypedDupBase::class.java,
            command = S4HoldsTypedDupBase::class.java,
        )
        complete(
            state = S4ComputedDupSealed::class.java,
            event = S4ComputedDupSealed::class.java,
            command = S4ComputedDupSealed::class.java,
        )
        complete(
            state = S4HoldsConvertedPayFromMap::class.java,
            event = S4HoldsConvertedPayFromMap::class.java,
            command = S4HoldsConvertedPayFromMap::class.java,
        )

        // Non-NAME/SIMPLE_NAME type ids (such as DEDUCTION, where branches have null names) are not refused as duplicates.
        WrittenModelRefusals.requireSupported(
            all = emptyList(),
            statesAndEvents = listOf(S4HoldsDeduced::class.java),
            commands = emptyList(),
            declared = emptySet(),
            models = WrittenModels(),
        )
    }

    @Test
    fun `refuses D504 Q1 and Q2 shapes with schemaOverrides escape hatch and exempts Wow query protocol mix-ins`() {
        assertThrows<IllegalStateException> { complete(state = S4ViewedPayload::class.java) }
            .message.orEmpty().assert().contains("JsonView")
        complete(
            state = S4ViewedPayload::class.java,
            overrides = mapOf(
                S4ViewedPayload::class.java.name to """{"type":"object","properties":{"a":{"type":"string"}}}"""
            ),
        )

        assertThrows<IllegalStateException> { complete(response = S4FilteredPayload::class.java) }
            .message.orEmpty().assert().contains("JsonFilter")
        complete(
            response = S4FilteredPayload::class.java,
            overrides = mapOf(
                S4FilteredPayload::class.java.name to """{"type":"object","properties":{"a":{"type":"string"}}}"""
            ),
        )

        assertThrows<IllegalStateException> { complete(state = S4ManagedParent::class.java) }
            .message.orEmpty().assert().contains("ManagedReference")
        complete(
            state = S4ManagedParent::class.java,
            overrides = mapOf(S4ManagedParent::class.java.name to """{"type":"object"}"""),
        )

        // Commands holding query protocol types (AggregationQuery) are now refused by StoredQueryTypes (#7840).
        assertThrows<IllegalStateException> { complete(command = S4QueryCommand::class.java) }
            .message.orEmpty().assert().contains("Contract payloads hold types of Wow's query protocol:")

        // Free-shape platform types (Any, CharSequence) are NOT refused by WrittenModelRefusals.
        complete(command = S4FreeShapeCommand::class.java)

        // Defense-in-depth Q2 checks in requireSupported (object identity and bean-as-array shape format).
        val models = WrittenModels()
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(S4IdentityBean::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("object identity")
        assertThrows<IllegalStateException> {
            WrittenModelRefusals.requireSupported(
                all = listOf(S4ArrayBean::class.java),
                statesAndEvents = emptyList(),
                commands = emptyList(),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert().contains("shape-changing @JsonFormat")
    }

    private fun parityProblems(
        root: Class<*>,
        schema: Map<String, Any?>,
        declared: Set<String> = emptySet(),
    ): List<String> = WrittenSchemaParity.problems(
        roots = mapOf(root.name to root),
        defs = mapOf(root.name to schema),
        declared = declared,
        models = WrittenModels(),
    )

    @Test
    fun `WrittenSchemaParity detects sensitive, writeOnly, and property divergences (#7812)`() {
        // 1. @Sensitive property missing x-wow-sensitive, or missing from schema altogether.
        parityProblems(
            S4SensitiveState::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf("id" to mapOf("type" to "string"), "secret" to mapOf("type" to "string")),
            ),
        ).single().assert().contains("@Sensitive property 'secret'", "x-wow-sensitive")

        parityProblems(
            S4SensitiveState::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive property 'secret'", "missing from schema")

        // Class-level @Sensitive type written without x-wow-sensitive (direct root & held property).
        parityProblems(
            S4SensitiveToken::class.java,
            mapOf("type" to "object", "properties" to mapOf("raw" to mapOf("type" to "string"))),
        ).single().assert().contains("@Sensitive type is written without x-wow-sensitive")
        parityProblems(
            S4HoldsSensitiveToken::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "token" to mapOf("type" to "object", "properties" to mapOf("raw" to mapOf("type" to "string"))),
                ),
            ),
        ).any { it.contains("@Sensitive type is written without x-wow-sensitive") }.assert().isTrue()

        // 2. Written property marked writeOnly, write-only property lacking writeOnly, missing & extra properties.
        val propProblems = parityProblems(
            S4WriteOnlyCommand::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "id" to mapOf("type" to "string", "writeOnly" to true),
                    "pin" to mapOf("type" to "string"),
                    "ghost" to mapOf("type" to "string"),
                ),
            ),
        )
        propProblems.any { it.contains("marks it writeOnly") }.assert().isTrue()
        propProblems.any { it.contains("lacks writeOnly: true") }.assert().isTrue()
        propProblems.any { it.contains("schema declares 'ghost'") }.assert().isTrue()

        // Missing written property in closed schema vs skipped by property override.
        parityProblems(
            S4State::class.java,
            mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
        ).single().assert().contains("Jackson writes 'id', which schema does not declare")
        parityProblems(
            S4State::class.java,
            mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
            declared = setOf("${S4State::class.java.name}#id"),
        ).assert().isEmpty()
    }

    @Test
    fun `WrittenSchemaParity detects open-object, external-id, and kind divergences (#7812)`() {
        val models = WrittenModels()
        // 3. Open object (@JsonAnyGetter) closed schema, @JsonAppend missing, external type id missing.
        parityProblems(
            S4PairedAnyGetter::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@JsonAnyGetter writes dynamic properties, but schema is closed")

        parityProblems(
            S4AppendedBean::class.java,
            mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ).single().assert().contains("@JsonAppend writes 'tenant'")

        parityProblems(
            S4HoldsExternal::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "payload" to mapOf("type" to "object", "properties" to mapOf("v" to mapOf("type" to "string"))),
                ),
            ),
        ).single().assert().contains("external type id 'kind'")

        // 4. Kind mismatches: object-as-string, array-as-string, map-as-string, scalar-as-object, tree-with-properties.
        parityProblems(S4State::class.java, mapOf("type" to "string"))
            .single().assert().contains("written as a JSON object, but schema describes string")

        val kindProblems = parityProblems(
            S4ContainersAndTree::class.java,
            mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "items" to mapOf("type" to "string"),
                    "labels" to mapOf("type" to "string"),
                    "raw" to mapOf("type" to "object", "properties" to mapOf("a" to mapOf("type" to "string"))),
                    "count" to mapOf("type" to "object", "properties" to mapOf("n" to mapOf("type" to "integer"))),
                ),
            ),
        )
        kindProblems.any { it.contains("written as a JSON array") }.assert().isTrue()
        kindProblems.any { it.contains("written as a JSON object map") }.assert().isTrue()
        kindProblems.any { it.contains("Jackson tree is described with bean properties") }.assert().isTrue()
        kindProblems.any { it.contains("written as a scalar/enum, but schema describes an object") }.assert().isTrue()

        // 5. WrittenSchemaParity.require throws a diagnostic message without internal issue ids and skips overrides.
        assertThrows<IllegalStateException> {
            WrittenSchemaParity.require(
                roots = mapOf(S4State::class.java.name to S4State::class.java),
                defs = mapOf(S4State::class.java.name to mapOf("type" to "string")),
                declared = emptySet(),
                models = models,
            )
        }.message.orEmpty().assert()
            .contains("Generated schemas disagree with what Wow's JSON writes")
            .doesNotContain("#7812")

        WrittenSchemaParity.require(
            roots = mapOf(S4State::class.java.name to S4State::class.java),
            defs = mapOf(S4State::class.java.name to mapOf("type" to "string")),
            declared = setOf(S4State::class.java.name),
            models = models,
        )
    }

    companion object {
        private val mappers: List<JsonMapper> = listOf(StateJson.mapper, WowJson.mapper) +
            listOf("mapper", "whole", "wholeWithTypeId").map { name ->
                CommandBodyJson::class.java.getDeclaredField(name).apply { isAccessible = true }.get(null) as JsonMapper
            }
    }
}
