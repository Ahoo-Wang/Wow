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

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.wire.CallWires
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Commands named by their type, to a peer described by its Manifest alone (decision D257). */
class NamedCommandTest {
    @Test
    fun `a named command's text names its type, never its body (#7658)`() {
        val command = NamedCommand("shop.locker.Unlock", WowJson.mapper.readTree("""{"locker":"l-9","pin":"1234"}"""))
        command.toString().assert().isEqualTo("NamedCommand(type=shop.locker.Unlock)")
    }

    private val peer = FakePeer()

    @AfterEach
    fun close() {
        peer.close()
    }

    private val ref = BOX.ref("t1", "b-1")
    private val alice = Caller.of(tenantId = "t1", subject = "alice")

    private fun client(
        mode: ClientMode = ClientMode.Service(
            SERVICE
        ),
        described: Set<String> = setOf("mail")
    ) =
        WowClient.open(
            mode,
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(manifestPeers = described),
            contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
        ).commands

    private fun deliver(items: String = "mug") =
        NamedCommand("mail.box.DeliverItems", WowJson.mapper.readTree("""{"items":["$items"]}"""))

    @Test
    fun `a declared command should go to its route as the caller, its body as is`(): Unit = runBlocking {
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)), Reply.json(resultOf(ref)))
        val result = client().of(alice).wait(CommandRequest.builder(ref, deliver()).wait(WaitPlan.DEFAULT).build())
        result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val (manifest, command) = peer.taken
        manifest.method.assert().isEqualTo("GET")
        manifest.path.assert().isEqualTo("/wow/manifest")
        CallWires.decode(manifest.headers.getValue(WowHeaders.CALL)).operator?.id.assert().isEqualTo("alice")
        command.path.assert().isEqualTo("/mail/box/b-1/deliver-items")
        command.body.assert().isEqualTo("""{"items":["mug"]}""")
        CallWires.decode(command.headers.getValue(WowHeaders.CALL)).operator?.id.assert().isEqualTo("alice")
    }

    @Test
    fun `the Manifest should be kept, and an alias should name its command`(): Unit = runBlocking {
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)), Reply.json(resultOf(ref)), Reply.json(resultOf(ref)))
        val commands = client().of(alice)
        commands.wait(CommandRequest.to(ref, deliver()))
        commands.wait(CommandRequest.to(ref, NamedCommand("mail.box.Deliver", WowJson.mapper.readTree("{}"))))
        peer.taken.map { it.path }.assert().containsExactly(
            "/wow/manifest",
            "/mail/box/b-1/deliver-items",
            "/mail/box/b-1/deliver-items",
        )
    }

    @Test
    fun `an undeclared command should fail before it is sent, the Manifest read again once`(): Unit = runBlocking {
        peer.reply(
            Reply.json(ManifestTree.write(MANIFEST)),
            Reply.json(resultOf(ref)),
            Reply.json(ManifestTree.write(MANIFEST))
        )
        val commands = client().of(alice)
        commands.wait(CommandRequest.to(ref, deliver()))
        assertThrownBy<Misuse.Argument> {
            runBlocking {
                commands.wait(
                    CommandRequest.to(ref, NamedCommand("mail.box.Burn", WowJson.mapper.readTree("{}")))
                )
            }
        }.hasMessageContaining("does not declare the command Burn")
        peer.taken.map { it.path }.assert().containsExactly(
            "/wow/manifest",
            "/mail/box/b-1/deliver-items",
            "/wow/manifest",
        )
        // Repeated sends of undeclared commands within the TTL must not re-fetch the Manifest (#7997).
        repeat(3) { index ->
            assertThrownBy<Misuse.Argument> {
                runBlocking {
                    commands.wait(
                        CommandRequest.to(ref, NamedCommand("mail.box.Burn$index", WowJson.mapper.readTree("{}")))
                    )
                }
            }.hasMessageContaining("does not declare the command Burn$index")
        }
        peer.taken.count { it.path == "/wow/manifest" }.assert().isEqualTo(2)
    }

    @Test
    fun `concurrent and repeated undeclared sends should share one Manifest fetch until TTL elapses`(): Unit =
        runBlocking {
            val clock = TestTimeSource()
            val http = HttpCommandCaller.client()
            try {
                val transport = HttpTransport(
                    EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
                    ClientMode.Service(SERVICE),
                    http,
                    5.seconds,
                    RetryPolicy.NONE,
                )
                val peers = ManifestPeers(setOf("mail"), transport, ttl = ManifestPeers.DEFAULT_TTL, time = clock)
                peer.reply(Reply.json(ManifestTree.write(MANIFEST)), Reply.json(ManifestTree.write(MANIFEST)))
                // Concurrent cold fetches share one HTTP call.
                val concurrent = (1..6).map {
                    async { peers.manifestOf("mail", alice, null) }
                }.awaitAll()
                concurrent.forEach { it.assert().isEqualTo(MANIFEST) }
                peer.taken.count { it.path == "/wow/manifest" }.assert().isEqualTo(1)
                // Concurrent undeclared misses refresh once, not once per caller or per request.
                val burn = NamedCommand("mail.box.Burn", WowJson.mapper.readTree("{}"))
                val misses = (1..6).map {
                    async { runCatching { peers.commandOf(burn, BOX, alice, null) }.exceptionOrNull() }
                }.awaitAll()
                misses.forEach { it.assert().isInstanceOf(Misuse.Argument::class.java) }
                peer.taken.count { it.path == "/wow/manifest" }.assert().isEqualTo(2)
                // Further undeclared sends within TTL trigger zero additional fetches.
                assertThrownBy<Misuse.Argument> {
                    runBlocking { peers.commandOf(burn, BOX, alice, null) }
                }
                peer.taken.count { it.path == "/wow/manifest" }.assert().isEqualTo(2)
                // Once TTL elapses, a newly deployed Manifest is fetched again.
                clock += ManifestPeers.DEFAULT_TTL
                val upgraded = Manifest(
                    contexts = listOf(
                        ContextManifest(
                            name = "mail",
                            aggregates = listOf(
                                AggregateManifest(
                                    name = "box",
                                    state = StateManifest("#/\$defs/mail.BoxState"),
                                    commands = listOf(
                                        CommandManifest(
                                            name = "Burn",
                                            schema = "#/\$defs/mail.Burn",
                                            routes = CommandRoutes.of("mail", "box", "Burn", Creation.NONE),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                )
                peer.reply(Reply.json(ManifestTree.write(upgraded)))
                peers.commandOf(burn, BOX, alice, null).name.assert().isEqualTo("Burn")
                peer.taken.count { it.path == "/wow/manifest" }.assert().isEqualTo(3)
            } finally {
                http.close()
            }
        }

    @Test
    fun `a user-mode command should forward the end user's credential, and its refusal should pass through`(): Unit =
        runBlocking {
            val rejected = resultOf(
                ref,
                CommandResult.Status.REJECTED,
                ErrorInfo("wow.auth.forbidden", "alice may not.")
            )
            peer.reply(
                Reply.json(ManifestTree.write(MANIFEST)),
                Reply.problem(
                    403,
                    mapOf("code" to "wow.auth.forbidden", "detail" to "alice may not.", "result" to rejected)
                ),
            )
            val exception = assertThrownBy<CommandRejectedException> {
                runBlocking(ForwardedHeaders(mapOf("Authorization" to "Bearer alice"))) {
                    client(ClientMode.User(UserCredential.FORWARDED)).of(alice).wait(CommandRequest.to(ref, deliver()))
                }
            }.actual()
            exception.code.assert().isEqualTo("wow.auth.forbidden")
            peer.taken.forEach { it.headers["Authorization"].assert().isEqualTo("Bearer alice") }
            peer.taken.forEach { it.headers.containsKey(WowHeaders.CALL).assert().isFalse() }
        }

    @Test
    fun `a named command should go only to a peer described by its Manifest, and only to its own aggregate`(): Unit =
        runBlocking {
            assertThrownBy<Misuse.Argument> {
                runBlocking { client(described = setOf("other")).wait(CommandRequest.to(ref, deliver())) }
            }.hasMessageContaining("not described by its Manifest")
            assertThrownBy<Misuse.Argument> {
                runBlocking {
                    client().wait(
                        CommandRequest.to(ref, NamedCommand("mail.drawer.DeliverItems", WowJson.mapper.readTree("{}")))
                    )
                }
            }.hasMessageContaining("is not one of mail.box")
            peer.taken.assert().isEmpty()
        }

    @Test
    fun `the Manifest of a peer described by it should be read as the caller and kept`(): Unit = runBlocking {
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)))
        val client = WowClient.openService(
            SERVICE,
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(manifestPeers = setOf("mail")),
            contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
        )
        client.manifestPeers.assert().containsExactly("mail")
        client.manifestOf("mail", alice).assert().isEqualTo(MANIFEST)
        client.manifestOf("mail", alice).assert().isEqualTo(MANIFEST)
        peer.taken.single().path.assert().isEqualTo("/wow/manifest")
        CallWires.decode(
            peer.taken.single().headers.getValue(WowHeaders.CALL)
        ).operator?.id.assert().isEqualTo("alice")
        assertThrownBy<Misuse.Argument> { runBlocking { client.manifestOf("other", alice) } }
            .hasMessageContaining("not described by its Manifest")
        // In user mode, from the public port with the forwarded credential: no root is asserted.
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)))
        val user = WowClient.user(
            UserCredential.FORWARDED,
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(manifestPeers = setOf("mail")),
        )
        user.manifestPeers.assert().containsExactly("mail")
        withContext(ForwardedHeaders(mapOf("Authorization" to "Bearer alice"))) { user.manifestOf("mail", alice) }
            .assert().isEqualTo(MANIFEST)
        peer.taken.last().headers.containsKey(WowHeaders.CALL).assert().isFalse()
        val plain = WowClient.service("console", EndpointResolver.NONE)
        plain.manifestPeers.assert().isEmpty()
        assertThrownBy<Misuse.Argument> { runBlocking { plain.manifestOf("mail", alice) } }
            .hasMessageContaining("not described by its Manifest")
    }

    @Test
    fun `a peer's Manifest that cannot be read should fail the send, naming the id its request gave (#10682)`() {
        val unread = Reply.problem(503, mapOf("code" to "wow.auth.unavailable", "retry" to "none"))
        val commands = client().of(alice)

        /** The id the exception of [command] names, sent with [requestId], whose Manifest is not read. */
        fun named(command: NamedCommand, requestId: String?): String? = caught<WowProblemException> {
            runBlocking { commands.wait(CommandRequest.builder(ref, command).requestId(requestId).build()) }
        }.also { it.message.assert().contains("The Manifest of mail") }.requestId
        peer.reply(unread)
        // The command of an attempt before may have committed under it: whoever keeps the id an exception names has it.
        named(deliver(), "mine").assert().isEqualTo("mine")
        named(deliver(), null).assert().isNull()
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)), Reply.json(resultOf(ref)), unread)
        runBlocking { commands.wait(CommandRequest.to(ref, deliver())) }
        named(NamedCommand("mail.box.Burn", WowJson.mapper.readTree("{}")), "mine").assert().isEqualTo("mine")
    }

    @Test
    fun `a peer Manifest answered 200 with a body that is no Manifest ends as wow-query-failed naming the peer and request id (#11022)`():
        Unit = runBlocking {
        val bodies = listOf(
            "sign-in page" to Reply(200, mapOf("Content-Type" to "text/html"), "<html>Sign in</html>".toByteArray()),
            "array" to Reply(200, mapOf("Content-Type" to "application/json"), "[1]".toByteArray()),
            "non-manifest object" to Reply(200, mapOf("Content-Type" to "application/json"), """{"a":1}""".toByteArray()),
            "null" to Reply(200, mapOf("Content-Type" to "application/json"), "null".toByteArray()),
            "empty" to Reply(200, mapOf("Content-Type" to "application/json"), ByteArray(0)),
            "newer format" to Reply(200, mapOf("Content-Type" to "application/json"), """{"format":2}""".toByteArray()),
            "overflowing format" to
                Reply(200, mapOf("Content-Type" to "application/json"), """{"format":1e2147483648}""".toByteArray()),
        )
        val wowClient = WowClient.openService(
            SERVICE,
            EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
            WowClientOptions(manifestPeers = setOf("mail")),
            contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
        )
        val commands = wowClient.commands.of(alice)
        bodies.forEach { (label, reply) ->
            peer.taken.clear()
            peer.reply(reply)
            val fromCommand = caught<WowProblemException> {
                runBlocking {
                    commands.wait(CommandRequest.builder(ref, deliver()).requestId("req-7").build())
                }
            }
            fromCommand.code.assert().describedAs(label).isEqualTo(FrameworkCodes.QUERY_FAILED)
            fromCommand.status.assert().describedAs(label).isEqualTo(502)
            fromCommand.retry.assert().describedAs(label).isEqualTo(RetryAdvice.NONE)
            fromCommand.requestId.assert().describedAs(label).isEqualTo("req-7")
            fromCommand.message.assert().describedAs(label).contains("The Manifest of mail")
            fromCommand.cause.assert().describedAs(label).isNotNull()
            peer.taken.map { it.path }.assert().describedAs(label).containsExactly("/wow/manifest")

            peer.taken.clear()
            peer.reply(reply)
            val fromManifest = caught<WowProblemException> {
                runBlocking { wowClient.manifestOf("mail", alice) }
            }
            fromManifest.code.assert().describedAs(label).isEqualTo(FrameworkCodes.QUERY_FAILED)
            fromManifest.status.assert().describedAs(label).isEqualTo(502)
            fromManifest.retry.assert().describedAs(label).isEqualTo(RetryAdvice.NONE)
            fromManifest.requestId.assert().describedAs(label).isNull()
            fromManifest.message.assert().describedAs(label).contains("The Manifest of mail")
            fromManifest.cause.assert().describedAs(label).isNotNull()
        }
        // Failed reads are not cached: a valid Manifest afterwards succeeds cleanly.
        peer.taken.clear()
        peer.reply(Reply.json(ManifestTree.write(MANIFEST)), Reply.json(resultOf(ref)))
        commands.wait(CommandRequest.to(ref, deliver())).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        peer.taken.map { it.path }.assert().containsExactly("/wow/manifest", "/mail/box/b-1/deliver-items")
    }

    @Test
    fun `a peer's Manifest accepts future x-wow extensions and refuses plain keywords naming the context (#10490)`(): Unit =
        runBlocking {
            val withLaterWow = Manifest(
                contexts = MANIFEST.contexts,
                defs = mapOf(
                    "mail.BoxState" to mapOf(
                        "type" to "object",
                        "x-wow-later" to true,
                        "properties" to mapOf(
                            "secret" to mapOf(
                                "type" to "string",
                                "x-wow-sensitive" to mapOf("level" to "later", "futureNote" to true),
                            ),
                            "ref" to mapOf(
                                "type" to "string",
                                "x-wow-reference" to mapOf("aggregate" to "order", "futureFlag" to true),
                            ),
                        ),
                    ),
                ),
            )
            peer.reply(Reply.json(ManifestTree.write(withLaterWow)))
            val client = WowClient.openService(
                SERVICE,
                EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
                WowClientOptions(manifestPeers = setOf("mail")),
                contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
            )
            client.manifestOf("mail", alice).assert().isEqualTo(withLaterWow)

            val withPlainUnknown = Manifest(
                contexts = MANIFEST.contexts,
                defs = mapOf(
                    "mail.BoxState" to mapOf(
                        "type" to "object",
                        "patternProperties" to mapOf("^x-" to mapOf("type" to "string")),
                    ),
                ),
            )
            peer.reply(Reply.json(ManifestTree.write(withPlainUnknown)))
            val strict = WowClient.openService(
                SERVICE,
                EndpointResolver.of(mapOf("mail" to peer.base), mapOf("mail" to peer.base)),
                WowClientOptions(manifestPeers = setOf("mail")),
                contracts = contractOf(BOX, HttpCommandClientTest.DeliverItems::class.java),
            )
            val failure = caught<WowProblemException> {
                runBlocking { strict.manifestOf("mail", alice) }
            }
            failure.code.assert().isEqualTo(FrameworkCodes.QUERY_FAILED)
            failure.status.assert().isEqualTo(502)
            failure.message.assert().contains("The Manifest of mail")
            failure.cause.assert().isInstanceOf(IllegalArgumentException::class.java)
            failure.cause?.message.assert().contains("patternProperties")
        }

    @Test
    fun `a command object to a peer described by its Manifest should be a configuration error`(): Unit = runBlocking {
        assertThrownBy<Misuse.State> {
            runBlocking { client().wait(CommandRequest.to(ref, HttpCommandClientTest.DeliverItems(listOf("mug")))) }
        }.hasMessageContaining("send it a NamedCommand")
    }

    @Test
    fun `a named command should have a full type, and equal another of its type and body`() {
        assertThrownBy<IllegalArgumentException> { NamedCommand("box.Deliver", WowJson.mapper.readTree("{}")) }
        val command = deliver()
        command.name.assert().isEqualTo("DeliverItems")
        command.aggregateType.assert().isEqualTo("mail.box")
        command.assert().isEqualTo(deliver())
        command.hashCode().assert().isEqualTo(deliver().hashCode())
        command.assert().isNotEqualTo(deliver("cup"))
        command.toString().assert().contains("mail.box.DeliverItems")
    }

    private companion object {
        const val SERVICE = "basket-service"

        val MANIFEST = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "mail",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "box",
                            state = StateManifest("#/\$defs/mail.BoxState"),
                            commands = listOf(
                                CommandManifest(
                                    name = "DeliverItems",
                                    aliases = listOf("Deliver"),
                                    schema = "#/\$defs/mail.DeliverItems",
                                    routes = CommandRoutes.of("mail", "box", "DeliverItems", Creation.NONE),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }
}
