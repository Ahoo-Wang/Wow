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
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.UnwrittenReads.KeptAtMain
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.COMMAND_BODY
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.WOW_JSON
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.json.JsonMapper

/** A value behind a write-only property, which a command's body writes and Wow's JSON does not. */
class UrBehindWriteOnly(
    val sku: String,
    @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val knock: UnwrittenReadsTest.Knock,
)

/** An unwrapped value whose class reads a value it does not write. */
class UrUnwrapped(val sku: String, @field:JsonUnwrapped val knock: UnwrittenReadsTest.Knock)

/** An object written as an array, holding a value whose class reads a value it does not write. */
@JsonFormat(shape = JsonFormat.Shape.ARRAY)
class UrArrayShaped(val sku: String, val knock: UnwrittenReadsTest.Knock)

/** A value no row classes the serializer of (an `Iterable`), whose argument's class reads a value it does not write. */
class UrIterable(val knocks: Iterable<UnwrittenReadsTest.Knock>)

/** A platform class's object (`kotlin.Pair`), holding such a value. */
class UrPair(val pair: Pair<String, UnwrittenReadsTest.Knock>)

/** Read through a delegating creator, beside a setter it would read property by property. */
class UrDelegating
@JsonCreator(mode = JsonCreator.Mode.DELEGATING)
constructor(val note: String) {
    private var pin: String = ""

    fun setPin(value: String) {
        pin = value
    }
}

/** A bean as a map's key, which is written as text and read by a key deserializer. */
class UrKeyed(val byKnock: Map<UnwrittenReadsTest.Knock, String>)

/**
 * [UnwrittenReads] on the model ([WrittenModel]) answers as `main` did, before it moved onto it: each row is a fixture's
 * answer on a writer, `main`'s recorded from `main`'s code (its walk of the format visitor, its deserialization
 * descriptions and `JacksonReads.reads`) before that code went, and the answer now where it differs. The fixtures are
 * the contract shapes inventory's ([ContractShapeFixtures]), [WrittenModelTest]'s, [UnwrittenReadsTest]'s, this file's
 * (each a place the walk keeps `main`'s answer on purpose), and each fixture of another test on which the two answers
 * differed in a comparison over every class of this module's tests.
 */
class UnwrittenReadsModelTest {
    /** A fixture's answer on [writer]: `main`'s, and [now] where the answer changed. */
    internal class Row(val type: Class<*>, val writer: Writer, val main: List<String>, val now: List<String> = main) {
        override fun toString(): String = "${type.simpleName} ${writer.name}"
    }

    companion object {
        private const val PACKAGE = "me.ahoo.wow.manifest.tools."

        /** The fixtures on which `main` found nothing on either writer, nor does the model. */
        private val NOTHING: List<Class<*>> = listOf(
            UrUnwrapped::class.java,
            UrDelegating::class.java,
            CsAmount::class.java,
            CsBean::class.java,
            CsByArray::class.java,
            CsByDeduction::class.java,
            CsByExisting::class.java,
            CsByProperty::class.java,
            CsByWrapper::class.java,
            CsCircle::class.java,
            CsCode::class.java,
            CsContainer::class.java,
            CsEnum::class.java,
            CsHolder::class.java,
            CsIgnoral::class.java,
            CsInclusion::class.java,
            CsObjectIdentity::class.java,
            CsOpenObject::class.java,
            CsReference::class.java,
            CsRename::class.java,
            CsSealedUnion::class.java,
            CsShape::class.java,
            CsShapeFormat::class.java,
            CsSquare::class.java,
            CsTags::class.java,
            CsTree::class.java,
            CsUnion::class.java,
            CsUnwrapped::class.java,
            CsValue::class.java,
            CsView::class.java,
            CsViewed::class.java,
            CsWideBean::class.java,
            CsWritten::class.java,
            HsReadArray::class.java,
            HsReadList::class.java,
            HsReadMapValue::class.java,
            HsReadProperty::class.java,
            HsReadReference::class.java,
            HsReadTypeArgument::class.java,
            UnwrittenReadsTest.Account::class.java,
            UnwrittenReadsTest.Coded::class.java,
            UnwrittenReadsTest.CodedReader::class.java,
            UnwrittenReadsTest.Computed::class.java,
            UnwrittenReadsTest.Delegated::class.java,
            UnwrittenReadsTest.Entries::class.java,
            UnwrittenReadsTest.Ignored::class.java,
            UnwrittenReadsTest.Listed::class.java,
            WmAnimal::class.java,
            WmBeanKeyed::class.java,
            WmBuilt::class.java,
            WmCat::class.java,
            WmConflict::class.java,
            WmContexts::class.java,
            WmDelegated::class.java,
            WmEmpty::class.java,
            WmEnums::class.java,
            WmFormats::class.java,
            WmIncluded::class.java,
            WmIterables::class.java,
            WmKinds::class.java,
            WmLeakChild::class.java,
            WmLeakMid::class.java,
            WmLeakOuter::class.java,
            WmMaybeKeyed::class.java,
            WmMid::class.java,
            WmNoneFilter::class.java,
            WmOpenMid::class.java,
            WmOpenOne::class.java,
            WmOpenTwo::class.java,
            WmOthers::class.java,
            WmOuter::class.java,
            WmOuterOpen::class.java,
            WmPlain::class.java,
            WmPlainA::class.java,
            WmPlainB::class.java,
            WmPlainHolder::class.java,
            WmPlainWriter::class.java,
            WmReadOnly::class.java,
            WmSelfWritten::class.java,
            WmSensitive::class.java,
            WmSetterless::class.java,
            WmTree::class.java,
            WmTwice::class.java,
            WmTwo::class.java,
            WmUnwrappedField::class.java,
            WmUnwrappedVar::class.java,
        )

        /** `main`'s answers that stand. */
        private val SAME: List<Row> = listOf(
            // Kept as main walked: below an array-shaped object, a platform object at its holder's path; and where a
            // mechanism keeps main's answer (`STEP_4`): behind a write-only property, through an `Iterable`'s argument.
            Row(UrBehindWriteOnly::class.java, WOW_JSON, listOf("knock, a constructor parameter of UrBehindWriteOnly")),
            Row(
                UrArrayShaped::class.java,
                COMMAND_BODY,
                listOf("knock.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UrArrayShaped::class.java,
                WOW_JSON,
                listOf("knock.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UrIterable::class.java,
                COMMAND_BODY,
                listOf("knocks.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UrIterable::class.java,
                WOW_JSON,
                listOf("knocks.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UrPair::class.java,
                COMMAND_BODY,
                listOf("pair.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(UrPair::class.java, WOW_JSON, listOf("pair.pin, a constructor parameter of UnwrittenReadsTest\$Knock")),
            Row(Auth.Mfa::class.java, WOW_JSON, listOf("primary.secret, a constructor parameter of Auth\$Password")),
            Row(CardPin::class.java, WOW_JSON, listOf("pin, a setter of CardPin")),
            Row(Credential.Pin::class.java, WOW_JSON, listOf("code, a constructor parameter of Credential\$Pin")),
            Row(CsAccess::class.java, WOW_JSON, listOf("w, a constructor parameter of CsAccess")),
            Row(CsChild::class.java, COMMAND_BODY, listOf("parent, a constructor parameter of CsChild")),
            Row(CsChild::class.java, WOW_JSON, listOf("parent, a constructor parameter of CsChild")),
            Row(
                CsManagedReference::class.java,
                COMMAND_BODY,
                listOf("child.parent, a constructor parameter of CsChild")
            ),
            Row(CsManagedReference::class.java, WOW_JSON, listOf("child.parent, a constructor parameter of CsChild")),
            Row(Lock.Keyed::class.java, WOW_JSON, listOf("key, a constructor parameter of Lock\$Keyed")),
            Row(
                Login::class.java,
                WOW_JSON,
                listOf("auth<Mfa>.primary.secret, a constructor parameter of Auth\$Password")
            ),
            Row(Payment.Card::class.java, WOW_JSON, listOf("cvv, a constructor parameter of Payment\$Card")),
            Row(SplitNamesPin::class.java, COMMAND_BODY, listOf("pin, a setter of SplitNamesPin")),
            Row(SplitNamesPin::class.java, WOW_JSON, listOf("pin, a setter of SplitNamesPin")),
            Row(Tender.ByCard::class.java, WOW_JSON, listOf("card.number, a constructor parameter of TenderCard")),
            Row(
                UnwrittenReadsTest.Bag::class.java,
                COMMAND_BODY,
                listOf("the entries the @JsonAnySetter of UnwrittenReadsTest\$Bag reads")
            ),
            Row(
                UnwrittenReadsTest.Bag::class.java,
                WOW_JSON,
                listOf("the entries the @JsonAnySetter of UnwrittenReadsTest\$Bag reads")
            ),
            Row(
                UnwrittenReadsTest.Bagged::class.java,
                COMMAND_BODY,
                listOf("bag, the entries the @JsonAnySetter of UnwrittenReadsTest\$Bag reads")
            ),
            Row(
                UnwrittenReadsTest.Bagged::class.java,
                WOW_JSON,
                listOf("bag, the entries the @JsonAnySetter of UnwrittenReadsTest\$Bag reads")
            ),
            Row(
                UnwrittenReadsTest.Batch::class.java,
                COMMAND_BODY,
                listOf("knocks[].pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Batch::class.java,
                WOW_JSON,
                listOf("knocks[].pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Built::class.java,
                COMMAND_BODY,
                listOf("pin, a property of its builder UnwrittenReadsTest\$Built\$Builder")
            ),
            Row(
                UnwrittenReadsTest.Built::class.java,
                WOW_JSON,
                listOf("pin, a property of its builder UnwrittenReadsTest\$Built\$Builder")
            ),
            Row(
                UnwrittenReadsTest.FieldRead::class.java,
                COMMAND_BODY,
                listOf("code, a field of UnwrittenReadsTest\$FieldRead")
            ),
            Row(
                UnwrittenReadsTest.FieldRead::class.java,
                WOW_JSON,
                listOf("code, a field of UnwrittenReadsTest\$FieldRead")
            ),
            Row(
                UnwrittenReadsTest.Hidden::class.java,
                COMMAND_BODY,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Hidden")
            ),
            Row(
                UnwrittenReadsTest.Hidden::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Hidden")
            ),
            Row(
                UnwrittenReadsTest.Holder::class.java,
                COMMAND_BODY,
                listOf("knock.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Holder::class.java,
                WOW_JSON,
                listOf("knock.pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Knock::class.java,
                COMMAND_BODY,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Knock::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Knock")
            ),
            Row(
                UnwrittenReadsTest.Pinned::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Pinned")
            ),
            Row(
                UnwrittenReadsTest.Plain::class.java,
                COMMAND_BODY,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Plain")
            ),
            Row(
                UnwrittenReadsTest.Plain::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of UnwrittenReadsTest\$Plain")
            ),
            Row(
                UnwrittenReadsTest.SetOnly::class.java,
                COMMAND_BODY,
                listOf("pin, a setter of UnwrittenReadsTest\$SetOnly")
            ),
            Row(
                UnwrittenReadsTest.SetOnly::class.java,
                WOW_JSON,
                listOf("pin, a setter of UnwrittenReadsTest\$SetOnly")
            ),
            Row(WmAnySetter::class.java, COMMAND_BODY, listOf("the entries the @JsonAnySetter of WmAnySetter reads")),
            Row(WmAnySetter::class.java, WOW_JSON, listOf("the entries the @JsonAnySetter of WmAnySetter reads")),
            // Read as the class it is read as, which reads a value it writes none of.
            Row(UrField::class.java, WOW_JSON, listOf("kept, a setter of UrField")),
            Row(UrHoldsField::class.java, WOW_JSON, listOf("field.kept, a setter of UrField")),
            Row(UrHoldsBareFieldAs::class.java, WOW_JSON, listOf("field.kept, a setter of UrBareField")),
        )

        /**
         * The other tests' types whose walk `main` ended in a stack overflow, each a type whose arguments grow at each
         * level or one that holds or is written as one.
         */
        private val GROWING: List<Class<*>> = listOf(
            GtCycleA::class.java,
            GtCycleB::class.java,
            GtCycleC::class.java,
            GtSuper::class.java,
            GtThroughAnnotated::class.java,
            GtThroughSuper::class.java,
            GtThroughWildcard::class.java,
            WoDeep::class.java,
            WoDeepHolder::class.java,
            WoGrowsA::class.java,
            WoGrowsB::class.java,
            WoWrittenAsDeep::class.java,
        )

        /**
         * Where the answer changed, each a value `main` refused (or a walk `main` could not finish) that passes now:
         * - an abstract class no subtype of which is named, which the model says is unknown: the writer writes each
         *   value as its own class, and the reader cannot read it at all (`AttrKept`, `AttrSealed`, `PinPlaced`,
         *   `PlacedValue`, and `UrAbstractTarget`, `UrBareField`, `UrPlain`, read as a class only where a property
         *   says so); step 4 refuses it as unknown;
         * - a value its class's `@JsonIncludeProperties` leaves out, which Jackson reads no more than it writes
         *   (`ExcludedRegion`, `ExcludedHiddenRegion`): `main` applied the class's ignorals, not its inclusions;
         * - a filter, whose walk the format visitor refused (`CsFilter`): in a build the walk of [NestedUnwrapping]
         *   runs first and refuses it the same way;
         * - a bean as a map's key (`UrKeyed`), whose class `main` walked: a key is written as text by its key
         *   serializer and read by a key deserializer, never by its properties;
         * - a walk `main` ended in a stack overflow (`WmDeep` and [GROWING], a type whose arguments grow at each level;
         *   `WmChain`, a value that unwraps its own class), which the model ends on an unknown: in a build the walk of
         *   [NestedUnwrapping] runs first and overflows the same way;
         * - a type whose arguments grow through arrays (`GtThroughArray`), whose walk of the format visitor `main` ended
         *   in an exception: the model says unknown, and step 4 refuses it as unknown;
         * - a type whose arguments grow through its creator's parameter only (`GtThroughCreator`), which `main` refused
         *   for that parameter: Jackson's reader overflows its stack on it and reads nothing; the model says unknown,
         *   and step 4 refuses it as unknown;
         * - a class that inherits an `as` naming a class it cannot be narrowed to (`UrAbstractTargetImpl`,
         *   `UrAsUnrelatedImpl`): Jackson refuses to read it at all, loudly, which `main` did not see, so no value is
         *   lost silently; the model says its reader reads no property, as of one read whole, which step 4 tells apart;
         * - an abstract class held by a concrete payload and read as no class (no subtype named and no `as`, or `as` an
         *   abstract class or a class that is no subtype), which the model says is unknown, as at a root: Jackson
         *   reads it nowhere; step 4 refuses it as unknown;
         * - an abstract class read `as` a class that writes and reads back what `main` refused of the abstract
         *   declaration (`UrReadable`, `UrHoldsReadable`, `UrHoldsPlainAs`): `main` judged a declaration Jackson
         *   neither reads nor writes.
         */
        private val CHANGED: List<Row> = listOf(
            Row(
                UrKeyed::class.java,
                COMMAND_BODY,
                listOf("byKnock{key}.pin, a constructor parameter of UnwrittenReadsTest\$Knock"),
                now = emptyList()
            ),
            Row(
                UrKeyed::class.java,
                WOW_JSON,
                listOf("byKnock{key}.pin, a constructor parameter of UnwrittenReadsTest\$Knock"),
                now = emptyList()
            ),
            Row(WmDeep::class.java, COMMAND_BODY, listOf("THROWS StackOverflowError"), now = emptyList()),
            Row(WmDeep::class.java, WOW_JSON, listOf("THROWS StackOverflowError"), now = emptyList()),
            Row(WmChain::class.java, COMMAND_BODY, listOf("THROWS StackOverflowError"), now = emptyList()),
            Row(WmChain::class.java, WOW_JSON, listOf("THROWS StackOverflowError"), now = emptyList()),
            Row(GtThroughArray::class.java, COMMAND_BODY, listOf("THROWS DatabindException"), now = emptyList()),
            Row(GtThroughArray::class.java, WOW_JSON, listOf("THROWS DatabindException"), now = emptyList()),
            Row(
                GtThroughCreator::class.java,
                COMMAND_BODY,
                listOf("next, a constructor parameter of GtThroughCreator"),
                now = emptyList()
            ),
            Row(
                GtThroughCreator::class.java,
                WOW_JSON,
                listOf("next, a constructor parameter of GtThroughCreator"),
                now = emptyList()
            ),
            Row(UrAbstractTarget::class.java, WOW_JSON, listOf("kept, a setter of UrAsAbstract"), now = emptyList()),
            Row(
                UrAbstractTargetImpl::class.java,
                WOW_JSON,
                listOf("kept, a setter of UrAsAbstract"),
                now = emptyList()
            ),
            Row(UrAsUnrelatedImpl::class.java, WOW_JSON, listOf("kept, a setter of UrAsUnrelated"), now = emptyList()),
            Row(UrBareField::class.java, WOW_JSON, listOf("kept, a setter of UrBareField"), now = emptyList()),
            Row(UrPlain::class.java, WOW_JSON, listOf("pin, a constructor parameter of UrPlain"), now = emptyList()),
            Row(AttrKept::class.java, WOW_JSON, listOf("kept, a setter of AttrKept"), now = emptyList()),
            Row(AttrSealed::class.java, WOW_JSON, listOf("sealed, a field of AttrSealed"), now = emptyList()),
            Row(CsFilter::class.java, COMMAND_BODY, listOf("THROWS InvalidDefinitionException"), now = emptyList()),
            Row(CsFilter::class.java, WOW_JSON, listOf("THROWS InvalidDefinitionException"), now = emptyList()),
            Row(
                ExcludedHiddenRegion::class.java,
                COMMAND_BODY,
                listOf("region, a setter of ExcludedHiddenRegion"),
                now = emptyList()
            ),
            Row(
                ExcludedHiddenRegion::class.java,
                WOW_JSON,
                listOf("region, a setter of ExcludedHiddenRegion"),
                now = emptyList()
            ),
            Row(
                ExcludedRegion::class.java,
                COMMAND_BODY,
                listOf("region, a setter of ExcludedRegion"),
                now = emptyList()
            ),
            Row(ExcludedRegion::class.java, WOW_JSON, listOf("region, a setter of ExcludedRegion"), now = emptyList()),
            Row(
                PinPlaced::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of PinPlaced"),
                now = emptyList()
            ),
            Row(
                PlacedValue::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of PlacedValue"),
                now = emptyList()
            ),
            Row(UrHoldsKept::class.java, WOW_JSON, listOf("kept.kept, a setter of AttrKept"), now = emptyList()),
            Row(UrListOfKept::class.java, WOW_JSON, listOf("kept[].kept, a setter of AttrKept"), now = emptyList()),
            Row(
                UrHoldsPinPlaced::class.java,
                WOW_JSON,
                listOf("placed.pin, a constructor parameter of PinPlaced"),
                now = emptyList()
            ),
            Row(
                UrHoldsPlacedValue::class.java,
                WOW_JSON,
                listOf("placed.pin, a constructor parameter of PlacedValue"),
                now = emptyList()
            ),
            Row(UrHoldsSealed::class.java, WOW_JSON, listOf("sealed.sealed, a field of AttrSealed"), now = emptyList()),
            Row(UrAsAbstract::class.java, WOW_JSON, listOf("kept, a setter of UrAsAbstract"), now = emptyList()),
            Row(
                UrHoldsAsAbstract::class.java,
                WOW_JSON,
                listOf("held.kept, a setter of UrAsAbstract"),
                now = emptyList()
            ),
            Row(UrAsUnrelated::class.java, WOW_JSON, listOf("kept, a setter of UrAsUnrelated"), now = emptyList()),
            Row(
                UrHoldsAsUnrelated::class.java,
                WOW_JSON,
                listOf("held.kept, a setter of UrAsUnrelated"),
                now = emptyList()
            ),
            Row(
                UrHoldsPropertyUnrelated::class.java,
                WOW_JSON,
                listOf("held.kept, a setter of UrBareField"),
                now = emptyList()
            ),
            Row(
                UrReadable::class.java,
                WOW_JSON,
                listOf("pin, a constructor parameter of UrReadable"),
                now = emptyList()
            ),
            Row(
                UrHoldsReadable::class.java,
                WOW_JSON,
                listOf("readable.pin, a constructor parameter of UrReadable"),
                now = emptyList()
            ),
            Row(
                UrHoldsPlainAs::class.java,
                WOW_JSON,
                listOf("plain.pin, a constructor parameter of UrPlain"),
                now = emptyList()
            ),
        ) + GROWING.flatMap { type ->
            Writer.entries.map { Row(type, it, listOf("THROWS StackOverflowError"), now = emptyList()) }
        }

        /**
         * Step 4's rows: where a mechanism keeps `main`'s answer ([UnwrittenReads.KeptAtMain]), the model's answer
         * there. Each mechanism deleted, its rows take these answers, and every other row keeps its own.
         */
        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            // A property's own `@JsonIgnoreProperties` drops at its position a value the reader reads.
            KeptAtMain.CLASS_WRITES to listOf(
                Row(
                    WmContexts::class.java,
                    WOW_JSON,
                    main = emptyList(),
                    now = listOf(
                        "opens[].b, a constructor parameter of WmOpenTwo",
                        "maybe.b, a constructor parameter of WmTwo",
                        "plain<WmPlainA>.a, a constructor parameter of WmPlainA",
                    ),
                ),
            ),
            // The body writes `knock`, and `Knock` reads a parameter no getter writes.
            KeptAtMain.BODY_ONLY_VALUES to listOf(
                Row(UrBehindWriteOnly::class.java, COMMAND_BODY, emptyList(), listOf("knock.pin, a constructor parameter of UnwrittenReadsTest\$Knock")),
            ),
            // `Knock`'s properties are written in place, and its parameter `pin` by none.
            KeptAtMain.UNWRAPPED_OBJECTS to Writer.entries.map {
                Row(UrUnwrapped::class.java, it, emptyList(), listOf("pin, a constructor parameter of UnwrittenReadsTest\$Knock"))
            },
            // Below an `Iterable`, which the model cannot describe: step 4 refuses the node itself.
            KeptAtMain.UNKNOWN_ARGUMENTS to Writer.entries.map {
                Row(UrIterable::class.java, it, listOf("knocks.pin, a constructor parameter of UnwrittenReadsTest\$Knock"), emptyList())
            },
        )

        @JvmStatic
        fun rows(): List<Arguments> {
            val answered = SAME + CHANGED
            // A fixture answered on one writer found nothing on the other.
            val unanswered = answered.map { it.type }.distinct().flatMap { type ->
                Writer.entries.filter { writer -> answered.none { it.type == type && it.writer == writer } }
                    .map { Row(type, it, emptyList()) }
            }
            return (NOTHING.flatMap { type -> Writer.entries.map { Row(type, it, emptyList()) } } + answered + unanswered)
                .map { Arguments.of(it) }
        }

        /**
         * The mapper that writes a command's body, which [CommandBodyJson] keeps to itself. Reached by reflection: it
         * is private to `:spi`, and an `internal` accessor there is not visible from this module.
         */
        private val body: JsonMapper =
            CommandBodyJson::class.java.getDeclaredField("mapper").apply { isAccessible = true }.get(null) as JsonMapper
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    internal fun `each fixture's answer is main's, or the one listed where it changed`(row: Row) {
        UnwrittenReads.problems("x", row.type, row.writer, WrittenModels())
            .map { it.what.replace(PACKAGE, "") }.assert().isEqualTo(row.now)
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        val models = WrittenModels()
        val table = rows().map { it.get()[0] as Row }
        val differ = KeptAtMain.entries.flatMap { deleted ->
            val kept = KeptAtMain.entries.toSet() - deleted
            table.mapNotNull { row ->
                val expected = STEP_4.getValue(deleted).firstOrNull { it.type == row.type && it.writer == row.writer }
                    ?.now ?: row.now
                val actual = UnwrittenReads.problems(
                    "x",
                    row.type,
                    row.writer,
                    models,
                    kept
                ).map { it.what.replace(PACKAGE, "") }
                if (actual == expected) null else "$deleted $row: $actual, expected $expected"
            }
        }
        differ.assert().isEmpty()
        STEP_4.values.flatten().forEach { step4 ->
            table.single { it.type == step4.type && it.writer == step4.writer }.now.assert().isNotEqualTo(step4.now)
        }
    }

    @Test
    fun `the model on the body a node writes writes of each class what CommandBodyJson says it writes`() {
        val types = NOTHING + (SAME + CHANGED).map { it.type }
        val classes = types.distinct().flatMap { WrittenModel.of(it, body, WowJson.mapper).objects }
            .map {
                it.type.rawClass
            }.distinct().filterNot { type -> WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) } }
        val differ = classes.mapNotNull { type ->
            val own = WrittenModel.of(type, body, WowJson.mapper).objects.first { it.type.rawClass == type }
            val modelled = if (own.open?.anyGetter != null) {
                null
            } else {
                own.properties.filter { it.written }.map { it.name }.toSet() + own.open?.appended.orEmpty()
            }
            val said = CommandBodyJson.properties(type)
            if (modelled == said) null else "${type.name}: $said, the model $modelled"
        }
        classes.size.assert().isGreaterThan(100)
        differ.assert().isEmpty()
    }
}
