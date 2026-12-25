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

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Whether two command names refer to the same command on this release's model (#11246).
 *
 * Ordered so three-valued OR is `maxOf` and three-valued AND is `minOf`:
 * - [OTHER]: both names are known to this release and resolve to different command types.
 * - [UNDECIDED]: the names differ and at least one is unknown to this release, so an `@Alias` rename on a newer
 *   release cannot be ruled out.
 * - [SAME]: the names are equal, or both resolve to the same command type (including via `@Alias`).
 */
@InternalWowApi
enum class Sameness {
    OTHER,
    UNDECIDED,
    SAME,
}

/**
 * Compares the [sent] command name against the [recorded] command name using [known] (this release's command
 * vocabulary, including `@Alias` names).
 *
 * Equal names are always [Sameness.SAME], even when dropped from this release. Distinct names are [Sameness.OTHER]
 * only when this release knows both and they resolve to different types; if either name is unknown, returns
 * [Sameness.UNDECIDED] so an older node never answers a newer release's `@Alias` rename with a final rejection.
 */
@InternalWowApi
fun sameCommand(sent: String, recorded: String, known: (String) -> CommandType?): Sameness {
    if (sent == recorded) {
        return Sameness.SAME
    }
    val mine = known(sent) ?: return Sameness.UNDECIDED
    val theirs = known(recorded) ?: return Sameness.UNDECIDED
    return if (mine == theirs) Sameness.SAME else Sameness.OTHER
}

/**
 * Thrown when a retry check cannot determine whether a sent command matches the committed stream because at least one
 * command type name is unknown to this release (#11246).
 *
 * Messages name only aggregate types and command type names (including `wow.transformed-from`): never request bodies,
 * ids, or caller headers. Stack trace capture is omitted because the condition is expected during rolling upgrades.
 */
@InternalWowApi
class UndecidedRetryException(message: String) : IllegalStateException(message) {
    override fun fillInStackTrace(): Throwable = this
}
