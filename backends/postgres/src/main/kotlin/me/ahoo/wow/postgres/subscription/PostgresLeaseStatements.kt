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

package me.ahoo.wow.postgres.subscription

import me.ahoo.wow.postgres.subscription.PostgresLeaseStore.Companion.LEASES
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore.Companion.LEASE_COLUMNS
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore.Companion.MEMBERS_TABLE

/** The statements of [PostgresLeaseStore], each one autocommitted on its connection. */
internal object PostgresLeaseStatements {
    /**
     * Inserts a first lease at epoch 1, or takes over a stored one that has expired (parameter 7) or is the
     * acquirer's. The epoch stays when the acquirer still holds it live (parameter 6) and is one more otherwise.
     */
    val ACQUIRE = """
        INSERT INTO $LEASES AS l ($LEASE_COLUMNS) VALUES (?, ?, ?, ?, 1, ?)
        ON CONFLICT (service, lease_group, partition) DO UPDATE SET
            owner = excluded.owner,
            epoch = CASE WHEN l.owner = excluded.owner AND l.expires_at > ? THEN l.epoch ELSE l.epoch + 1 END,
            expires_at = excluded.expires_at
        WHERE l.expires_at <= ? OR l.owner = excluded.owner
        RETURNING $LEASE_COLUMNS
    """.trimIndent()

    /** Renews the live leases of every partition in the array (parameter 5) the owner holds. */
    val RENEW = """
        UPDATE $LEASES SET expires_at = ?
        WHERE service = ? AND lease_group = ? AND owner = ? AND partition = ANY(?) AND expires_at > ?
        RETURNING $LEASE_COLUMNS
    """.trimIndent()

    const val RELEASE = "UPDATE $LEASES SET expires_at = 0 " +
        "WHERE service = ? AND lease_group = ? AND partition = ? AND owner = ? AND expires_at > ?"

    const val OWNERS = "SELECT $LEASE_COLUMNS FROM $LEASES " +
        "WHERE service = ? AND lease_group = ? AND expires_at > ? ORDER BY partition"

    const val MEMBER_COLUMNS = "service, membership, node, address, expires_at, groups, wow_version"

    const val HEARTBEAT = "INSERT INTO $MEMBERS_TABLE ($MEMBER_COLUMNS) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (service, membership, node) " +
        "DO UPDATE SET address = excluded.address, expires_at = excluded.expires_at, groups = excluded.groups, " +
        "wow_version = excluded.wow_version"

    const val MEMBERS = "SELECT $MEMBER_COLUMNS FROM $MEMBERS_TABLE " +
        "WHERE service = ? AND membership = ? AND expires_at > ? ORDER BY node"

    const val LEAVE = "DELETE FROM $MEMBERS_TABLE WHERE service = ? AND membership = ? AND node = ?"
    const val DELETE_EXPIRED = "DELETE FROM $MEMBERS_TABLE WHERE service = ? AND membership = ? AND expires_at < ?"
}
