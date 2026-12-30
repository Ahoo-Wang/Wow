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

package me.ahoo.wow.postgres.reservation

import me.ahoo.wow.postgres.PostgresIdentifiers

/**
 * The reservations' table of one aggregate type, `wow_reservation__<context>__<aggregate>` (the type is
 * the unit of placement, so its reservations follow its log's store), and its statements. The column layout is part of
 * the format, version [FORMAT]: a reservation is keyed by `(tenant_id, namespace, key_digest)`, the key by its digest
 * alone ([me.ahoo.wow.spi.reservation.ReservationScope.digestOf]), compared by code point (`COLLATE "C"`) whatever the
 * database's default (the system tenant is the empty string).
 */
internal class PostgresReservationTables private constructor(val name: String) {
    constructor(context: String, aggregate: String) : this(PostgresIdentifiers.of(PREFIX, context, aggregate))

    val table = "\"$name\""
    val primaryKey: String = PostgresIdentifiers.limited(name, "pkey")

    /**
     * `reservation` is the key's row, JSON text the store never reads into, nor the database: a `jsonb` would write it
     * anew, and a change is only made to the very text it was decided on. Every statement finds a reservation by its
     * key, so the table has no other index.
     */
    val ddl = listOf(
        """
        CREATE TABLE IF NOT EXISTS $table (
            tenant_id text COLLATE "C" NOT NULL,
            namespace text COLLATE "C" NOT NULL,
            key_digest text COLLATE "C" NOT NULL,
            reservation text COLLATE "C" NOT NULL,
            CONSTRAINT "$primaryKey" PRIMARY KEY (tenant_id, namespace, key_digest)
        )
        """.trimIndent(),
    )

    /** Parameters: the key's three columns. */
    val read = "SELECT reservation FROM $table WHERE $KEY"

    /** Parameters: the key's three columns, the reservation. Inserts none where the key has one. */
    val insert = "INSERT INTO $table (tenant_id, namespace, key_digest, reservation) VALUES (?, ?, ?, ?) " +
        "ON CONFLICT (tenant_id, namespace, key_digest) DO NOTHING"

    /**
     * Parameters: the reservation, then the key's three columns and the reservation it replaces. An update that waited
     * for another writer's row re-checks its condition against what that one committed.
     */
    val update = "UPDATE $table SET reservation = ? WHERE $KEY AND reservation = ?"

    /** Parameters: the key's three columns, the reservation it deletes. */
    val delete = "DELETE FROM $table WHERE $KEY AND reservation = ?"

    companion object {
        /** The version of this layout. */
        const val FORMAT = 1

        /** The prefix of the tables' names, `wow_reservation__<context>__<aggregate>`. */
        const val PREFIX = "wow_reservation"
        private const val KEY = "tenant_id = ? AND namespace = ? AND key_digest = ?"

        /** The table [name], as `wow_format` has it recorded, whichever type it is of. */
        fun recorded(name: String): PostgresReservationTables = PostgresReservationTables(name)
    }
}
