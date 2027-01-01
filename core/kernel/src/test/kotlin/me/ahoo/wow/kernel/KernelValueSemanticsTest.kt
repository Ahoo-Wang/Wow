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

package me.ahoo.wow.kernel

import me.ahoo.wow.tck.values.ValueSemanticsSpec

/** The hand-written equals of the kernel compare every field (finding R5.B-13). */
class KernelValueSemanticsTest : ValueSemanticsSpec() {
    override val packages: List<String> = listOf("me.ahoo.wow")

    override val excluded: Map<String, String> = emptyMap()

    override val excludedClasses: Map<String, String> = mapOf(
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$UnknownRole" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$NoneText" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$DefaultMapFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$DefaultSetFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$ThousandFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionCommitTest\$AlwaysThrowFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionLossTest\$DropExplicitPort" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionLossTest\$DropSecret" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionLossTest\$FailThenOmitFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionLossTest\$DropUpperEscape" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionLossTest\$PassThenOmit" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$UnknownRole" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$Zero" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$NoneText" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$DefaultMapFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$DefaultSetFilter" to FILTER_REASON,
        "me.ahoo.wow.kernel.CustomInclusionsTest\$InFreeShapes" to
            "test fixture holding an Optional field that ValueSemantics cannot synthesize",
        "me.ahoo.wow.kernel.CustomInclusionsTest\$Passing" to
            "test fixture whose equals intentionally skips role to prove field-by-field comparison catches the loss",
    )

    private companion object {
        const val FILTER_REASON = "test fixture for a Jackson @JsonInclude(CUSTOM) value filter"
    }
}
