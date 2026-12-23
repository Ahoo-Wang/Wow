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

package me.ahoo.wow.postgres.ledger

import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.PostgresIdentifiers

/** The failure ledger's table and statements. The column layout is part of the format ([FORMAT]). */
internal class PostgresFailureLedgerTables(val name: String) {
    init {
        require(IDENTIFIER.matches(name)) { "A ledger table name is a lower-case SQL identifier: $name." }
    }

    val table = "\"$name\""
    val primaryKey: String = PostgresIdentifiers.limited(name, "pkey")
    val dueIndex: String = PostgresIdentifiers.limited(name, "due")
    val tenantIndex: String = PostgresIdentifiers.limited(name, "tenant")

    val ddl = """
        CREATE TABLE IF NOT EXISTS $table (
            service text COLLATE "C" NOT NULL,
            subscription_context text COLLATE "C" NOT NULL,
            subscription text COLLATE "C" NOT NULL,
            context text COLLATE "C" NOT NULL,
            aggregate text COLLATE "C" NOT NULL,
            tenant_id text COLLATE "C" NOT NULL,
            aggregate_id text COLLATE "C" NOT NULL,
            partition integer NOT NULL,
            from_version integer NOT NULL,
            reason text NOT NULL,
            failed_at bigint NOT NULL,
            from_position bigint,
            from_incarnation text,
            skip_only boolean NOT NULL DEFAULT false,
            $RETRY_COLUMNS,
            CONSTRAINT "$primaryKey" PRIMARY KEY ($KEY)
        )
    """.trimIndent()

    /**
     * The table, then its indexes: on (service, subscription, partition, next attempt, then the aggregate key), which
     * answers what is due in a node's partitions in due order with no sort ([dueFirst], [dueAfterUnscheduled],
     * [dueAfterScheduled]), and on (service, subscription, tenant, then the key's context, aggregate and id), which
     * answers a tenant's listing in its order ([listTenantFirst]), the tenant being fixed, a subscription being its
     * context and name. The primary key answers [count] and the other listings.
     */
    val ddls = listOf(
        ddl,
        "CREATE INDEX IF NOT EXISTS \"$dueIndex\" ON $table ($SUBSCRIPTION_COLUMNS, partition, next_attempt_at, $ORDER)",
        "CREATE INDEX IF NOT EXISTS \"$tenantIndex\" ON $table ($SUBSCRIPTION_COLUMNS, $TENANT_ORDER)",
    )

    /**
     * Inserts the entry (at revision 0, the column's default), or replaces where the parked one is parked and why
     * only when this entry's from version is earlier, at the next revision and unscheduled, clearing any operator's
     * request and ensuring a distinct failure time when the incoming time equals the stored one (#8988). The conflict
     * update locks the row and re-checks its condition against the latest committed row, so concurrent parks keep the
     * earliest. Returns a row only when the ledger changed.
     */
    val park = """
        INSERT INTO $table AS parked ($KEY, $PLACE, $RETRY_STATE)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT ($KEY) DO UPDATE
        SET partition = excluded.partition, from_version = excluded.from_version, reason = excluded.reason,
            failed_at = CASE WHEN excluded.failed_at = parked.failed_at THEN parked.failed_at + 1 ELSE excluded.failed_at END,
            from_position = excluded.from_position, skip_only = excluded.skip_only,
            from_incarnation = excluded.from_incarnation,
            request = NULL,
            $UNSCHEDULED, revision = parked.revision + 1
        WHERE excluded.from_version < parked.from_version
        RETURNING from_version
    """.trimIndent()

    /**
     * Inserts the adopted entry (at revision 0), or atomically merges it into an existing entry (#8961): an earlier
     * from version replaces the place, reason, failure time (advancing by 1 ms on equality, #8988), retry history,
     * request and claim TTL while falling back to the standing entry's retry spec and recoverability when unset; an
     * equal or later from version keeps the standing place and retry history and adopts any missing request (with its
     * claim TTL), recoverability mark, or retry spec. Returns a row only when the ledger changed.
     */
    val adopt = """
        INSERT INTO $table AS parked ($KEY, $PLACE, $RETRY_STATE)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT ($KEY) DO UPDATE
        SET partition = CASE WHEN excluded.from_version < parked.from_version THEN excluded.partition ELSE parked.partition END,
            from_version = CASE WHEN excluded.from_version < parked.from_version THEN excluded.from_version ELSE parked.from_version END,
            reason = CASE WHEN excluded.from_version < parked.from_version THEN excluded.reason ELSE parked.reason END,
            failed_at = CASE
                WHEN excluded.from_version < parked.from_version THEN
                    CASE WHEN excluded.failed_at = parked.failed_at THEN parked.failed_at + 1 ELSE excluded.failed_at END
                ELSE parked.failed_at
            END,
            from_position = CASE WHEN excluded.from_version < parked.from_version THEN excluded.from_position ELSE parked.from_position END,
            skip_only = CASE WHEN excluded.from_version < parked.from_version THEN excluded.skip_only ELSE parked.skip_only END,
            from_incarnation = CASE WHEN excluded.from_version < parked.from_version THEN excluded.from_incarnation ELSE parked.from_incarnation END,
            retries = CASE WHEN excluded.from_version < parked.from_version THEN excluded.retries ELSE parked.retries END,
            last_retry_at = CASE WHEN excluded.from_version < parked.from_version THEN excluded.last_retry_at ELSE parked.last_retry_at END,
            retry_max_retries = CASE
                WHEN excluded.from_version < parked.from_version THEN COALESCE(excluded.retry_max_retries, parked.retry_max_retries)
                ELSE COALESCE(parked.retry_max_retries, excluded.retry_max_retries)
            END,
            retry_initial_backoff_millis = CASE
                WHEN excluded.from_version < parked.from_version THEN
                    CASE WHEN excluded.retry_max_retries IS NOT NULL THEN excluded.retry_initial_backoff_millis ELSE parked.retry_initial_backoff_millis END
                ELSE
                    CASE WHEN parked.retry_max_retries IS NULL THEN excluded.retry_initial_backoff_millis ELSE parked.retry_initial_backoff_millis END
            END,
            retry_claim_ttl_millis = CASE
                WHEN excluded.from_version < parked.from_version THEN
                    CASE WHEN excluded.retry_max_retries IS NOT NULL THEN excluded.retry_claim_ttl_millis ELSE parked.retry_claim_ttl_millis END
                ELSE
                    CASE WHEN parked.retry_max_retries IS NULL THEN excluded.retry_claim_ttl_millis ELSE parked.retry_claim_ttl_millis END
            END,
            recoverable = CASE
                WHEN excluded.from_version < parked.from_version THEN
                    CASE WHEN excluded.recoverable <> '$UNKNOWN_RECOVERABLE' THEN excluded.recoverable ELSE parked.recoverable END
                ELSE
                    CASE WHEN parked.recoverable = '$UNKNOWN_RECOVERABLE' THEN excluded.recoverable ELSE parked.recoverable END
            END,
            request = CASE
                WHEN excluded.from_version < parked.from_version THEN excluded.request
                ELSE COALESCE(parked.request, excluded.request)
            END,
            next_attempt_at = CASE
                WHEN excluded.from_version < parked.from_version THEN excluded.next_attempt_at
                WHEN parked.request IS NOT NULL THEN parked.next_attempt_at
                WHEN excluded.request IS NOT NULL THEN excluded.next_attempt_at
                ELSE NULL
            END,
            revision = parked.revision + 1
        WHERE excluded.from_version < parked.from_version
           OR (parked.request IS NULL AND excluded.request IS NOT NULL)
           OR (parked.recoverable = '$UNKNOWN_RECOVERABLE' AND excluded.recoverable <> '$UNKNOWN_RECOVERABLE')
           OR (parked.retry_max_retries IS NULL AND excluded.retry_max_retries IS NOT NULL)
        RETURNING from_version
    """.trimIndent()

    /**
     * Replaces the parked entry's partition, from version, reason, time, position and whether it can only be skipped,
     * only while it is parked in that partition and is the parking of the failure time given last (any, when null),
     * at the next revision and unscheduled, clearing an operator's request left for a parking of another failure
     * time: the place, the failure time again, the key, the partition, the parking's failure time.
     */
    val repark = "UPDATE $table SET ($PLACE) = (?, ?, ?, ?, ?, ?, ?), " +
        "request = CASE WHEN failed_at = ? THEN request END, $UNSCHEDULED, $NEXT_REVISION " +
        "WHERE $MATCH AND partition = ? AND $OF_PARKING"

    val parked = "SELECT * FROM $table WHERE $MATCH"

    val listFirst = "SELECT * FROM $table WHERE $OF_SUBSCRIPTION ORDER BY $ORDER LIMIT ?"

    val listAfter =
        "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND ($ORDER) > (?, ?, ?, ?) ORDER BY $ORDER LIMIT ?"

    /** A tenant's first page: the service, the subscription's context and name, the tenant, the limit. */
    val listTenantFirst =
        "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND tenant_id = ? ORDER BY $ORDER LIMIT ?"

    /** A tenant's next page: the key read last, the tenant, the limit. */
    val listTenantAfter = "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND ($ORDER) > (?, ?, ?, ?) " +
        "AND tenant_id = ? ORDER BY $ORDER LIMIT ?"

    /**
     * What is due in sorted distinct partitions, ordered by partition ascending, then `next_attempt_at` ascending with
     * `NULL` (unscheduled) first, then aggregate order ([ORDER]): for each partition, unscheduled entries first and
     * scheduled entries up to `now` next, each an index scan on [dueIndex] stopped at `limit`.
     * Parameters: partitions (`integer[]`), subscription (3), limit, subscription (3), now, limit, limit.
     */
    val dueFirst = """
        SELECT due.*
        FROM unnest(?::integer[]) AS owned(partition)
        CROSS JOIN LATERAL (
            (SELECT * FROM $table
             WHERE $OF_SUBSCRIPTION AND partition = owned.partition AND next_attempt_at IS NULL
             ORDER BY next_attempt_at, $ORDER
             LIMIT ?)
            UNION ALL
            (SELECT * FROM $table
             WHERE $OF_SUBSCRIPTION AND partition = owned.partition AND next_attempt_at <= ?
             ORDER BY next_attempt_at, $ORDER
             LIMIT ?)
        ) AS due
        LIMIT ?
    """.trimIndent()

    /**
     * What is due after an unscheduled entry (`next_attempt_at IS NULL`) in its partition, followed by any due entries
     * in later partitions: first the remaining unscheduled entries of `after.partition`, then its scheduled entries up
     * to `now`, then [dueFirst] over the partitions strictly after `after.partition`.
     * Parameters: subscription (3), partition, ref (4), limit, subscription (3), partition, now, limit, then
     * [dueFirst]'s parameters for the later partitions, then outer limit.
     */
    val dueAfterUnscheduled = """
        SELECT * FROM (
            (SELECT * FROM $table
             WHERE $OF_SUBSCRIPTION AND partition = ? AND next_attempt_at IS NULL AND ($ORDER) > (?, ?, ?, ?)
             ORDER BY next_attempt_at, $ORDER
             LIMIT ?)
            UNION ALL
            (SELECT * FROM $table
             WHERE $OF_SUBSCRIPTION AND partition = ? AND next_attempt_at <= ?
             ORDER BY next_attempt_at, $ORDER
             LIMIT ?)
            UNION ALL
            ($dueFirst)
        ) AS page
        LIMIT ?
    """.trimIndent()

    /**
     * What is due after a scheduled entry (`next_attempt_at <= now`) in its partition, followed by any due entries in
     * later partitions: first the remaining scheduled entries of `after.partition` up to `now`, then [dueFirst] over
     * the partitions strictly after `after.partition`.
     * Parameters: subscription (3), partition, now, nextAttemptAt, ref (4), limit, then [dueFirst]'s parameters for
     * the later partitions, then outer limit.
     */
    val dueAfterScheduled = """
        SELECT * FROM (
            (SELECT * FROM $table
             WHERE $OF_SUBSCRIPTION AND partition = ? AND next_attempt_at <= ?
               AND (next_attempt_at, $ORDER) > (?, ?, ?, ?, ?)
             ORDER BY next_attempt_at, $ORDER
             LIMIT ?)
            UNION ALL
            ($dueFirst)
        ) AS page
        LIMIT ?
    """.trimIndent()

    /** Counts up to a bound: the service, the subscription's context and name, the bound. */
    val count = "SELECT count(*) FROM (SELECT 1 FROM $table WHERE $OF_SUBSCRIPTION LIMIT ?) AS parked"

    /**
     * Resolves an entry wherever it is parked while it is the parking of a failure time (any, when null): the key,
     * then the parking's failure time (#8949).
     */
    val resolve = "DELETE FROM $table WHERE $MATCH AND $OF_PARKING RETURNING *"

    /**
     * Resolves an entry while it is parked in a partition and is the parking of a failure time, at a revision (any,
     * when null): the key, the partition, the parking's failure time, then the revision.
     */
    val resolveIn = "DELETE FROM $table WHERE $MATCH AND partition = ? AND $OF_PARKING " +
        "AND revision = coalesce(?::bigint, revision) RETURNING *"

    /** Claims a retry: the value is the start, then the key, the revision read, and the parking's failure time. */
    val claimRetry = "UPDATE $table SET retries = retries + 1, last_retry_at = ?, $UNSCHEDULED, $NEXT_REVISION " +
        "WHERE $MATCH AND revision = ? AND $OF_PARKING RETURNING *"

    /** Marks the entry: the mark, the key, then the parking's failure time, or null for whichever is there. */
    val markRecoverable = "UPDATE $table SET recoverable = ?, $UNSCHEDULED, $NEXT_REVISION " +
        "WHERE $MATCH AND $OF_PARKING RETURNING *"

    /** Leaves a request: the request, the key, then the parking's failure time, or null for whichever is there. */
    val request = "UPDATE $table SET request = ?, $UNSCHEDULED, $NEXT_REVISION WHERE $MATCH AND $OF_PARKING RETURNING *"

    /**
     * Schedules the next attempt, or the end of a request's claim: the time, then the key, the revision read, and the
     * parking's failure time.
     */
    val schedule = "UPDATE $table SET next_attempt_at = ?, $NEXT_REVISION " +
        "WHERE $MATCH AND revision = ? AND $OF_PARKING RETURNING *"

    /**
     * Restates why the entry is parked and its retry state: the reason, the failure time, the retries, the last retry's
     * start, the spec's three columns and the mark, then the key, the revision read, and the parking's failure time.
     * The mark is the caller's statement of the entry's new state, written as given, as [markRecoverable] writes one.
     */
    val restate = """
        UPDATE $table SET reason = ?, failed_at = ?, retries = ?, last_retry_at = ?, retry_max_retries = ?,
            retry_initial_backoff_millis = ?, retry_claim_ttl_millis = ?, recoverable = ?, $UNSCHEDULED, $NEXT_REVISION
        WHERE $MATCH AND revision = ? AND $OF_PARKING RETURNING *
    """.trimIndent()

    /**
     * Replaces the retry state and revision while the entry is still at the revision and failure time read, an
     * amendment's generic path (#8969): never overwrites where the entry is parked or why, and fences by both revision
     * and failure time so a resolve and new park at revision 0 is never overwritten. A `recoverable` or a `request` a
     * later version stored, which this one read as `unknown` or as none, is kept ([KEPT_RECOVERABLE], [KEPT_REQUEST]).
     */
    val replace = "UPDATE $table SET ($RETRY_STATE, revision) = " +
        "(?, ?, ?, ?, ?, $KEPT_RECOVERABLE, $KEPT_REQUEST, ?, ?) " +
        "WHERE $MATCH AND revision = ? AND failed_at = ?"

    /** Says that an entry is held back behind whichever parking is there: the key. */
    val hold = "UPDATE $table SET $NEXT_REVISION WHERE $MATCH RETURNING *"

    /** Takes a request: the key, the revision read, and the parking's failure time. */
    val takeRequest = "UPDATE $table SET request = NULL, $NEXT_REVISION " +
        "WHERE $MATCH AND revision = ? AND $OF_PARKING RETURNING *"

    companion object {
        /**
         * The layout version of the table: an entry is keyed by service and by its subscription's context and name
         * (`subscription_context`, `subscription`), in the key and both indexes; it holds its partition, its next
         * attempt and its revision; an applied spec's claim TTL is `retry_claim_ttl_millis`, an operator's request to
         * retry `RETRY`; `skip_only` is whether the source no longer holds what the entry is parked from.
         */
        const val FORMAT = 1

        /**
         * The retry state: the automatic retries made and the start of the last one; the retry spec an
         * operator applied (null for the subscription's), its durations in milliseconds; what an operator marked it
         * and the request left for the owner of its partition, by their names; when that owner next looks at it; the
         * entry's revision ([me.ahoo.wow.spi.ledger.ParkedAggregate.revision]).
         */
        private val RETRY_COLUMNS = """
            retries integer NOT NULL DEFAULT 0,
            last_retry_at bigint,
            retry_max_retries integer,
            retry_initial_backoff_millis bigint,
            retry_claim_ttl_millis bigint,
            recoverable text NOT NULL DEFAULT 'unknown',
            request text,
            next_attempt_at bigint,
            revision bigint NOT NULL DEFAULT 0
        """.trimIndent()

        /**
         * Where an entry is parked and why: its partition, from version, reason, time, position, `skip_only`, and the
         * incarnation of the topic its position is of.
         */
        private const val PLACE = "partition, from_version, reason, failed_at, from_position, skip_only, from_incarnation"

        /** The parking an operator's amendment names, by its failure time; any parking for null. */
        private const val OF_PARKING = "failed_at = coalesce(?::bigint, failed_at)"
        private const val RETRY_STATE = "retries, last_retry_at, retry_max_retries, retry_initial_backoff_millis, " +
            "retry_claim_ttl_millis, recoverable, request, next_attempt_at"
        private const val UNSCHEDULED = "next_attempt_at = NULL"
        private const val NEXT_REVISION = "revision = revision + 1"

        private val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
        private const val ORDER = "context, aggregate, tenant_id, aggregate_id"

        /** A tenant's entries in [ORDER]: the tenant, then the rest of the key, the tenant named once. */
        private const val TENANT_ORDER = "tenant_id, context, aggregate, aggregate_id"

        /** Wire name of [Recoverable.UNKNOWN], the unset recoverability mark. */
        private val UNKNOWN_RECOVERABLE = WireNames.of(Recoverable.UNKNOWN)

        /**
         * A `recoverable` written in place of the stored one only when this version knows the stored one: a later
         * version's, which this one reads as `unknown`, is kept rather than written back as `unknown`.
         */
        private val KEPT_RECOVERABLE =
            "CASE WHEN recoverable IN (${WireNames.namesOf<Recoverable>().joinToString { "'$it'" }}) THEN ? " +
                "ELSE recoverable END"

        /**
         * A `request` written in place of the stored one only when there is none or this version knows it: a later
         * version's, which this one reads as none, is kept rather than written back as none.
         */
        private val KEPT_REQUEST =
            "CASE WHEN request IS NULL OR request IN (${WireNames.namesOf<LedgerRequest>().joinToString { "'$it'" }}) " +
                "THEN ? ELSE request END"
        private const val SUBSCRIPTION_COLUMNS = "service, subscription_context, subscription"
        private const val KEY = "$SUBSCRIPTION_COLUMNS, $ORDER"

        /** The entries of a service's subscription: the service, the subscription's context, its name. */
        private const val OF_SUBSCRIPTION = "service = ? AND subscription_context = ? AND subscription = ?"
        private const val MATCH = "$OF_SUBSCRIPTION AND context = ? AND aggregate = ? AND tenant_id = ? AND " +
            "aggregate_id = ?"
    }
}
