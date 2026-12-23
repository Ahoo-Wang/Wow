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
 * database's default (the system tenant is the empty string), names its owner by two columns (the owner's type is the
 * table's) and records the holds of its owner's attempts, each as its fields.
 */
internal class PostgresReservationTables(context: String, aggregate: String) {
    val name: String = PostgresIdentifiers.of(PREFIX, context, aggregate)

    val table = "\"$name\""
    val primaryKey: String = PostgresIdentifiers.limited(name, "pkey")

    /**
     * A null `expires_at` marks a confirmed reservation, `version` the owner's fact that last confirmed it; a pending
     * one expires at that epoch millisecond, the latest its holds were given, and has version 0. `holds` is a `jsonb`
     * array of the attempts that hold the key, each `{"attempt": text, "request_id": text, "version": int,
     * "expires_at": bigint}` in reserve order; a confirmed reservation holds those of the owner's attempts that
     * reserved it while confirmed. Every rule of a hold's version is the statement's own (jsonpath over typed numbers), never text parsed
     * by the store. Every statement finds a reservation by its key, so the table has no other index.
     */
    val ddl = listOf(
        """
        CREATE TABLE IF NOT EXISTS $table (
            tenant_id text COLLATE "C" NOT NULL,
            namespace text COLLATE "C" NOT NULL,
            key_digest text COLLATE "C" NOT NULL,
            aggregate_tenant_id text NOT NULL,
            aggregate_id text NOT NULL,
            expires_at bigint,
            holds jsonb NOT NULL DEFAULT '[]',
            version integer NOT NULL DEFAULT 0,
            CONSTRAINT "$primaryKey" PRIMARY KEY (tenant_id, namespace, key_digest)
        )
        """.trimIndent(),
    )

    /**
     * Takes the key, or adds a hold to the owner's own reservation, in one statement, and otherwise reads who holds it.
     * The conflict update locks the row and re-checks its condition against the latest committed row, so of
     * concurrent reservations exactly one takes a free key. The condition admits the key's owner only: another
     * owner's reservation, live or expired, is never changed here ([takeOver]). The owner's reservation, confirmed or
     * pending, live or expired, gains the hold (an attempt already holding it keeps its place, with the later of its
     * expiries); a pending one keeps the later expiry, a confirmed one stays confirmed. The rows it returns: the
     * owner's reservation, `mine` true, when it holds the key now; otherwise the holder's as the statement's snapshot
     * reads it, `mine` false; none when the holder went away or committed after the snapshot, to be reserved again.
     *
     * Parameters: the key's three columns, the owner's two, the expiry, the hold (`jsonb`), then the key's three
     * columns again.
     */
    val reserve = """
        WITH taken AS (
            INSERT INTO $table AS held ($COLUMNS) VALUES (?, ?, ?, ?, ?, ?, jsonb_build_array(?::jsonb), 0)
            ON CONFLICT (tenant_id, namespace, key_digest) DO UPDATE
            SET expires_at = CASE
                    WHEN held.expires_at IS NULL THEN NULL
                    ELSE greatest(held.expires_at, excluded.expires_at)
                END,
                holds = CASE
                    WHEN jsonb_path_exists(held.holds, '$[*] ? (@.attempt == ${'$'}a)',
                        jsonb_build_object('a', excluded.holds -> 0 -> 'attempt'))
                    THEN (
                        SELECT jsonb_agg(CASE
                            WHEN h -> 'attempt' = excluded.holds -> 0 -> 'attempt' THEN jsonb_set(h, '{expires_at}',
                                to_jsonb(greatest((h -> 'expires_at')::bigint, excluded.expires_at)))
                            ELSE h
                        END ORDER BY o)
                        FROM jsonb_array_elements(held.holds) WITH ORDINALITY AS e(h, o)
                    )
                    ELSE held.holds || excluded.holds
                END
            WHERE $SAME_OWNER
            RETURNING $OWNER_COLUMNS
        )
        SELECT $OWNER_COLUMNS, true AS mine FROM taken
        UNION ALL
        SELECT $OWNER_COLUMNS, false AS mine FROM $table WHERE $KEY AND NOT EXISTS (SELECT 1 FROM taken)
    """.trimIndent()

    /**
     * Takes the key over from another owner's expired pending reservation: only while that reservation — the same
     * owner, the same expiry and holds matching on the four known fields (ignoring any extra fields a later version
     * added to a hold) — still holds it and has expired. Returns a row only when it took the key.
     *
     * Parameters: the new owner's two columns, the expiry, the new hold (`jsonb`), the key's three columns, the
     * expired reservation's owner (two), expiry and known-field holds (`jsonb`), then now.
     */
    val takeOver = """
        UPDATE $table SET aggregate_tenant_id = ?, aggregate_id = ?, expires_at = ?,
            holds = jsonb_build_array(?::jsonb), version = 0
        WHERE $KEY AND $OWNER AND expires_at = ? AND $KNOWN_HOLDS = ?::jsonb AND expires_at <= ?
        RETURNING $OWNER_COLUMNS
    """.trimIndent()

    /**
     * Renews an owner's own expired pending reservation for an attempt that committed: keeps every existing hold
     * verbatim (including any extra fields a later version added to a hold), merging the renewed hold's known fields
     * into its existing element or appending it when not present. Only while that reservation — the same owner, the
     * same expiry and holds matching on the four known fields — still holds the key and has expired.
     *
     * Parameters: the hold (`jsonb`), the expiry, the key's three columns, the expired reservation's owner (two),
     * expiry and known-field holds (`jsonb`), then now.
     */
    val renew = """
        WITH incoming AS (SELECT ?::jsonb AS hold)
        UPDATE $table AS held
        SET expires_at = ?,
            holds = CASE
                WHEN jsonb_path_exists(held.holds, '$[*] ? (@.attempt == ${'$'}a)',
                    jsonb_build_object('a', incoming.hold -> 'attempt'))
                THEN (
                    SELECT jsonb_agg(CASE
                        WHEN h -> 'attempt' = incoming.hold -> 'attempt' THEN h || incoming.hold
                        ELSE h
                    END ORDER BY o)
                    FROM jsonb_array_elements(held.holds) WITH ORDINALITY AS e(h, o)
                )
                ELSE held.holds || jsonb_build_array(incoming.hold)
            END,
            version = 0
        FROM incoming
        WHERE $KEY AND $OWNER AND held.expires_at = ? AND $KNOWN_HOLDS = ?::jsonb AND held.expires_at <= ?
        RETURNING $OWNER_COLUMNS
    """.trimIndent()

    /**
     * Removes an attempt's hold from the owner's reservation, pending or confirmed; a pending one then expires when the
     * latest of the holds left does, and keeps its expiry without any, to be freed ([abandoned]). Returns the holds
     * left and whether it is pending. Parameters: the attempt's id twice, the key, the owner, the attempt's id.
     */
    val abandon = """
        UPDATE $table
        SET holds = jsonb_path_query_array(holds, '$[*] ? (@.attempt != ${'$'}a)', jsonb_build_object('a', ?::text)),
            expires_at = CASE WHEN expires_at IS NOT NULL THEN coalesce(
                (SELECT max(e::bigint) FROM jsonb_path_query(holds, '$[*] ? (@.attempt != ${'$'}a).expires_at',
                    jsonb_build_object('a', ?::text)) AS e),
                expires_at)
            END
        WHERE $KEY AND $OWNER AND jsonb_path_exists(holds, '$[*] ? (@.attempt == ${'$'}a)', jsonb_build_object('a', ?::text))
        RETURNING jsonb_array_length(holds), expires_at IS NOT NULL
    """.trimIndent()

    /** Frees the owner's pending reservation without holds. Parameters: the key, the owner. */
    val abandoned = "DELETE FROM $table WHERE $KEY AND $OWNER AND expires_at IS NOT NULL AND jsonb_array_length(holds) = 0"

    /**
     * Confirms the owner's reservation, or takes the key confirmed when it is free or held by an expired pending one,
     * in one statement as [reserve] does, keeping the greater version (a pending row's is 0) and, of the owner's own
     * reservation, the holds of attempts at later versions than the confirming fact's. Returns a row only when the
     * owner now holds the key confirmed.
     *
     * Parameters: the key's three columns, the owner's two, the version, then now.
     */
    val confirm = """
        INSERT INTO $table AS held ($COLUMNS) VALUES (?, ?, ?, ?, ?, NULL, '[]', ?)
        ON CONFLICT (tenant_id, namespace, key_digest) DO UPDATE
        SET aggregate_tenant_id = excluded.aggregate_tenant_id, aggregate_id = excluded.aggregate_id, expires_at = NULL,
            holds = CASE
                WHEN $SAME_OWNER THEN jsonb_path_query_array(held.holds, '$[*] ? (@.version > ${'$'}v)',
                    jsonb_build_object('v', excluded.version))
                ELSE '[]'
            END,
            version = greatest(held.version, excluded.version)
        WHERE $SAME_OWNER OR held.expires_at <= ?
        RETURNING expires_at
    """.trimIndent()

    /**
     * Releases the owner's reservation for its fact at a version: a pending one, or one confirmed at that version or
     * below. Its holds of attempts at that version or before go: none left, the row is deleted; some left, it stays
     * (or turns) pending for them, a confirmed one expiring when the latest of them does. Returns whether it gave its
     * confirmation or a hold up.
     *
     * Parameters: the version, the key, the owner, the version; then the key and owner twice.
     */
    val release = """
        WITH target AS (
            SELECT jsonb_path_query_array(holds, '$[*] ? (@.version > ${'$'}v)', jsonb_build_object('v', ?::int)) AS later
            FROM $table WHERE $KEY AND $OWNER AND (expires_at IS NOT NULL OR version <= ?) FOR UPDATE
        ), gone AS (
            DELETE FROM $table USING target WHERE $KEY AND $OWNER AND jsonb_array_length(target.later) = 0 RETURNING 1
        ), kept AS (
            UPDATE $table AS held SET holds = target.later, version = 0, expires_at = coalesce(
                held.expires_at,
                (SELECT max((h -> 'expires_at')::bigint) FROM jsonb_array_elements(target.later) AS h)
            )
            FROM target
            WHERE $KEY AND $OWNER AND jsonb_array_length(target.later) > 0
                AND (held.expires_at IS NULL OR held.holds <> target.later)
            RETURNING 1
        )
        SELECT (SELECT count(*) FROM gone) + (SELECT count(*) FROM kept)
    """.trimIndent()

    /** Parameters: the key. */
    val held = "SELECT $OWNER_COLUMNS FROM $table WHERE $KEY"

    /** Parameters: the key, now. */
    val find = "SELECT $OWNER_COLUMNS FROM $table WHERE $KEY AND (expires_at IS NULL OR expires_at > ?)"

    companion object {
        /** The version of this layout: the key compares by code point, and there is no owner index. */
        const val FORMAT = 1

        /** The prefix of the tables' names, `wow_reservation__<context>__<aggregate>`. */
        const val PREFIX = "wow_reservation"
        private const val COLUMNS = "tenant_id, namespace, key_digest, aggregate_tenant_id, aggregate_id, expires_at, " +
            "holds, version"
        private const val OWNER_COLUMNS = "aggregate_tenant_id, aggregate_id, expires_at, holds, version"
        private const val KEY = "tenant_id = ? AND namespace = ? AND key_digest = ?"
        private const val OWNER = "aggregate_tenant_id = ? AND aggregate_id = ?"
        private const val SAME_OWNER =
            "(held.aggregate_tenant_id = excluded.aggregate_tenant_id AND held.aggregate_id = excluded.aggregate_id)"

        /**
         * The `holds` column projected to the four fields this version knows (`attempt`, `request_id`, `version`,
         * `expires_at`), preserving order, so CAS matching ignores extra fields a later version added to a hold.
         */
        private const val KNOWN_HOLDS =
            "COALESCE((SELECT jsonb_agg(jsonb_build_object(" +
                "'attempt', h -> 'attempt', " +
                "'request_id', h -> 'request_id', " +
                "'version', h -> 'version', " +
                "'expires_at', h -> 'expires_at'" +
                ") ORDER BY o) FROM jsonb_array_elements(holds) WITH ORDINALITY AS e(h, o)), '[]'::jsonb)"
    }
}
