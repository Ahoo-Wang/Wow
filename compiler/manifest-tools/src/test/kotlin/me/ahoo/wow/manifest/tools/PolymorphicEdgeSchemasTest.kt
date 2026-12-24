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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test

/**
 * Edge shapes of polymorphic types in [SchemaIntrospector]:
 * - a class-level `schemaOverrides` entry on a type that lists its subtypes stands for the type at every position —
 *   direct property, nullable property, computed getter, list items, and map values (#7873);
 * - an open class that lists itself among its `@JsonSubTypes` is described cleanly without overflowing the stack,
 *   matching what Jackson writes across include styles, id modes, recursion, and sensitivity (#7872).
 */
class PolymorphicEdgeSchemasTest {
    // --- #7873 fixtures: type listing subtypes with a class-level schemaOverrides entry ---

    interface OverriddenTyped {
        val type: String
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(OverriddenCircle::class, name = "circle"),
        JsonSubTypes.Type(OverriddenSquare::class, name = "square"),
    )
    interface OverriddenShape : OverriddenTyped

    data class OverriddenCircle(val radius: Int) : OverriddenShape {
        override val type: String = "circle"
    }

    data class OverriddenSquare(val side: Int) : OverriddenShape {
        override val type: String = "square"
    }

    class OverriddenShapeState(
        val id: String,
        val required: OverriddenShape,
        val nullable: OverriddenShape?,
        val list: List<OverriddenShape>,
        val map: Map<String, OverriddenShape>,
    ) {
        val primary: OverriddenShape
            get() = required
    }

    // --- #7872 fixtures: open classes listing themselves among @JsonSubTypes ---

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(SelfPay::class, name = "plain"),
        JsonSubTypes.Type(SelfCardPay::class, name = "card"),
    )
    open class SelfPay(val amount: Int)

    class SelfCardPay(amount: Int, val network: String) : SelfPay(amount)

    data class SelfPayState(
        val id: String,
        val payment: SelfPay?,
        val payments: List<SelfPay>,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(OnlySelfPay::class, name = "only"))
    open class OnlySelfPay(val amount: Int)

    data class OnlySelfPayState(val payment: OnlySelfPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(ExistingSelfPay::class, name = "plain"),
        JsonSubTypes.Type(ExistingCardPay::class, name = "card"),
    )
    open class ExistingSelfPay(val amount: Int) {
        open val kind: String = "plain"
    }

    class ExistingCardPay(amount: Int, val network: String) : ExistingSelfPay(amount) {
        override val kind: String = "card"
    }

    data class ExistingSelfPayState(val payment: ExistingSelfPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(WrappedObjSelf::class, name = "plain"),
        JsonSubTypes.Type(WrappedObjSub::class, name = "card"),
    )
    open class WrappedObjSelf(val amount: Int)

    class WrappedObjSub(amount: Int, val network: String) : WrappedObjSelf(amount)

    data class WrappedObjSelfState(val payment: WrappedObjSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(
        JsonSubTypes.Type(WrappedArrSelf::class, name = "plain"),
        JsonSubTypes.Type(WrappedArrSub::class, name = "card"),
    )
    open class WrappedArrSelf(val amount: Int)

    class WrappedArrSub(amount: Int, val network: String) : WrappedArrSelf(amount)

    data class WrappedArrSelfState(val payment: WrappedArrSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@class")
    @JsonSubTypes(
        JsonSubTypes.Type(ClassIdSelf::class),
        JsonSubTypes.Type(ClassIdSub::class),
    )
    open class ClassIdSelf(val amount: Int)

    class ClassIdSub(amount: Int, val tag: String) : ClassIdSelf(amount)

    data class ClassIdSelfState(val payment: ClassIdSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonTypeName("base-pay")
    @JsonSubTypes(
        JsonSubTypes.Type(TypeNamedSelf::class),
        JsonSubTypes.Type(TypeNamedSub::class, name = "sub-pay"),
    )
    open class TypeNamedSelf(val amount: Int)

    class TypeNamedSub(amount: Int, val note: String) : TypeNamedSelf(amount)

    data class TypeNamedSelfState(val payment: TypeNamedSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(UnnamedSelf::class),
        JsonSubTypes.Type(UnnamedSub::class),
    )
    open class UnnamedSelf(val amount: Int)

    class UnnamedSub(amount: Int, val note: String) : UnnamedSelf(amount)

    data class UnnamedSelfState(val payment: UnnamedSelf)

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        property = "kind",
        defaultImpl = DefaultImplSelf::class,
    )
    @JsonSubTypes(
        JsonSubTypes.Type(DefaultImplSelf::class, name = "plain"),
        JsonSubTypes.Type(DefaultImplSub::class, name = "card"),
    )
    open class DefaultImplSelf(val amount: Int)

    class DefaultImplSub(amount: Int, val network: String) : DefaultImplSelf(amount)

    data class DefaultImplSelfState(val payment: DefaultImplSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(RecursiveSelf::class, name = "node"),
        JsonSubTypes.Type(RecursiveSub::class, name = "labeled"),
    )
    open class RecursiveSelf(val amount: Int, val parent: RecursiveSelf? = null)

    class RecursiveSub(amount: Int, val label: String, parent: RecursiveSelf? = null) : RecursiveSelf(amount, parent)

    data class RecursiveSelfState(val root: RecursiveSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(SensitiveSelf::class, name = "plain"),
        JsonSubTypes.Type(SensitiveSub::class, name = "card"),
    )
    open class SensitiveSelf(
        val amount: Int,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String,
    )

    class SensitiveSub(amount: Int, secret: String, val network: String) : SensitiveSelf(amount, secret)

    data class SensitiveSelfState(val payment: SensitiveSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
    @JsonSubTypes(JsonSubTypes.Type(UntypedSelf::class))
    open class UntypedSelf(val amount: Int)

    data class UntypedSelfState(val payment: UntypedSelf)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(GenericSelfBox::class, name = "plain"),
        JsonSubTypes.Type(GenericTaggedBox::class, name = "tagged"),
    )
    open class GenericSelfBox<T>(val value: T)

    class GenericTaggedBox<T>(value: T, val tag: String) : GenericSelfBox<T>(value)

    data class GenericSelfBoxState(val box: GenericSelfBox<Int>)

    private fun complete(state: Class<*>, overrides: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(state))

    @Suppress("UNCHECKED_CAST")
    private fun rawProperty(defs: Map<String, Any?>, holder: Class<*>, name: String): Map<String, Any?> {
        val owner = Polymorphs.resolved(defs, SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), holder))
        return (owner["properties"] as Map<String, Any?>).getValue(name) as Map<String, Any?>
    }

    @Test
    fun `a class-level schemaOverrides entry for a listed-subtypes type stands at every position`() {
        val override = """{"type":"object","properties":{"type":{"type":"string"},""" +
            """"custom":{"type":"integer","format":"int32"}}}"""
        val defs = complete(OverriddenShapeState::class.java, mapOf(OverriddenShape::class.java.name to override)).defs
        val expectedProps = setOf("type", "custom")

        // Direct non-null property resolves to the declared override, never inline Circle/Square alternatives.
        val required = Polymorphs.property(defs, OverriddenShapeState::class.java, "required")
        (required["properties"] as Map<*, *>).keys.assert().containsExactlyInAnyOrderElementsOf(expectedProps)
        required.containsKey("anyOf").assert().isFalse()

        // Nullable property wraps a reference to the declared override with null.
        val nullable = rawProperty(defs, OverriddenShapeState::class.java, "nullable")
        val branches = nullable["anyOf"] as List<*>
        branches.size.assert().isEqualTo(2)
        val nonNull = Polymorphs.resolved(
            defs,
            branches.map { it as Map<*, *> }.single { it["type"] != "null" },
        )
        (nonNull["properties"] as Map<*, *>).keys.assert().containsExactlyInAnyOrderElementsOf(expectedProps)
        nonNull.containsKey("anyOf").assert().isFalse()

        // Computed getter, list items, and map values all resolve to the same declared override.
        for (prop in listOf("primary", "list", "map")) {
            val schema = Polymorphs.property(defs, OverriddenShapeState::class.java, prop)
            (schema["properties"] as Map<*, *>).keys.assert().describedAs(prop)
                .containsExactlyInAnyOrderElementsOf(expectedProps)
            schema.containsKey("anyOf").assert().describedAs(prop).isFalse()
        }
    }

    @Test
    fun `a property-level schemaOverrides entry still wins over a class-level entry on a listed-subtypes type`() {
        val classOverride = """{"type":"object","properties":{"kind":{"type":"string"}}}"""
        val propOverride = """{"type":"object","properties":{"overrideOnly":{"type":"boolean"}}}"""
        val defs = complete(
            OverriddenShapeState::class.java,
            mapOf(
                OverriddenShape::class.java.name to classOverride,
                "${OverriddenShapeState::class.java.name}#required" to propOverride,
            ),
        ).defs

        val required = Polymorphs.property(defs, OverriddenShapeState::class.java, "required")
        (required["properties"] as Map<*, *>).keys.assert().containsExactly("overrideOnly")
        val listItem = Polymorphs.property(defs, OverriddenShapeState::class.java, "list")
        (listItem["properties"] as Map<*, *>).keys.assert().containsExactly("kind")
    }

    @Test
    fun `an open class listing itself in JsonSubTypes is described cleanly directly and in a list`() {
        val completed = complete(SelfPayState::class.java)
        SchemaReferences.check(completed, "self-pay.json")
        val defs = completed.defs

        // Nullable direct property and list items both refer to SelfPay's polymorphic definition.
        val nullableBranches = (rawProperty(defs, SelfPayState::class.java, "payment")["anyOf"] as List<*>)
            .map { it as Map<*, *> }
        val directSchema = Polymorphs.resolved(defs, nullableBranches.single { it["type"] != "null" })
        val listSchema = Polymorphs.property(defs, SelfPayState::class.java, "payments")
        directSchema.assert().isEqualTo(listSchema)
        directSchema["x-wow-class"].assert().isEqualTo(SelfPay::class.java.name)

        val alternatives = Polymorphs.alternatives(defs, listSchema)
        alternatives.map { it["x-wow-class"] }.assert()
            .containsExactlyInAnyOrder(SelfPay::class.java.name, SelfCardPay::class.java.name)

        val plainWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(SelfPay::class.java).writeValueAsString(SelfPay(10)),
        )
        val cardWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(SelfPay::class.java).writeValueAsString(SelfCardPay(20, "visa")),
        )
        alternatives.map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactlyInAnyOrder(plainWritten["kind"].asString(), cardWritten["kind"].asString())

        val selfAlt = alternatives.single { Polymorphs.constOf(it, "kind") == "plain" }
        val selfObj = (selfAlt["allOf"] as List<*>).map { Polymorphs.resolved(defs, it as Map<*, *>) }
            .single { (it["properties"] as? Map<*, *>)?.containsKey("amount") == true }
        (selfObj["properties"] as Map<*, *>).keys.assert().containsExactly("amount")
    }

    @Test
    fun `an open class listing only itself uses allOf with its discriminator`() {
        val defs = complete(OnlySelfPayState::class.java).defs
        val schema = Polymorphs.property(defs, OnlySelfPayState::class.java, "payment")
        (schema["allOf"] as List<*>).size.assert().isEqualTo(1)
        val written = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(OnlySelfPay::class.java).writeValueAsString(OnlySelfPay(5)),
        )
        Polymorphs.alternatives(defs, schema).map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactly(written["kind"].asString())
    }

    @Test
    fun `a self-listed open class matches Jackson across EXISTING_PROPERTY, WRAPPER_OBJECT, and WRAPPER_ARRAY`() {
        // EXISTING_PROPERTY
        val existingDefs = complete(ExistingSelfPayState::class.java).defs
        val existingAlts = Polymorphs.alternatives(
            existingDefs,
            Polymorphs.property(existingDefs, ExistingSelfPayState::class.java, "payment"),
        )
        val existingWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(ExistingSelfPay::class.java).writeValueAsString(ExistingSelfPay(10)),
        )
        existingAlts.map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactlyInAnyOrder(existingWritten["kind"].asString(), "card")

        // WRAPPER_OBJECT
        val objDefs = complete(WrappedObjSelfState::class.java).defs
        val objAlts = Polymorphs.alternatives(
            objDefs,
            Polymorphs.property(objDefs, WrappedObjSelfState::class.java, "payment"),
        )
        val objWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(WrappedObjSelf::class.java).writeValueAsString(WrappedObjSelf(10)),
        )
        val objKey = objWritten.propertyNames().single()
        val objSelf = objAlts.single { it["x-wow-class"] == WrappedObjSelf::class.java.name }
        objSelf["type"].assert().isEqualTo("object")
        (objSelf["required"] as List<*>).assert().containsExactly(objKey)
        val innerObj = Polymorphs.resolved(objDefs, (objSelf["properties"] as Map<*, *>)[objKey] as Map<*, *>)
        (innerObj["properties"] as Map<*, *>).keys.assert().containsExactly("amount")

        // WRAPPER_ARRAY
        val arrDefs = complete(WrappedArrSelfState::class.java).defs
        val arrAlts = Polymorphs.alternatives(
            arrDefs,
            Polymorphs.property(arrDefs, WrappedArrSelfState::class.java, "payment"),
        )
        val arrWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(WrappedArrSelf::class.java).writeValueAsString(WrappedArrSelf(10)),
        )
        val arrSelf = arrAlts.single { it["x-wow-class"] == WrappedArrSelf::class.java.name }
        arrSelf["type"].assert().isEqualTo("array")
        val (idItem, valueItem) = (arrSelf["prefixItems"] as List<*>).map { it as Map<*, *> }
        idItem["const"].assert().isEqualTo(arrWritten[0].asString())
        val innerArrObj = Polymorphs.resolved(arrDefs, valueItem)
        (innerArrObj["properties"] as Map<*, *>).keys.assert().containsExactly("amount")
    }

    @Test
    fun `a self-listed open class resolves CLASS id, JsonTypeName, unqualified default name, and defaultImpl`() {
        // Id.CLASS
        val classDefs = complete(ClassIdSelfState::class.java).defs
        val classWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(ClassIdSelf::class.java).writeValueAsString(ClassIdSelf(1)),
        )
        Polymorphs.alternatives(classDefs, Polymorphs.property(classDefs, ClassIdSelfState::class.java, "payment"))
            .map { Polymorphs.constOf(it, "@class") }
            .assert().containsExactlyInAnyOrder(classWritten["@class"].asString(), ClassIdSub::class.java.name)

        // @JsonTypeName fallback when @JsonSubTypes.Type omits name
        val namedDefs = complete(TypeNamedSelfState::class.java).defs
        val namedWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(TypeNamedSelf::class.java).writeValueAsString(TypeNamedSelf(1)),
        )
        Polymorphs.alternatives(namedDefs, Polymorphs.property(namedDefs, TypeNamedSelfState::class.java, "payment"))
            .map { Polymorphs.constOf(it, "kind") }
            .assert().containsExactlyInAnyOrder(namedWritten["kind"].asString(), "sub-pay")

        // Unqualified class name fallback when neither @JsonSubTypes.Type nor @JsonTypeName sets a name
        val unnamedDefs = complete(UnnamedSelfState::class.java).defs
        val unnamedWritten = StateJson.mapper.readTree(
            StateJson.mapper.writerFor(UnnamedSelf::class.java).writeValueAsString(UnnamedSelf(1)),
        )
        Polymorphs.alternatives(unnamedDefs, Polymorphs.property(unnamedDefs, UnnamedSelfState::class.java, "payment"))
            .map { Polymorphs.constOf(it, "kind") }
            .assert().containsExactlyInAnyOrder(
                unnamedWritten["kind"].asString(),
                "PolymorphicEdgeSchemasTest\$UnnamedSub",
            )

        // defaultImpl == self omits required on the discriminator property, matching Jackson's schema module
        val defaultDefs = complete(DefaultImplSelfState::class.java).defs
        val defaultSelf = Polymorphs.alternatives(
            defaultDefs,
            Polymorphs.property(defaultDefs, DefaultImplSelfState::class.java, "payment"),
        ).single { Polymorphs.constOf(it, "kind") == "plain" }
        val discriminatorPart = (defaultSelf["allOf"] as List<*>)
            .map { it as Map<*, *> }
            .single { Polymorphs.constOf(it, "kind") == "plain" }
        discriminatorPart.containsKey("required").assert().isFalse()
    }

    @Test
    fun `a recursive or sensitive self-listed open class and a class-level override on one all complete cleanly`() {
        // Recursive self-listed open class completes with valid $refs and keeps its discriminator on the self branch
        val recursive = complete(RecursiveSelfState::class.java)
        SchemaReferences.check(recursive, "recursive-self.json")
        val recRaw = Polymorphs.property(recursive.defs, RecursiveSelfState::class.java, "root")["anyOf"] as List<*>
        val recDiscriminators = recRaw.map { entry ->
            val map = entry as Map<*, *>
            Polymorphs.constOf(map, "kind") ?: Polymorphs.constOf(Polymorphs.resolved(recursive.defs, map), "kind")
        }
        recDiscriminators.assert().containsExactlyInAnyOrder("node", "labeled")

        // Untyped (Id.NONE) self-listed open class produces its object schema with no discriminator wrapper
        val untypedDefs = complete(UntypedSelfState::class.java).defs
        val untyped = Polymorphs.alternatives(
            untypedDefs,
            Polymorphs.property(untypedDefs, UntypedSelfState::class.java, "payment"),
        ).single()
        (untyped["properties"] as Map<*, *>).keys.assert().containsExactly("amount")

        // Generic self-listed open class preserves its bound type argument on both self and subclass alternatives
        val genericDefs = complete(GenericSelfBoxState::class.java).defs
        val genericAlts = Polymorphs.alternatives(
            genericDefs,
            Polymorphs.property(genericDefs, GenericSelfBoxState::class.java, "box"),
        )
        genericAlts.map { Polymorphs.constOf(it, "kind") }.assert().containsExactlyInAnyOrder("plain", "tagged")
        genericAlts.forEach { alt ->
            val obj = (alt["allOf"] as List<*>).map { Polymorphs.resolved(genericDefs, it as Map<*, *>) }
                .single { (it["properties"] as? Map<*, *>)?.containsKey("value") == true }
            ((obj["properties"] as Map<*, *>)["value"] as Map<*, *>)["type"].assert().isEqualTo("integer")
        }

        // Sensitive property on the self-listed open class keeps x-wow-sensitive on both alternatives
        val sensitiveDefs = complete(SensitiveSelfState::class.java).defs
        val sensAlts = Polymorphs.alternatives(
            sensitiveDefs,
            Polymorphs.property(sensitiveDefs, SensitiveSelfState::class.java, "payment"),
        )
        sensAlts.size.assert().isEqualTo(2)
        sensAlts.forEach { alt ->
            val obj = (alt["allOf"] as List<*>).map { Polymorphs.resolved(sensitiveDefs, it as Map<*, *>) }
                .single { (it["properties"] as? Map<*, *>)?.containsKey("secret") == true }
            val secret = (obj["properties"] as Map<*, *>)["secret"] as Map<*, *>
            secret["x-wow-sensitive"].assert().isEqualTo(mapOf("level" to "confidential"))
        }

        // Combined #7872 + #7873: class-level override on a self-listed open class honours the override
        val override = """{"type":"object","properties":{"override":{"type":"string"}}}"""
        val overriddenDefs = complete(SelfPayState::class.java, mapOf(SelfPay::class.java.name to override)).defs
        val listSchema = Polymorphs.property(overriddenDefs, SelfPayState::class.java, "payments")
        (listSchema["properties"] as Map<*, *>).keys.assert().containsExactly("override")
    }
}
