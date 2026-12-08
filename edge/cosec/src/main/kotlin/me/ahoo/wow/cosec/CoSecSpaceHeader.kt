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

package me.ahoo.wow.cosec

import me.ahoo.cosec.runtime.http.CoSecParameters
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.http.WowHttpOptions

/**
 * CoSec's space header (`CoSec-Space-Id`) as the host's own-space header in place of `Wow-Space`: on a CoSec host
 * CoSec validates space membership and resolves the principal's roles in that space (or behind a CoSec gateway, the
 * gateway forwards the validated space in `CoSec-Identity`), so `CoSec-Space-Id` is the one header that selects a
 * caller's own space and the one the host's OpenAPI document lists.
 */
@InternalWowApi
object CoSecSpaceHeader {
    const val HEADER: String = CoSecParameters.SPACE_ID

    /** [options] with `CoSec-Space-Id` as its [WowHttpOptions.spaceHeader]. */
    @JvmStatic
    fun applyTo(options: WowHttpOptions): WowHttpOptions =
        if (options.spaceHeader == HEADER) options else options.copyWith(spaceHeader = HEADER)
}
