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

package me.ahoo.wow.viewstore.domain

import me.ahoo.wow.api.annotation.ErrorCode

/**
 * The codes the view store rejects a command with: the 9.x `ViewStoreErrorCodes` as 10.x rejections. A rule the 9.x
 * starter checked on the path (the scope ids, the closed routes) has no code: 10.x takes the identity from the
 * principal, and its routes are the Manifest's.
 */
object ViewStoreRejections {
    @ErrorCode(
        description = "The request is not a valid write: its config, title, preferences or wording.",
        status = 400
    )
    const val INVALID = "view-store.invalid"

    @ErrorCode(
        description = "The request's CoSec scope has no application (behind the CoSec gateway, the one it forwarded).",
        status = 400
    )
    const val APP_REQUIRED = "view-store.app-required"

    @ErrorCode(
        description = "A view is saved by an owner: a user, (shared), or (system) under (platform).",
        status = 400
    )
    const val OWNER_REQUIRED = "view-store.owner-required"

    @ErrorCode(description = "The aggregate belongs to another application, which reads as none.", status = 404)
    const val NOT_FOUND = "view-store.not-found"

    @ErrorCode(description = "A system view never moves audience: it is neither shared nor claimed.", status = 403)
    const val SYSTEM_VIEW_READ_ONLY = "view-store.system-view-read-only"

    @ErrorCode(description = "A shared dashboard shows the view, which stays shared.", status = 409)
    const val REFERENCED_BY_SHARED_DASHBOARD = "view-store.referenced-by-shared-dashboard"

    /**
     * The extension of a [REFERENCED_BY_SHARED_DASHBOARD] rejection that lists the dashboards showing the view that the
     * caller may read, and only those, each `{"id", "title"}` ([me.ahoo.wow.viewstore.domain.view.BoardReference]): its
     * problem carries it as the member `boards`, and its `detail` names them for people. A dashboard outside the
     * caller's space refuses the claim as well and is not listed, so the list is empty when only such ones show it.
     */
    const val BOARDS = "boards"
}
