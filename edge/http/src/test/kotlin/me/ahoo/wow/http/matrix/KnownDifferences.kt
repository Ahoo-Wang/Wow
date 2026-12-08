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

import me.ahoo.wow.test.matrix.KnownDifference

/** The cells of the entry matrix that answer otherwise on `main`, by the issue that holds each (#7610). */
object KnownDifferences {
    val ALL: List<KnownDifference<EntryAnswer>> = listOf(
        // The test DSL's aggregate specification decides a governed aggregate's command on the sender's own scope, not
        // the one it acts in, as a node does (#8520).
        KnownDifference(
            TenantTypeRows.OTHER_TENANT_OWNER_POLICY.key,
            EntryColumn.TEST_DSL_AGGREGATE_SPEC.key,
            8520,
            EntryAnswer.Refused(
                "wow.aggregate.forbidden",
                "shop.cart/acme/c-1 would be out of the reach of the command's caller",
            ),
        ),
    )
}
