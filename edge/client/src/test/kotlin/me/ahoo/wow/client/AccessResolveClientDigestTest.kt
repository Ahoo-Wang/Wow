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

package me.ahoo.wow.client

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.CredentialKind
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.time.TestTimeSource

/**
 * Contract tests for [AccessResolveClient.callerDigestOf] and cache key isolation:
 * distinct caller identities have distinct cache keys.
 */
class AccessResolveClientDigestTest {
    private val document = AggregateType("docs", "document")
    private val sha256Hex = Regex("^[0-9a-f]{64}$")

    @Test
    fun `callerDigestOf covers every declared stored field of Caller and Scope`() {
        val callerFields = Caller::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        callerFields.assert().isEqualTo(
            setOf("tenantId", "scope", "subject", "crossScope", "attributes", "service", "tenantLevel", "roles"),
        )

        val scopeFields = Scope::class.java.declaredFields
            .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
            .map { it.name }
            .toSet()
        scopeFields.assert().isEqualTo(setOf("ownerId", "spaceId"))
    }

    @Test
    fun `distinct caller identities produce distinct SHA-256 digests across field and attribute boundaries`() {
        val distinctCallers = LinkedHashMap<String, Caller>().apply {
            putAll(distinctAttributeCallers())
            putAll(distinctFieldCallers())
            putAll(distinctRoleAndSurrogateCallers())
        }

        val digestsByLabel = distinctCallers.mapValues { (_, caller) ->
            AccessResolveClient.callerDigestOf(caller).also { digest ->
                sha256Hex.matches(digest).assert().describedAs("valid SHA-256 hex").isTrue()
            }
        }

        distinctCallers.values.toSet().size.assert().isEqualTo(distinctCallers.size)
        val duplicates = digestsByLabel.entries
            .groupBy({ it.value }, { it.key })
            .filterValues { it.size > 1 }
        duplicates.assert().isEmpty()
    }

    @Test
    fun `equal caller identities produce identical digests regardless of attribute map order`() {
        val ordered = Caller.of(
            tenantId = "t-1",
            scope = Scope("alice", "s-1"),
            subject = "alice",
            crossScope = true,
            attributes = linkedMapOf(
                "departments" to listOf("sales", "finance"),
                "region" to listOf("west"),
            ),
            roles = listOf("analyst", "auditor"),
        )
        val reversed = Caller.of(
            tenantId = "t-1",
            scope = Scope("alice", "s-1"),
            subject = "alice",
            crossScope = true,
            attributes = linkedMapOf(
                "region" to listOf("west"),
                "departments" to listOf("sales", "finance"),
            ),
            roles = listOf("analyst", "auditor"),
        )
        val viaConstructor = Caller(
            tenantId = "t-1",
            scope = Scope("alice", "s-1"),
            subject = "alice",
            crossScope = true,
            attributes = linkedMapOf(
                "region" to listOf("west"),
                "departments" to listOf("sales", "finance"),
            ),
            roles = listOf("analyst", "auditor"),
        )

        ordered.assert().isEqualTo(reversed)
        ordered.assert().isEqualTo(viaConstructor)

        val digest = AccessResolveClient.callerDigestOf(ordered)
        AccessResolveClient.callerDigestOf(reversed).assert().isEqualTo(digest)
        AccessResolveClient.callerDigestOf(viaConstructor).assert().isEqualTo(digest)
        AccessResolveClient.callerDigestOf(ordered).assert().isEqualTo(digest)
    }

    @Test
    fun `randomized boundary caller identities satisfy equality-preserving distinctness`() {
        val random = Random(20260401)
        val nonBlankTokens = listOf("a", "b", "=", ";", ":", "#", "\u0000", "\u0001", "\u0002", "a=b", "a\u0000b", "-1")
        val anyTokens = nonBlankTokens + listOf("", "0", "1", "a\u0002b", "1:a;b", "\uD800", "\uD801")

        val digestToCaller = LinkedHashMap<String, Caller>()
        repeat(400) {
            val tenantId = nonBlankTokens[random.nextInt(nonBlankTokens.size)]
            val ownerId = if (random.nextBoolean()) null else nonBlankTokens[random.nextInt(nonBlankTokens.size)]
            val spaceId = if (random.nextBoolean()) null else nonBlankTokens[random.nextInt(nonBlankTokens.size)]
            val service = random.nextBoolean()
            val subject = if (!service && random.nextBoolean()) {
                null
            } else {
                nonBlankTokens[random.nextInt(nonBlankTokens.size)]
            }
            val crossScope = random.nextBoolean()
            val attrs = LinkedHashMap<String, List<String>>()
            repeat(random.nextInt(4)) {
                val key = anyTokens[random.nextInt(anyTokens.size)]
                attrs[key] = List(random.nextInt(4)) { anyTokens[random.nextInt(anyTokens.size)] }
            }
            val roles: List<String>? = when (random.nextInt(3)) {
                0 -> null
                1 -> emptyList()
                else -> List(random.nextInt(3) + 1) { anyTokens[random.nextInt(anyTokens.size)] }
            }
            val caller = Caller.of(
                tenantId = tenantId,
                scope = Scope(ownerId, spaceId),
                subject = subject,
                crossScope = crossScope,
                attributes = attrs,
                service = service,
                roles = roles,
            )
            val digest = AccessResolveClient.callerDigestOf(caller)
            val shuffled = Caller.of(
                tenantId = tenantId,
                scope = Scope(ownerId, spaceId),
                subject = subject,
                crossScope = crossScope,
                attributes = attrs.entries.shuffled(random).associate { it.key to it.value },
                service = service,
                roles = roles,
            )
            AccessResolveClient.callerDigestOf(shuffled).assert().isEqualTo(digest)

            val prior = digestToCaller.putIfAbsent(digest, caller)
            if (prior != null) {
                prior.assert().isEqualTo(caller)
            }
        }
    }

    @Test
    fun `AccessResolveClient never shares cached resolutions across distinct caller identities`() = runTest {
        val pairs = distinctCachePairs()
        val counter = AtomicInteger(0)
        FakePeer().use { peer ->
            repeat(pairs.size * 2) {
                peer.reply(grantReply("grant-${counter.incrementAndGet()}"))
            }
            val client = AccessResolveClient(
                service = "insights-service",
                endpoints = EndpointResolver.of(emptyMap(), mapOf("docs" to peer.base)),
                identityHeaders = { mapOf("CoSec-Identity" to "token") },
                timeSource = TestTimeSource(),
            )
            val req = AccessResolveRequest.of(document, "list")
            var expectedCalls = 0
            for ((label, pair) in pairs) {
                val (first, second) = pair
                val firstResult = client.resolve(first, listOf(req)).getValue(document)
                expectedCalls++
                peer.taken.size.assert().describedAs("$label first").isEqualTo(expectedCalls)

                val secondResult = client.resolve(second, listOf(req)).getValue(document)
                expectedCalls++
                peer.taken.size.assert().describedAs("$label second").isEqualTo(expectedCalls)
                firstResult.predicate.assert().describedAs("$label distinct predicates")
                    .isNotEqualTo(secondResult.predicate)

                val firstReordered = Caller.of(
                    tenantId = first.tenantId,
                    scope = first.scope,
                    subject = first.subject,
                    crossScope = first.crossScope,
                    attributes = first.attributes.entries.reversed().associate { it.key to it.value },
                    service = first.service,
                    roles = first.roles,
                    tenantLevel = first.tenantLevel,
                )
                val cached = client.resolve(firstReordered, listOf(req)).getValue(document)
                peer.taken.size.assert().describedAs("$label cached hit").isEqualTo(expectedCalls)
                cached.predicate.assert().isEqualTo(
                    AccessPredicate.Comparison(
                        AccessAttribute.single<Any, String>("tag", String::class.java),
                        AccessOperator.EQUAL,
                        listOf("grant-${expectedCalls - 1}"),
                    ),
                )
            }
        }
    }

    private fun grantReply(tag: String): Reply {
        val payload = """{"results":[{
            "aggregate":"docs.document",
            "authorized":true,
            "predicate":{"type":"comparison","attribute":"tag","valueType":"string","operator":"equal","values":["$tag"]},
            "ttlSeconds":30
        }]}"""
        return Reply(200, mapOf("Content-Type" to "application/json"), payload.toByteArray())
    }

    private fun distinctAttributeCallers(): Map<String, Caller> = linkedMapOf(
        "attr key-value shift left" to Caller.of(tenantId = "t-1", attributes = mapOf("a" to listOf("b=c"))),
        "attr key-value shift right" to Caller.of(tenantId = "t-1", attributes = mapOf("a=b" to listOf("c"))),
        "attr colon shift left" to Caller.of(tenantId = "t-1", attributes = mapOf("a:1" to listOf("b"))),
        "attr colon shift right" to Caller.of(tenantId = "t-1", attributes = mapOf("a" to listOf("1:b"))),
        "attr empty key with eq" to Caller.of(tenantId = "t-1", attributes = mapOf("" to listOf("a=b"))),
        "attr key eq with empty val" to Caller.of(tenantId = "t-1", attributes = mapOf("a=b" to listOf(""))),
        "attr empty list" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to emptyList())),
        "attr single empty string" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf(""))),
        "attr two empty strings" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("", ""))),
        "attr absent" to Caller.of(tenantId = "t-1", attributes = emptyMap()),
        "attr empty key empty list" to Caller.of(tenantId = "t-1", attributes = mapOf("" to emptyList())),
        "attr empty key empty string" to Caller.of(tenantId = "t-1", attributes = mapOf("" to listOf(""))),
        "attr entry delimiter in value" to Caller.of(tenantId = "t-1", attributes = mapOf("a" to listOf("1\u0001b=2"))),
        "attr two separate entries" to Caller.of(
            tenantId = "t-1",
            attributes = mapOf("a" to listOf("1"), "b" to listOf("2")),
        ),
        "attr value delimiter in value" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("a\u0002b"))),
        "attr two separate values" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("a", "b"))),
        "attr framing syntax in value" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("1:a;2:b;"))),
        "attr framing syntax split" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("1:a", "2:b"))),
    )

    private fun distinctFieldCallers(): Map<String, Caller> = linkedMapOf(
        "tenant NUL boundary left" to Caller.of(tenantId = "a\u0000b", scope = Scope.NONE),
        "tenant NUL boundary right" to Caller.of(tenantId = "a", scope = Scope(ownerId = "b")),
        "tenant trailing NUL" to Caller.of(tenantId = "t\u0000", scope = Scope(ownerId = "b")),
        "owner leading NUL" to Caller.of(tenantId = "t", scope = Scope(ownerId = "\u0000b")),
        "owner trailing NUL" to Caller.of(tenantId = "t", scope = Scope(ownerId = "a\u0000", spaceId = "b")),
        "space leading NUL" to Caller.of(tenantId = "t", scope = Scope(ownerId = "a", spaceId = "\u0000b")),
        "space trailing NUL" to Caller.of(tenantId = "t", scope = Scope(spaceId = "a\u0000"), subject = "b"),
        "subject leading NUL" to Caller.of(tenantId = "t", scope = Scope(spaceId = "a"), subject = "\u0000b"),
        "owner NUL boundary left" to Caller.of(tenantId = "t", scope = Scope(ownerId = "a\u0000b", spaceId = null)),
        "owner NUL boundary right" to Caller.of(tenantId = "t", scope = Scope(ownerId = "a", spaceId = "b")),
        "space NUL boundary left" to Caller.of(tenantId = "t", scope = Scope(spaceId = "a\u0000b"), subject = null),
        "space NUL boundary right" to Caller.of(tenantId = "t", scope = Scope(spaceId = "a"), subject = "b"),
        "scope owner null vs space present" to Caller.of(tenantId = "t", scope = Scope(ownerId = null, spaceId = "s")),
        "scope owner present vs space null" to Caller.of(tenantId = "t", scope = Scope(ownerId = "s", spaceId = null)),
        "scope owner NUL vs space null" to Caller.of(tenantId = "t", scope = Scope(ownerId = "\u0000", spaceId = null)),
        "scope owner null vs space NUL" to Caller.of(tenantId = "t", scope = Scope(ownerId = null, spaceId = "\u0000")),
        "subject null vs present" to Caller.of(tenantId = "t", subject = "alice"),
        "subject null" to Caller.of(tenantId = "t", subject = null),
        "subject NUL with crossScope false" to Caller.of(tenantId = "t", subject = "s\u0000true", crossScope = false),
        "subject with crossScope true" to Caller.of(tenantId = "t", subject = "s", crossScope = true),
        "subject with service false" to Caller.of(tenantId = "t", subject = "s", service = false),
        "subject with service true" to Caller.of(tenantId = "t", subject = "s", service = true),
        "subject with tenantLevel true" to Caller.of(tenantId = "t", subject = "s", tenantLevel = true),
        "subject with roles null" to Caller.of(tenantId = "t", subject = "s", roles = null),
        "subject with embedded attr framing" to Caller.of(tenantId = "t", subject = "s\u0000false\u0000false\u0001k=v"),
        "subject plus explicit attr" to Caller.of(
            tenantId = "t",
            subject = "s",
            attributes = mapOf("k" to listOf("v")),
        ),
    )

    private fun distinctRoleAndSurrogateCallers(): Map<String, Caller> = linkedMapOf(
        "unpaired surrogate D800" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("\uD800"))),
        "unpaired surrogate D801" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("\uD801"))),
        "replacement char FFFD" to Caller.of(tenantId = "t-1", attributes = mapOf("k" to listOf("\uFFFD"))),
        "roles ordered ab" to Caller.of(tenantId = "t-1", roles = listOf("analyst", "auditor")),
        "roles ordered ba" to Caller.of(tenantId = "t-1", roles = listOf("auditor", "analyst")),
        "roles joined with delimiter" to Caller.of(tenantId = "t-1", roles = listOf("analyst\u0002auditor")),
        "roles single" to Caller.of(tenantId = "t-1", roles = listOf("analyst")),
        "roles null" to Caller.of(tenantId = "t-1", roles = null),
        "roles list of empty string" to Caller.of(tenantId = "t-1", roles = listOf("")),
    )

    private fun distinctCachePairs(): List<Pair<String, Pair<Caller, Caller>>> = listOf(
        "attr-eq-shift" to (
            Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("a" to listOf("b=c"))) to
                Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("a=b" to listOf("c")))
            ),
        "empty-list-vs-empty-string" to (
            Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("k" to emptyList())) to
                Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("k" to listOf("")))
            ),
        "attr-value-control-char" to (
            Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("k" to listOf("a\u0002b"))) to
                Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("k" to listOf("a", "b")))
            ),
        "attr-entry-control-char" to (
            Caller.of(
                tenantId = "t-1",
                subject = "u-1",
                attributes = linkedMapOf("a" to listOf("1"), "b" to listOf("2")),
            ) to Caller.of(tenantId = "t-1", subject = "u-1", attributes = mapOf("a" to listOf("1\u0001b=2")))
            ),
        "field-nul-shift" to (
            Caller.of(tenantId = "t\u0000", scope = Scope(ownerId = "b"), subject = "u-1") to
                Caller.of(tenantId = "t", scope = Scope(ownerId = "\u0000b"), subject = "u-1")
            ),
        "role-order" to (
            Caller.of(tenantId = "t-1", subject = "u-1", roles = listOf("analyst", "auditor")) to
                Caller.of(tenantId = "t-1", subject = "u-1", roles = listOf("auditor", "analyst"))
            ),
        "credential-kind" to (
            Caller.of(tenantId = "t-1", subject = "u-1", credentialKind = CredentialKind.PERSON) to
                Caller.of(tenantId = "t-1", subject = "u-1", credentialKind = CredentialKind.WORKLOAD)
            ),
        "roles-unknown" to (
            Caller.of(tenantId = "t-1", subject = "u-1") to
                Caller.of(tenantId = "t-1", subject = "u-1", roles = null)
            ),
    )
}
