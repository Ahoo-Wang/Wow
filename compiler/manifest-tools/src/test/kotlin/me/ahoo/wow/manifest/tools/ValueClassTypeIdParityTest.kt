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

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.tools.ValueClassPayload.COMMAND
import me.ahoo.wow.manifest.tools.ValueClassPayload.REQUEST
import me.ahoo.wow.manifest.tools.ValueClassPayload.RESPONSE
import me.ahoo.wow.manifest.tools.ValueClassPayload.STATE
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.manifest.tools.probe.WrittenTypeIdParity
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.deser.std.StdDeserializer
import tools.jackson.databind.ser.std.StdSerializer
import java.util.Optional

/**
 * Polymorphic type-id and schema parity inside `@JvmInline value class` holders (#11248): a value class that Wow's
 * JSON writes as what it holds has the same parity outcome as a property declared as what it holds.
 */
class ValueClassTypeIdParityTest {
    // ---- Mismatched type id (`names = ["card"]`, generator describes `CardPay`) ----

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(BadCard::class, names = ["card"]))
    sealed interface BadPay

    data class BadCard(val last4: String) : BadPay

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    @JsonSubTypes(JsonSubTypes.Type(BadExistingCard::class, names = ["card"]))
    sealed interface BadExistingPay {
        val kind: String
    }

    data class BadExistingCard(val last4: String, override val kind: String = "card") : BadExistingPay

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(BadWrapObjCard::class, names = ["card"]))
    sealed interface BadWrapObjPay

    data class BadWrapObjCard(val last4: String) : BadWrapObjPay

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(BadWrapArrCard::class, names = ["card"]))
    sealed interface BadWrapArrPay

    data class BadWrapArrCard(val last4: String) : BadWrapArrPay

    // ---- Valid type ids (`name = "card"`) ----

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(GoodCard::class, name = "card"))
    sealed interface GoodPay

    data class GoodCard(val last4: String) : GoodPay

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    @JsonSubTypes(JsonSubTypes.Type(GoodExistingCard::class, name = "card"))
    sealed interface GoodExistingPay {
        val kind: String
    }

    data class GoodExistingCard(val last4: String, override val kind: String = "card") : GoodExistingPay

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(GoodWrapObjCard::class, name = "card"))
    sealed interface GoodWrapObjPay

    data class GoodWrapObjCard(val last4: String) : GoodWrapObjPay

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(GoodWrapArrCard::class, name = "card"))
    sealed interface GoodWrapArrPay

    data class GoodWrapArrCard(val last4: String) : GoodWrapArrPay

    // ---- Multi-id polymorphic type (`names = ["credit", "card"]`) ----

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(MultiCard::class, names = ["credit", "card"]))
    sealed interface MultiPay

    data class MultiCard(val last4: String) : MultiPay

    // ---- Value class holders ----

    @JvmInline value class HeldBadList(val all: List<BadPay>)

    @JvmInline value class HeldBadMap(val all: Map<String, BadPay>)

    @JvmInline value class HeldBadArray(val all: Array<BadPay>)

    @JvmInline value class HeldBadOptional(val item: Optional<BadPay>)
    data class BadBean(val pay: BadPay)

    @JvmInline value class HeldBadBean(val bean: BadBean)

    @JvmInline value class NestedBadList(val inner: HeldBadList)

    @JvmInline value class BoundedBad<T : BadPay>(val item: T)

    @JvmInline value class HeldBadExistingList(val all: List<BadExistingPay>)

    @JvmInline value class HeldBadWrapObjList(val all: List<BadWrapObjPay>)

    @JvmInline value class HeldBadWrapArrList(val all: List<BadWrapArrPay>)

    // Directly polymorphic subtype whose body contains a mismatched polymorphic property (R6).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(OuterSub::class, name = "outer"))
    sealed interface OuterPoly

    data class OuterSub(val nested: BadPay) : OuterPoly

    @JvmInline
    value class HeldOuterPoly(val poly: OuterPoly)

    // Boxed value class that is itself a collection or map (R8).
    @JvmInline
    value class BadPaysCollection(val all: List<BadPay>) : List<BadPay> by all

    @JvmInline
    value class GoodPaysCollection(val all: List<GoodPay>) : List<GoodPay> by all

    @JvmInline
    value class BadPaysMap(val all: Map<String, BadPay>) : Map<String, BadPay> by all

    @JvmInline
    value class GoodPaysMap(val all: Map<String, GoodPay>) : Map<String, GoodPay> by all

    // Write-only holders (R9, R10, R11).
    @JvmInline
    value class HeldMulti(val pay: MultiPay)

    @JvmInline
    value class HeldMultiList(val pays: List<MultiPay>)

    @JvmInline
    value class NestedMulti(val inner: HeldMulti)

    @JvmInline
    value class HeldBadSingle(val pay: BadPay)

    @JvmInline
    value class HeldGoodSingle(val pay: GoodPay)

    @JvmInline value class HeldGoodList(val all: List<GoodPay>)

    @JvmInline value class HeldGoodMap(val all: Map<String, GoodPay>)

    @JvmInline value class HeldGoodArray(val all: Array<GoodPay>)

    @JvmInline value class HeldGoodOptional(val item: Optional<GoodPay>)
    data class GoodBean(val pay: GoodPay)

    @JvmInline value class HeldGoodBean(val bean: GoodBean)

    @JvmInline value class NestedGoodList(val inner: HeldGoodList)

    @JvmInline value class BoundedGood<T : GoodPay>(val item: T)

    @JvmInline value class HeldGoodExistingList(val all: List<GoodExistingPay>)

    @JvmInline value class HeldGoodWrapObjList(val all: List<GoodWrapObjPay>)

    @JvmInline value class HeldGoodWrapArrList(val all: List<GoodWrapArrPay>)

    // Plain polymorphic interface with no class-level @JsonTypeInfo, typed at property level (R7 / C7).
    sealed interface PlainItem

    data class PlainCard(val last4: String) : PlainItem

    @JvmInline
    value class HeldPlainList(val all: List<PlainItem>)

    @JvmInline
    value class HeldPlainItem(val item: PlainItem)

    // Bean for hand-made $defs parity check (R12).
    data class SecretBean(
        val label: String,
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL) val ssn: String,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pin: String = "",
    )

    @JvmInline
    value class HeldSecretBean(val bean: SecretBean)

    data class HeldSecretState(val secret: HeldSecretBean)

    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
    data class SensitiveHeldBean(val number: String)

    @JvmInline
    value class HeldSensitiveBean(val bean: SensitiveHeldBean)

    data class HeldSensitiveClassState(val secret: HeldSensitiveBean)

    // Custom serializer / @JsonValue controls (C3): hold BadBean (unboxed) and BadPay (boxed) so mutating
    // isConvertedHeld or isValueClassWriter to true immediately trips parity.
    class CustomCardSerializer : StdSerializer<CustomSerializedHolder>(CustomSerializedHolder::class.java) {
        override fun serialize(value: CustomSerializedHolder, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString((value.bad.pay as? BadCard)?.last4.orEmpty())
        }
    }

    class CustomCardDeserializer : tools.jackson.databind.ValueDeserializer<CustomSerializedHolder>() {
        override fun deserialize(
            p: tools.jackson.core.JsonParser,
            ctxt: tools.jackson.databind.DeserializationContext,
        ): CustomSerializedHolder = CustomSerializedHolder(BadBean(BadCard(p.valueAsString)))
    }

    @JsonSerialize(using = CustomCardSerializer::class)
    @tools.jackson.databind.annotation.JsonDeserialize(using = CustomCardDeserializer::class)
    @JvmInline
    value class CustomSerializedHolder(val bad: BadBean)

    @JvmInline
    value class JsonValueObjectHolder(val bad: BadBean) {
        @JsonValue
        fun json(): Map<String, String> = mapOf("kind" to (bad.pay as? BadCard)?.last4.orEmpty())

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(json: Map<String, String>): JsonValueObjectHolder =
                JsonValueObjectHolder(BadBean(BadCard(json["kind"].orEmpty())))
        }
    }

    // Recursive bean and self-referential value class controls (C6).
    data class CyclicBean(val label: String, val next: HeldCyclicBean? = null)

    @JvmInline
    value class HeldCyclicBean(val bean: CyclicBean)

    @JvmInline
    value class Tree(val all: List<Tree>)

    @JvmInline
    value class SelfList(val all: List<SelfList>) : List<SelfList> by all

    // Value class as polymorphic subtype control (C5).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(VcSub::class, name = "vc"))
    sealed interface PolyWithVcSub

    @JsonTypeName("vc")
    @JvmInline
    value class VcSub(val bean: GoodBean) : PolyWithVcSub

    // Scalar / enum / erased Box<String> controls (C8).
    enum class Currency { USD, EUR }

    @JvmInline
    value class HeldText(val value: String)

    @JvmInline
    value class HeldCurrency(val value: Currency)

    @JvmInline
    value class ErasedBox<T>(val value: T)

    // ---- Root payloads (held vs plain pairs) ----

    data class HeldBadListRoot(val pays: HeldBadList)
    data class PlainBadListRoot(val pays: List<BadPay>)

    data class HeldBadMapRoot(val pays: HeldBadMap)
    data class PlainBadMapRoot(val pays: Map<String, BadPay>)

    data class HeldBadArrayRoot(val pays: HeldBadArray)
    data class PlainBadArrayRoot(val pays: Array<BadPay>)

    data class HeldBadOptionalRoot(val pay: HeldBadOptional)
    data class PlainBadOptionalRoot(val pay: Optional<BadPay>)

    data class HeldBadBeanRoot(val holder: HeldBadBean)
    data class PlainBadBeanRoot(val holder: BadBean)

    data class NestedBadListRoot(val pays: NestedBadList)
    data class BoundedBadRoot(val pay: BoundedBad<BadPay>)

    data class HeldBadExistingRoot(val pays: HeldBadExistingList)
    data class HeldBadWrapObjRoot(val pays: HeldBadWrapObjList)
    data class HeldBadWrapArrRoot(val pays: HeldBadWrapArrList)

    data class HeldOuterPolyRoot(val poly: HeldOuterPoly)
    data class PlainOuterPolyRoot(val poly: OuterPoly)

    data class PropertyTypedBadSingleRoot(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(PlainCard::class, names = ["card"]))
        val pay: HeldPlainItem,
    )

    data class PropertyTypedGoodSingleRoot(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(PlainCard::class, name = "card"))
        val pay: HeldPlainItem,
    )

    data class WriteOnlyPropertyTypedMultiListCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(PlainCard::class, names = ["credit", "card"]))
        val pays: HeldPlainList,
    )

    data class BoxedBadCollectionListRoot(val groups: List<BadPaysCollection>)
    data class BoxedBadMapListRoot(val groups: List<BadPaysMap>)

    data class WriteOnlyHeldMultiCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: HeldMulti,
    )

    data class WriteOnlyHeldMultiListCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pays: HeldMultiList,
    )

    data class WriteOnlyNestedMultiCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: NestedMulti,
    )

    data class WriteOnlyHeldBadSingleCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: HeldBadSingle,
    )

    data class WriteOnlyHeldBadListCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pays: HeldBadList,
    )

    data class WriteOnlyControlCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: HeldGoodSingle,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val nullable: HeldGoodSingle?,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val text: HeldText,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val custom: JsonValueObjectHolder,
    )

    data class WriteOnlyHeldGoodSingleCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: HeldGoodSingle,
    )

    data class WriteOnlyPropertyTypedGoodCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @JsonSubTypes(JsonSubTypes.Type(PlainCard::class, name = "card"))
        val pays: HeldPlainList,
    )

    data class HeldGoodListRoot(val pays: HeldGoodList)
    data class HeldGoodMapRoot(val pays: HeldGoodMap)
    data class HeldGoodArrayRoot(val pays: HeldGoodArray)
    data class HeldGoodOptionalRoot(val pay: HeldGoodOptional)
    data class HeldGoodBeanRoot(val holder: HeldGoodBean)
    data class NestedGoodListRoot(val pays: NestedGoodList)
    data class BoundedGoodRoot(val pay: BoundedGood<GoodPay>)
    data class HeldGoodExistingRoot(val pays: HeldGoodExistingList)
    data class HeldGoodWrapObjRoot(val pays: HeldGoodWrapObjList)
    data class HeldGoodWrapArrRoot(val pays: HeldGoodWrapArrList)
    data class BoxedGoodCollectionListRoot(val groups: List<GoodPaysCollection>)
    data class BoxedGoodMapListRoot(val groups: List<GoodPaysMap>)
    data class CustomSerializedRoot(val holder: CustomSerializedHolder)
    data class BoxedCustomSerializedRoot(val holders: List<CustomSerializedHolder>)
    data class JsonValueObjectRoot(val holder: JsonValueObjectHolder)
    data class BoxedJsonValueObjectRoot(val holders: List<JsonValueObjectHolder>)
    data class CyclicBeanRoot(val root: HeldCyclicBean)
    data class TreeRoot(val tree: Tree)
    data class SelfListRoot(val items: List<SelfList>)
    data class PolyWithVcSubRoot(val poly: PolyWithVcSub)
    data class ScalarAndErasedRoot(
        val text: HeldText,
        val currency: HeldCurrency,
        val boxed: ErasedBox<String>,
    )

    @Test
    fun `R1 value class over List with mismatched type id is refused across all five payloads`() {
        for (payload in ValueClassPayload.entries) {
            val held = outcomeOf(HeldBadListRoot::class.java, payload)
            val plain = outcomeOf(PlainBadListRoot::class.java, payload)
            held.assert().describedAs("held $payload").isNotNull()
            held!!.assert().contains("written as 'card'")
            held.replace(HeldBadListRoot::class.java.name, PlainBadListRoot::class.java.name)
                .assert().describedAs("held vs plain parity for $payload").isEqualTo(plain)
        }
    }

    @Test
    fun `R2 to R8 mismatched type ids inside Map, Array, Optional, Bean, nested, bounded, inclusions, property-level, and boxed collections are refused`() {
        val cases = listOf(
            "R2 Map" to HeldBadMapRoot::class.java,
            "R2 Array" to HeldBadArrayRoot::class.java,
            "R2 Optional" to HeldBadOptionalRoot::class.java,
            "R3 Bean" to HeldBadBeanRoot::class.java,
            "R4 Nested" to NestedBadListRoot::class.java,
            "R4 Bounded" to BoundedBadRoot::class.java,
            "R5 EXISTING_PROPERTY" to HeldBadExistingRoot::class.java,
            "R5 WRAPPER_OBJECT" to HeldBadWrapObjRoot::class.java,
            "R5 WRAPPER_ARRAY" to HeldBadWrapArrRoot::class.java,
            "R6 Directly polymorphic subtype body" to HeldOuterPolyRoot::class.java,
            "R7 Property-level type id on held value" to PropertyTypedBadSingleRoot::class.java,
            "R8 Boxed collection in List" to BoxedBadCollectionListRoot::class.java,
            "R8 Boxed map in List" to BoxedBadMapListRoot::class.java,
        )
        for ((label, root) in cases) {
            val outcome = outcomeOf(root, STATE)
            outcome.assert().describedAs(label).isNotNull()
            outcome!!.assert().describedAs(label).contains("written as 'card'")
        }
    }

    @Test
    fun `R9 to R11 write-only value class parameters with multi-id or mismatched type ids are refused even with outer override`() {
        for (root in listOf(
            WriteOnlyHeldMultiCmd::class.java,
            WriteOnlyHeldMultiListCmd::class.java,
            WriteOnlyNestedMultiCmd::class.java,
            WriteOnlyPropertyTypedMultiListCmd::class.java,
        )) {
            val outcome = outcomeOf(root, COMMAND)
            outcome.assert().describedAs(root.simpleName).isNotNull()
            outcome!!.assert().contains("more than one type id")
        }
        for (payload in listOf(COMMAND, REQUEST)) {
            for (root in listOf(WriteOnlyHeldBadSingleCmd::class.java, WriteOnlyHeldBadListCmd::class.java)) {
                val outcome = outcomeOf(root, payload)
                outcome.assert().describedAs("${root.simpleName} $payload").isNotNull()
                outcome!!.assert().contains("written as 'card'")
            }
        }
        // R11: schemaOverride on the unboxed outer value class is ignored by the generator, so parity still refuses.
        val r11Single = outcomeOf(
            WriteOnlyHeldBadSingleCmd::class.java,
            COMMAND,
            mapOf(HeldBadSingle::class.java.name to ANY_OBJECT),
        )
        r11Single.assert().describedAs("R11 outer override single").isNotNull()
        r11Single!!.assert().contains("written as 'card'")
        val r11List = outcomeOf(
            WriteOnlyHeldBadListCmd::class.java,
            COMMAND,
            mapOf(HeldBadList::class.java.name to ANY_OBJECT),
        )
        r11List.assert().describedAs("R11 outer override list").isNotNull()
        r11List!!.assert().contains("written as 'card'")
    }

    @Test
    fun `R12 hand-made defs missing property, x-wow-sensitive, or writeOnly inside a held bean are caught by WrittenSchemaParity`() {
        val root = HeldSecretState::class.java
        val key = root.name
        fun problemsFor(secretProps: Map<String, Any?>): List<String> = WrittenSchemaParity.problems(
            roots = mapOf(key to root),
            defs = mapOf(
                key to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "secret" to mapOf(
                            "type" to "object",
                            "properties" to secretProps,
                        ),
                    ),
                ),
            ),
            declared = emptySet(),
            models = WrittenModels(),
        )
        // Control: complete schema has 0 problems.
        problemsFor(
            mapOf(
                "label" to mapOf("type" to "string"),
                "ssn" to mapOf("type" to "string", "x-wow-sensitive" to true),
                "pin" to mapOf("type" to "string", "writeOnly" to true),
            ),
        ).assert().isEmpty()
        // Missing written property.
        problemsFor(
            mapOf(
                "ssn" to mapOf("type" to "string", "x-wow-sensitive" to true),
                "pin" to mapOf("type" to "string", "writeOnly" to true),
            ),
        ).size.assert().isEqualTo(1)
        // Missing x-wow-sensitive.
        problemsFor(
            mapOf(
                "label" to mapOf("type" to "string"),
                "ssn" to mapOf("type" to "string"),
                "pin" to mapOf("type" to "string", "writeOnly" to true),
            ),
        ).size.assert().isEqualTo(1)
        // Missing writeOnly mark on write-only property.
        val missingWriteOnly = problemsFor(
            mapOf(
                "label" to mapOf("type" to "string"),
                "ssn" to mapOf("type" to "string", "x-wow-sensitive" to true),
                "pin" to mapOf("type" to "string"),
            ),
        )
        missingWriteOnly.any { "lacks writeOnly: true" in it }.assert().isTrue()
    }

    @Test
    fun `R12b class-level Sensitive on a held bean is caught when x-wow-sensitive is missing`() {
        val classKey = HeldSensitiveClassState::class.java.name
        WrittenSchemaParity.problems(
            roots = mapOf(classKey to HeldSensitiveClassState::class.java),
            defs = mapOf(
                classKey to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "secret" to mapOf("type" to "object", "properties" to mapOf("number" to mapOf("type" to "string"))),
                    ),
                ),
            ),
            declared = emptySet(),
            models = WrittenModels(),
        ).any { "x-wow-sensitive" in it }.assert().isTrue()
    }

    @Test
    fun `WrittenModel keeps phase-two held objects out of model objects while heldAt reaches them`() {
        val model = WrittenModels().of(HeldBadBeanRoot::class.java)
        val rootObj = model.objectOf(model.root)!!
        val holderProp = rootObj.properties.single { it.name == "holder" }
        val heldNode = model.heldAt(holderProp.node)
        model.objectOf(heldNode)!!.type.rawClass.assert().isEqualTo(BadBean::class.java)
        model.objects.map { it.type.rawClass }.assert().doesNotContain(BadBean::class.java)
    }

    @Test
    fun `C1 valid value class shapes and write-only holders build with exact discriminator const`() {
        val validStateRoots = listOf(
            HeldGoodListRoot::class.java,
            HeldGoodMapRoot::class.java,
            HeldGoodArrayRoot::class.java,
            HeldGoodOptionalRoot::class.java,
            HeldGoodBeanRoot::class.java,
            NestedGoodListRoot::class.java,
            BoundedGoodRoot::class.java,
            HeldGoodExistingRoot::class.java,
            HeldGoodWrapObjRoot::class.java,
            HeldGoodWrapArrRoot::class.java,
            BoxedGoodCollectionListRoot::class.java,
            BoxedGoodMapListRoot::class.java,
            PropertyTypedGoodSingleRoot::class.java,
            CyclicBeanRoot::class.java,
            ScalarAndErasedRoot::class.java,
        )
        for (root in validStateRoots) {
            outcomeOf(root, STATE).assert().describedAs(root.simpleName).isNull()
        }
        // C1: valid held list schema carries the exact 'card' const discriminator in $defs.
        val goodManifest = SchemaIntrospector(HeldGoodListRoot::class.java.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(HeldGoodListRoot::class.java))
        goodManifest.defs.toString().assert().contains("kind={const=card}")
        outcomeOf(WriteOnlyHeldGoodSingleCmd::class.java, COMMAND).assert().isNull()
        outcomeOf(
            WriteOnlyControlCmd::class.java,
            COMMAND,
            mapOf(
                HeldGoodSingle::class.java.name to ANY_OBJECT,
                JsonValueObjectHolder::class.java.name to ANY_OBJECT,
            ),
        ).assert().isNull()
        outcomeOf(WriteOnlyPropertyTypedGoodCmd::class.java, COMMAND).assert().isNull()
    }

    @Test
    fun `C3 and C4 custom serializers, JsonValue functions, and schemaOverrides skip parity cleanly`() {
        // C3: custom serializer and @JsonValue function stay leaves (unboxed and boxed).
        outcomeOf(CustomSerializedRoot::class.java, STATE).assert().isNull()
        outcomeOf(
            BoxedCustomSerializedRoot::class.java,
            STATE,
            mapOf(CustomSerializedHolder::class.java.name to """{"type":"string"}"""),
        ).assert().isNull()
        outcomeOf(
            JsonValueObjectRoot::class.java,
            STATE,
            mapOf(JsonValueObjectHolder::class.java.name to ANY_OBJECT),
        ).assert().isNull()
        outcomeOf(
            BoxedJsonValueObjectRoot::class.java,
            STATE,
            mapOf(JsonValueObjectHolder::class.java.name to ANY_OBJECT),
        ).assert().isNull()
        // C4: property override, inner held class override, and boxed collection override skip parity.
        outcomeOf(
            HeldBadListRoot::class.java,
            STATE,
            mapOf("${HeldBadListRoot::class.java.name}#pays" to """{"type":"array"}"""),
        ).assert().isNull()
        outcomeOf(
            HeldBadBeanRoot::class.java,
            STATE,
            mapOf(BadBean::class.java.name to ANY_OBJECT),
        ).assert().isNull()
        outcomeOf(
            BoxedBadCollectionListRoot::class.java,
            STATE,
            mapOf(BadPaysCollection::class.java.name to """{"type":"array"}"""),
        ).assert().isNull()
    }

    @Test
    fun `C5 to C8 polymorphic value class subtypes, recursive types, and scalars terminate cleanly`() {
        // C5: value class as polymorphic subtype with declared schema.
        outcomeOf(
            PolyWithVcSubRoot::class.java,
            STATE,
            mapOf(VcSub::class.java.name to ANY_OBJECT),
        ).assert().isNull()
        // C6: Tree and self-referential boxed collection value class terminate without StackOverflowError.
        outcomeOf(
            TreeRoot::class.java,
            STATE,
            mapOf(Tree::class.java.name to """{"type":"array"}"""),
        ).assert().isNull()
        val selfListKey = SelfListRoot::class.java.name
        val selfListDefs = mapOf(
            selfListKey to mapOf(
                "type" to "object",
                "properties" to mapOf("items" to mapOf("\$ref" to "#/\$defs/SelfArr")),
            ),
            "SelfArr" to mapOf(
                "type" to "array",
                "items" to mapOf("\$ref" to "#/\$defs/SelfArr"),
            ),
        )
        WrittenSchemaParity.problems(
            roots = mapOf(selfListKey to SelfListRoot::class.java),
            defs = selfListDefs,
            declared = emptySet(),
            models = WrittenModels(),
        ).assert().isEmpty()
        WrittenTypeIdParity.typeIdProblems(
            roots = mapOf(selfListKey to SelfListRoot::class.java),
            defs = selfListDefs,
            declared = emptySet(),
            models = WrittenModels(),
        ).assert().isEmpty()
    }

    // ---- Open / self-listed polymorphic hierarchies (H1 regression) ----

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(SelfListedNameBase::class, name = "base"),
        JsonSubTypes.Type(SelfListedNameSub::class, name = "sub"),
    )
    open class SelfListedNameBase(val id: String)

    class SelfListedNameSub(id: String, val extra: String) : SelfListedNameBase(id)

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(SelfListedClassBase::class),
        JsonSubTypes.Type(SelfListedClassSub::class),
    )
    open class SelfListedClassBase(val id: String)

    class SelfListedClassSub(id: String, val extra: String) : SelfListedClassBase(id)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(SelfListedWrapBase::class, name = "base"),
        JsonSubTypes.Type(SelfListedWrapSub::class, name = "sub"),
    )
    open class SelfListedWrapBase(val id: String)

    class SelfListedWrapSub(id: String, val extra: String) : SelfListedWrapBase(id)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(HierarchyCard::class, name = "card"),
        JsonSubTypes.Type(HierarchyVisa::class, name = "visa"),
        JsonSubTypes.Type(HierarchyCash::class, name = "cash"),
    )
    sealed interface HierarchyPay

    @JsonSubTypes(
        JsonSubTypes.Type(HierarchyCard::class, name = "card"),
        JsonSubTypes.Type(HierarchyVisa::class, name = "visa"),
    )
    open class HierarchyCard(val last4: String) : HierarchyPay

    class HierarchyVisa(last4: String, val tier: String) : HierarchyCard(last4)

    data class HierarchyCash(val amount: Int) : HierarchyPay

    @JvmInline
    value class HeldSelfListedName(val value: SelfListedNameBase)

    @JvmInline
    value class HeldSelfListedClass(val value: SelfListedClassBase)

    @JvmInline
    value class HeldSelfListedWrap(val value: SelfListedWrapBase)

    @JvmInline
    value class HeldHierarchyPay(val value: HierarchyPay)

    @JvmInline
    value class HeldHierarchyCard(val value: HierarchyCard)

    data class HeldSelfListedNameRoot(val item: HeldSelfListedName)
    data class HeldSelfListedClassRoot(val item: HeldSelfListedClass)
    data class HeldSelfListedWrapRoot(val item: HeldSelfListedWrap)
    data class HeldHierarchyPayRoot(val pay: HeldHierarchyPay)
    data class HeldHierarchyCardRoot(val card: HeldHierarchyCard)

    @Test
    fun `valid value classes over open self-listed and multi-level polymorphic hierarchies build cleanly`() {
        for (payload in listOf(STATE, COMMAND, RESPONSE)) {
            for (root in listOf(
                HeldSelfListedNameRoot::class.java,
                HeldSelfListedClassRoot::class.java,
                HeldSelfListedWrapRoot::class.java,
                HeldHierarchyPayRoot::class.java,
                HeldHierarchyCardRoot::class.java,
            )) {
                outcomeOf(root, payload).assert().describedAs("${root.simpleName} $payload").isNull()
            }
        }
    }

    // ---- Write-only @JsonCreator, custom @JsonSerialize, and custom @JsonDeserialize value classes (M1 / L1) ----

    @JvmInline
    value class CreatorBadPay(val pay: BadPay) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(pay: BadPay): CreatorBadPay = CreatorBadPay(pay)
        }
    }

    @JvmInline
    value class CreatorMultiPay(val pay: MultiPay) {
        companion object {
            @JvmStatic
            @JsonCreator
            fun of(pay: MultiPay): CreatorMultiPay = CreatorMultiPay(pay)
        }
    }

    @JvmInline
    value class CreatorStringOfBadBean(val bean: BadBean) {
        @JsonValue
        fun json(): String = (bean.pay as? BadCard)?.last4.orEmpty()

        companion object {
            @JvmStatic
            @JsonCreator
            fun of(text: String): CreatorStringOfBadBean = CreatorStringOfBadBean(BadBean(BadCard(text)))
        }
    }

    class CustomSerOnlySerializer : StdSerializer<CustomSerWriteOnlyBadPay>(CustomSerWriteOnlyBadPay::class.java) {
        override fun serialize(value: CustomSerWriteOnlyBadPay, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeString("custom")
        }
    }

    @JsonSerialize(using = CustomSerOnlySerializer::class)
    @JvmInline
    value class CustomSerWriteOnlyBadPay(val pay: BadPay)

    class CustomDeserBadPayReader :
        StdDeserializer<CustomDeserWriteOnlyBadPay>(CustomDeserWriteOnlyBadPay::class.java) {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): CustomDeserWriteOnlyBadPay =
            CustomDeserWriteOnlyBadPay(BadCard(p.string))
    }

    @JsonDeserialize(using = CustomDeserBadPayReader::class)
    @JvmInline
    value class CustomDeserWriteOnlyBadPay(val pay: BadPay)

    data class WriteOnlyCreatorBadCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: CreatorBadPay,
    )

    data class WriteOnlyCreatorMultiCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: CreatorMultiPay,
    )

    data class WriteOnlyCustomSerBadCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: CustomSerWriteOnlyBadPay,
    )

    data class WriteOnlyCreatorStringCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val bean: CreatorStringOfBadBean,
    )

    data class WriteOnlyCustomDeserCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: CustomDeserWriteOnlyBadPay,
    )

    @Test
    fun `write-only value classes follow read-side creator and deserializer rules`() {
        for (payload in listOf(COMMAND, REQUEST)) {
            val creatorBad = outcomeOf(WriteOnlyCreatorBadCmd::class.java, payload)
            creatorBad.assert().describedAs("CreatorBad $payload").isNotNull()
            creatorBad!!.assert().contains("written as 'card'")

            val creatorMulti = outcomeOf(WriteOnlyCreatorMultiCmd::class.java, payload)
            creatorMulti.assert().describedAs("CreatorMulti $payload").isNotNull()
            creatorMulti!!.assert().contains("more than one type id")

            val customSerBad = outcomeOf(WriteOnlyCustomSerBadCmd::class.java, payload)
            customSerBad.assert().describedAs("CustomSerBad $payload").isNotNull()
            customSerBad!!.assert().contains("written as 'card'")

            outcomeOf(
                WriteOnlyCreatorStringCmd::class.java,
                payload,
                mapOf(CreatorStringOfBadBean::class.java.name to """{"type":"string"}"""),
            ).assert().describedAs("CreatorString $payload").isNull()
            outcomeOf(WriteOnlyCustomDeserCmd::class.java, payload)
                .assert().describedAs("CustomDeser $payload").isNull()
        }
    }
}
