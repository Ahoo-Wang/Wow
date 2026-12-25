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

package me.ahoo.wow.analytics.catalog.domain.dataset

/**
 * Why a definition does not bind, in the order found. Those said to be [absent] are of what is not there for now: a
 * source gone or under review, a value its source no longer has. They say nothing of how a value is protected, or
 * whose rows are read; any other may.
 */
internal class DatasetProblems private constructor(
    private val all: MutableList<String>,
) : MutableList<String> by all {
    constructor() : this(mutableListOf())

    private val absences = HashSet<String>()

    /** Whether nothing but what is not there for now is wrong. */
    val absentOnly: Boolean get() = all.isNotEmpty() && all.all { it in absences }

    /** Adds [problem], of a source or a value that is not there for now. */
    fun absent(problem: String) {
        all += problem
        absences += problem
    }

    /** Records [refused] as an absence or a hard refusal according to [Resolution.Refused.absent]. */
    fun record(refused: Resolution.Refused) {
        if (refused.absent) absent(refused.problem) else all += refused.problem
    }
}
