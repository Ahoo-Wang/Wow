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

package me.ahoo.wow.http

import me.ahoo.wow.query.QueryCaller
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * The request attribute that marks a peer read the internal port admitted to reveal `DISPLAY` values
 * ([me.ahoo.wow.api.wire.WowHeaders.REVEAL], [PeerRoots]); no other route sets it.
 */
internal const val REVEALS_DISPLAY: String = "me.ahoo.wow.http.revealsDisplay"

/** This caller of [request]'s read, revealing `DISPLAY` values when the peer read routes admitted it to. */
internal fun QueryCaller.revealedFor(request: ServerRequest): QueryCaller =
    if (request.attribute(REVEALS_DISPLAY).orElse(false) == true) copy(revealsDisplay = true) else this

/**
 * The request attribute that marks a peer read the internal port admitted for a caller's request, whose caller the
 * calling service vouches for ([QueryCaller.vouched], [PeerRoots], #7729); no other route sets it.
 */
internal const val VOUCHED_READER: String = "me.ahoo.wow.http.vouchedReader"

/** This caller of [request]'s read, one a calling service vouches for when the peer read routes admitted it so. */
internal fun QueryCaller.vouchedFor(request: ServerRequest): QueryCaller =
    if (request.attribute(VOUCHED_READER).orElse(false) == true) copy(vouched = true) else this
