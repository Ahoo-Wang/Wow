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

package me.ahoo.wow.http.matrix.corpus

/** A value of the marked property [leaf] found where no read may show it. */
internal data class Leak(val leaf: String, val sentinel: String)

/**
 * Judges what a node answered or published by its text alone, never by a schema: a marked value is leaked where its
 * sentinel is anywhere in the text, whatever name it stands under. The falsification of [GeneratedCorpusTest] shows
 * that it tells each marked property of each case.
 */
internal object LeakOracle {
    /** The leaks of [leaves] in [text], a read's that [reveals] the `DISPLAY` values or not. */
    fun findings(text: String, leaves: List<Leaf>, reveals: Boolean): Set<Leak> =
        every(leaves.filterNot { reveals && it.protection == Protection.DISPLAY }).filterTo(LinkedHashSet()) {
            it.sentinel in text
        }

    /** Every leak [leaves] could have. */
    fun every(leaves: List<Leaf>): Set<Leak> =
        leaves.flatMap { leaf -> leaf.sentinels.map { Leak(leaf.name, it) } }.toSet()
}
