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

import me.ahoo.wow.api.annotation.InternalWowApi
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.env.Environment
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * Whether this host believes the `CoSec-Identity` of a request it serves. It governs both uses of the header:
 * forwarding it to another service in a call made while serving the request, and reading the caller from it on the
 * internal `POST /wow/internal/access/resolve` route. CoSec's settings say so: behind a CoSec gateway
 * (`cosec.pipeline.mode=gateway`), or as a host that takes its callers from a forwarded identity
 * (`cosec.pipeline.caller=forwarded-identity`), each under the operator's statement of who can reach it. On any other
 * host the header is the client's own, which the host does not read: nothing forwards it, unless the operator lists it
 * in `wow.peer.forwarded-headers`.
 */
@InternalWowApi
object IdentityRelaying {
    /** `gateway` and `forwarded-identity`, by their [letters]. */
    private const val GATEWAY = "gateway"
    private const val FORWARDED_IDENTITY = "forwardedidentity"

    /** Whether the host of [environment] takes its callers from the `CoSec-Identity` of their requests. */
    fun believesIdentity(environment: Environment): Boolean =
        behindGateway(environment) ||
            (
                cosecEnabled(environment) &&
                    letters(environment.getProperty(COSEC_PIPELINE_CALLER)) == FORWARDED_IDENTITY
                )

    /** Whether the host of [environment] runs behind a CoSec gateway, which decides its requests. */
    fun behindGateway(environment: Environment): Boolean =
        cosecEnabled(environment) && letters(environment.getProperty(COSEC_PIPELINE_MODE)) == GATEWAY

    private fun cosecEnabled(environment: Environment): Boolean =
        environment.getProperty(COSEC_ENABLED, "true").equals("true", ignoreCase = true)

    /** An enum constant of CoSec's as [value] spells it: its letters and digits alone, as Spring Boot binds one. */
    private fun letters(value: String?): String = value.orEmpty().filter(Char::isLetterOrDigit).lowercase()

    /** [believesIdentity], as a condition of a bean. */
    internal class Believed : Condition {
        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            believesIdentity(context.environment)
    }
}
