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

import me.ahoo.wow.api.aggregate.AggregateRef

/**
 * An event of [ref]'s stream at [version] that its model cannot read: its record [name] at [revision] fails to decode
 * or to upgrade, as [cause] says. The kernel throws it from rebuilding a state, so the failure names the aggregate.
 * Its message describes [cause] through [FailureReasons] (path and expected type, never a value from the event), and
 * it classifies as its [cause] does: Wow's own rolling-upgrade decode mismatches ([EventRevisionException],
 * [UnknownEventException]) classify recoverable as [AggregateOwnFailure] before any `@Retry` list or classifier,
 * while payload decode errors see through to a handler's `@Retry` lists and the failure classifiers
 * (`FailureClassification`).
 */
class UnreadableEventException(
    val ref: AggregateRef,
    val version: Int,
    val name: String,
    val revision: Int,
    override val cause: RuntimeException,
) : IllegalStateException(
    "$ref v$version: the event $name@$revision does not read: ${FailureReasons.DEFAULT.reasonOf(cause)}",
    cause,
)
