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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.UnwrittenReads.KeptAtMain
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.COMMAND_BODY
import me.ahoo.wow.manifest.tools.UnwrittenReads.Writer.WOW_JSON
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelMainRows.NOTHING
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelMainRows.ROOTS
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelMainRows.SAME
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.DatabindException
import tools.jackson.databind.json.JsonMapper

/**
 * [UnwrittenReads] on the model ([WrittenModel]) answers as `main` did, before it moved onto it: each row is a fixture's
 * answer on a writer, `main`'s recorded from `main`'s code (its walk of the format visitor, its deserialization
 * descriptions and `JacksonReads.reads`) before that code went, and the answer now where it differs. The fixtures are
 * the contract shapes inventory's ([ContractShapeFixtures]), [WrittenModelTest]'s, [UnwrittenReadsTest]'s, `UnwrittenReadsModelFixtures.kt`'s
 * (each a place the walk keeps `main`'s answer on purpose), and each fixture of another test on which the two answers
 * differed in a comparison over every class of this module's tests.
 */
class UnwrittenReadsModelTest {
    /** A fixture's answer on [writer]: `main`'s, and [now] where the answer changed. */
    internal class Row(val type: Class<*>, val writer: Writer, val main: List<String>, val now: List<String> = main) {
        override fun toString(): String = "${type.simpleName} ${writer.name}"
    }

    companion object {
        internal const val PACKAGE = "me.ahoo.wow.manifest.tools."
        internal const val KNOCK = "a constructor parameter of UnwrittenReadsTest\$Knock"
        private const val CARD = "a constructor parameter of WoCard"
        private const val KNOCK_CARD = "a constructor parameter of UrKnockCard"
        private const val SECRET = "a constructor parameter of UrSecretImpl"
        private const val BUILT_CARD = "a property of its builder UrBuiltCard\$Builder"

        /**
         * The abstract `WoHeld`, read `as` `WoCard`, written as itself (`@JsonSerialize(typing = STATIC)`, by the property
         * or by its holder class) where a property or a list holds it, and its path there. Each holds it where its
         * static typing does not depend on the serializer Jackson built first; an `Optional`'s does (a test of its own).
         */
        private val STATIC_HELD: List<Pair<Class<*>, String>> = listOf(
            WoStaticHolder::class.java to "held",
            WoStaticHolders::class.java to "held[]",
            WoStaticClass::class.java to "held",
            WoBothHolders::class.java to "static[]",
        )

        /**
         * The other tests' types whose walk `main` ended in a stack overflow, each a type whose arguments grow at each
         * level or one that holds or is written as one. In a build each overflows first in a check that runs before
         * this one ([StoredQueryTypes] on an event, [NestedUnwrapping] on a command), so the build's answer is `main`'s.
         */
        private val GROWING: List<Class<*>> = listOf(
            GtAutoDetected::class.java,
            GtBaseNode::class.java,
            GtConverted::class.java,
            GtCycleA::class.java,
            GtCycleB::class.java,
            GtCycleC::class.java,
            GtElementsWhole::class.java,
            GtHoldsOverridden::class.java,
            GtListed::class.java,
            GtRefWhole::class.java,
            GtRefWrittenOnly::class.java,
            GtRefined::class.java,
            GtSubNode::class.java,
            GtSuper::class.java,
            GtThroughAnnotated::class.java,
            GtThroughIsMethod::class.java,
            GtThroughSuper::class.java,
            GtThroughWildcard::class.java,
            GtTypedBase::class.java,
            GtTypedSub::class.java,
            GtWrittenOnly::class.java,
            GtWrittenOnlyWhole::class.java,
            GtWrittenWhole::class.java,
            WgContextual::class.java,
            WgHoldsQuiet::class.java,
            WgHoldsTyped::class.java,
            WgLoop::class.java,
            WgQuiet::class.java,
            WgTyped::class.java,
            WgTypedLeaf::class.java,
            WgTypedList::class.java,
            WoDeep::class.java,
            WoDeepHolder::class.java,
            WoGrowsA::class.java,
            WoGrowsB::class.java,
            WoHoldsCustom::class.java,
            WoHoldsNest::class.java,
            WoNest::class.java,
            WoNest.Leaf::class.java,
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
         *   `WmChain`, a value that unwraps its own class; `UrAbstractDeep`, an abstract type whose getter returns a
         *   growing type, and `UrHoldsSerializedDeep`, which writes one with a serializer of its own), which the model
         *   ends on an unknown or that serializer's value: in a build the walk of [NestedUnwrapping] runs first and
         *   overflows the same way;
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
         *   declaration (`UrReadable`, `UrHoldsReadable`, `UrHoldsPlainAs`, and `UrContentAs` and `UrOptionalContentAs`,
         *   read so by the list's or the reference's `contentAs`): `main` judged a declaration Jackson neither reads nor
         *   writes;
         * - a value written as another object (`UrHoldsValued`, a `@JsonValue` returning a bean), whose delegate `main`
         *   walked: the model describes nothing below such a value (a declared one), and step 4 decides it;
         * - a class literal (`UrClassOf`), written and read as the class's name, whose argument `main` walked;
         * - a concrete class listing a subtype with no type id (`UrHoldsListedParent`), which Jackson writes as the
         *   value's own class and reads as the declared class only, and an abstract class whose named subtype reads its
         *   value through its own constructor (`UrHoldsNamedParent`): `main` judged classes Jackson does not read there;
         * - a type whose arguments grow only through a builder's property (`GtBuilt`), a creator's parameter of an
         *   ignored type (`GtCreatesIgnoredType`) or an `Optional` only read (`GtReadRefWhole`), which `main` refused
         *   for that member: the model says unknown, and step 4 refuses it as unknown;
         * - a field Jackson reads no more than it writes, its type `@JsonIgnoreType` (`GtHoldsIgnoredType`) or left out
         *   by the class's `@JsonIncludeProperties` (`GtOnlyValue`): `main` judged a field Jackson ignores;
         * - an abstract class no subtype of which is named as a map's value or a reference's content (`WoKeptByKey`,
         *   `WoMaybeKept`), as at a property: unknown, for step 4;
         * - two getters under one name (`WoConflicting`), whose walk of the format visitor `main` ended in an exception:
         *   the model says unknown (the writer finds no serializer of it), and in a build the walk of [NestedUnwrapping]
         *   (on a command) or of [StoredQueryTypes] (on an event) runs first and refuses it the same way;
         * - a label only: a sealed type between a union and its leaf (`UrHoldsOuter`) is not named; a concrete union's
         *   own class is walked first, at the union's path (`UrHoldsFirstBase`); a builder's property is named by the
         *   builder that declares its method (`UrInheritedBuilt`).
         */
        private val CHANGED: List<Row> = listOf(
            Row(
                UrKeyed::class.java,
                COMMAND_BODY,
                listOf("byKnock{key}.pin, $KNOCK"),
                now = emptyList()
            ),
            Row(
                UrKeyed::class.java,
                WOW_JSON,
                listOf("byKnock{key}.pin, $KNOCK"),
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
            Row(UrHoldsValued::class.java, COMMAND_BODY, listOf("valued.knock.pin, $KNOCK"), emptyList()),
            Row(UrHoldsValued::class.java, WOW_JSON, listOf("valued.knock.pin, $KNOCK"), emptyList()),
            Row(UrClassOf::class.java, COMMAND_BODY, listOf("type.pin, $KNOCK"), emptyList()),
            Row(UrClassOf::class.java, WOW_JSON, listOf("type.pin, $KNOCK"), emptyList()),
            Row(UrHoldsListedParent::class.java, COMMAND_BODY, listOf("held<UrListedLeaf>.knock.pin, $KNOCK"), emptyList()),
            Row(UrHoldsListedParent::class.java, WOW_JSON, listOf("held<UrListedLeaf>.knock.pin, $KNOCK"), emptyList()),
            Row(UrHoldsOuter::class.java, COMMAND_BODY, listOf("held<Mid><Leaf>.knock.pin, $KNOCK"), listOf("held<Leaf>.knock.pin, $KNOCK")),
            Row(UrHoldsOuter::class.java, WOW_JSON, listOf("held<Mid><Leaf>.knock.pin, $KNOCK"), listOf("held<Leaf>.knock.pin, $KNOCK")),
            Row(UrHoldsFirstBase::class.java, COMMAND_BODY, listOf("held<UrFirstSub>.knock.pin, $KNOCK"), listOf("held.knock.pin, $KNOCK")),
            Row(UrHoldsFirstBase::class.java, WOW_JSON, listOf("held<UrFirstSub>.knock.pin, $KNOCK"), listOf("held.knock.pin, $KNOCK")),
            Row(UrInheritedBuilt::class.java, COMMAND_BODY, listOf("pin, a property of its builder UrInheritedBuilt\$Builder"), listOf("pin, a property of its builder UrInheritedBuilt\$BaseBuilder")),
            Row(UrInheritedBuilt::class.java, WOW_JSON, listOf("pin, a property of its builder UrInheritedBuilt\$Builder"), listOf("pin, a property of its builder UrInheritedBuilt\$BaseBuilder")),
            Row(UrHoldsNamedParent::class.java, WOW_JSON, listOf("held.pin, a constructor parameter of UrNamedParent"), emptyList()),
            Row(UrContentAs::class.java, WOW_JSON, listOf("items[].pin, a constructor parameter of UrPlain"), emptyList()),
            Row(UrOptionalContentAs::class.java, WOW_JSON, listOf("item.pin, a constructor parameter of UrPlain"), emptyList()),
            // Growing, through a builder's property or a creator's parameter of an ignored type: `Unknown`, for step 4.
            Row(GtBuilt::class.java, COMMAND_BODY, listOf("next, a property of its builder GtBuilt\$Builder"), emptyList()),
            Row(GtBuilt::class.java, WOW_JSON, listOf("next, a property of its builder GtBuilt\$Builder"), emptyList()),
            Row(GtCreatesIgnoredType::class.java, COMMAND_BODY, listOf("deeper, a constructor parameter of GtCreatesIgnoredType"), emptyList()),
            Row(GtCreatesIgnoredType::class.java, WOW_JSON, listOf("deeper, a constructor parameter of GtCreatesIgnoredType"), emptyList()),
            // Growing only through a field Jackson reads no more than it writes: its type `@JsonIgnoreType`, or left out
            // by the class's `@JsonIncludeProperties`.
            Row(GtHoldsIgnoredType::class.java, COMMAND_BODY, listOf("deeper, a field of GtHoldsIgnoredType"), emptyList()),
            Row(GtHoldsIgnoredType::class.java, WOW_JSON, listOf("deeper, a field of GtHoldsIgnoredType"), emptyList()),
            Row(GtOnlyValue::class.java, COMMAND_BODY, listOf("deeper, a field of GtOnlyValue"), emptyList()),
            Row(GtOnlyValue::class.java, WOW_JSON, listOf("deeper, a field of GtOnlyValue"), emptyList()),
            // Growing through an `Optional` only read: `Unknown`, for step 4.
            Row(GtReadRefWhole::class.java, WOW_JSON, listOf("next, a setter of GtReadRefWhole"), emptyList()),
            // An abstract class no subtype of which is named, as a map's value and a reference's content: `Unknown`.
            Row(WoKeptByKey::class.java, WOW_JSON, listOf("kept{}.kept, a setter of AttrKept"), emptyList()),
            Row(WoMaybeKept::class.java, WOW_JSON, listOf("kept.kept, a setter of AttrKept"), emptyList()),
            // Two getters under one name: the writer finds no serializer of it (`Unknown`).
            Row(WoConflicting::class.java, COMMAND_BODY, listOf("THROWS InvalidDefinitionException"), emptyList()),
            Row(WoConflicting::class.java, WOW_JSON, listOf("THROWS InvalidDefinitionException"), emptyList()),
            // The class read as overrides the declared type's write-only setter: named by the override Jackson uses.
            Row(UrHoldsPinAs::class.java, WOW_JSON, listOf("held.pin, a setter of UrPinBase"), listOf("held.pin, a setter of UrPinSub")),
            // A listing that names its own supertype back, which `main`'s walk could not resolve: walked once.
            Row(UrHoldsLoop::class.java, COMMAND_BODY, listOf("THROWS IllegalArgumentException"), listOf("held<UrLoopLeaf>.knock.pin, $KNOCK")),
            Row(UrHoldsLoop::class.java, WOW_JSON, listOf("THROWS IllegalArgumentException"), listOf("held<UrLoopLeaf>.knock.pin, $KNOCK")),
        ) + (GROWING + listOf(UrAbstractDeep::class.java, UrHoldsSerializedDeep::class.java)).flatMap { type ->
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
                // Walked as the position writes, not below the value it leaves out; on a command the body is the class's,
                // so nothing is found there (for step 4).
                Row(UrHoldsIgnoredAt::class.java, COMMAND_BODY, emptyList(), emptyList()),
                Row(
                    UrHoldsIgnoredAt::class.java,
                    WOW_JSON,
                    emptyList(),
                    listOf("inner.knock, a constructor parameter of UrIgnoredInner")
                ),
                Row(UrHoldsWrittenAsSuper::class.java, COMMAND_BODY, emptyList(), emptyList()),
                Row(
                    UrHoldsWrittenAsSuper::class.java,
                    WOW_JSON,
                    emptyList(),
                    listOf("card.knock, a constructor parameter of UrKnockingCard")
                ),
            ),
            // The body writes `knock`, and `Knock` reads a parameter no getter writes.
            KeptAtMain.BODY_ONLY_VALUES to listOf(
                Row(UrBehindWriteOnly::class.java, COMMAND_BODY, emptyList(), listOf("knock.pin, $KNOCK")),
                // Unwrapped in place: the walk names it under its own name, not in its owner's place (for step 4).
                Row(WoUnwrappedWriteOnly::class.java, COMMAND_BODY, emptyList(), listOf("knock.pin, $KNOCK")),
            ),
            // `Knock`'s properties are written in place, and its parameter `pin` by none.
            KeptAtMain.UNWRAPPED_OBJECTS to Writer.entries.map {
                Row(UrUnwrapped::class.java, it, emptyList(), listOf("pin, $KNOCK"))
            },
            // Below an `Iterable`, which the model cannot describe: step 4 refuses the node itself.
            KeptAtMain.UNKNOWN_ARGUMENTS to Writer.entries.flatMap {
                listOf(
                    Row(UrIterable::class.java, it, listOf("knocks.pin, $KNOCK"), emptyList()),
                    Row(UrIterableBoxes::class.java, it, listOf("knocks.value.pin, $KNOCK"), emptyList()),
                )
            },
            // What the class read beyond the declared type's own declaration reads, which the writer leaves out.
            KeptAtMain.OWN_DECLARATIONS to listOf(
                Row(UrHoldsReadAsSecret::class.java, WOW_JSON, emptyList(), listOf("held.secret, a constructor parameter of UrReadAsSecretImpl")),
            ) + STATIC_HELD.flatMap { (type, path) ->
                // `WoHeld` written as itself and read as `WoCard`: the body writes nothing of it, Wow's JSON no `number`.
                listOf(
                    Row(type, COMMAND_BODY, emptyList(), listOf("$path.holder, $CARD", "$path.number, $CARD")),
                    Row(type, WOW_JSON, emptyList(), listOf("$path.number, $CARD")),
                )
            } + Writer.entries.flatMap {
                listOf(
                    Row(UrHoldsNarrowed::class.java, it, emptyList(), listOf("held.extra, a constructor parameter of UrNarrowedSub")),
                    Row(UrBag::class.java, it, emptyList(), listOf("the entries the @JsonAnySetter of UrBag\$Builder reads")),
                    Row(UrHoldsBuiltAs::class.java, it, emptyList(), listOf("held.extra, a property of its builder UrBuiltSub\$Builder")),
                    Row(UrHoldsBagAs::class.java, it, emptyList(), listOf("held, the entries the @JsonAnySetter of UrBagSub reads")),
                    Row(UrTwiceHeldKnock::class.java, it, emptyList(), listOf("a.knock.pin, $KNOCK")),
                )
            } + listOf(
                Row(UrTwiceHeld::class.java, WOW_JSON, emptyList(), listOf("a.secret, $SECRET", "b.secret, $SECRET")),
                Row(UrStaticKnock::class.java, COMMAND_BODY, emptyList(), listOf("held.knock, $KNOCK_CARD", "held.number, $KNOCK_CARD", "held.knock.pin, $KNOCK")),
                Row(UrStaticKnock::class.java, WOW_JSON, emptyList(), listOf("held.number, $KNOCK_CARD", "held.knock.pin, $KNOCK")),
                // `UrBuiltFace` written as itself and read as `UrBuiltCard`, which its builder builds.
                Row(UrStaticBuilt::class.java, COMMAND_BODY, emptyList(), listOf("held.note, $BUILT_CARD", "held.extra, $BUILT_CARD")),
                Row(UrStaticBuilt::class.java, WOW_JSON, emptyList(), listOf("held.extra, $BUILT_CARD")),
            ),
            // A subtype only a supertype's `@JsonSubTypes` lists, which reads a write-only value.
            KeptAtMain.OWN_SUBTYPES to listOf(
                Row(UrPaid::class.java, WOW_JSON, emptyList(), listOf("card<UrVisa>.cvv, a constructor parameter of UrVisa")),
            ),
        )

        /**
         * Rows that pass now where `main` refused, which no mechanism keeps and step 4 refuses: Jackson fails every read
         * of each at runtime, for another reason than the one `main` gave (the value read and never written). Each with
         * what the model says, which step 4 refuses: a growing type's `Unknown`, or a reader Jackson refuses to build.
         */
        private val STEP_4_REFUSED: List<Pair<Row, String>> = listOf(
            Row(UrAbstractTargetImpl::class.java, WOW_JSON, emptyList()) to READER_REFUSED,
            Row(UrAsUnrelatedImpl::class.java, WOW_JSON, emptyList()) to READER_REFUSED,
        ) + Writer.entries.flatMap {
            listOf(Row(GtThroughCreator::class.java, it, emptyList()) to GROWS, Row(GtBuilt::class.java, it, emptyList()) to GROWS)
        }

        private const val READER_REFUSED = "a reader Jackson refuses to build"
        private const val GROWS = "a type whose arguments grow at each level"

        @JvmStatic
        fun rows(): List<Arguments> = table(NOTHING, SAME + CHANGED + ROOTS).map { Arguments.of(it) }

        /** [nothing]'s rows on both writers, [answered], and each answered fixture's other writer, which found nothing. */
        internal fun table(nothing: List<Class<*>>, answered: List<Row>): List<Row> {
            val unanswered = answered.map { it.type }.distinct().flatMap { type ->
                Writer.entries.filter { writer -> answered.none { it.type == type && it.writer == writer } }
                    .map { Row(type, it, emptyList()) }
            }
            return nothing.flatMap { type -> Writer.entries.map { Row(type, it, emptyList()) } } + answered + unanswered
        }

        /** [row]'s fixture's answer on its writer, with [kept] keeping `main`'s, without the package. */
        internal fun answer(row: Row, kept: Set<KeptAtMain>, models: WrittenModels): List<String> =
            UnwrittenReads.problems("x", row.type, row.writer, models, kept).map { it.what.replace(PACKAGE, "") }

        /**
         * Each mechanism deleted: the rows of [table] that do not take [step4]'s answer where it lists one, else their
         * own; and each of [step4]'s rows that pins nothing, its answer the row's own.
         */
        internal fun deletedDiffers(table: List<Row>, step4: Map<KeptAtMain, List<Row>>): List<String> {
            val models = WrittenModels()
            return KeptAtMain.entries.flatMap { deleted ->
                table.mapNotNull { row ->
                    val expected = step4[deleted].orEmpty().firstOrNull { it.type == row.type && it.writer == row.writer }
                        ?.now ?: row.now
                    val actual = answer(row, KeptAtMain.entries.toSet() - deleted, models)
                    if (actual == expected) null else "$deleted $row: $actual, expected $expected"
                }
            } + step4.values.flatten().mapNotNull { step ->
                val row = table.single { it.type == step.type && it.writer == step.writer }
                if (row.now == step.now) "$row pins nothing: ${step.now}" else null
            }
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
        answer(row, KeptAtMain.entries.toSet(), WrittenModels()).assert().isEqualTo(row.now)
    }

    @Test
    fun `a non-final class holding a final growing type, whose serializer Jackson cannot build, ends the walk of it`() {
        // `main` ended in a stack overflow (or ran out of heap once an overflow had left Jackson's caches half built).
        // Walked once each on a small stack, not in the table: each overflow builds thousands of levels.
        val answers = listOf(
            UrHoldsOpenMid::class.java,
            UrOpenMid::class.java,
            WoMidAndSku::class.java,
            WoTwiceMid::class.java,
        ).flatMap { type ->
            Writer.entries.map { writer ->
                "${type.simpleName} $writer: " + onSmallStack { UnwrittenReads.problems("x", type, writer, WrittenModels()) }
            }
        }
        answers.assert().allMatch { it.endsWith(": []") }
    }

    @Test
    fun `an abstract type written as itself in an Optional passes as on main, whichever serializer Jackson built first`() {
        // Jackson keeps one serializer of `Optional<WoHeld>`, whose static typing follows the position it was built for
        // first (#8096, item 7), and the model follows it. Kept as `main` judged `WoHeld`, by its own declaration, the
        // answer is `main`'s in either order; deleted, the model's follows the order, for step 4.
        fun answers(kept: Set<KeptAtMain>, vararg types: Class<*>): List<String> {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
            val models = WrittenModels()
            return types.flatMap { type ->
                Writer.entries.flatMap { writer ->
                    UnwrittenReads.problems("x", type, writer, models, kept)
                        .map { "${type.simpleName} $writer ${it.what.replace(PACKAGE, "")}" }
                }
            }
        }
        val all = KeptAtMain.entries.toSet()
        val model = all - KeptAtMain.OWN_DECLARATIONS
        answers(
            all,
            WoStaticClassMaybe::class.java,
            WoBothMaybe::class.java,
            WoStaticMaybe::class.java,
        ).assert().isEmpty()
        answers(
            all,
            WoBothMaybe::class.java,
            WoStaticMaybe::class.java,
            WoStaticClassMaybe::class.java,
        ).assert().isEmpty()
        // Written as itself first: every `Optional<WoHeld>` after it is written so, `plain` included.
        answers(model, WoStaticClassMaybe::class.java, WoBothMaybe::class.java).assert().containsExactly(
            "WoStaticClassMaybe COMMAND_BODY held.holder, $CARD",
            "WoStaticClassMaybe COMMAND_BODY held.number, $CARD",
            "WoStaticClassMaybe WOW_JSON held.number, $CARD",
            "WoBothMaybe COMMAND_BODY plain.holder, $CARD",
            "WoBothMaybe COMMAND_BODY plain.number, $CARD",
            "WoBothMaybe WOW_JSON plain.number, $CARD",
        )
        // Written as its runtime class first: only the property's own `typing` writes it as itself.
        answers(model, WoBothMaybe::class.java, WoStaticClassMaybe::class.java).assert().containsExactly(
            "WoBothMaybe COMMAND_BODY static.holder, $CARD",
            "WoBothMaybe COMMAND_BODY static.number, $CARD",
            "WoBothMaybe WOW_JSON static.number, $CARD",
        )
    }

    @Test
    fun `a write-only value whose reader Jackson cannot build passes on an event, as a value read whole`() {
        // `main` refused `deep`. Its reader overflows and reads no property; step 4 tells that apart from a value read
        // whole. Not in the table: on a command, the body's own mapper overflows in `CommandBodyJson`, as on `main`.
        UnwrittenReads.problems("x", UrHoldsDeepWriteOnly::class.java, WOW_JSON, WrittenModels()).assert().isEmpty()
    }

    @Test
    fun `each row that passes until step 4 refuses it fails every read at runtime, and the model says why`() {
        val table = rows().map { it.get()[0] as Row }
        val differ = STEP_4_REFUSED.mapNotNull { (row, why) ->
            val listed = table.single { it.type == row.type && it.writer == row.writer }
            val mapper = if (row.writer == COMMAND_BODY) body else StateJson.mapper
            val said = onSmallStack {
                val model = WrittenModel.of(row.type, mapper, row.writer.reader)
                when (val root = model.root) {
                    is WrittenNode.Unknown -> root.reason
                    else -> READER_REFUSED.takeIf { model.objectOf(root)?.readsProperties == false }
                }
            }
            val read = onSmallStack { runCatching { row.writer.reader.readValue("{}", row.type) }.exceptionOrNull() }
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
            body.clearCaches()
            val failed = read is DatabindException || read is StackOverflowError
            "$row: model says $said, a read throws $read".takeUnless {
                listed.main.isNotEmpty() && listed.now.isEmpty() && said == why && failed
            }
        }
        differ.assert().isEmpty()
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        deletedDiffers(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
    }

    @Test
    fun `the model on the body a node writes writes of each class what CommandBodyJson says it writes`() {
        val types = NOTHING + (SAME + CHANGED).map { it.type }
        val held = types.distinct().flatMap { WrittenModel.of(it, body, WowJson.mapper).objects }
            .filterNot { held -> WrittenShapes.UNWALKED_PACKAGES.any { held.type.rawClass.name.startsWith(it) } }
            .distinctBy { it.type.rawClass }
        val classes = held.map { it.type.rawClass }
        val differ = held.mapNotNull { first ->
            val type = first.type.rawClass
            // An abstract type written as itself has no object of its own where nothing holds it: the one held is it.
            val own = WrittenModel.of(type, body, WowJson.mapper).objects.firstOrNull { it.type.rawClass == type } ?: first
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
