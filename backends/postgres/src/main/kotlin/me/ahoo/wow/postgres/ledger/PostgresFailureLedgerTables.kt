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
            parking_id text COLLATE "C" NOT NULL,
            partition integer NOT NULL,
            from_version integer NOT NULL,
            reason text NOT NULL,
            failed_at bigint NOT NULL,
            from_position bigint,
            from_incarnation text,
            skip_only boolean NOT NULL DEFAULT false,
            $RETRY_COLUMNS,
            parked boolean NOT NULL DEFAULT true,
            skipped_from bigint,
            skipped_through bigint,
            awaited text,
            held_through bigint,
            CONSTRAINT "$primaryKey" PRIMARY KEY ($KEY)
        )
    """.trimIndent()

    /**
     * The table, then its indexes: on (service, subscription, partition, next attempt, then the aggregate key), which
     * answers what is due in a node's partitions in due order with no sort ([dueFirst], [dueAfterUnscheduled],
     * [dueAfterScheduled]), and on (service, subscription, tenant, then the key's context, aggregate and id), which
     * answers a tenant's listing in its order ([listTenantFirst]), the tenant being fixed, a subscription being its
     * context and name. The primary key answers [count], [parkedSubscriptions], and the other listings.
     */
    val ddls = listOf(
        ddl,
        "CREATE INDEX IF NOT EXISTS \"$dueIndex\" ON $table ($SUBSCRIPTION_COLUMNS, partition, next_attempt_at, $ORDER)",
        "CREATE INDEX IF NOT EXISTS \"$tenantIndex\" ON $table ($SUBSCRIPTION_COLUMNS, $TENANT_ORDER)",
    )

    /**
     * Inserts a new entry if absent: key (7), place (8), retry state (8), revision (1), and what it holds besides its
     * parking (5).
     */
    val insert = """
        INSERT INTO $table ($KEY, $PLACE, $RETRY_STATE, revision, $REMAINS)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT ($KEY) DO NOTHING
    """.trimIndent()

    /** Deletes an entry while its two guard fields still match: key (7), guard (2). */
    val delete = "DELETE FROM $table WHERE $MATCH AND $GUARD"

    /** Updates only the changed columns of an entry while its two guard fields still match. */
    fun update(assignments: List<String>): String =
        "UPDATE $table SET ${assignments.joinToString(", ")} WHERE $MATCH AND $GUARD"

    /**
     * Says that entries are held back, the last at a sequence, behind whichever parking is there: bumps the revision and
     * raises `held_through`, neither in an index (HOT-eligible). The sequence, then the key (7).
     */
    val hold = "UPDATE $table SET revision = revision + 1, " +
        "held_through = GREATEST(COALESCE(held_through, -1), ?) WHERE $MATCH AND parked"

    /** An entry by its key, whether or not it parks its aggregate. */
    val row = "SELECT * FROM $table WHERE $MATCH"

    val listFirst = "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND parked ORDER BY $ORDER LIMIT ?"

    val listAfter =
        "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND ($ORDER) > (?, ?, ?, ?) AND parked ORDER BY $ORDER LIMIT ?"

    /** A tenant's first page: the service, the subscription's context and name, the tenant, the limit. */
    val listTenantFirst =
        "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND tenant_id = ? AND parked ORDER BY $ORDER LIMIT ?"

    /** A tenant's next page: the key read last, the tenant, the limit. */
    val listTenantAfter = "SELECT * FROM $table WHERE $OF_SUBSCRIPTION AND ($ORDER) > (?, ?, ?, ?) " +
        "AND tenant_id = ? AND parked ORDER BY $ORDER LIMIT ?"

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
    val count = "SELECT count(*) FROM (SELECT 1 FROM $table WHERE $OF_SUBSCRIPTION AND parked LIMIT ?) AS counted"

    /**
     * Probes which of the given subscriptions hold at least one entry, whether or not it parks its aggregate, in one
     * round trip via the primary key.
     */
    val parkedSubscriptions = """
        SELECT s.ctx, s.sub
        FROM unnest(?::text[], ?::text[]) AS s(ctx, sub)
        WHERE EXISTS (
            SELECT 1 FROM $table
            WHERE service = ? AND subscription_context = s.ctx AND subscription = s.sub
        )
    """.trimIndent()

    companion object {
        /**
         * The layout version of the table: an entry is keyed by service and by its subscription's context and name
         * (`subscription_context`, `subscription`), in the key and both indexes; it holds its partition, its next
         * attempt and its revision; an applied spec's claim TTL is `retry_claim_ttl_millis`, an operator's request to
         * retry `RETRY`; `skip_only` is whether the source no longer holds what the entry is parked from; `parked` is
         * whether it holds its aggregate back, and [REMAINS] what it keeps besides, or once it does not.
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
         * Where an entry is parked and why: its parking id, partition, from version, reason, time, position,
         * `skip_only`, and the incarnation of the topic its position is of.
         */
        private const val PLACE =
            "parking_id, partition, from_version, reason, failed_at, from_position, skip_only, from_incarnation"
        private const val RETRY_STATE = "retries, last_retry_at, retry_max_retries, retry_initial_backoff_millis, " +
            "retry_claim_ttl_millis, recoverable, request, next_attempt_at"

        /**
         * Whether the entry parks its aggregate, the first ordinal and the last sequence of what was skipped (both null
         * when nothing was), what is awaited, a JSON object ([PostgresAwaitedReceipts]) no statement looks into, and the
         * last sequence held back behind its parking (null when it was told of none).
         */
        private const val REMAINS = "parked, skipped_from, skipped_through, awaited, held_through"

        private val IDENTIFIER = Regex("[a-z_][a-z0-9_]{0,62}")
        private const val ORDER = "context, aggregate, tenant_id, aggregate_id"

        /** A tenant's entries in [ORDER]: the tenant, then the rest of the key, the tenant named once. */
        private const val TENANT_ORDER = "tenant_id, context, aggregate, aggregate_id"
        private const val SUBSCRIPTION_COLUMNS = "service, subscription_context, subscription"
        private const val KEY = "$SUBSCRIPTION_COLUMNS, $ORDER"

        /** The entries of a service's subscription: the service, the subscription's context, its name. */
        private const val OF_SUBSCRIPTION = "service = ? AND subscription_context = ? AND subscription = ?"
        private const val MATCH = "$OF_SUBSCRIPTION AND context = ? AND aggregate = ? AND tenant_id = ? AND " +
            "aggregate_id = ?"
        private const val GUARD = "parking_id = ? AND revision = ?"
    }
}
