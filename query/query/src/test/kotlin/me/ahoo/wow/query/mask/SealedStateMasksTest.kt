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
package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * A state that holds a sealed type of a type id and no listed subtypes is masked by what its schema declares of each
 * subclass (#7299): described as its base alone, the read pruned every subclass's property as undeclared, and a
 * subclass's `@Sensitive` property could not be masked.
 */
class SealedStateMasksTest {
    private val masks = PayloadMasks(
        ManifestFixtures.manifest(defs = ManifestFixtures.SEALED_DEFS, state = ManifestFixtures.SEALED_STATE),
    )

    private fun tree(json: String) = WowJson.mapper.readTree(json)

    private val circle = """{"kind":"SealedTypeSchemasTest${'$'}Figure${'$'}Circle","radius":7}"""
    private val square = """{"kind":"SealedTypeSchemasTest${'$'}Figure${'$'}Square","side":3,"label":"secret"}"""

    @Test
    fun `a subclass without a sensitive property should be answered as it is stored`() {
        val stored = tree("""{"main":$circle,"figures":[$circle,$circle]}""")
        masks.state(ManifestFixtures.ORDER, stored.deepCopy()).assert().isEqualTo(stored)
    }

    @Test
    fun `a subclass's sensitive property should be masked, and the rest answered as stored`() {
        val masked = masks.state(ManifestFixtures.ORDER, tree("""{"main":$square,"figures":[$circle,$square]}"""))
        for (square in listOf(masked["main"], masked["figures"][1])) {
            square["label"].asString().assert().isNotEqualTo("secret")
            square["side"].asInt().assert().isEqualTo(3)
            square["kind"].asString().assert().isEqualTo("SealedTypeSchemasTest\$Figure\$Square")
        }
        masked["figures"][0].assert().isEqualTo(tree(circle))
    }
}
