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

package me.ahoo.wow.spi.reservation

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi

/**
 * One attempt of an owner's command that reserves a key: its own [id] among the attempts of its request (a handover,
 * a retry), its [requestId], which a taker looks up in the log, and the [version] its stream commits at if it commits
 * at all (the version it was decided on, plus one). A confirm or release by a fact of the owner at a version below
 * [version] never gives this attempt's hold up: it is a later fact's, which may still commit.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class ReservationAttempt @InternalWowApi constructor(val id: String, val requestId: String, val version: Int) {
    init {
        require(id.isNotBlank()) { "A reservation attempt's id is not blank." }
        require(requestId.isNotBlank()) { "A reservation attempt's request id is not blank." }
        require(version > ReservationStore.UNVERSIONED) { "An attempt commits at version 1 or later, not $version." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is ReservationAttempt && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ReservationAttempt(id=$id, requestId=$requestId, version=$version)"

    private fun valueFields(): List<Any?> = listOf(id, requestId, version)

    companion object {
        /** A ReservationAttempt of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(id: String, requestId: String, version: Int): ReservationAttempt =
            ReservationAttempt(id, requestId, version)
    }
}

/**
 * An [attempt]'s hold of a reservation, which keeps the key for it until [expiresAt] (epoch milliseconds, by the
 * store's clock) unless the attempt's fact confirms it first, or the attempt is given up
 * ([ReservationStore.abandon]). A store keeps each of a hold's fields as a field of its own.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
class ReservationHold @InternalWowApi constructor(val attempt: ReservationAttempt, val expiresAt: Long) {
    override fun equals(other: Any?): Boolean =
        this === other || other is ReservationHold && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String = "ReservationHold(attempt=$attempt, expiresAt=$expiresAt)"

    private fun valueFields(): List<Any?> = listOf(attempt, expiresAt)

    companion object {
        /** A ReservationHold of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(attempt: ReservationAttempt, expiresAt: Long): ReservationHold = ReservationHold(attempt, expiresAt)
    }
}
