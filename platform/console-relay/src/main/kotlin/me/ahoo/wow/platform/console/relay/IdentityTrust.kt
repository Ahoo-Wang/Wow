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

package me.ahoo.wow.platform.console.relay

import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.core.env.Environment

/**
 * Determines whether a platform relay may forward a request's `CoSec-Identity` header to upstream services.
 *
 * A server believes `CoSec-Identity` only when CoSec is enabled and runs behind a CoSec gateway
 * (`cosec.pipeline.mode=gateway`) or resolves callers from a forwarded identity
 * (`cosec.pipeline.caller=forwarded-identity`). The Insights dataset BFF additionally honors an explicit operator
 * statement in `wow.peer.forwarded-headers`.
 */
object IdentityTrust {
    /** The forwarded identity header written by a CoSec gateway. */
    const val IDENTITY_HEADER: String = "CoSec-Identity"

    private const val COSEC_ENABLED = "cosec.enabled"
    private const val COSEC_PIPELINE_MODE = "cosec.pipeline.mode"
    private const val COSEC_PIPELINE_CALLER = "cosec.pipeline.caller"
    private const val PEER_FORWARDED_HEADERS = "wow.peer.forwarded-headers"

    private const val GATEWAY = "gateway"
    private const val FORWARDED_IDENTITY = "forwardedidentity"

    /** Whether the server of [environment] takes its callers from `CoSec-Identity`. */
    fun believes(environment: Environment): Boolean =
        behindGateway(environment) ||
            (cosecEnabled(environment) && letters(environment.getProperty(COSEC_PIPELINE_CALLER)) == FORWARDED_IDENTITY)

    /**
     * Whether a dataset BFF in [environment] may forward `CoSec-Identity`: either [believes] holds, or the operator
     * explicitly listed `CoSec-Identity` in `wow.peer.forwarded-headers`.
     */
    fun believesOrForwards(environment: Environment): Boolean =
        believes(environment) || forwardsIdentity(environment)

    private fun behindGateway(environment: Environment): Boolean =
        cosecEnabled(environment) && letters(environment.getProperty(COSEC_PIPELINE_MODE)) == GATEWAY

    private fun cosecEnabled(environment: Environment): Boolean =
        environment.getProperty(COSEC_ENABLED, "true").equals("true", ignoreCase = true)

    private fun forwardsIdentity(environment: Environment): Boolean =
        Binder.get(environment)
            .bind(PEER_FORWARDED_HEADERS, Bindable.listOf(String::class.java))
            .orElse(emptyList())
            .orEmpty()
            .any { it.trim().equals(IDENTITY_HEADER, ignoreCase = true) }

    private fun letters(value: String?): String = value.orEmpty().filter(Char::isLetterOrDigit).lowercase()
}
