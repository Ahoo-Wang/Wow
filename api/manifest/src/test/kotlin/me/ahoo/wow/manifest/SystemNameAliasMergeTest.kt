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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Verifies #7912: the merge holds every command's former names (`@Alias`) to the system-namespace rule, in both
 * directions, matching `AggregateModel` at startup.
 */
class SystemNameAliasMergeTest {
    private fun shop(
        putItemAliases: List<String>,
        deleteAliases: List<String> = emptyList(),
    ): ManifestFragment {
        val cart = Manifests.cart()
        return ManifestFragment(
            "shop.json",
            Manifests.fragment(
                aggregates = listOf(
                    cart.copyWith(
                        commands = cart.commands.map {
                            when (it.name) {
                                "PutItem" -> it.copyWith(aliases = putItemAliases)
                                "wow.lifecycle.DeleteAggregate" -> it.copyWith(aliases = deleteAliases)
                                else -> it
                            }
                        },
                    ),
                ),
            ),
        )
    }

    @Test
    fun `a domain command whose alias takes a system name should conflict at the merge`() {
        // Control: a domain command with a domain alias and a system command with a system alias merge cleanly.
        ManifestMerger.merge(
            listOf(shop(putItemAliases = listOf("AddItem"), deleteAliases = listOf("wow.lifecycle.LegacyDelete"))),
        )

        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(shop(putItemAliases = listOf("AddItem", "wow.lifecycle.DeleteAggregate"))),
            )
        }.conflicts
        conflicts.filter { "wow.lifecycle.DeleteAggregate" in it }.assert().isNotEmpty()
    }

    @Test
    fun `a system command whose alias takes a domain command's name should conflict at the merge`() {
        val conflicts = assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(shop(putItemAliases = listOf("AddItem"), deleteAliases = listOf("shop.cart.PutItem"))),
            )
        }.conflicts
        conflicts.filter { "shop.cart.PutItem" in it }.assert().isNotEmpty()
    }
}
