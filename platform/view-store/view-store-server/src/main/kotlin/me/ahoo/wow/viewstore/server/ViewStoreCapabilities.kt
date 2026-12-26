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

package me.ahoo.wow.viewstore.server

import me.ahoo.wow.api.annotation.RouteMethod
import me.ahoo.wow.api.annotation.ServiceRoute
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.view.ViewConfigs

/** CRUD write capabilities for one view audience (`personal` or `shared`). */
data class AudienceCapabilities(
    val create: Boolean,
    val save: Boolean,
    val rename: Boolean,
    val delete: Boolean,
) {
    companion object {
        fun all(allowed: Boolean): AudienceCapabilities =
            AudienceCapabilities(create = allowed, save = allowed, rename = allowed, delete = allowed)
    }
}

/** Edit capability for stored system views. */
data class SystemAudienceCapabilities(
    val edit: Boolean,
)

/** Per-audience write capabilities for the view store. */
data class ViewStoreAudienceCapabilities(
    val personal: AudienceCapabilities,
    val shared: AudienceCapabilities,
    val system: SystemAudienceCapabilities,
)

/** Preference write capabilities (`reorder` and `setDefault`). */
data class PreferenceCapabilities(
    val reorder: Boolean,
    val setDefault: Boolean,
)

/** Dataset wording write capabilities. */
data class DatasetWordingCapabilities(
    val edit: Boolean,
)

/** Service limits exposed by `GET /view-store/capabilities`. */
data class ViewStoreCapabilityLimits(
    val maxPageSize: Int?,
    val maxViewConfigBytes: Int = ViewConfigs.MAX_CONFIG_BYTES,
)

/**
 * Authoritative capability snapshot returned by `GET /view-store/capabilities`, mapping 1:1 to the view engine's
 * `ViewPermissions` alongside configured service limits.
 */
data class ViewStoreCapabilities(
    val available: Boolean = true,
    val audiences: ViewStoreAudienceCapabilities,
    val changeAudience: Boolean,
    val preferences: PreferenceCapabilities,
    val datasetWording: DatasetWordingCapabilities,
    val limits: ViewStoreCapabilityLimits,
) {
    companion object {
        /**
         * Derives capabilities for [caller] from the same authorization rules enforced by [ViewStoreAuthorizer],
         * [ViewApps], and [ViewStoreRoles].
         */
        fun of(caller: Caller?, limits: ViewStoreCapabilityLimits): ViewStoreCapabilities {
            val hasApp = caller != null && ViewApps.appOf(caller) != null
            val ownerId = caller?.scope?.ownerId
            val hasPersonalOwner = hasApp && ownerId != null && !ViewStoreContext.isReserved(ownerId)
            val sharedWriter = hasApp && caller.hasRole(ViewStoreRoles.SHARED_WRITER)
            val systemWriter = hasApp &&
                caller.tenantId == ViewStoreContext.SYSTEM_TENANT_ID &&
                caller.hasRole(ViewStoreRoles.SYSTEM_WRITER)
            return ViewStoreCapabilities(
                available = true,
                audiences = ViewStoreAudienceCapabilities(
                    personal = AudienceCapabilities.all(hasPersonalOwner),
                    shared = AudienceCapabilities.all(sharedWriter),
                    system = SystemAudienceCapabilities(edit = systemWriter),
                ),
                changeAudience = hasPersonalOwner && sharedWriter,
                preferences = PreferenceCapabilities(
                    reorder = hasPersonalOwner,
                    setDefault = hasPersonalOwner,
                ),
                datasetWording = DatasetWordingCapabilities(edit = sharedWriter),
                limits = limits,
            )
        }
    }
}

/** The view store's [ViewStoreCapabilities], a service route of the context: `GET /view-store/capabilities`. */
class ViewStoreCapabilitiesRoute(private val limits: ViewStoreCapabilityLimits) {
    /**
     * Authoritative write capabilities and configured limits of the view store for the authenticated caller, aligned
     * 1:1 with [ViewStoreAuthorizer] and HTTP query limits.
     */
    @ServiceRoute(method = RouteMethod.GET, path = "capabilities")
    suspend fun capabilities(call: RouteCall): ViewStoreCapabilities =
        ViewStoreCapabilities.of(call.caller, limits)
}
