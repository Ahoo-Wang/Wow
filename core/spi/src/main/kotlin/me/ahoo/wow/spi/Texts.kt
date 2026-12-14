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

package me.ahoo.wow.spi

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Truncates this string to at most [maxLength] UTF-16 code units without splitting a UTF-16 surrogate pair (#9313).
 *
 * When [maxLength] falls between the high surrogate (`this[maxLength - 1]`) and low surrogate (`this[maxLength]`) of a
 * supplementary Unicode character, the high surrogate is excluded too so the result never ends with an unpaired high
 * surrogate manufactured by truncation. Returns an empty string when [maxLength] is not positive.
 */
@InternalWowApi
fun String.truncateUtf16(maxLength: Int): String {
    if (maxLength <= 0) return ""
    if (length <= maxLength) return this
    val end = if (this[maxLength - 1].isHighSurrogate() && this[maxLength].isLowSurrogate()) {
        maxLength - 1
    } else {
        maxLength
    }
    return substring(0, end)
}
