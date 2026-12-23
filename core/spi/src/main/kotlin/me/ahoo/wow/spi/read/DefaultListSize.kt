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

package me.ahoo.wow.spi.read

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.result.Violation

/**
 * What a list breaks that names no limit and matches more than the [size] rows it is read with by default: those rows
 * are not every match, and nothing in a [me.ahoo.wow.api.read.RowQueries.list] would say so. Every implementation of
 * it refuses such a list with this, as `wow.query.invalid`, before its first row; the query routes, whose answer has
 * a member for it, answer `limited` instead.
 */
@InternalWowApi
fun defaultListSizeExceeded(size: Int): Violation = Violation.of(
    "limit",
    QueryErrorCodes.SIZE_OUT_OF_RANGE,
    "This list names no limit and matches more than the [$size] rows it is read with by default: name a limit, or " +
        "stream it to read every match.",
)
