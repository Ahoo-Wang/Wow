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

package com.example.shared.core

/** Simulates a cross-module shared internal organization value object (#8839). */
data class DeliveryTime(val startHour: Int, val endHour: Int) {
    init {
        require(endHour > startHour) { "Delivery end hour must be after start hour." }
    }
}

object Weight {
    fun parse(raw: String): Double {
        val parsed = requireNotNull(raw.toDoubleOrNull()) { "Weight must be a valid number." }
        require(parsed > 0.0) { "Weight must be positive." }
        return parsed
    }

    fun brokenInvariant(): Nothing = error("Shared core unreachable branch.")
}
