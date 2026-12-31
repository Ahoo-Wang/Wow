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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.schema.QueryViolation

/**
 * Shared offset-pagination window bound checks used during query admission.
 */
@InternalWowApi
object PageWindows {
    private const val PAGINATION = "pagination"

    /** Validates that `index * size` does not exceed [maxOffsetWindow]. */
    fun requirePageWindow(index: Int, size: Int, maxOffsetWindow: Int?) {
        val max = maxOffsetWindow?.toLong() ?: return
        val window = index.toLong() * size
        if (window > max) {
            throw QueryViolation.SizeOutOfRange("Storage", "page window", window, null, max, PAGINATION).rejection()
        }
    }
}
