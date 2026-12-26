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

package me.ahoo.wow.spring.boot.security

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.DevelopmentHeaders.APP
import me.ahoo.wow.api.wire.DevelopmentHeaders.OWNER
import me.ahoo.wow.api.wire.DevelopmentHeaders.ROLES
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.http.caller.CallerResolver
import org.springframework.web.reactive.function.server.ServerRequest

/**
 * The host's callers in a development profile (a profile of `wow.dev-profiles`), when the application has no
 * `CallerResolver` and CoSec is off: the caller the request's identity headers ([DevelopmentHeaders]) name, so a
 * service runs and is tried out at every caller level without an identity provider. Any client sets these headers, so
 * the host wires it only when a development profile is active: outside one, it never does.
 *
 * - [USER]: the caller's subject. Without it, the request is the anonymous caller of [defaultTenant], which has no owner
 *   and is not tenant-level, and the other identity headers are ignored but [APP].
 * - [OWNER]: the owner of its scope, an owner-level caller that reads and writes its own aggregates alone; without it,
 *   this resolver states a tenant-level caller ([Caller.tenantLevel]). The owner is never the user unless the header
 *   says so.
 * - [ROLES]: its roles, comma-separated, its [Caller.roles].
 * - [TENANT]: its tenant; [defaultTenant] (`wow.tenant.default`) without it.
 * - [APP]: the application it calls in, its standard attribute [Caller.APP], which the edge records as each command's
 *   request fact `app_id`; CoSec's resolver takes the one CoSec authorized instead. The anonymous caller keeps it too.
 *
 * A client writes a caller as these headers with its development credential (`UserCredential.DEVELOPMENT` of
 * `wow-client`), as a test server's typed clients do.
 *
 * The constructor is internal to Wow: only the host wires it under an active development profile, so an application
 * cannot register it in production by mistake.
 */
class DevelopmentCallerResolver @InternalWowApi constructor(
    private val defaultTenant: String = Caller.DEFAULT_TENANT,
) : CallerResolver {
    private val anonymous = if (defaultTenant == Caller.DEFAULT_TENANT) Caller.ANONYMOUS else Caller(defaultTenant)

    override suspend fun resolve(request: ServerRequest): Caller {
        val headers = request.headers()
        val app = headers.firstHeader(APP).value()?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty()
        val user = headers.firstHeader(USER).value()
        if (user == null) {
            val ignored = IDENTITY.filter { headers.firstHeader(it) != null }
            if (ignored.isNotEmpty()) {
                logger.debug { "No $USER header: the anonymous caller, ignoring ${ignored.joinToString()}." }
            }
            return if (app.isEmpty()) anonymous else Caller.of(tenantId = defaultTenant, attributes = app)
        }
        val roles = headers.firstHeader(ROLES)?.split(',')?.mapNotNull { it.value() }.orEmpty()
        val owner = headers.firstHeader(OWNER).value()
        return Caller.of(
            tenantId = headers.firstHeader(TENANT).value() ?: defaultTenant,
            scope = owner?.let { Scope(ownerId = it) } ?: Scope.NONE,
            subject = user,
            attributes = app,
            roles = roles,
            tenantLevel = owner == null,
        )
    }

    private fun String?.value(): String? = this?.trim()?.ifEmpty { null }

    private companion object {
        /** The identity headers that only name a caller with [USER]. */
        val IDENTITY = listOf(OWNER, ROLES, TENANT)

        val logger = KotlinLogging.logger {}
    }
}
