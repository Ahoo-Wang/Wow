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
 * What [ReservationStore.lookup] finds under a key: [Live] for a confirmed or unexpired pending reservation, [Expired]
 * for an expired pending reservation (whose attempts may have committed before anything confirmed it, to be checked in
 * the log), or [Absent] when no reservation sits there.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. The `else` reads a case as no
 * reservation holding the key, as Wow's callers do.
 */
@WowSpi
sealed interface ReservationLookup {
    /** No reservation holds the key. */
    data object Absent : ReservationLookup

    /**
     * A live reservation, [reservation], holds the key: confirmed, or pending and not expired.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Live @InternalWowApi constructor(val reservation: Reservation) : ReservationLookup {
        override fun equals(other: Any?): Boolean =
            this === other || other is Live && reservation == other.reservation

        override fun hashCode(): Int = reservation.hashCode()

        override fun toString(): String = "Live(reservation=$reservation)"

        companion object {
            /** A Live of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(reservation: Reservation): Live = Live(reservation)
        }
    }

    /**
     * An expired pending reservation, [by], still sits under the key: its attempts may have committed with the key
     * before anything confirmed it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Expired @InternalWowApi constructor(val by: Reservation) : ReservationLookup {
        init {
            require(!by.confirmed) { "Only a pending reservation expires." }
        }

        override fun equals(other: Any?): Boolean = this === other || other is Expired && by == other.by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Expired(by=$by)"

        companion object {
            /** An Expired of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(by: Reservation): Expired = Expired(by)
        }
    }
}
