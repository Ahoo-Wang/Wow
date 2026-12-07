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

package me.ahoo.wow.http.matrix

import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.matrix.EntryAnswer.Refused
import me.ahoo.wow.test.matrix.KnownDifference

/** The cells of the entry matrix that answer otherwise on `main`, by the issue that holds each (#7610). */
object KnownDifferences {
    /** The cross-scope refusal of admission. */
    private val ACT_REFUSAL = Refused(FrameworkCodes.AUTH_FORBIDDEN, "The caller may not act in another scope.")

    private fun listed(row: EntryCase, column: EntryColumn, issue: Int, answer: EntryAnswer) =
        KnownDifference(row.key, column.key, issue, answer)

    val ALL: List<KnownDifference<EntryAnswer>> = listOf(
        // #7740: both ends decide a relayed caller's request (#7676), and the relaying service, which does not reserve
        // the cart's targets, refuses one to a caller without reach before the cart's service is asked.
        listed(ReservedRows.NO_TENANT_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(PlatformRows.RESERVED_FROM_ANOTHER_TENANT, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(ReservedRows.OWN_TENANT_OMITTED_WITHOUT_REACH, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(
            ReservedRows.NO_TENANT_OWN_TENANT_NAMED_WITHOUT_REACH,
            EntryColumn.COMMAND_TOPIC_RELAY,
            7740,
            ACT_REFUSAL,
        ),
        listed(IdentityRows.FIXED_SHARED_OWN_TENANT, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
        listed(IdentityRows.FIXED_SHARED, EntryColumn.COMMAND_TOPIC_RELAY, 7740, ACT_REFUSAL),
    )
}
