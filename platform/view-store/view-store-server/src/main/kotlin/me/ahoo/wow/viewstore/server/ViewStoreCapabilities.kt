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

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.PlatformRoles
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.problem.Problem
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.view.ViewConfigs
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerRequest
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.bodyValueAndAwait
import org.springframework.web.reactive.function.server.coRouter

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

/**
 * Serves `GET /view-store/capabilities` with `Cache-Control: private, no-cache`, enforcing the same public-port
 * caller authentication, reserved-subject, platform-role, and own-space checks as Wow's generated routes.
 */
internal object ViewStoreCapabilitiesRoutes {
    const val PATH: String = "/view-store/capabilities"
    const val MAX_PAGE_SIZE_PROPERTY: String = "wow.query.budgets.http.max-page-size"
    const val DEFAULT_MAX_PAGE_SIZE: Int = 100
    private const val CACHE_CONTROL: String = "private, no-cache"

    fun router(
        callers: CallerResolver,
        options: WowHttpOptions,
        limits: ViewStoreCapabilityLimits,
    ): RouterFunction<ServerResponse> = coRouter {
        GET(PATH) { request -> handle(request, callers, options, limits) }
    }

    private suspend fun handle(
        request: ServerRequest,
        callers: CallerResolver,
        options: WowHttpOptions,
        limits: ViewStoreCapabilityLimits,
    ): ServerResponse {
        val caller = callers.resolve(request) ?: return problem(
            HttpStatus.UNAUTHORIZED,
            "Authentication required",
            "The request carries no credentials accepted here.",
            FrameworkCodes.AUTH_UNAUTHENTICATED,
        )
        forbiddenReason(request, caller, options.platformRoles, options.spaceHeader)?.let { detail ->
            return problem(HttpStatus.FORBIDDEN, "Forbidden", detail, FrameworkCodes.AUTH_FORBIDDEN)
        }
        val payload = WowJson.mapper.writeValueAsBytes(ViewStoreCapabilities.of(caller, limits))
        return ServerResponse.ok()
            .contentType(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.CACHE_CONTROL, CACHE_CONTROL)
            .bodyValueAndAwait(payload)
    }

    private fun forbiddenReason(
        request: ServerRequest,
        caller: Caller,
        platformRoles: PlatformRoles,
        spaceHeader: String,
    ): String? {
        if (caller.service) {
            return "The caller resolved for this request is a service identity (${caller.subject}), " +
                "which is taken on the internal port alone."
        }
        reservedSubjectReason(caller)?.let { return it }
        if (caller.tenantId != Caller.PLATFORM_TENANT) {
            platformRoles.heldBy(caller).firstOrNull()?.let { role ->
                return "The caller of tenant ${caller.tenantId} holds $role, a platform role, " +
                    "which counts only for a caller of tenant ${Caller.PLATFORM_TENANT}."
            }
        }
        val space = request.headers().firstHeader(spaceHeader)
        if (space != null && space.trim() != caller.scope.spaceId) {
            return "The caller does not act in space '${space.trim()}'."
        }
        return null
    }

    private fun reservedSubjectReason(caller: Caller): String? {
        val subject = caller.subject ?: return null
        val prefix = Caller.RESERVED_SUBJECT_PREFIXES.firstOrNull {
            subject.startsWith(it, ignoreCase = true)
        } ?: return null
        return "The caller's subject $subject starts with $prefix, which the framework reserves for its own."
    }

    private suspend fun problem(status: HttpStatus, title: String, detail: String, code: String): ServerResponse =
        Problem.of(status.value(), title, detail, code).respond()
}
