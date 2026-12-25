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
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.manifest.tools.probe.WrittenTypeIdParity
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Optional

/**
 * Type ids listed via `@JsonSubTypes.Type(names = ...)` or diverging from what Jackson writes (#11116):
 * - A subtype read by Wow's JSON under more than one type id (`names = ["credit", "card"]`, `name = "credit"` with
 *   `names = ["card"]`, listed twice under different names, or conflicting `name`/`@JsonTypeName` on a sealed base)
 *   is refused with `@Revision`/`@Upgrade` guidance, including inside write-only and unwrapped command/request members.
 * - Any subtype whose described schema type id disagrees with what Jackson writes (`names = ["", "card"]`, middle
 *   interface `name`, generic subtypes, or single/multi-subtype wrappers) is refused by parity even when the subtype
 *   itself has a `schemaOverrides` entry.
 * - Valid shapes (`use = CLASS`, property-level `use = NONE` on direct/Optional properties, concrete sibling subtypes
 *   whose sibling uses `names`, valid two-level `@JsonSubTypes` hierarchies, property-level `@JsonSubTypes` without
 *   `@JsonTypeInfo`, listed `name` + different `@JsonTypeName` on a non-sealed base, identical property/class `name`,
 *   route requests with non-type-id differences, and base/property `schemaOverrides`) build with the exact type ids.
 */
class PolymorphicTypeIdNamesTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = NamesOnlyCard::class, names = ["credit", "card"]),
        JsonSubTypes.Type(value = NamesOnlyCash::class, name = "cash"),
    )
    interface NamesOnlyPay
    data class NamesOnlyCard(val last4: String) : NamesOnlyPay
    data class NamesOnlyCash(val amount: Int) : NamesOnlyPay
    data class NamesOnlyState(val pay: NamesOnlyPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = NameAndNamesCard::class, name = "credit", names = ["card"]),
        JsonSubTypes.Type(value = NameAndNamesCash::class, name = "cash"),
    )
    interface NameAndNamesPay
    data class NameAndNamesCard(val last4: String) : NameAndNamesPay
    data class NameAndNamesCash(val amount: Int) : NameAndNamesPay
    data class NameAndNamesState(val pay: NameAndNamesPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = PlainSingleNamesCard::class, names = ["card"]),
        JsonSubTypes.Type(value = PlainSingleNamesCash::class, name = "cash"),
    )
    interface PlainSingleNamesPay
    data class PlainSingleNamesCard(val last4: String) : PlainSingleNamesPay
    data class PlainSingleNamesCash(val amount: Int) : PlainSingleNamesPay
    data class PlainSingleNamesState(val pay: PlainSingleNamesPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = SingleInNamesCard::class, name = "", names = ["", "card"]),
        JsonSubTypes.Type(value = SingleInNamesCash::class, name = "cash"),
    )
    interface SingleInNamesPay
    data class SingleInNamesCard(val last4: String) : SingleInNamesPay
    data class SingleInNamesCash(val amount: Int) : SingleInNamesPay
    data class SingleInNamesState(val pay: SingleInNamesPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = NamedLeafCard::class, names = ["credit", "card"]))
    interface NamedLeafPay

    @JsonTypeName("typed")
    data class NamedLeafCard(val last4: String) : NamedLeafPay
    data class NamedLeafState(val pay: NamedLeafPay)

    interface PropPay
    data class PropCard(val last4: String) : PropPay
    data class PropState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(value = PropCard::class, names = ["credit", "card"]))
        val pay: PropPay,
    )
    data class PropListState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(value = PropCard::class, names = ["credit", "card"]))
        val pays: List<PropPay>,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = SelfListedBase::class, names = ["base", "legacy"]),
        JsonSubTypes.Type(value = SelfListedChild::class, name = "child"),
    )
    open class SelfListedBase(val id: String)
    class SelfListedChild(id: String, val extra: String) : SelfListedBase(id)
    data class SelfListedState(val item: SelfListedBase)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = SealedNamesPay.Card::class, names = ["credit", "card"]),
        JsonSubTypes.Type(value = SealedNamesPay.Cash::class, name = "cash"),
    )
    sealed interface SealedNamesPay {
        data class Card(val last4: String) : SealedNamesPay
        data class Cash(val amount: Int) : SealedNamesPay
    }
    data class SealedNamesState(val pay: SealedNamesPay)

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    @JsonSubTypes(JsonSubTypes.Type(value = ExistingCard::class, names = ["credit", "card"]))
    interface ExistingPay {
        val kind: String
    }
    data class ExistingCard(override val kind: String = "credit", val last4: String) : ExistingPay
    data class ExistingState(val pay: ExistingPay)

    @JsonTypeInfo(
        use = JsonTypeInfo.Id.NAME,
        include = JsonTypeInfo.As.EXISTING_PROPERTY,
        property = "kind",
        visible = true,
    )
    @JsonSubTypes(
        JsonSubTypes.Type(value = ExistingSingleCard::class, name = "", names = ["", "card"]),
        JsonSubTypes.Type(value = ExistingSingleCash::class, name = "cash"),
    )
    interface ExistingSinglePay {
        val kind: String
    }
    data class ExistingSingleCard(override val kind: String = "card", val last4: String) : ExistingSinglePay
    data class ExistingSingleCash(override val kind: String = "cash", val amount: Int) : ExistingSinglePay
    data class ExistingSingleState(val pay: ExistingSinglePay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(value = WrapObjCard::class, name = "credit", names = ["card"]))
    interface WrapObjPay
    data class WrapObjCard(val last4: String) : WrapObjPay
    data class WrapObjState(val pay: WrapObjPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(value = WrapArrCard::class, name = "credit", names = ["card"]))
    interface WrapArrPay
    data class WrapArrCard(val last4: String) : WrapArrPay
    data class WrapArrState(val pay: WrapArrPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(value = MultiWrapObjCard::class, name = "", names = ["", "card"]),
        JsonSubTypes.Type(value = MultiWrapObjCash::class, name = "cash"),
    )
    interface MultiWrapObjPay
    data class MultiWrapObjCard(val last4: String) : MultiWrapObjPay
    data class MultiWrapObjCash(val amount: Int) : MultiWrapObjPay
    data class MultiWrapObjState(val pay: MultiWrapObjPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(
        JsonSubTypes.Type(value = MultiWrapArrCard::class, name = "", names = ["", "card"]),
        JsonSubTypes.Type(value = MultiWrapArrCash::class, name = "cash"),
    )
    interface MultiWrapArrPay
    data class MultiWrapArrCard(val last4: String) : MultiWrapArrPay
    data class MultiWrapArrCash(val amount: Int) : MultiWrapArrPay
    data class MultiWrapArrState(val pay: MultiWrapArrPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(value = SingleWrapObjCard::class, name = "", names = ["", "card"]))
    interface SingleWrapObjPay
    data class SingleWrapObjCard(val last4: String) : SingleWrapObjPay
    data class SingleWrapObjState(val pay: SingleWrapObjPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(JsonSubTypes.Type(value = SingleWrapArrCard::class, name = "", names = ["", "card"]))
    interface SingleWrapArrPay
    data class SingleWrapArrCard(val last4: String) : SingleWrapArrPay
    data class SingleWrapArrState(val pay: SingleWrapArrPay)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = DupPin::class, name = "pin"),
        JsonSubTypes.Type(value = DupPin::class, name = "tack"),
    )
    interface DupFastener
    data class DupPin(val size: Int) : DupFastener
    data class DupState(val fastener: DupFastener)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    interface MiddleRoot

    @JsonSubTypes(JsonSubTypes.Type(value = MiddleLeaf::class, name = "leaf"))
    interface MiddleBranch : MiddleRoot
    data class MiddleLeaf(val v: Int) : MiddleBranch
    data class MiddleState(val item: MiddleBranch)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = TwoLevelMid::class, name = "mid"),
        JsonSubTypes.Type(value = TwoLevelDirect::class, name = "direct"),
    )
    interface TwoLevelRoot

    @JsonSubTypes(JsonSubTypes.Type(value = TwoLevelLeaf::class, name = "leaf"))
    interface TwoLevelMid : TwoLevelRoot
    data class TwoLevelLeaf(val v: Int) : TwoLevelMid
    data class TwoLevelDirect(val v: Int) : TwoLevelRoot
    data class TwoLevelState(val item: TwoLevelRoot)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(value = GenOk::class, name = "", names = ["", "ok"]),
        JsonSubTypes.Type(value = GenErr::class, name = "err"),
    )
    interface GenOutcome<T>
    data class GenOk<T>(val value: T) : GenOutcome<T>
    data class GenErr<T>(val code: String) : GenOutcome<T>
    data class GenAmount(val cents: Int)
    data class GenOutcomeReq(val outcome: GenOutcome<GenAmount>)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = SealedOverride.Leaf::class, name = "credit"))
    sealed interface SealedOverride {
        @JsonTypeName("typed")
        data class Leaf(val v: Int) : SealedOverride
    }
    data class SealedOverrideState(val item: SealedOverride)

    @JacksonAnnotationsInside
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = BundledCard::class, name = "credit", names = ["card"]))
    annotation class BundledPayType

    @BundledPayType
    interface BundledPay
    data class BundledCard(val last4: String) : BundledPay
    data class BundledState(val pay: BundledPay)

    // --- Write-only command & request shapes (H1 / L6) ---
    data class WriteOnlyNamesCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: NamesOnlyPay,
    )
    data class WriteOnlyMultiCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: NameAndNamesPay,
    )
    data class WriteOnlySingleCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: SingleInNamesPay,
    )
    data class WriteOnlyHolder(val pay: NameAndNamesPay)
    data class WriteOnlyNestedCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val holder: WriteOnlyHolder,
    )
    data class UnwrappedWriteOnlyInner(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val pay: SingleInNamesPay,
    )
    data class WriteOnlyUnwrappedCmd(@field:JsonUnwrapped val inner: UnwrappedWriteOnlyInner)

    // --- Accepted controls ---
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
    @JsonSubTypes(JsonSubTypes.Type(value = ClassIdCard::class, names = ["credit", "card"]))
    interface ClassIdPay
    data class ClassIdCard(val last4: String) : ClassIdPay
    data class ClassIdState(val pay: ClassIdPay)

    data class PropClassIdState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "@class")
        @field:JsonSubTypes(JsonSubTypes.Type(value = PropCard::class, names = ["credit", "card"]))
        val pay: PropPay,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = IgnoredPropCard::class, name = "card"))
    interface IgnoredPropPay
    data class IgnoredPropCard(val last4: String) : IgnoredPropPay
    data class IgnoredPropState(
        @field:JsonSubTypes(JsonSubTypes.Type(value = IgnoredPropCard::class, names = ["credit", "card"]))
        val pay: IgnoredPropPay,
    )
    data class SameNamePropAndClassState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(value = IgnoredPropCard::class, name = "card"))
        val pay: IgnoredPropPay,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = TypeNameOnlyLeaf::class))
    interface TypeNameOnlyPay

    @JsonTypeName("typed")
    data class TypeNameOnlyLeaf(val v: Int) : TypeNameOnlyPay
    data class TypeNameOnlyState(val pay: TypeNameOnlyPay)

    // Non-sealed base listing `name = "credit"` with `@JsonTypeName("typed")` on leaf: Jackson reads only `credit`.
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = NonSealedRenamedLeaf::class, name = "credit"))
    interface NonSealedRenamedPay

    @JsonTypeName("typed")
    data class NonSealedRenamedLeaf(val v: Int) : NonSealedRenamedPay
    data class NonSealedRenamedState(val pay: NonSealedRenamedPay)

    // Valid two-level hierarchy (`Root` -> `Mid` + `Dir`; `Mid` -> two `@JsonTypeName` leaves, H1).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = ValidTwoLevelMid::class, name = "mid"),
        JsonSubTypes.Type(value = ValidTwoLevelDirect::class, name = "dir"),
    )
    interface ValidTwoLevelRoot

    @JsonSubTypes(
        JsonSubTypes.Type(value = ValidTwoLevelLeaf1::class, name = "l1"),
        JsonSubTypes.Type(value = ValidTwoLevelLeaf2::class, name = "l2"),
    )
    interface ValidTwoLevelMid : ValidTwoLevelRoot

    @JsonTypeName("l1")
    data class ValidTwoLevelLeaf1(val a: Int) : ValidTwoLevelMid

    @JsonTypeName("l2")
    data class ValidTwoLevelLeaf2(val b: String) : ValidTwoLevelMid
    data class ValidTwoLevelDirect(val c: Int) : ValidTwoLevelRoot
    data class ValidTwoLevelState(val item: ValidTwoLevelRoot)
    data class ValidTwoLevelWriteOnlyCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val item: ValidTwoLevelRoot,
    )

    // 1-subtype `Root` -> `Mid` -> two leaves using `names` alone (M1: single-element `allOf` wrapper must be opened).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = SingleMidWrongMid::class, name = "mid"))
    interface SingleMidWrongRoot

    @JsonSubTypes(
        JsonSubTypes.Type(value = SingleMidWrongL1::class, names = ["l1"]),
        JsonSubTypes.Type(value = SingleMidWrongL2::class, names = ["l2"]),
    )
    interface SingleMidWrongMid : SingleMidWrongRoot
    data class SingleMidWrongL1(val a: Int) : SingleMidWrongMid
    data class SingleMidWrongL2(val b: String) : SingleMidWrongMid
    data class SingleMidWrongState(val item: SingleMidWrongRoot)
    data class SingleMidWrongWriteOnlyCmd(
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val item: SingleMidWrongRoot,
    )

    // Valid 1-leaf `Mid` under WRAPPER_OBJECT, WRAPPER_ARRAY, and 3-level PROPERTY (M2).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(value = ValidWrapObjMid::class, name = "mid"),
        JsonSubTypes.Type(value = ValidWrapObjDir::class, name = "dir"),
    )
    interface ValidWrapObjRoot

    @JsonSubTypes(JsonSubTypes.Type(value = ValidWrapObjLeaf::class, name = "leaf"))
    interface ValidWrapObjMid : ValidWrapObjRoot

    @JsonTypeName("leaf")
    data class ValidWrapObjLeaf(val a: Int) : ValidWrapObjMid
    data class ValidWrapObjDir(val b: Int) : ValidWrapObjRoot
    data class ValidWrapObjTwoLevelState(val item: ValidWrapObjRoot)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
    @JsonSubTypes(
        JsonSubTypes.Type(value = ValidWrapArrMid::class, name = "mid"),
        JsonSubTypes.Type(value = ValidWrapArrDir::class, name = "dir"),
    )
    interface ValidWrapArrRoot

    @JsonSubTypes(JsonSubTypes.Type(value = ValidWrapArrLeaf::class, name = "leaf"))
    interface ValidWrapArrMid : ValidWrapArrRoot

    @JsonTypeName("leaf")
    data class ValidWrapArrLeaf(val a: Int) : ValidWrapArrMid
    data class ValidWrapArrDir(val b: Int) : ValidWrapArrRoot
    data class ValidWrapArrTwoLevelState(val item: ValidWrapArrRoot)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = ThreeLevelMid::class, name = "mid"),
        JsonSubTypes.Type(value = ThreeLevelDir::class, name = "dir"),
    )
    interface ThreeLevelRoot

    @JsonSubTypes(JsonSubTypes.Type(value = ThreeLevelLow::class, name = "low"))
    interface ThreeLevelMid : ThreeLevelRoot

    @JsonSubTypes(
        JsonSubTypes.Type(value = ThreeLevelL1::class, name = "l1"),
        JsonSubTypes.Type(value = ThreeLevelL2::class, name = "l2"),
    )
    interface ThreeLevelLow : ThreeLevelMid

    @JsonTypeName("l1")
    data class ThreeLevelL1(val a: Int) : ThreeLevelLow

    @JsonTypeName("l2")
    data class ThreeLevelL2(val b: String) : ThreeLevelLow
    data class ThreeLevelDir(val c: Int) : ThreeLevelRoot
    data class ThreeLevelState(val item: ThreeLevelRoot)

    // 2-hop single-subtype chain `Root{Mid, Dir} -> Mid{Low} -> Low{Leaf}`: valid WRAPPER_OBJECT & wrong-id PROPERTY (M3).
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(
        JsonSubTypes.Type(value = TwoHopWrapMid::class, name = "mid"),
        JsonSubTypes.Type(value = TwoHopWrapDir::class, name = "dir"),
    )
    interface TwoHopWrapRoot

    @JsonSubTypes(JsonSubTypes.Type(value = TwoHopWrapLow::class, name = "low"))
    interface TwoHopWrapMid : TwoHopWrapRoot

    @JsonSubTypes(JsonSubTypes.Type(value = TwoHopWrapLeaf::class, name = "leaf"))
    interface TwoHopWrapLow : TwoHopWrapMid

    @JsonTypeName("leaf")
    data class TwoHopWrapLeaf(val a: Int) : TwoHopWrapLow
    data class TwoHopWrapDir(val b: Int) : TwoHopWrapRoot
    data class TwoHopWrapState(val item: TwoHopWrapRoot)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(
        JsonSubTypes.Type(value = TwoHopWrongMid::class, name = "mid"),
        JsonSubTypes.Type(value = TwoHopWrongDir::class, name = "dir"),
    )
    interface TwoHopWrongRoot

    @JsonSubTypes(JsonSubTypes.Type(value = TwoHopWrongLow::class, name = "low"))
    interface TwoHopWrongMid : TwoHopWrongRoot

    @JsonSubTypes(JsonSubTypes.Type(value = TwoHopWrongLeaf::class, name = "leaf"))
    interface TwoHopWrongLow : TwoHopWrongMid
    data class TwoHopWrongLeaf(val v: Int) : TwoHopWrongLow
    data class TwoHopWrongDir(val v: Int) : TwoHopWrongRoot
    data class TwoHopWrongState(val item: TwoHopWrongRoot)

    // Concrete sibling subtype whose sibling uses `names` (H2): `cash` builds, `card` directly is refused.
    data class SiblingCashState(val cash: NamesOnlyCash)
    data class CardDirectState(val card: NamesOnlyCard)

    // Property-level `use = NONE` on direct and Optional properties (M1).
    data class UseNoneDirectState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE) val card: NamesOnlyCard,
    )
    data class UseNoneOptionalState(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE) val card: Optional<NamesOnlyCard>,
    )

    // Single WRAPPER_OBJECT subtype with a 1-field unwrapped member (L1 guard: must not report field name as type id).
    data class OneFieldDetails(val last4: String)

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(value = UnwrappedWrapperCard::class, name = "card"))
    interface UnwrappedWrapperPay
    data class UnwrappedWrapperCard(@field:JsonUnwrapped val details: OneFieldDetails) : UnwrappedWrapperPay
    data class UnwrappedWrapperState(val pay: UnwrappedWrapperPay)

    // Route request holding polymorphic types in List, Map, and Optional containers.
    data class RequestContainers(
        val list: List<SingleInNamesPay> = emptyList(),
        val map: Map<String, SingleInNamesPay> = emptyMap(),
        val opt: Optional<SingleInNamesPay> = Optional.empty(),
    )

    // Route request with a non-type-id schema difference (must keep building; only type ids are checked on requests).
    data class RequestNonTypeIdDiff(
        val id: String,
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String,
    )

    private fun completeState(type: Class<*>, overrides: Map<String, String> = emptyMap()): Manifest =
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))

    private fun commandFragment(commandType: Class<*>, alsoRouteRequest: Boolean = false): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(schema = Manifest.schemaRef(ClassIdCard::class.java.name)),
                        commands = listOf(
                            CommandManifest("Pay", schema = Manifest.schemaRef(commandType.name)),
                        ),
                    ),
                ),
                routes = if (alsoRouteRequest) {
                    listOf(
                        ServiceRouteManifest(
                            name = "pay",
                            route = RouteManifest("POST", "/shop/pay"),
                            request = mapOf("\$ref" to Manifest.schemaRef(commandType.name)),
                            response = mapOf("\$ref" to Manifest.schemaRef(ClassIdCard::class.java.name)),
                        ),
                    )
                } else {
                    emptyList()
                },
            ),
        ),
    )

    private fun routeRequestFragment(requestType: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                routes = listOf(
                    ServiceRouteManifest(
                        name = "pay",
                        route = RouteManifest("POST", "/shop/pay"),
                        request = mapOf("\$ref" to Manifest.schemaRef(requestType.name)),
                        response = mapOf("\$ref" to Manifest.schemaRef(ClassIdCard::class.java.name)),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `a subtype read under more than one type id is refused with upgrade guidance`() {
        listOf(
            NamesOnlyState::class.java to listOf("credit", "card"),
            CardDirectState::class.java to listOf("credit", "card"),
            NameAndNamesState::class.java to listOf("credit", "card"),
            NamedLeafState::class.java to listOf("typed", "credit", "card"),
            PropState::class.java to listOf("credit", "card"),
            PropListState::class.java to listOf("credit", "card"),
            SelfListedState::class.java to listOf("base", "legacy"),
            SealedNamesState::class.java to listOf("credit", "card"),
            ExistingState::class.java to listOf("credit", "card"),
            WrapObjState::class.java to listOf("credit", "card"),
            WrapArrState::class.java to listOf("credit", "card"),
            DupState::class.java to listOf("pin", "tack"),
            SealedOverrideState::class.java to listOf("typed", "credit"),
            BundledState::class.java to listOf("credit", "card"),
        ).forEach { (stateType, expectedIds) ->
            val failure = assertThrows<IllegalStateException> {
                completeState(stateType)
            }.message.orEmpty()
            failure.assert().describedAs(stateType.simpleName)
                .contains("more than one type id", "for stored events use @Revision and @Upgrade")
            expectedIds.forEach { id ->
                failure.assert().describedAs("${stateType.simpleName} id=$id").contains(id)
            }
        }
    }

    @Test
    fun `a subtype whose written type id disagrees with the schema is refused by parity`() {
        listOf(
            PlainSingleNamesState::class.java to "card",
            SingleInNamesState::class.java to "card",
            ExistingSingleState::class.java to "card",
            MultiWrapObjState::class.java to "card",
            MultiWrapArrState::class.java to "card",
            SingleWrapObjState::class.java to "card",
            SingleWrapArrState::class.java to "card",
            MiddleState::class.java to "leaf",
            SingleMidWrongState::class.java to "l1",
            GenOutcomeReq::class.java to "ok",
        ).forEach { (stateType, expectedWritten) ->
            val failure = assertThrows<IllegalStateException> {
                completeState(stateType)
            }.message.orEmpty()
            failure.assert().describedAs(stateType.simpleName)
                .contains("its type id is written as '$expectedWritten'", "but the schema describes")
        }
    }

    @Test
    fun `schemaOverrides on a subtype alone does not hide a mismatched discriminator id`() {
        val cardOverride = """{"type":"object","properties":{"last4":{"type":"string"}},"required":["last4"]}"""
        assertThrows<IllegalStateException> {
            completeState(SingleInNamesState::class.java, mapOf(SingleInNamesCard::class.java.name to cardOverride))
        }.message.orEmpty().assert().contains("its type id is written as 'card'")
        assertThrows<IllegalStateException> {
            completeState(MultiWrapObjState::class.java, mapOf(MultiWrapObjCard::class.java.name to cardOverride))
        }.message.orEmpty().assert().contains("its type id is written as 'card'")
        val leafOverride =
            """{"type":"object","properties":{"v":{"type":"integer","format":"int32"}},"required":["v"]}"""
        assertThrows<IllegalStateException> {
            completeState(TwoLevelState::class.java, mapOf(TwoLevelLeaf::class.java.name to leafOverride))
        }.message.orEmpty().assert().contains("its type id is written as 'leaf'")
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(TwoLevelLeaf::class.java.name to leafOverride))
                .complete(routeRequestFragment(TwoLevelState::class.java))
        }.message.orEmpty().assert().contains("its type id is written as 'leaf'")
        assertThrows<IllegalStateException> {
            completeState(TwoHopWrongState::class.java, mapOf(TwoHopWrongLeaf::class.java.name to leafOverride))
        }.message.orEmpty().assert().contains("its type id is written as 'leaf'")
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, mapOf(TwoHopWrongLeaf::class.java.name to leafOverride))
                .complete(routeRequestFragment(TwoHopWrongState::class.java))
        }.message.orEmpty().assert().contains("its type id is written as 'leaf'")
    }

    @Test
    fun `write-only command properties and route request bodies enforce the same type-id rules`() {
        listOf(
            WriteOnlyNamesCmd::class.java to "more than one type id",
            WriteOnlyMultiCmd::class.java to "more than one type id",
            WriteOnlySingleCmd::class.java to "its type id is written as 'card'",
            WriteOnlyNestedCmd::class.java to "more than one type id",
            WriteOnlyUnwrappedCmd::class.java to "its type id is written as 'card'",
            SingleMidWrongWriteOnlyCmd::class.java to "its type id is written as 'l1'",
        ).forEach { (cmdType, expected) ->
            val failure = assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(commandFragment(cmdType))
            }.message.orEmpty()
            failure.assert().describedAs(cmdType.simpleName).contains(expected)
        }
        // A class that is both a command and a route request still checks write-only type ids.
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(commandFragment(WriteOnlySingleCmd::class.java, alsoRouteRequest = true))
        }.message.orEmpty().assert().contains("its type id is written as 'card'")

        listOf(
            NamesOnlyState::class.java to "more than one type id",
            WrapObjState::class.java to "more than one type id",
            WrapArrState::class.java to "more than one type id",
            PlainSingleNamesState::class.java to "its type id is written as 'card'",
            SingleInNamesState::class.java to "its type id is written as 'card'",
            SingleWrapObjState::class.java to "its type id is written as 'card'",
            SingleWrapArrState::class.java to "its type id is written as 'card'",
            MiddleState::class.java to "its type id is written as 'leaf'",
            RequestContainers::class.java to "its type id is written as 'card'",
            WriteOnlySingleCmd::class.java to "its type id is written as 'card'",
            GenOutcomeReq::class.java to "its type id is written as 'ok'",
            SingleMidWrongState::class.java to "its type id is written as 'l1'",
            TwoLevelState::class.java to "its type id is written as 'leaf'",
        ).forEach { (requestType, expected) ->
            val failure = assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(routeRequestFragment(requestType))
            }.message.orEmpty()
            failure.assert().describedAs(requestType.simpleName).contains(expected)
        }
    }

    @Test
    fun `valid shapes, use NONE overrides, and explicit base or property overrides continue to build`() {
        describedConsts(completeState(ClassIdState::class.java), ClassIdState::class.java, "pay", "@class")
            .assert().containsExactly(ClassIdCard::class.java.name)
        describedConsts(completeState(PropClassIdState::class.java), PropClassIdState::class.java, "pay", "@class")
            .assert().containsExactly(PropCard::class.java.name)
        describedConsts(completeState(IgnoredPropState::class.java), IgnoredPropState::class.java, "pay", "kind")
            .assert().containsExactly("card")
        describedConsts(
            completeState(SameNamePropAndClassState::class.java),
            SameNamePropAndClassState::class.java,
            "pay",
            "kind",
        ).assert().containsExactly("card")
        describedConsts(completeState(TypeNameOnlyState::class.java), TypeNameOnlyState::class.java, "pay", "kind")
            .assert().containsExactly("typed")
        describedConsts(
            completeState(NonSealedRenamedState::class.java),
            NonSealedRenamedState::class.java,
            "pay",
            "kind",
        ).assert().containsExactly("credit")
        describedConsts(completeState(SiblingCashState::class.java), SiblingCashState::class.java, "cash", "kind")
            .assert().containsExactly("cash")
        describedConsts(completeState(UseNoneDirectState::class.java), UseNoneDirectState::class.java, "card", "kind")
            .assert().isEmpty()
        describedConsts(
            completeState(UseNoneOptionalState::class.java),
            UseNoneOptionalState::class.java,
            "card",
            "kind",
        ).assert().isEmpty()

        // Valid two-level hierarchy builds as state, route request, and write-only command with exact ids (H1).
        describedConsts(completeState(ValidTwoLevelState::class.java), ValidTwoLevelState::class.java, "item", "kind")
            .assert().containsExactlyInAnyOrder("dir", "l1", "l2")
    }

    @Test
    fun `valid multi-level hierarchies, cyclic schemas, and explicit base or property overrides build cleanly`() {
        describedConsts(
            SchemaIntrospector(javaClass.classLoader).complete(routeRequestFragment(ValidTwoLevelState::class.java)),
            ValidTwoLevelState::class.java,
            "item",
            "kind",
        ).assert().containsExactlyInAnyOrder("dir", "l1", "l2")
        describedConsts(
            SchemaIntrospector(javaClass.classLoader)
                .complete(commandFragment(ValidTwoLevelWriteOnlyCmd::class.java)),
            ValidTwoLevelWriteOnlyCmd::class.java,
            "item",
            "kind",
        ).assert().containsExactlyInAnyOrder("dir", "l1", "l2")

        // Valid 1-subtype intermediate hierarchies (1-hop & 2-hop) build across wrappers and 3-level PROPERTY (M2/M3).
        listOf(
            ValidWrapObjTwoLevelState::class.java,
            TwoHopWrapState::class.java,
        ).forEach { type ->
            describedWrapperKeys(completeState(type), type, "item").assert().containsExactlyInAnyOrder("dir", "leaf")
            describedWrapperKeys(
                SchemaIntrospector(javaClass.classLoader).complete(routeRequestFragment(type)),
                type,
                "item",
            ).assert().containsExactlyInAnyOrder("dir", "leaf")
        }
        describedWrapperArrayIds(
            completeState(ValidWrapArrTwoLevelState::class.java),
            ValidWrapArrTwoLevelState::class.java,
            "item",
        ).assert().containsExactlyInAnyOrder("dir", "leaf")
        describedWrapperArrayIds(
            SchemaIntrospector(javaClass.classLoader)
                .complete(routeRequestFragment(ValidWrapArrTwoLevelState::class.java)),
            ValidWrapArrTwoLevelState::class.java,
            "item",
        ).assert().containsExactlyInAnyOrder("dir", "leaf")
        describedConsts(completeState(ThreeLevelState::class.java), ThreeLevelState::class.java, "item", "kind")
            .assert().containsExactlyInAnyOrder("dir", "l1", "l2")
        describedConsts(
            SchemaIntrospector(javaClass.classLoader).complete(routeRequestFragment(ThreeLevelState::class.java)),
            ThreeLevelState::class.java,
            "item",
            "kind",
        ).assert().containsExactlyInAnyOrder("dir", "l1", "l2")

        completeState(UnwrappedWrapperState::class.java).defs.assert().isNotEmpty()
        SchemaIntrospector(javaClass.classLoader)
            .complete(routeRequestFragment(RequestNonTypeIdDiff::class.java))
            .defs.assert().isNotEmpty()
        val payOverride = """{"type":"object","properties":{"kind":{"type":"string"}}}"""
        completeState(NamesOnlyState::class.java, mapOf(NamesOnlyPay::class.java.name to payOverride))
            .defs.assert().isNotEmpty()
        completeState(NamesOnlyState::class.java, mapOf("${NamesOnlyState::class.java.name}#pay" to payOverride))
            .defs.assert().isNotEmpty()
    }

    @Test
    fun `cyclic union schemas terminate and omitted alternatives honor schemaOverrides`() {
        // Self-referential anyOf/allOf with sibling keywords terminates cleanly without StackOverflowError (L1).
        val badAnyOf = mapOf<String, Any?>("anyOf" to listOf(mapOf("\$ref" to "#/\$defs/Bad", "title" to "loop")))
        val badAllOf = mapOf<String, Any?>("allOf" to listOf(mapOf("\$ref" to "#/\$defs/BadAllOf", "title" to "loop")))
        val cyclicWalk = WrittenSchemaParity.Walk(mapOf("Bad" to badAnyOf, "BadAllOf" to badAllOf), emptySet())
        WrittenTypeIdParity.flatAlternatives(cyclicWalk, badAnyOf).assert().isNotEmpty()
        WrittenTypeIdParity.flatAlternatives(cyclicWalk, badAllOf).assert().isEmpty()

        // Omitted subtype alternative is reported on type-id walk unless declared in schemaOverrides.
        val cashOnly = mapOf<String, Any?>(
            "type" to "object",
            "properties" to mapOf("kind" to mapOf("const" to "cash"), "amount" to mapOf("type" to "integer")),
            "x-wow-class" to SingleInNamesCash::class.java.name,
        )
        val omittedDefs = mapOf<String, Any?>(
            SingleInNamesState::class.java.name to mapOf(
                "type" to "object",
                "properties" to mapOf("pay" to mapOf("anyOf" to listOf(cashOnly))),
            ),
        )
        val omittedRoots = mapOf(SingleInNamesState::class.java.name to SingleInNamesState::class.java)
        WrittenTypeIdParity.typeIdProblems(omittedRoots, omittedDefs, emptySet(), WrittenModels())
            .single().assert().contains("missing from schema alternatives")
        WrittenTypeIdParity.typeIdProblems(
            omittedRoots,
            omittedDefs,
            setOf(SingleInNamesCard::class.java.name),
            WrittenModels(),
        ).assert().isEmpty()
    }

    private fun describedConsts(manifest: Manifest, owner: Class<*>, prop: String, typeIdProp: String): List<String> {
        val defs = manifest.defs
        val propSchema = Polymorphs.property(defs, owner, prop)
        return collectConsts(defs, propSchema, typeIdProp, HashSet()).distinct()
    }

    private fun collectConsts(
        defs: Map<String, Any?>,
        schema: Map<*, *>,
        prop: String,
        seen: MutableSet<String>,
    ): List<String> {
        val ref = schema["\$ref"] as? String
        if (ref != null && Manifest.isSchemaRef(ref)) {
            if (!seen.add(ref)) return emptyList()
            val target = defs[Manifest.schemaKey(ref)] as? Map<*, *> ?: return emptyList()
            return collectConsts(defs, target, prop, seen)
        }
        val props = schema["properties"] as? Map<*, *>
        val own = (props?.get(prop) as? Map<*, *>)?.get("const") as? String
        val nested = listOf("allOf", "anyOf", "oneOf").flatMap { key ->
            (schema[key] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
                .flatMap { collectConsts(defs, it, prop, seen) }
        }
        return listOfNotNull(own) + nested
    }

    private fun describedWrapperKeys(manifest: Manifest, owner: Class<*>, prop: String): List<String> =
        leafWrapperSchemas(manifest.defs, Polymorphs.property(manifest.defs, owner, prop), HashSet())
            .flatMap { ((it["properties"] as? Map<*, *>)?.keys.orEmpty()).filterIsInstance<String>() }
            .distinct()

    private fun describedWrapperArrayIds(manifest: Manifest, owner: Class<*>, prop: String): List<String> =
        leafWrapperSchemas(manifest.defs, Polymorphs.property(manifest.defs, owner, prop), HashSet())
            .mapNotNull { ((it["prefixItems"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("const") as? String }
            .distinct()

    private fun leafWrapperSchemas(
        defs: Map<String, Any?>,
        schema: Map<*, *>,
        seen: MutableSet<String>,
    ): List<Map<*, *>> {
        val ref = schema["\$ref"] as? String
        if (ref != null && Manifest.isSchemaRef(ref)) {
            if (!seen.add(ref)) return emptyList()
            val target = defs[Manifest.schemaKey(ref)] as? Map<*, *> ?: return emptyList()
            return leafWrapperSchemas(defs, target, seen)
        }
        val nested = listOf("allOf", "anyOf", "oneOf").flatMap { key ->
            (schema[key] as? List<*>)?.filterIsInstance<Map<*, *>>().orEmpty()
                .flatMap { leafWrapperSchemas(defs, it, seen) }
        }
        return nested.ifEmpty { listOf(schema) }
    }
}
