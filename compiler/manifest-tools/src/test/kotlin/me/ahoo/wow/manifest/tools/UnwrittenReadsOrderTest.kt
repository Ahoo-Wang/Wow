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
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.CARD
import me.ahoo.wow.manifest.tools.UnwrittenReadsModelTest.Companion.PACKAGE
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * [UnwrittenReads]' answer does not depend on which position Jackson built a shared serializer for first, where a
 * mechanism keeps `main`'s answer; deleted, the model's answer follows that order, for step 4.
 */
class UnwrittenReadsOrderTest {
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
        try {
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
            answers(
                model,
                WoStaticClassMaybe::class.java,
                WoBothMaybe::class.java,
                WoStaticMaybe::class.java
            ).assert().containsExactly(
                "WoStaticClassMaybe COMMAND_BODY held.holder, $CARD",
                "WoStaticClassMaybe COMMAND_BODY held.number, $CARD",
                "WoStaticClassMaybe WOW_JSON held.number, $CARD",
                "WoBothMaybe COMMAND_BODY plain.holder, $CARD",
                "WoBothMaybe COMMAND_BODY plain.number, $CARD",
                "WoBothMaybe WOW_JSON plain.number, $CARD",
                "WoStaticMaybe COMMAND_BODY held.holder, $CARD",
                "WoStaticMaybe COMMAND_BODY held.number, $CARD",
                "WoStaticMaybe WOW_JSON held.number, $CARD",
            )
            // Written as its runtime class first: only the property's own `typing` writes it as itself.
            answers(
                model,
                WoBothMaybe::class.java,
                WoStaticClassMaybe::class.java,
                WoStaticMaybe::class.java
            ).assert().containsExactly(
                "WoBothMaybe COMMAND_BODY static.holder, $CARD",
                "WoBothMaybe COMMAND_BODY static.number, $CARD",
                "WoBothMaybe WOW_JSON static.number, $CARD",
                "WoStaticMaybe COMMAND_BODY held.holder, $CARD",
                "WoStaticMaybe COMMAND_BODY held.number, $CARD",
                "WoStaticMaybe WOW_JSON held.number, $CARD",
            )
        } finally {
            StateJson.mapper.clearCaches()
            WowJson.mapper.clearCaches()
        }
    }
}
