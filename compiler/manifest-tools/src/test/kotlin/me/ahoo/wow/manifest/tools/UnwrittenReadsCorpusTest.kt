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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * [UnwrittenReads] on the comparison corpus (`UnwrittenReadsCorpusFixtures.kt`) answers as `main` did, or as listed
 * where it changed, in [UnwrittenReadsModelTest]'s terms: how a value is read (a constructor's parameter, a setter, a
 * field, a builder's property, an any-setter) against where the class that reads it comes from (a class read `as`
 * another, a subtype listed on the class, a subtype listed on the property, an unwrapped member), and a write-only mark
 * the declared type declares and a class below overrides.
 */
class UnwrittenReadsCorpusTest {
    companion object {
        /** The holders on which `main` found nothing on either writer, nor does the model. */
        private val NOTHING: List<Class<*>> = listOf(
            // An unwrapped value's object, walked for its values only, as on `main`: a row of step 4's.
            UcHoldsUnwrappedSetter::class.java,
            UcHoldsUnwrappedField::class.java,
            UcHoldsUnwrappedBuilt::class.java,
            // An unwrapped value's `@JsonAnySetter`: Jackson hands it what its owner does not read, and neither check
            // holds it (for step 4).
            UcHoldsUnwrappedBag::class.java,
            // An unwrapped value's write-only member, which the model holds no name in place for (`WriteOnlyMarks`).
            UcHoldsUnwrappedMarked::class.java,
            // A write-only value unwrapped in an unwrapped value's place (`WoUnwrappedWriteOnly`): Wow's JSON writes
            // none of it, so an event fails every read (`Knock`'s `note`), and the walk of a command's body-only values
            // goes below the owner's own properties only, not below it (for step 4).
            UcHoldsUnwrappedWriteOnly::class.java,
            // A platform class is walked at its holder's path and not held itself: `Random` reads a `seed` its writer
            // writes none of.
            UcHoldsRandom::class.java,
            // So is a Jackson class: `TokenStreamLocation`'s instantiator reads a `sourceRef` no member holds.
            UcHoldsLocation::class.java,
        )

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
                // What the class read as reads beyond the declared type's own declaration: held to the declared type.
                Row(
                    UcHoldsAs::class.java,
                    it,
                    listOf("held.code, a field of UcAsBase", "held.pin, a setter of UcAsBase")
                ),
                Row(UcHoldsListed::class.java, it, listed("UcListed")),
                Row(UcHoldsPropListed::class.java, it, listed("UcProp")),
                Row(
                    UcHoldsUntypedListed::class.java,
                    it,
                    listOf("held<UcUntypedLeaf>.pin, a constructor parameter of UcUntypedLeaf")
                ),
            )
        }

        private val CHANGED: List<Row> = listOf(
            // The declared type's own write-only setter, which the override inherits: named at the subtypes only.
            Row(
                UcMarked::class.java,
                WOW_JSON,
                listOf("pin, a setter of UcMarked", "<UcMarkedLeaf>.pin, a setter of UcMarkedLeaf"),
                listOf("<UcMarkedLeaf>.pin, a setter of UcMarkedLeaf"),
            ),
            Row(
                UcHoldsMarked::class.java,
                WOW_JSON,
                listOf("held.pin, a setter of UcMarked", "held<UcMarkedLeaf>.pin, a setter of UcMarkedLeaf"),
                listOf("held<UcMarkedLeaf>.pin, a setter of UcMarkedLeaf"),
            ),
            Row(
                UcHoldsPropMarked::class.java,
                WOW_JSON,
                listOf(
                    "held.pin, a setter of UcPropMarked",
                    "held<UcPropMarkedLeaf>.pin, a setter of UcPropMarkedLeaf",
                    "held<UcPropMarkedPlain>.pin, a setter of UcPropMarked",
                ),
                listOf("held<UcPropMarkedPlain>.pin, a setter of UcPropMarked", "held<UcPropMarkedLeaf>.pin, a setter of UcPropMarkedLeaf"),
            ),
            Row(
                UcPropMarked::class.java,
                WOW_JSON,
                listOf("pin, a setter of UcPropMarked", "<UcPropMarkedPlain>.pin, a setter of UcPropMarked"),
                listOf("<UcPropMarkedPlain>.pin, a setter of UcPropMarked"),
            ),
            // The declared type's write-only getter, overridden by the class read as: named by the member that reads.
            Row(
                UcMarkedGetter::class.java,
                WOW_JSON,
                listOf("pin, a field of UcMarkedGetter"),
                listOf("pin, a constructor parameter of UcMarkedCreated"),
            ),
            Row(
                UcMarkedBuiltBase::class.java,
                WOW_JSON,
                listOf("pin, a field of UcMarkedBuiltBase"),
                listOf("pin, a property of its builder UcMarkedBuilt\$Builder"),
            ),
            Row(
                UcHoldsMarkedGetter::class.java,
                WOW_JSON,
                listOf("held.pin, a field of UcMarkedGetter"),
                listOf("held.pin, a constructor parameter of UcMarkedCreated"),
            ),
            Row(
                UcHoldsMarkedBuilt::class.java,
                WOW_JSON,
                listOf("held.pin, a field of UcMarkedBuiltBase"),
                listOf("held.pin, a property of its builder UcMarkedBuilt\$Builder"),
            ),
            // A write-only field the class below hides with its own: Wow's JSON writes the subtype's `pin` and reads it
            // back, which `main` refused; the class read as is named by its own setter.
            Row(UcFieldMarked::class.java, WOW_JSON, listOf("pin, a setter of UcFieldMarked"), emptyList()),
            Row(UcHoldsFieldMarked::class.java, WOW_JSON, listOf("held.pin, a setter of UcFieldMarked"), emptyList()),
            Row(UcFieldMarkedAs::class.java, WOW_JSON, listOf("pin, a setter of UcFieldMarkedAs"), listOf("pin, a setter of UcFieldMarkedAsSub")),
            Row(
                UcHoldsFieldMarkedAs::class.java,
                WOW_JSON,
                listOf("held.pin, a setter of UcFieldMarkedAs"),
                listOf("held.pin, a setter of UcFieldMarkedAsSub"),
            ),
            // A creator property no member holds (the class's own value instantiator): named by the class of the member
            // that reads it, which there is none of, where `main` named the class read.
            Row(
                UcJavaInstantiated::class.java,
                COMMAND_BODY,
                listOf("extra, a constructor parameter of UcJavaInstantiated"),
                listOf("extra, a constructor parameter of null"),
            ),
            Row(
                UcJavaInstantiated::class.java,
                WOW_JSON,
                listOf("extra, a constructor parameter of UcJavaInstantiated", "secret, a constructor parameter of UcJavaInstantiated"),
                listOf("extra, a constructor parameter of null", "secret, a constructor parameter of null"),
            ),
        ) + Writer.entries.map {
            // A subtype listed on the property that lists its own: the model flattens the middle into the leaves.
            Row(
                UcHoldsDeepListed::class.java,
                it,
                listOf("held<UcDeepMid><UcDeepLeaf>.pin, a constructor parameter of UcDeepLeaf"),
                listOf("held<UcDeepLeaf>.pin, a constructor parameter of UcDeepLeaf"),
            )
        }

        /** Step 4's rows: where a mechanism keeps `main`'s answer, the model's answer there. */
        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            KeptAtMain.OWN_DECLARATIONS to Writer.entries.map {
                Row(
                    UcHoldsAs::class.java,
                    it,
                    emptyList(),
                    listOf(
                        "held.code, a field of UcAsBase",
                        "held.mark, a field of UcAsSub",
                        "held.pin, a setter of UcAsBase",
                        "held.tag, a setter of UcAsSub",
                    ),
                )
            },
            KeptAtMain.UNWRAPPED_OBJECTS to Writer.entries.flatMap {
                listOf(
                    Row(UcHoldsUnwrappedSetter::class.java, it, emptyList(), listOf("pin, a setter of UcUnwrappedSetter")),
                    Row(UcHoldsUnwrappedField::class.java, it, emptyList(), listOf("code, a field of UcUnwrappedField")),
                    Row(
                        UcHoldsUnwrappedBuilt::class.java,
                        it,
                        emptyList(),
                        listOf("pin, a property of its builder UcUnwrappedBuilt\$Builder"),
                    ),
                )
            },
        )

        /** What each kind of reader of [prefix]'s subtypes reads and no getter writes, under its subtype's name. */
        private fun listed(prefix: String): List<String> = listOf(
            "held<${prefix}ByCreator>.pin, a constructor parameter of ${prefix}ByCreator",
            "held<${prefix}BySetter>.pin, a setter of ${prefix}BySetter",
            "held<${prefix}ByField>.code, a field of ${prefix}ByField",
            "held<${prefix}ByBuilder>.pin, a property of its builder ${prefix}ByBuilder\$Builder",
            "held<${prefix}ByAnySetter>, the entries the @JsonAnySetter of ${prefix}ByAnySetter reads",
        )

        @JvmStatic
        fun rows(): List<Arguments> = UnwrittenReadsModelTest.table(NOTHING, SAME + CHANGED).map { Arguments.of(it) }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    internal fun `each holder's answer is main's, or the one listed where it changed`(row: Row) {
        UnwrittenReadsModelTest.answer(row, KeptAtMain.entries.toSet(), WrittenModels()).assert().isEqualTo(row.now)
    }

    @Test
    fun `each mechanism that keeps main's answer, deleted, changes its own rows to the model's answer and no other`() {
        UnwrittenReadsModelTest.deletedDiffers(rows().map { it.get()[0] as Row }, STEP_4).assert().isEmpty()
    }
}
