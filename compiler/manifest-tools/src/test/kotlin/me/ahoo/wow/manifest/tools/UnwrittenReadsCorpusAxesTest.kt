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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Row
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

/**
 * [UnwrittenReads] on the comparison corpus's axes that [UnwrittenReadsCorpusTest]'s do not cross
 * (`UnwrittenReadsCorpusAxesFixtures.kt`) answers as `main` did, or as listed where it changed, in
 * [UnwrittenReadsModelTest]'s terms: a class-level ignoral on a built class against on its builder, a rename of a
 * builder's property, a builder's property the built class does not declare.
 */
class UnwrittenReadsCorpusAxesTest {
    companion object {
        /** The fixtures on which `main` found nothing on either writer, nor does the model. */
        private val NOTHING: List<Class<*>> = listOf(
            // The built class's own ignoral of what its builder reads, which `main` subtracted (`STEP_4`).
            UcIgnoredOnBuilt::class.java,
        )

        private val SAME: List<Row> = Writer.entries.flatMap {
            listOf(
                // A builder's property renamed, by `@JsonProperty` and by the builder's `@JsonNaming`.
                Row(UcRenamedBuilt::class.java, it, listOf("code, a property of its builder UcRenamedBuilt\$Builder")),
                Row(
                    UcSnakeBuilt::class.java,
                    it,
                    listOf("secret_code, a property of its builder UcSnakeBuilt\$Builder")
                ),
                // A builder's property the built class does not declare: read by the builder's description alone.
                Row(UcBuilderOnly::class.java, it, listOf("code, a property of its builder UcBuilderOnly\$Builder")),
            )
        }

        private val CHANGED: List<Row> = Writer.entries.map {
            // The builder's own ignoral, which Jackson's builder deserializer reads: `main` refused a value Jackson
            // never reads (a false refusal removed).
            Row(
                UcIgnoredOnBuilder::class.java,
                it,
                listOf("code, a property of its builder UcIgnoredOnBuilder\$Builder"),
                emptyList(),
            )
        }

        /** Step 4's rows: where a mechanism keeps `main`'s answer, the model's answer there. */
        private val STEP_4: Map<KeptAtMain, List<Row>> = mapOf(
            // The builder reads `code`, which the built class's ignoral does not reach and no writer writes.
            KeptAtMain.OWN_DECLARATIONS to Writer.entries.map {
                Row(
                    UcIgnoredOnBuilt::class.java,
                    it,
                    emptyList(),
                    listOf("code, a property of its builder UcIgnoredOnBuilt\$Builder")
                )
            },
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
    }

    @Test
    fun `a builder's property the built class's own ignoral names is read by the builder`() {
        // Why step 4 refuses `UcIgnoredOnBuilt`: the builder reads `code`, and Wow's JSON writes none of it.
        StateJson.mapper.readValue("""{"note":"n","code":"abc"}""", UcIgnoredOnBuilt::class.java).note
            .assert().isEqualTo("n3")
        StateJson.mapper.writeValueAsString(UcIgnoredOnBuilt("n")).assert().isEqualTo("""{"note":"n"}""")
    }
}
