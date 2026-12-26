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

package me.ahoo.wow.analytics.catalog.domain

import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.reject

/**
 * Shared guard for every approver decision in the analytics catalog: a decision applies to the version of the record
 * it was decided over (`If-Match`), never to whichever version happens to be current when the request arrives.
 */
object CatalogApprovals {
    @ErrorCode(
        description = "An approval must name the version of the record it was decided over (If-Match).",
        status = 428,
    )
    const val VERSION_REQUIRED = "analytics.catalog.version-required"

    /** Rejects [command] when it names no expected version (`If-Match` missing or `*`). */
    fun requireVersion(command: Command<*>) {
        if (command.expectedVersion == null) {
            reject(
                VERSION_REQUIRED,
                "An approval must name the version of the record it was decided over (If-Match).",
            )
        }
    }
}
