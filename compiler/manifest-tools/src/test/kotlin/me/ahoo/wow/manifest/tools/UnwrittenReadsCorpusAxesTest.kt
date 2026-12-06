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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.KNOCK
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.DatabindException

/**
 * [UnwrittenReads] on the comparison corpus's axes that [UnwrittenReadsCorpusTest]'s do not cross
 * (`UnwrittenReadsCorpusAxesFixtures.kt`, `UnwrittenReadsCorpusReadAsFixtures.kt`,
 * `UnwrittenReadsCorpusDeclaredFixtures.kt`) answers as `main` did, or as listed where it changed, in
 * [UnwrittenReadsModelTest]'s terms: a class-level ignoral or inclusion on a built class against on its builder, for
 * reading and for writing only; a rename on each way a value is read, and below a value read `as` another class, with a
 * creator property no member reads there; a builder's property the built class does not declare; a built class's
 * `@JsonAnySetter` against its builder's; the walk below a value read `as` another class, by how that class holds the
 * declared type's getter, and by where an unwrapped value there is declared; what that class writes, and whether it is
 * read whole, against the declared type; the class an any-setter is named by; the declared type's own object, found by
 * its type's arguments.
 */
class UnwrittenReadsCorpusAxesTest {
    companion object {
        private const val PLAIN = "a constructor parameter of UnwrittenReadsTest\$Plain"

        /** The fixtures on which `main` found nothing on either writer, nor does the model. */
        private val NOTHING: List<Class<*>> = listOf(
            // The built class's own ignoral of what its builder reads, which `main` subtracted (`STEP_4`).
            UcIgnoredOnBuilt::class.java,
            // The class an abstract type is read as writes less than the type (`STEP_4`), and a concrete type's: written
            // as its declared type, which writes it, though Jackson writes each value as its own class, and neither
            // check sees that.
            UcHoldsPassHeld::class.java,
            UcPassHeld::class.java,
            UcHoldsPassOpen::class.java,
            // The declared type is read whole, by a delegating creator, and the class read as is not (`STEP_4`).
            UcHoldsWholeHeld::class.java,
            UcWholeHeld::class.java,
            UcHoldsWholeOpen::class.java,
            // The declared type's own converter, which the class read as inherits: the model reads its object whole,
            // though Jackson reads the class read as property by property there, and loses `pin`, which neither sees.
            UcHoldsConvertedHeld::class.java,
            UcHoldsConvertedOpen::class.java,
            // The class read as narrows the declared type's getter to a `Knock`: the type writes an `Any` (`STEP_4`).
            // Or its type argument: the type writes a box of an `Any` (`STEP_4`).
            UcHoldsKnockNarrow::class.java,
            UcHoldsBoxNarrow::class.java,
            // The declared type unwraps the getter's value itself: what it writes of it are properties of its own, in
            // place, and no value of the getter's name is walked (`STEP_4` of `UNWRAPPED_OBJECTS`).
            UcHoldsKnockFlat::class.java,
            // The declared type writes `Knock`s as an `@JsonAnyGetter`'s entries: neither walk goes below them.
            UcHoldsKnockExtras::class.java,
            // The class read as's own write-only `Knock`, which the declared type's body writes none of: not walked
            // where `BODY_ONLY_VALUES` is deleted either (`STEP_4` of `OWN_DECLARATIONS` only).
            UcHoldsSoloHeld::class.java,
            // The declared type is read whole, read `as` a class of its own by its property only (`STEP_4`).
            UcHoldsWholeAt::class.java,
            // The declared type is written as a value of its own, which the class read as turns off: the type's writer
            // cannot say what it writes, so nothing is held to it (`STEP_4`).
            UcHoldsValued::class.java,
            // An abstract declared type with no `@JsonAnySetter`, whose class read as has one (`STEP_4`).
            UcHoldsBagPlain::class.java,
            // The class read as unwraps a value of its own, which the declared type does not write (`STEP_4`).
            UcHoldsExtraFace::class.java,
            // The class read as's override lists a subtype the declared type's getter does not (`STEP_4`).
            UcHoldsPurseOwnListed::class.java,
        )

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
                // The built class's own ignoral for writing only (`allowSetters`): it excuses no read.
                Row(
                    UcSettersOnBuilt::class.java,
                    it,
                    listOf("code, a property of its builder UcSettersOnBuilt\$Builder")
                ),
                // The built class's own inclusion, which Jackson's builder deserializer does not read either.
                Row(
                    UcIncludedOnBuilt::class.java,
                    it,
                    listOf("code, a property of its builder UcIncludedOnBuilt\$Builder")
                ),
                // A value no getter writes, renamed by `@JsonProperty` and by the class's `@JsonNaming`, on each way it
                // is read.
                Row(UcRenamedParam::class.java, it, listOf("code, a constructor parameter of UcRenamedParam")),
                Row(UcRenamedSetter::class.java, it, listOf("code, a setter of UcRenamedSetter")),
                Row(UcRenamedField::class.java, it, listOf("code, a field of UcRenamedField")),
                Row(UcRenamedBuilt::class.java, it, listOf("code, a property of its builder UcRenamedBuilt\$Builder")),
                Row(UcSnakeParam::class.java, it, listOf("secret_code, a constructor parameter of UcSnakeParam")),
                Row(UcSnakeSetter::class.java, it, listOf("secret_code, a setter of UcSnakeSetter")),
                Row(UcSnakeField::class.java, it, listOf("secret_code, a field of UcSnakeField")),
                Row(
                    UcSnakeBuilt::class.java,
                    it,
                    listOf("secret_code, a property of its builder UcSnakeBuilt\$Builder")
                ),
                // A builder's property the built class does not declare: read by the builder's description alone.
                Row(UcBuilderOnly::class.java, it, listOf("code, a property of its builder UcBuilderOnly\$Builder")),
                // The walk below a value read `as` another class follows the declared type's getters, however the class
                // read as holds them: overriding, inheriting, or built by a builder.
                Row(UcHoldsKnockFace::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockAbstract::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcKnockAbstract::class.java, it, listOf("knock.pin, $KNOCK")),
                Row(UcHoldsKnockBase::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockBuilt::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockBuiltFace::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockOpen::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // The class read as overrides the getter write-only, or ignores it: the type's value walked as before.
                Row(UcHoldsKnockHidden::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockIgnored::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // The class read as unwraps the getter's value, which the type writes as an object: walked as an object,
                // a bean below it too.
                Row(UcHoldsKnockUnwrapped::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsWrapUnwrapped::class.java, it, listOf("held.wrap.knock.pin, $KNOCK")),
                // The declared type unwraps the getter's value: its properties walked in place, however the class read
                // as writes it (as an object, not at all, unwrapped too).
                Row(UcHoldsWrapOff::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsWrapIgnored::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsWrapFlat::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // A generic interface written as its own class, read as its class over the same argument.
                Row(UcHoldsBox::class.java, it, listOf("held.value.pin, $KNOCK")),
                // The class read as ignores two getters of one class over two arguments: each walked in its own type's
                // model, its argument bound, the second as well as the first (`STEP_4`).
                Row(
                    UcHoldsBoxesIgnored::class.java,
                    it,
                    listOf("held.first.value.pin, $KNOCK", "held.second.value.pin, $PLAIN")
                ),
                // The declared type's getter lists a subtype its type does not: walked beside the getter's type, whether
                // the class read as inherits the listing or ignores the getter.
                Row(UcHoldsPurseListed::class.java, it, listOf("held.purse<UrNote>.knock.pin, $KNOCK")),
                Row(UcHoldsPurseIgnored::class.java, it, listOf("held.purse<UrNote>.knock.pin, $KNOCK")),
                // The same listing on a list's elements and on a map's values.
                Row(
                    UcHoldsPouches::class.java,
                    it,
                    listOf(
                        "held.list[]<UcPouchKnock>.knock.pin, $KNOCK",
                        "held.map{}<UcPouchPlain>.plain.pin, $PLAIN",
                    )
                ),
                // And on an array's elements.
                Row(UcHoldsPouchArray::class.java, it, listOf("held.array[]<UcPouchKnock>.knock.pin, $KNOCK")),
                // The class read as writes the getter by a converter, by a serializer of its own, or under another name:
                // the declared type's value walked as the type writes it (`STEP_4`).
                Row(UcHoldsKnockConverted::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockStringed::class.java, it, listOf("held.knock.pin, $KNOCK")),
                Row(UcHoldsKnockRenamed::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // A generic interface held over two arguments, read `as` one class of none: walked over each argument,
                // the second's object the first's (`STEP_4`).
                Row(
                    UcHoldsLooseBoxes::class.java,
                    it,
                    listOf("first.value.pin, $KNOCK", "second.value.pin, $PLAIN")
                ),
                // A generic interface whose getter writes it over another argument, below where another declared type
                // writes it: walked over each argument once, the second where the first writes it.
                Row(
                    UcHoldsLinkOuter::class.java,
                    it,
                    listOf("held.link.next.value.pin, $PLAIN", "held.link.value.pin, $KNOCK")
                ),
                // A `@JsonAnySetter` named by the declared type, whose own it is: not by the builder's beside it, nor by
                // the class read as, which inherits it.
                Row(UcBuiltBothBags::class.java, it, listOf("the entries the @JsonAnySetter of UcBuiltBothBags reads")),
                Row(UcHoldsBagOpen::class.java, it, listOf("held, the entries the @JsonAnySetter of UcBagOpen reads")),
                Row(UcHoldsBagHeld::class.java, it, listOf("held, the entries the @JsonAnySetter of UcBagHeld reads")),
                Row(UcBagHeld::class.java, it, listOf("the entries the @JsonAnySetter of UcBagHeld reads")),
                // The class read as has an `@JsonAnyGetter`, the declared type none: held to what the type writes.
                Row(UcHoldsGetterAny::class.java, it, listOf("held.pin, a setter of UcGetterAnyHeld")),
                Row(UcGetterAnyHeld::class.java, it, listOf("pin, a setter of UcGetterAnyHeld")),
                Row(UcHoldsGetterAnyOpen::class.java, it, listOf("held.pin, a setter of UcGetterAnyOpen")),
                // The class read as is read whole, the declared type property by property: held as the type is read.
                Row(UcHoldsPartsHeld::class.java, it, listOf("held.pin, a setter of UcPartsHeld")),
                Row(UcPartsHeld::class.java, it, listOf("pin, a setter of UcPartsHeld")),
                Row(UcHoldsPartsOpen::class.java, it, listOf("held.pin, a setter of UcPartsOpen")),
                // The declared type has a delegating creator beside a creator of properties: read property by property.
                Row(UcHoldsTwoCreators::class.java, it, listOf("held.pin, a setter of UcTwoCreators")),
                // A generic interface written as itself, whose class read as holds it over another argument: held to its
                // own object, found by its type and its arguments.
                Row(UcHoldsStaticBox::class.java, it, listOf("held.value.pin, $KNOCK")),
                // A creator property no member reads, of the class read as's own instantiator: named by the declared
                // type, as an any-setter's entries are (`STEP_4`).
                Row(
                    UcHoldsJavaInstantiated::class.java,
                    it,
                    listOf("held.extra, a constructor parameter of UcJavaInstantiatedHeld")
                ),
            )
        } + listOf(
            // The built class's write-only getter of the name its builder reads: the body writes it, Wow's JSON does not.
            Row(
                UcRenamedOnBuilt::class.java,
                Writer.WOW_JSON,
                listOf("code, a property of its builder UcRenamedOnBuilt\$Builder")
            ),
        )

        private val CHANGED: List<Row> = Writer.entries.flatMap {
            listOf(
                // The declared type's getter lists a class that is no subtype of its type, which `main`'s walk could not
                // narrow the type to: left out, and the subtype listed beside it walked. In a build the walk of
                // `NestedUnwrapping` runs first and refuses it the same way.
                Row(
                    UcHoldsStrayListed::class.java,
                    it,
                    listOf("THROWS IllegalArgumentException"),
                    listOf("held.purse<UrNote>.knock.pin, $KNOCK"),
                ),
                // The declared type unwraps a value whose serializer Jackson refuses to build (two getters under one
                // name), which ended `main`'s walk: Jackson fails every write of it, and nothing is held to what the type
                // writes. In a build the walk of `NestedUnwrapping` runs first and refuses it the same way.
                Row(UcHoldsFlatConflict::class.java, it, listOf("THROWS DatabindException"), emptyList()),
                // The declared type writes a type whose arguments grow at each level twice, beside itself, over two
                // arguments: `main`'s walk overflowed its stack, as on `UnwrittenReadsModelTest`'s growing types; the walk
                // goes into a type of that class that names a class it did not (`List`) and stops at a deeper one, on the
                // way down only, and goes into it again beside.
                Row(
                    UcHoldsGrowPair::class.java,
                    it,
                    listOf("THROWS StackOverflowError"),
                    listOf("held.first.next.value[].pin, $KNOCK", "held.second.next.value[].pin, $PLAIN"),
                ),
                // The builder's own ignoral, which Jackson's builder deserializer reads: `main` refused a value Jackson
                // never reads (a false refusal removed).
                Row(
                    UcIgnoredOnBuilder::class.java,
                    it,
                    listOf("code, a property of its builder UcIgnoredOnBuilder\$Builder"),
                    emptyList(),
                ),
                // The builder's own inclusion: the same.
                Row(
                    UcIncludedOnBuilder::class.java,
                    it,
                    listOf("code, a property of its builder UcIncludedOnBuilder\$Builder"),
                    emptyList(),
                ),
                // A built class's own `@JsonAnySetter`, which Jackson's builder deserializer never hands an entry: the
                // same.
                Row(
                    UcBuiltOwnBag::class.java,
                    it,
                    listOf("the entries the @JsonAnySetter of UcBuiltOwnBag reads"),
                    emptyList(),
                ),
            )
        } + listOf(
            // The declared type's write-only property, overridden by the class read as: named by the member that reads.
            Row(
                UcHoldsPinHeld::class.java,
                Writer.WOW_JSON,
                listOf("held.pin, a setter of UcPinHeld"),
                listOf("held.pin, a setter of UcPinHeldImpl"),
            ),
            Row(UcPinHeld::class.java, Writer.WOW_JSON, listOf("pin, a setter of UcPinHeld"), listOf("pin, a setter of UcPinHeldImpl")),
            // The same, at the root: the class an unwrapped value is read as (its holder passes, a NOTHING row).
            Row(
                UcUnwrappedMarked::class.java,
                Writer.WOW_JSON,
                listOf("pin, a setter of UcUnwrappedMarked"),
                listOf("pin, a setter of UcUnwrappedMarkedSub"),
            ),
        ) + Writer.entries.flatMap {
            listOf(
                // The class read as reads the declared type's setter under another name: named by the name and the
                // override Jackson reads it by (a label only).
                Row(
                    UcHoldsRenamedPin::class.java,
                    it,
                    listOf("held.pin, a setter of UcRenamedPin"),
                    listOf("held.code, a setter of UcRenamedPinImpl"),
                ),
                // The same, the declared type's own ignoral naming `code`, which the class read as's own replaces.
                Row(
                    UcHoldsIgnoredPin::class.java,
                    it,
                    listOf("held.pin, a setter of UcIgnoredPin"),
                    listOf("held.code, a setter of UcIgnoredPinImpl"),
                ),
            )
        }

        /** Step 4's rows of [KeptAtMain.OWN_DECLARATIONS]: where it keeps `main`'s answer, the model's answer there. */
        private val OWN_DECLARATIONS: List<Row> =
            // The builder reads `code`, which the built class's ignoral does not reach and no writer writes.
            Writer.entries.map {
                Row(
                    UcIgnoredOnBuilt::class.java,
                    it,
                    emptyList(),
                    listOf("code, a property of its builder UcIgnoredOnBuilt\$Builder")
                )
            } + Writer.entries.flatMap {
                listOf(
                    // A concrete type's class read as reads `number`, which the type's getters do not write.
                    Row(
                        UcHoldsKnockOpen::class.java,
                        it,
                        emptyList(),
                        listOf("held.number, a constructor parameter of UcKnockOpenSub", "held.knock.pin, $KNOCK")
                    ),
                    // The class read as ignores `knock`: no `Knock` is read there. Nor a box, of either argument.
                    Row(UcHoldsKnockIgnored::class.java, it, emptyList(), emptyList()),
                    Row(UcHoldsBoxesIgnored::class.java, it, emptyList(), emptyList()),
                    // The class read as unwraps `knock`: its `Knock` is held in its place only where
                    // `UNWRAPPED_OBJECTS` is deleted.
                    Row(UcHoldsKnockUnwrapped::class.java, it, emptyList(), emptyList()),
                    // What the class read as writes in its place: a value only it unwraps, or one it unwraps where the
                    // declared type writes an object; an object where the type unwraps it; nothing where it ignores it.
                    Row(UcHoldsExtraFace::class.java, it, emptyList(), listOf("held.knock.pin, $KNOCK")),
                    Row(UcHoldsWrapUnwrapped::class.java, it, emptyList(), listOf("held.knock.pin, $KNOCK")),
                    Row(UcHoldsWrapOff::class.java, it, emptyList(), listOf("held.wrap.knock.pin, $KNOCK")),
                    Row(UcHoldsWrapIgnored::class.java, it, emptyList(), emptyList()),
                    // What the class read as writes of the getter: a value written whole, by a converter or a serializer
                    // of its own; under its own name; with its own listing; nothing, where it ignores the getter. And
                    // the generic interface over each argument, in the model's order.
                    Row(UcHoldsKnockConverted::class.java, it, emptyList(), emptyList()),
                    Row(UcHoldsKnockStringed::class.java, it, emptyList(), emptyList()),
                    Row(UcHoldsKnockRenamed::class.java, it, emptyList(), listOf("held.code.pin, $KNOCK")),
                    Row(
                        UcHoldsPurseOwnListed::class.java,
                        it,
                        emptyList(),
                        listOf("held.purse<UrNote>.knock.pin, $KNOCK")
                    ),
                    Row(UcHoldsPurseIgnored::class.java, it, emptyList(), emptyList()),
                    Row(UcHoldsLooseBoxes::class.java, it, emptyList(), emptyList()),
                    // A creator property no member reads named by the class whose reader reads it, as an any-setter's.
                    Row(
                        UcHoldsJavaInstantiated::class.java,
                        it,
                        listOf("held.extra, a constructor parameter of UcJavaInstantiatedHeld"),
                        listOf("held.extra, a constructor parameter of UcJavaInstantiatedHeld\$Impl")
                    ),
                    Row(
                        UcHoldsLinkOuter::class.java,
                        it,
                        emptyList(),
                        listOf("held.link.value.pin, $KNOCK", "held.link.next.value.pin, $PLAIN")
                    ),
                    // The class read as writes no `next`, which only the declared type's growing type writes.
                    Row(
                        UcHoldsGrowPair::class.java,
                        it,
                        emptyList(),
                        listOf("held.first.value.pin, $KNOCK", "held.second.value.pin, $PLAIN")
                    ),
                    // The class read as narrows the getter, or its type argument: the `Knock` it writes and reads.
                    Row(UcHoldsKnockNarrow::class.java, it, emptyList(), listOf("held.knock.pin, $KNOCK")),
                    Row(UcHoldsBoxNarrow::class.java, it, emptyList(), listOf("held.box.value.pin, $KNOCK")),
                    // What the class read as writes, an `@JsonAnyGetter`'s entries beside its properties: nothing to say.
                    Row(UcHoldsGetterAny::class.java, it, emptyList(), emptyList()),
                    Row(UcGetterAnyHeld::class.java, it, emptyList(), emptyList()),
                    // The class read as reads `pin` property by property, and nothing writes it.
                    Row(UcHoldsWholeHeld::class.java, it, emptyList(), listOf("held.pin, a setter of UcWholeHeld")),
                    Row(UcWholeHeld::class.java, it, emptyList(), listOf("pin, a setter of UcWholeHeld")),
                    Row(UcHoldsWholeOpen::class.java, it, emptyList(), listOf("held.pin, a setter of UcWholeOpen")),
                    Row(UcHoldsWholeAt::class.java, it, emptyList(), listOf("held.pin, a setter of UcWholeAt")),
                    // The class read as writes its properties, and reads `pin`, which none of them is.
                    Row(UcHoldsValued::class.java, it, emptyList(), listOf("held.pin, a setter of UcValued")),
                    // The class read as is read whole.
                    Row(UcHoldsPartsHeld::class.java, it, emptyList(), emptyList()),
                    Row(UcPartsHeld::class.java, it, emptyList(), emptyList()),
                    Row(UcHoldsPartsOpen::class.java, it, emptyList(), emptyList()),
                    // The `@JsonAnySetter` named by the class whose reader holds it: the builder, the class read as.
                    Row(
                        UcBuiltBothBags::class.java,
                        it,
                        emptyList(),
                        listOf("the entries the @JsonAnySetter of UcBuiltBothBags\$Builder reads")
                    ),
                    Row(
                        UcHoldsBagOpen::class.java,
                        it,
                        emptyList(),
                        listOf("held, the entries the @JsonAnySetter of UcBagOpenSub reads")
                    ),
                    Row(
                        UcHoldsBagHeld::class.java,
                        it,
                        emptyList(),
                        listOf("held, the entries the @JsonAnySetter of UcBagHeldImpl reads")
                    ),
                    Row(UcBagHeld::class.java, it, emptyList(), listOf("the entries the @JsonAnySetter of UcBagHeldImpl reads")),
                    Row(
                        UcHoldsBagPlain::class.java,
                        it,
                        emptyList(),
                        listOf("held, the entries the @JsonAnySetter of UcBagPlainImpl reads")
                    ),
                )
            } + listOf(
                // The class read as writes no `password`, its override write-only.
                Row(
                    UcHoldsPassHeld::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("held.password, a constructor parameter of UcPassImpl")
                ),
                Row(
                    UcPassHeld::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("password, a constructor parameter of UcPassImpl")
                ),
                // The class read as's own `knock`, write-only, which the declared type does not declare.
                Row(
                    UcHoldsSoloHeld::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("held.knock, a constructor parameter of UcSoloImpl")
                ),
                // The class read as writes no `knock`, its override write-only, and the walk goes below no write-only
                // value of a command while `BODY_ONLY_VALUES` keeps to that.
                Row(UcHoldsKnockHidden::class.java, Writer.COMMAND_BODY, emptyList(), emptyList()),
                Row(
                    UcHoldsKnockHidden::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("held.knock, a constructor parameter of UcKnockHiddenImpl")
                ),
                // `other`, which only the class read as writes, written as its declared type: as `UrStaticKnock`.
                Row(
                    UcHoldsBox::class.java,
                    Writer.COMMAND_BODY,
                    emptyList(),
                    listOf(
                        "held.value.pin, $KNOCK",
                        "held.other.value, a constructor parameter of UcBoxCard",
                        "held.other.other, a constructor parameter of UcBoxCard",
                    )
                ),
                Row(
                    UcHoldsBox::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("held.value.pin, $KNOCK", "held.other.other, a constructor parameter of UcBoxCard")
                ),
                Row(
                    UcHoldsStaticBox::class.java,
                    Writer.COMMAND_BODY,
                    emptyList(),
                    listOf(
                        "held.value, a constructor parameter of UcBoxCard",
                        "held.other, a constructor parameter of UcBoxCard",
                        "held.value.pin, $KNOCK",
                    )
                ),
                Row(
                    UcHoldsStaticBox::class.java,
                    Writer.WOW_JSON,
                    emptyList(),
                    listOf("held.other, a constructor parameter of UcBoxCard", "held.value.pin, $KNOCK")
                ),
            )

        /** Step 4's rows of [KeptAtMain.UNWRAPPED_OBJECTS]. */
        private val UNWRAPPED_OBJECTS: List<Row> = Writer.entries.flatMap {
            listOf(
                // `pin` of the `Knock` the class read as unwraps, in its place, and where the declared type's getter
                // wrote it.
                Row(
                    UcHoldsKnockUnwrapped::class.java,
                    it,
                    emptyList(),
                    listOf("held.pin, $KNOCK", "held.knock.pin, $KNOCK")
                ),
                // `pin` of the `Knock` the declared type unwraps itself, in its place only.
                Row(UcHoldsKnockFlat::class.java, it, emptyList(), listOf("held.pin, $KNOCK")),
            )
        }

        /** Step 4's rows: where a mechanism keeps `main`'s answer, the model's answer there. */
        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            KeptAtMain.OWN_DECLARATIONS to OWN_DECLARATIONS,
            KeptAtMain.UNWRAPPED_OBJECTS to UNWRAPPED_OBJECTS,
        )

        @JvmStatic
        fun rows(): List<Arguments> = UnwrittenReadsModelTest.table(NOTHING, SAME + CHANGED).map { Arguments.of(it) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    internal fun `each fixture's answer is main's, or the one listed where it changed`(row: Row) {
        UnwrittenReadsModelTest.answer(row, KeptAtMain.entries.toSet(), WrittenModels()).assert().isEqualTo(row.now)
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        UnwrittenReadsModelTest.deletedDiffers(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
    }

    @Test
    fun `with BODY_ONLY_VALUES deleted beside OWN_DECLARATIONS, a command walks the class read as's own write-only value`() {
        // Step 4's walk: the body writes `knock`, which only the class read as declares (not walked while
        // `OWN_DECLARATIONS` keeps to the declared type), and `Knock` reads a `pin` no getter writes.
        val kept = KeptAtMain.entries.toSet() - KeptAtMain.BODY_ONLY_VALUES - KeptAtMain.OWN_DECLARATIONS
        val row = Row(UcHoldsSoloHeld::class.java, Writer.COMMAND_BODY, emptyList())
        UnwrittenReadsModelTest.answer(row, kept, WrittenModels()).assert().isEqualTo(listOf("held.knock.pin, $KNOCK"))
    }

    @Test
    fun `each refusal main gave and the model removes is of a value Jackson never reads`() {
        // The builder's own ignoral: `code` never reaches it, and the note it builds counts none of it.
        StateJson.mapper.readValue("""{"note":"n","code":"abc"}""", UcIgnoredOnBuilder::class.java).note
            .assert().isEqualTo("n0")
        // The builder's own inclusion: the same.
        StateJson.mapper.readValue("""{"note":"n","code":"abc"}""", UcIncludedOnBuilder::class.java).note
            .assert().isEqualTo("n0")
        // The built class's own any-setter: the builder reads `note` and drops `x`, which the class never sees.
        StateJson.mapper.readValue("""{"note":"n","x":1}""", UcBuiltOwnBag::class.java).restSize().assert().isEqualTo(0)
    }

    @Test
    fun `a builder's property the built class's own ignoral names is read by the builder`() {
        // Why step 4 refuses `UcIgnoredOnBuilt`: the builder reads `code`, and Wow's JSON writes none of it.
        StateJson.mapper.readValue("""{"note":"n","code":"abc"}""", UcIgnoredOnBuilt::class.java).note
            .assert().isEqualTo("n3")
        StateJson.mapper.writeValueAsString(UcIgnoredOnBuilt("n")).assert().isEqualTo("""{"note":"n"}""")
        // An ignoral for writing only (`allowSetters`) excuses no read either, as both checks say.
        StateJson.mapper.readValue("""{"note":"n","code":"abc"}""", UcSettersOnBuilt::class.java).note
            .assert().isEqualTo("n3")
        StateJson.mapper.writeValueAsString(UcSettersOnBuilt("n")).assert().isEqualTo("""{"note":"n"}""")
    }

    @Test
    fun `each label that changed below a value read as another class names what Jackson reads there`() {
        // The class read as reads `code` by its override, not `pin`, whatever the declared type's own ignoral names.
        StateJson.mapper.readValue("""{"sku":"s","held":{"code":"c","pin":"pp"}}""", UcHoldsRenamedPin::class.java)
            .held.pinLength().assert().isEqualTo(1)
        StateJson.mapper.readValue("""{"sku":"s","held":{"code":"c"}}""", UcHoldsIgnoredPin::class.java)
            .held.pinLength().assert().isEqualTo(1)
        // The class read as's own instantiator reads `extra`, and Wow's JSON writes none of it (named by that class at
        // step 4).
        val read = """{"sku":"s","held":{"sku":"a","extra":"e"}}"""
        StateJson.mapper.readValue(read, UcHoldsJavaInstantiated::class.java).held.hasExtra().assert().isTrue()
        StateJson.mapper.writeValueAsString(UcHoldsJavaInstantiated("s", UcJavaInstantiatedHeld.Impl("a", "e")))
            .assert().isEqualTo("""{"sku":"s","held":{"sku":"a"}}""")
    }

    @Test
    fun `each refusal step 4 adds below a value read as another class is of a value Wow's JSON loses`() {
        // The class read as writes no `password`, and requires it.
        val written = StateJson.mapper.writeValueAsString(UcHoldsPassHeld("s", UcPassImpl("p")))
        written.assert().isEqualTo("""{"sku":"s","held":{}}""")
        assertThrows<DatabindException> { StateJson.mapper.readValue(written, UcHoldsPassHeld::class.java) }
        // The class read as reads `pin` property by property, and nothing writes it.
        StateJson.mapper.readValue("""{"sku":"s","held":{"pin":"p"}}""", UcHoldsWholeHeld::class.java).held.pinLength()
            .assert().isEqualTo(1)
        StateJson.mapper.writeValueAsString(UcHoldsWholeHeld("s", UcWholeHeldImpl().apply { setPin("p") }))
            .assert().isEqualTo("""{"sku":"s","held":{}}""")
        // The same where only the property reads the value `as` that class.
        StateJson.mapper.readValue("""{"sku":"s","held":{"pin":"p"}}""", UcHoldsWholeAt::class.java).held.pinLength()
            .assert().isEqualTo(1)
        StateJson.mapper.writeValueAsString(UcHoldsWholeAt("s", UcWholeAtImpl().apply { setPin("p") }))
            .assert().isEqualTo("""{"sku":"s","held":{}}""")
        // The class read as writes its properties, which the declared type's own value hid, and none of them is `pin`.
        StateJson.mapper.readValue("""{"sku":"s","held":{"note":"n","pin":"p"}}""", UcHoldsValued::class.java)
            .held.pinLength().assert().isEqualTo(1)
        StateJson.mapper.writeValueAsString(UcHoldsValued("s", UcValuedImpl("n").apply { setPin("p") }))
            .assert().isEqualTo("""{"sku":"s","held":{"note":"n"}}""")
    }

    @Test
    fun `each refusal step 4 removes where the class read as is read whole is of a value Jackson never reads`() {
        // Jackson reads no object of the class read as at all: its one creator delegates.
        assertThrows<DatabindException> {
            StateJson.mapper.readValue("""{"sku":"s","held":{"pin":"p"}}""", UcHoldsPartsHeld::class.java)
        }
    }
}
