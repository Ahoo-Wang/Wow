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

package me.ahoo.wow.example.eshop.e2e.cluster

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.ForwardedHeaders
import me.ahoo.wow.client.RetryPolicy
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.client.WowClientOptions
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.example.eshop.e2e.Answer
import me.ahoo.wow.example.eshop.e2e.json
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.time.toKotlinDuration

/**
 * Who sends a request: a CoSec principal ([id], [roles]) of [tenant], whose token the gateway verifies, decides with
 * its documents (.github/ga-e2e/gateway/documents) and forwards as a CoSec-Identity header. Behind it, each eShop
 * service reads the caller from that header in CoSec's gateway mode: a principal with the role `employee` is an
 * employee (`wow.cosec.tenant-level.roles`), any other a buyer; ops reads its operators' roles the same way. The shop's
 * principals are of CoSec's default tenant, whose document holds the shop's rules; the ops operators and viewers are of
 * the platform's tenant, whose document holds ops's, since their roles are platform roles (#7510).
 */
data class Who(val id: String, val roles: List<String> = emptyList(), val tenant: String = SHOP_TENANT) {
    companion object {
        /** CoSec's default tenant, Wow's default tenant behind it, whose document holds the shop's rules. */
        const val SHOP_TENANT = "(0)"

        /** The platform's tenant, where every tenant's parked entries are and the ops roles count. */
        const val PLATFORM_TENANT = "(platform)"

        fun buyer(id: String): Who = Who(id)
        val EMPLOYEE: Who = Who("erin-employee", roles = listOf("employee"))
        val OPERATOR: Who = Who("olivia-operator", roles = listOf("ops.operator"), tenant = PLATFORM_TENANT)
        val VIEWER: Who = Who("victor-viewer", roles = listOf("ops.viewer"), tenant = PLATFORM_TENANT)
    }
}

/**
 * The CoSec access tokens of the run's principals, people all: HMAC256 with the gateway's secret, with the claims
 * CoSec's JWT verifier reads (`jti`, `sub`, `tenantId`, `roles`, an `exp` it requires, and `cosec.kind`, without which
 * it reads a workload's token).
 */
class Tokens(private val secret: String) {
    fun of(who: Who, ttl: Duration = Duration.ofHours(2)): String {
        val now = System.currentTimeMillis() / MILLIS
        val header = encode("""{"alg":"HS256","typ":"JWT"}""")
        val claims = linkedMapOf<String, Any>(
            "jti" to UUID.randomUUID().toString(),
            "sub" to who.id,
            "tenantId" to who.tenant,
            "cosec.kind" to "person",
            // Issued a little in the past: the gateway refuses an iat in its future, with no leeway, and its clock may
            // be a few milliseconds behind this one, which refused about one probe in fifty.
            "iat" to now - ISSUED_BEFORE.seconds,
            "exp" to now + ttl.seconds,
        )
        if (who.roles.isNotEmpty()) claims["roles"] = who.roles
        val payload = encode(json.writeValueAsString(claims))
        val mac = Mac.getInstance(ALGORITHM).apply { init(SecretKeySpec(secret.toByteArray(), ALGORITHM)) }
        val signature = Base64.getUrlEncoder().withoutPadding().encodeToString(
            mac.doFinal("$header.$payload".toByteArray())
        )
        return "$header.$payload.$signature"
    }

    /**
     * The CoSec-Identity header the gateway forwards for [who] once it has verified a token and permitted the request:
     * what a service behind it believes, unsigned, which is why only the gateway's pods reach a service's public port.
     */
    @OptIn(ExperimentalWowApi::class) // wow-cosec is experimental in 10.0
    fun identity(who: Who, ttl: Duration = Duration.ofHours(2)): String =
        CoSecIdentity(who.id, who.roles, tenant = who.tenant, ttl = ttl).header()

    private fun encode(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(
        text.toByteArray()
    )

    private companion object {
        const val ALGORITHM = "HmacSHA256"
        const val MILLIS = 1000

        /** How far before now a token says it was issued, which the clocks' skew never reaches. */
        val ISSUED_BEFORE: Duration = Duration.ofSeconds(30)
    }
}

/**
 * The shop as a client reaches it: through the CoSec gateway's node port (`ga.gateway`), each request with the
 * sender's token. A request that could not be sent (refused, reset, timed out) is answered with
 * [UNREACHABLE] and the reason as its body, so a fault's window counts it as a failure instead of failing the run.
 */
class Shop(private val gateway: String, private val tokens: Tokens) {
    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    /**
     * Wow's typed user-mode client over the same gateway URL and JDK [HttpClient], forwarding each request's bearer
     * token through [ForwardedHeaders] so every query and state read uses the wire contract directly (#8655).
     */
    private val client: WowClient by lazy {
        val target = URI.create(gateway)
        WowClient.user(
            UserCredential.FORWARDED,
            EndpointResolver { _, _ -> target },
            WowClientOptions(
                httpClient = http,
                timeout = TIMEOUT.toKotlinDuration(),
                retry = RetryPolicy.NONE,
            ),
        )
    }

    /** Runs a typed [Queries] read through the gateway authenticated as [who]. */
    fun <T> query(who: Who, block: suspend Queries.() -> T): T = runBlocking {
        withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer ${tokens.of(who)}"))) {
            client.queries.of(Caller.ANONYMOUS).block()
        }
    }

    fun get(path: String, who: Who?, headers: Map<String, String> = emptyMap(), timeout: Duration = TIMEOUT): Answer =
        send(HttpRequest.newBuilder(URI.create("$gateway$path")).GET(), who, headers, timeout)

    fun post(
        path: String,
        body: String,
        who: Who?,
        headers: Map<String, String> = emptyMap(),
        timeout: Duration = TIMEOUT,
    ): Answer = send(
        HttpRequest.newBuilder(URI.create("$gateway$path"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)),
        who,
        headers,
        timeout,
    )

    private fun send(request: HttpRequest.Builder, who: Who?, headers: Map<String, String>, timeout: Duration): Answer {
        who?.let { request.header("Authorization", "Bearer ${tokens.of(it)}") }
        headers.forEach { (name, value) -> request.header(name, value) }
        return try {
            val response = http.send(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString())
            Answer(response.statusCode(), response.body())
        } catch (timedOut: HttpTimeoutException) {
            Answer(UNREACHABLE, "timed out: ${timedOut.message}")
        } catch (failed: IOException) {
            Answer(UNREACHABLE, "${failed.javaClass.simpleName}: ${failed.message}")
        }
    }

    companion object {
        /** The status of a request that got no response. */
        const val UNREACHABLE = 0
        val TIMEOUT: Duration = Duration.ofSeconds(40)
    }
}
