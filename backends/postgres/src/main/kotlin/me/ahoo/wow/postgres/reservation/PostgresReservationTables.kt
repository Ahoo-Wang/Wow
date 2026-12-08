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
 * the format, version [FORMAT]: a reservation is keyed by `(tenant_id, namespace, key)`, compared by code point
 * (`COLLATE "C"`) whatever the database's default (the system tenant is the empty string), names its owner by two columns (the owner's type is the table's) and records
 * the holds of a pending reservation.
 */
internal class PostgresReservationTables(context: String, aggregate: String) {
    val name: String = PostgresIdentifiers.of(PREFIX, context, aggregate)

    val table = "\"$name\""

    /**
     * A null `expires_at` marks a confirmed reservation, its `holds` empty and `version` the owner's fact that last
     * confirmed it; a pending one expires at that epoch millisecond, is held by the attempts in `holds` and has version
     * 0. Every statement finds a reservation by its key, so the table has no other index.
     */
    val ddl = listOf(
        """
        CREATE TABLE IF NOT EXISTS $table (
            tenant_id text COLLATE "C" NOT NULL,
            namespace text COLLATE "C" NOT NULL,
            key text COLLATE "C" NOT NULL,
            aggregate_tenant_id text NOT NULL,
            aggregate_id text NOT NULL,
            expires_at bigint,
            holds text[] NOT NULL DEFAULT '{}',
            version integer NOT NULL DEFAULT 0,
            PRIMARY KEY (tenant_id, namespace, key)
        )
        """.trimIndent(),
    )

    /**
     * Takes the key, or adds a hold to the owner's own reservation, in one statement, and otherwise reads who holds it.
     * The conflict update locks the row and re-checks its condition against the latest committed row, so of
     * concurrent reservations exactly one takes a free key. The condition admits the key's owner only: another
     * owner's reservation, live or expired, is never changed here ([takeOver]). The owner's confirmed reservation
     * stays as it is; its live pending one gains the hold and keeps the later expiry; its expired pending one starts
     * afresh, its old holds dropped. The rows it returns: the owner's reservation, `mine` true, when it holds the key
     * now; otherwise the holder's as the statement's snapshot reads it, `mine` false; none when the holder went away
     * or committed after the snapshot, to be reserved again.
     *
     * Parameters: the key's three columns, the owner's two, the expiry, the hold, now twice, then the key's three
     * columns again.
     */
    val reserve = """
        WITH taken AS (
            INSERT INTO $table AS held ($COLUMNS) VALUES (?, ?, ?, ?, ?, ?, ARRAY[?]::text[], 0)
            ON CONFLICT (tenant_id, namespace, key) DO UPDATE
            SET expires_at = CASE
                    WHEN held.expires_at IS NULL THEN NULL
                    WHEN held.expires_at > ? THEN greatest(held.expires_at, excluded.expires_at)
                    ELSE excluded.expires_at
                END,
                holds = CASE
                    WHEN held.expires_at IS NULL THEN held.holds
                    WHEN held.expires_at > ?
                        THEN array_append(array_remove(held.holds, excluded.holds[1]), excluded.holds[1])
                    ELSE excluded.holds
                END
            WHERE $SAME_OWNER
            RETURNING $OWNER_COLUMNS
        )
        SELECT $OWNER_COLUMNS, true AS mine FROM taken
        UNION ALL
        SELECT $OWNER_COLUMNS, false AS mine FROM $table WHERE $KEY AND NOT EXISTS (SELECT 1 FROM taken)
    """.trimIndent()

    /**
     * Takes the key over from another owner's expired pending reservation: only while that reservation, the same owner
     * with the same expiry, still holds it and has expired. Returns a row only when it took the key.
     *
     * Parameters: the owner's two columns, the expiry, the hold, the key's three columns, the expired reservation's
     * owner (two) and expiry, then now.
     */
    val takeOver = """
        UPDATE $table SET aggregate_tenant_id = ?, aggregate_id = ?, expires_at = ?, holds = ARRAY[?]::text[], version = 0
        WHERE $KEY AND $OWNER AND expires_at = ? AND expires_at <= ?
        RETURNING $OWNER_COLUMNS
    """.trimIndent()

    /** Removes a hold from the owner's pending reservation. Parameters: the hold, the key, the owner, the hold. */
    val abandon = "UPDATE $table SET holds = array_remove(holds, ?) WHERE $KEY AND $OWNER " +
        "AND expires_at IS NOT NULL AND ? = ANY(holds) RETURNING cardinality(holds)"

    /** Frees the owner's pending reservation without holds. Parameters: the key, the owner. */
    val abandoned = "DELETE FROM $table WHERE $KEY AND $OWNER AND expires_at IS NOT NULL AND cardinality(holds) = 0"

    /**
     * Confirms the owner's reservation, or takes the key confirmed when it is free or held by an expired pending one,
     * in one statement as [reserve] does, keeping the greater version (a pending row's is 0). Returns a row only when
     * the owner now holds the key confirmed.
     *
     * Parameters: the key's three columns, the owner's two, the version, then now.
     */
    val confirm = """
        INSERT INTO $table AS held ($COLUMNS) VALUES (?, ?, ?, ?, ?, NULL, '{}', ?)
        ON CONFLICT (tenant_id, namespace, key) DO UPDATE
        SET aggregate_tenant_id = excluded.aggregate_tenant_id, aggregate_id = excluded.aggregate_id, expires_at = NULL, holds = '{}',
            version = greatest(held.version, excluded.version)
        WHERE $SAME_OWNER OR held.expires_at <= ?
        RETURNING expires_at
    """.trimIndent()

    /** Frees a pending reservation, or one confirmed at the version or below. Parameters: the key, owner, version. */
    val release = "DELETE FROM $table WHERE $KEY AND $OWNER AND (expires_at IS NOT NULL OR version <= ?)"

    /** Parameters: the key. */
    val held = "SELECT $OWNER_COLUMNS FROM $table WHERE $KEY"

    /** Parameters: the key, now. */
    val find = "SELECT $OWNER_COLUMNS FROM $table WHERE $KEY AND (expires_at IS NULL OR expires_at > ?)"

    companion object {
        /** The version of this layout: the key compares by code point, and there is no owner index. */
        const val FORMAT = 1

        /** The prefix of the tables' names, `wow_reservation__<context>__<aggregate>`. */
        const val PREFIX = "wow_reservation"
        private const val COLUMNS = "tenant_id, namespace, key, aggregate_tenant_id, aggregate_id, expires_at, holds, version"
        private const val OWNER_COLUMNS = "aggregate_tenant_id, aggregate_id, expires_at, holds, version"
        private const val KEY = "tenant_id = ? AND namespace = ? AND key = ?"
        private const val OWNER = "aggregate_tenant_id = ? AND aggregate_id = ?"
        private const val SAME_OWNER =
            "(held.aggregate_tenant_id = excluded.aggregate_tenant_id AND held.aggregate_id = excluded.aggregate_id)"
    }
}
