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

package me.ahoo.wow.ops.api.parked

import me.ahoo.wow.api.annotation.Summary

/** The owning service published its entry as [entry] says: parked, as its ledger holds it now. */
@Summary("A parked entry was recorded")
data class ParkedRecorded(val entry: ParkedEntry)

/**
 * The owning service published that its entry is no longer parked, as of [resolvedAt]: its parking [parkingId], never
 * blank, came to [outcome] (`retried`, `skipped`, `resolved` or `not-parked`).
 */
@Summary("A parked entry was resolved")
data class ParkedResolved(val outcome: String, val resolvedAt: Long, val parkingId: String) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }
}

/**
 * The owning service refused an operator's request on the entry, the one the entry's commit [requestVersion] records:
 * the ledger's system command [action], with the error [code] and [reason] of its rejection. A later request may be
 * pending by then, which this one's refusal does not answer.
 */
@Summary("An action was refused")
data class ActionRefused(
    val requestVersion: Int,
    val action: String,
    val code: String,
    val reason: String,
)

/** An operator asked the owning service to retry the entry's parking [parkingId], for [reason]. */
@Summary("A retry was requested")
data class RetryRequested(val reason: String? = null, val parkingId: String) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }
}

/** An operator asked the owning service to skip the entry's parking [parkingId], for [reason]. */
@Summary("A skip was requested")
data class SkipRequested(val reason: String? = null, val parkingId: String) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }
}

/** An operator asked the owning service to mark the entry's parking [parkingId] [recoverable]. */
@Summary("A recoverable mark was requested")
data class MarkRecoverableRequested(val recoverable: String, val parkingId: String) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }
}

/** An operator asked the owning service to apply a retry spec to the entry's parking [parkingId]; see [ApplyRetrySpec]. */
@Summary("A retry spec was requested")
data class ApplyRetrySpecRequested(
    val maxRetries: Int? = null,
    val initialBackoff: String? = null,
    val claimTtl: String? = null,
    val parkingId: String,
) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
    }
}

/** Where an entry is, as the ops view shows it: its ledger's status while parked, then [RESOLVED]. */
object ParkedStatus {
    const val SCHEDULED: String = "scheduled"
    const val EXHAUSTED: String = "exhausted"
    const val UNRECOVERABLE: String = "unrecoverable"
    const val RESOLVED: String = "resolved"
}
