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

package me.ahoo.wow.spi

import me.ahoo.wow.tck.values.ValueSemanticsSpec

/** The hand-written equals of the SPI's records compare every field (finding R5.B-13). */
class SpiValueSemanticsTest : ValueSemanticsSpec() {
    override val packages: List<String> = listOf("me.ahoo.wow.spi")

    override val excluded: Map<String, String> = mapOf(
        "me.ahoo.wow.spi.state.StateEventPayload#bodyText" to
            "the payload's text, which equals compares through the tree it parses into",
        "me.ahoo.wow.spi.state.PublishedState#stateText" to
            "the state's text, which equals compares through the tree it parses into",
    )

    override val excludedClasses: Map<String, String> = mapOf(
        "me.ahoo.wow.spi.json.query.MatchAllFilterExclusion" to
            "a Jackson inclusion filter: it is equal to the match-all filter, so that filter is left out of the JSON",
        "me.ahoo.wow.spi.json.ValueClassesTest\$PaymentOptional" to UNBUILT_VALUE,
        "me.ahoo.wow.spi.json.ValueClassesTest\$OverBareOptional" to UNBUILT_VALUE,
        "me.ahoo.wow.spi.json.ValueClassContainersTest\$Next" to UNBUILT_VALUE,
        "me.ahoo.wow.spi.json.ValueClassesTest\$OuterOfMaybe" to UNBUILT_VALUE,
    )

    private companion object {
        const val UNBUILT_VALUE =
            "a test's value class over an Optional or a nullable value class, which the check builds no value of: " +
                "the compiler writes its equals"
    }
}
