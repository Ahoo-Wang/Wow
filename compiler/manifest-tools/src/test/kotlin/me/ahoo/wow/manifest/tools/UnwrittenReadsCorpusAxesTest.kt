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
 * (`UnwrittenReadsCorpusAxesFixtures.kt`, `UnwrittenReadsCorpusReadAsFixtures.kt`) answers as `main` did, or as listed
 * where it changed, in [UnwrittenReadsModelTest]'s terms: a class-level ignoral or inclusion on a built class against
 * on its builder; a rename on each way a value is read; a builder's property the built class does not declare; a built
 * class's `@JsonAnySetter` against its builder's; the walk below a value read `as` another class, by how that class
 * holds the declared type's getter; what that class writes, and whether it is read whole, against the declared type;
 * the class an any-setter is named by; the declared type's own object, found by its type's arguments.
 */
class UnwrittenReadsCorpusAxesTest {
    companion object {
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
            UcHoldsKnockNarrow::class.java,
            // An abstract declared type with no `@JsonAnySetter`, whose class read as has one (`STEP_4`).
            UcHoldsBagPlain::class.java,
        )

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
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
                // The class read as unwraps the getter's value, which the type writes as an object: walked as an object.
                Row(UcHoldsKnockUnwrapped::class.java, it, listOf("held.knock.pin, $KNOCK")),
                // A generic interface written as its own class, read as its class over the same argument.
                Row(UcHoldsBox::class.java, it, listOf("held.value.pin, $KNOCK")),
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
                // A generic interface written as itself, whose class read as holds it over another argument: held to its
                // own object, found by its type and its arguments.
                Row(UcHoldsStaticBox::class.java, it, listOf("held.value.pin, $KNOCK")),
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
        )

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
                    // The class read as ignores `knock`: no `Knock` is read there.
                    Row(UcHoldsKnockIgnored::class.java, it, emptyList(), emptyList()),
                    // The class read as unwraps `knock`: its `Knock` is held in its place only where
                    // `UNWRAPPED_OBJECTS` is deleted.
                    Row(UcHoldsKnockUnwrapped::class.java, it, emptyList(), emptyList()),
                    // The class read as narrows the getter: the `Knock` it writes and reads.
                    Row(UcHoldsKnockNarrow::class.java, it, emptyList(), listOf("held.knock.pin, $KNOCK")),
                    // What the class read as writes, an `@JsonAnyGetter`'s entries beside its properties: nothing to say.
                    Row(UcHoldsGetterAny::class.java, it, emptyList(), emptyList()),
                    Row(UcGetterAnyHeld::class.java, it, emptyList(), emptyList()),
                    // The class read as reads `pin` property by property, and nothing writes it.
                    Row(UcHoldsWholeHeld::class.java, it, emptyList(), listOf("held.pin, a setter of UcWholeHeld")),
                    Row(UcWholeHeld::class.java, it, emptyList(), listOf("pin, a setter of UcWholeHeld")),
                    Row(UcHoldsWholeOpen::class.java, it, emptyList(), listOf("held.pin, a setter of UcWholeOpen")),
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
        private val UNWRAPPED_OBJECTS: List<Row> = Writer.entries.map {
            // `pin` of the `Knock` the class read as unwraps, in its place, and where the declared type's getter wrote it.
            Row(
                UcHoldsKnockUnwrapped::class.java,
                it,
                emptyList(),
                listOf("held.pin, $KNOCK", "held.knock.pin, $KNOCK")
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
    }

    @Test
    fun `each refusal step 4 removes where the class read as is read whole is of a value Jackson never reads`() {
        // Jackson reads no object of the class read as at all: its one creator delegates.
        assertThrows<DatabindException> {
            StateJson.mapper.readValue("""{"sku":"s","held":{"pin":"p"}}""", UcHoldsPartsHeld::class.java)
        }
    }
}
