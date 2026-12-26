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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.CARD
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.PACKAGE
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * [UnwrittenReads]' answer does not depend on which position Jackson built a shared serializer for first (#8096 item 7).
 */
class UnwrittenReadsOrderTest {
    @Test
    fun `an abstract type written as itself in an Optional gives the same answer whichever serializer Jackson built first`() {
        fun answers(vararg types: Class<*>): List<String> {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
            val models = WrittenModels()
            return types.flatMap { type ->
                CORPUS_WRITERS.flatMap { writer ->
                    UnwrittenReads.problems("x", type, writer, models)
                        .map { "${type.simpleName} $writer ${it.what.replace(PACKAGE, "")}" }
                }
            }
        }
        try {
            val expectedModel = listOf(
                "WoBothMaybe COMMAND_BODY static.holder, $CARD",
                "WoBothMaybe COMMAND_BODY static.number, $CARD",
                "WoBothMaybe WOW_JSON static.number, $CARD",
                "WoStaticMaybe COMMAND_BODY held.holder, $CARD",
                "WoStaticMaybe COMMAND_BODY held.number, $CARD",
                "WoStaticMaybe WOW_JSON held.number, $CARD",
            )
            answers(
                WoStaticClassMaybe::class.java,
                WoBothMaybe::class.java,
                WoStaticMaybe::class.java,
            ).assert().containsExactlyElementsOf(expectedModel)
            answers(
                WoBothMaybe::class.java,
                WoStaticClassMaybe::class.java,
                WoStaticMaybe::class.java,
            ).assert().containsExactlyElementsOf(expectedModel)
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }
}
