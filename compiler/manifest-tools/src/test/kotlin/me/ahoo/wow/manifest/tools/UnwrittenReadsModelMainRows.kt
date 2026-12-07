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

import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.COMMAND_BODY
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.WOW_JSON
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.KNOCK
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row

/**
 * The rows of [UnwrittenReadsModelTest]'s table where `main`'s answer stands: the fixtures on which `main` found
 * nothing on either writer, nor does the model ([NOTHING]), and `main`'s answers the model gives too ([SAME]).
 */
internal object UnwrittenReadsModelMainRows {
    /** The fixtures on which `main` found nothing on either writer, nor does the model. */
    val NOTHING: List<Class<*>> = listOf(
        UrUnwrapped::class.java,
        UrDelegating::class.java,
        UrHoldsReadAsSecret::class.java,
        UrPaid::class.java,
        UrHoldsNarrowed::class.java,
        UrBag::class.java,
        UrHoldsTag::class.java,
        UrHoldsPrivatelyGrowing::class.java,
        UrHoldsWrittenAs::class.java,
        // Read unwrapped in its owner's place and written nowhere on an event: a loss for step 4 (see the body).
        WoUnwrappedWriteOnly::class.java,
        // An abstract type written as itself and read `as` another class, which `main` judged by its own declaration: on a
        // command the body writes nothing of it, and on an event Wow's JSON writes no `number` (`STEP_4`).
        WoStaticHolder::class.java,
        WoStaticHolders::class.java,
        WoStaticClass::class.java,
        WoBothHolders::class.java,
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
        // Read `as` a subclass whose builder or any-setter reads what the declared type does not (`STEP_4`), and an
        // unwrapped value holding a value only written and an unwrapped value of its own.
        UrHoldsBuiltAs::class.java,
        UrHoldsBagAs::class.java,
        UrUnwrappedNested::class.java,
        // An interface written as itself and read `as` a class a builder builds: judged by its own declaration.
        UrStaticBuilt::class.java,
    )

    /** `main`'s answers that stand. */
    val SAME: List<Row> = listOf(
        // Kept as main walked: below an array-shaped object, a platform object at its holder's path; and where a
        // mechanism keeps main's answer (`STEP_4`): behind a write-only property, through an `Iterable`'s argument.
        Row(UrIterableBoxes::class.java, COMMAND_BODY, listOf("knocks.value.pin, $KNOCK")),
        Row(UrIterableBoxes::class.java, WOW_JSON, listOf("knocks.value.pin, $KNOCK")),
        Row(
            UrHoldsIgnoredDeeper::class.java,
            WOW_JSON,
            listOf("box.secret, a constructor parameter of UrIgnoredDeeper"),
        ),
        Row(UrHoldsSingle::class.java, COMMAND_BODY, listOf("held<Only>.knock.pin, $KNOCK")),
        Row(UrHoldsSingle::class.java, WOW_JSON, listOf("held<Only>.knock.pin, $KNOCK")),
        Row(UrListAs::class.java, WOW_JSON, listOf("items[].kept, a setter of UrField")),
        Row(UrDelegatingBeside::class.java, WOW_JSON, listOf("pin, a constructor parameter of UrDelegatingBeside")),
        Row(UrBehindWriteOnly::class.java, WOW_JSON, listOf("knock, a constructor parameter of UrBehindWriteOnly")),
        Row(
            UrArrayShaped::class.java,
            COMMAND_BODY,
            listOf("knock.pin, $KNOCK")
        ),
        Row(
            UrArrayShaped::class.java,
            WOW_JSON,
            listOf("knock.pin, $KNOCK")
        ),
        Row(
            UrIterable::class.java,
            COMMAND_BODY,
            listOf("knocks.pin, $KNOCK")
        ),
        Row(
            UrIterable::class.java,
            WOW_JSON,
            listOf("knocks.pin, $KNOCK")
        ),
        Row(
            UrPair::class.java,
            COMMAND_BODY,
            listOf("pair.pin, $KNOCK")
        ),
        Row(UrPair::class.java, WOW_JSON, listOf("pair.pin, $KNOCK")),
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
            listOf("knocks[].pin, $KNOCK")
        ),
        Row(
            UnwrittenReadsTest.Batch::class.java,
            WOW_JSON,
            listOf("knocks[].pin, $KNOCK")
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
            listOf("knock.pin, $KNOCK")
        ),
        Row(
            UnwrittenReadsTest.Holder::class.java,
            WOW_JSON,
            listOf("knock.pin, $KNOCK")
        ),
        Row(
            UnwrittenReadsTest.Knock::class.java,
            COMMAND_BODY,
            listOf("pin, $KNOCK")
        ),
        Row(
            UnwrittenReadsTest.Knock::class.java,
            WOW_JSON,
            listOf("pin, $KNOCK")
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
        // A class read as, held itself after: checked there in its own terms. And below a value written as its declared
        // type, the declared type's getter decides the walk.
        Row(UrTwiceHeld::class.java, WOW_JSON, listOf("b.secret, a constructor parameter of UrSecretImpl")),
        Row(UrTwiceHeldKnock::class.java, COMMAND_BODY, listOf("b.knock.pin, $KNOCK")),
        Row(UrTwiceHeldKnock::class.java, WOW_JSON, listOf("b.knock.pin, $KNOCK")),
        Row(UrStaticKnock::class.java, COMMAND_BODY, listOf("held.knock.pin, $KNOCK")),
        Row(UrStaticKnock::class.java, WOW_JSON, listOf("held.knock.pin, $KNOCK")),
        // An appended attribute of the read name: the body writes no such attribute, Wow's JSON's model counts it.
        Row(UrAppendedPin::class.java, COMMAND_BODY, listOf("pin, a constructor parameter of UrAppendedPin")),
        // An `Optional` only read whose content its property reads whole (`contentUsing`): not growing, refused as on main.
        Row(GtReadRefWhole::class.java, WOW_JSON, listOf("next, a setter of GtReadRefWhole")),
    ) + Writer.entries.flatMap {
        listOf(
            // Below a value its position writes less of than its class (`CLASS_WRITES`, `STEP_4`): walked as the
            // class writes it.
            Row(UrHoldsIgnoredAt::class.java, it, listOf("inner.knock.pin, $KNOCK")),
            Row(UrHoldsIgnoredBoxAt::class.java, it, listOf("inner.knock.pin, $KNOCK")),
            Row(UrHoldsWrittenAsSuper::class.java, it, listOf("card.knock.pin, $KNOCK")),
            // A subtype only the property lists, on the value and on a list's elements.
            Row(UrHoldsListedNote::class.java, it, listOf("purse<UrNote>.knock.pin, $KNOCK")),
            Row(UrHoldsListedNotes::class.java, it, listOf("purses[]<UrNote>.knock.pin, $KNOCK")),
            // Below a `@JsonValue` returning a bean, walked as the bean writes it, a getter's converter or a map's
            // key, walked as the declared type, and a class literal's type argument (`DECLARED_VALUES`, `STEP_4`).
            Row(UrValued::class.java, it, listOf("knock.pin, $KNOCK")),
            Row(UrHoldsValued::class.java, it, listOf("valued.knock.pin, $KNOCK")),
            Row(UrHoldsConverted::class.java, it, listOf("knock.pin, $KNOCK")),
            Row(UrKeyed::class.java, it, listOf("byKnock{key}.pin, $KNOCK")),
            Row(UrClassOf::class.java, it, listOf("type.pin, $KNOCK")),
            // Below a concrete class listing subtypes with no type id (`UNTYPED_SUBTYPES`, `STEP_4`).
            Row(UrListedParent::class.java, it, listOf("<UrListedLeaf>.knock.pin, $KNOCK")),
            Row(UrHoldsListedParent::class.java, it, listOf("held<UrListedLeaf>.knock.pin, $KNOCK")),
        )
    }

    /**
     * The changed rows' fixtures as payloads themselves, where `main` answered differently at the root as well: an
     * abstract class whose named subtype reads its write-only value, a sealed type between a union and its leaf, a
     * concrete union with a named subtype, a listing that names its own supertype back, a class read as that overrides
     * the declared type's write-only setter.
     */
    val ROOTS: List<Row> = listOf(
        Row(UrNamedParent::class.java, WOW_JSON, listOf("pin, a constructor parameter of UrNamedParent"), emptyList()),
        Row(UrPinBase::class.java, WOW_JSON, listOf("pin, a setter of UrPinBase"), listOf("pin, a setter of UrPinSub")),
    ) + Writer.entries.flatMap {
        listOf(
            Row(UrOuter::class.java, it, listOf("<Mid><Leaf>.knock.pin, $KNOCK"), listOf("<Leaf>.knock.pin, $KNOCK")),
            Row(UrFirstBase::class.java, it, listOf("<UrFirstSub>.knock.pin, $KNOCK"), listOf("knock.pin, $KNOCK")),
            Row(UrLoopBase::class.java, it, listOf("THROWS IllegalArgumentException"), listOf("<UrLoopLeaf>.knock.pin, $KNOCK")),
            Row(UrLoopLeaf::class.java, it, listOf("THROWS IllegalArgumentException"), listOf("knock.pin, $KNOCK")),
        )
    }
}
