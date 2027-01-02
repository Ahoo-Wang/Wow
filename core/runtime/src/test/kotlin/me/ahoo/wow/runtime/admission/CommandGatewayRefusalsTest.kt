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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.id.AggregateIdGenerator
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What admission refuses or reshapes before a command runs: identity sources, the authorizer, bodies that do not
 * decode or carry NUL characters, ids over 256 characters, unhandled types, validators and transformers; and that a
 * creation it refuses was given no id, so nothing was claimed for it, nor read unless its validators refused it.
 */
class CommandGatewayRefusalsTest : CommandGatewayFixtures() {
    /** What admission asked of the log for the id of a creation that names none: its lookups and its claims. */
    private val lookups = CopyOnWriteArrayList<String>()
    private val claims = CopyOnWriteArrayList<String>()

    private val recording = object : CommittedRequests {
        override suspend fun find(
            ref: AggregateRef,
            requestId: String,
            sourceAppendId: String?,
        ): RequestAnswer = RequestAnswer.Free.also { lookups += requestId }

        override suspend fun find(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            sourceAppendId: String?,
        ): RequestAnswer = RequestAnswer.Free.also { lookups += requestId }

        override suspend fun claim(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim = claim.also { claims += requestId }

        override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

        override fun partitions(type: AggregateType): Int = log.partitions
    }

    /** A generator that cannot aim at a partition, as a domain's own or CosId's: each creation's id is claimed. */
    private val drawing = AtomicInteger().let { drawn ->
        IdGenerators(aggregates = AggregateIdGenerator { "${it.name}-${drawn.incrementAndGet()}" })
    }

    @Test
    fun `conflicting or missing identity sources are refused as malformed`(): Unit = runBlocking {
        val gateway = gateway()
        gateway.execute(request(headers = mapOf("Wow-Tenant-Id" to "other")))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request(headers = mapOf("wow.owner" to "bob"))).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        // A rejection's stream records its rejection under wow.rejection.*: no request may set it.
        gateway.execute(request(headers = mapOf(EventStreamRecord.REJECTION_CODE to "forged")))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request(requestId = " ")).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request(aggregateId = " ")).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        // "(none)" stands for an id not chosen yet: no caller names it.
        gateway.execute(request(aggregateId = AggregateRef.UNASSIGNED)).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request().copyWith(expectedVersion = -1)).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        val missing = gateway.execute(request(command = "Checkout", body = "{}", aggregateId = null))
        missing.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        missing.ref.id.assert().isEqualTo(CommandGateway.UNADDRESSED)
        decided.assert().isEmpty()
        // A request fact outside the framework's namespace travels with the command.
        gateway.execute(request(headers = mapOf("CoSec-App-Id" to "app"))).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `the authorizer sees the action before the body is decoded`(): Unit = runBlocking {
        val actions = CopyOnWriteArrayList<CommandAction>()
        val denying = CommandAuthorizer { caller, action ->
            actions += action
            if (caller == bob) Authorization.Denied("Bob may not add items.") else Authorization.Allowed
        }
        val gateway = gateway(authorizer = denying)
        gateway.execute(request(caller = bob, body = "{not json")).assertRefused(FrameworkCodes.AUTH_FORBIDDEN)
        actions.single().also {
            it.type.name.assert().isEqualTo("shop.cart.AddItem")
            it.ref.assert().isEqualTo(model.type.ref(TENANT, "cart-1"))
            it.scope.assert().isEqualTo(bob.scope)
            it.creation.assert().isEqualTo(Creation.ALLOWED)
        }
        val coded = gateway(authorizer = { _, _ -> Authorization.Denied("No.", "shop.cart.closed") })
        coded.execute(request()).assertRefused("shop.cart.closed")
        decided.assert().isEmpty()
    }

    @Test
    fun `a gateway without an authorizer allows every action and says none decides the operational ones`(): Unit = runBlocking {
        val bare = CommandGateway(
            ModelRegistry(listOf(model)),
            mapOf(CONTEXT to coordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
        )
        bare.decidesOperational.assert().isFalse()
        bare.execute(request()).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        // An authorizer that allows everything decides no operational command: the public port still refuses them.
        gateway(authorizer = CommandAuthorizer.ALLOW_ALL).decidesOperational.assert().isFalse()
        // One that decides them, alone or among others, is left to decide.
        val operators = CommandAuthorizer.operational { _, _ -> Authorization.Allowed }
        gateway(authorizer = operators).decidesOperational.assert().isTrue()
        gateway(authorizer = CommandAuthorizer.allOf(listOf(CommandAuthorizer.ALLOW_ALL, operators)))
            .decidesOperational.assert().isTrue()
    }

    @Test
    fun `a body that does not decode as the command is malformed, naming the property and why`(): Unit = runBlocking {
        val gateway = gateway()
        suspend fun malformed(body: String, vararg violations: Violation) = gateway.execute(request(body = body)).run {
            assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            error!!.message.assert().isEqualTo("The body is not a $CONTEXT.cart.AddItem.")
            error!!.violations.assert().describedAs(body).containsExactly(*violations)
        }
        // Not JSON, or no value: nothing to name.
        malformed("{not json")
        malformed("null")
        malformed("""{"quantity":2}""", Violation.of("sku", "wrong-kind", "A value is required, given none."))
        malformed(
            """{"sku":"apple","quantity":"many"}""",
            Violation.of("quantity", "wrong-kind", "Expected an integer, given a string."),
        )
        malformed(
            """{"sku":"apple","quantity":1.5}""",
            Violation.of("quantity", "wrong-kind", "Expected an integer, given a number."),
        )
        malformed(
            """{"sku":"apple","quantity":2147483648}""",
            Violation.of("quantity", "out-of-range", "Out of range: -2147483648 to 2147483647."),
        )
        // A property the command does not have is refused, a typo of an optional one first: it would take its default.
        malformed(
            """{"sku":"apple","Quantity":5}""",
            Violation.of("Quantity", "unknown-property", "Not a property of its type."),
        )
        // A property given twice is refused where a plain read keeps the last.
        malformed(
            """{"sku":"apple","quantity":1,"sku":"pear"}""",
            Violation.of("sku", "duplicate-property", "Given more than once in its object."),
        )
        malformed(
            """["apple"]""",
            Violation.of("", "invalid-format", "Not a valid value of its type, given an array."),
        )
        // A tree is read as its text is.
        val quantity = JsonMapper.builder().build().readTree("""{"sku":"pear","quantity":true}""")
        gateway.execute(request().copyWith(body = CommandBody.Tree(quantity))).error!!.violations.assert()
            .containsExactly(Violation.of("quantity", "wrong-kind", "Expected an integer, given a boolean."))
        decided.assert().isEmpty()
        val tree = JsonMapper.builder().build().readTree("""{"sku":"pear","quantity":3}""")
        gateway.execute(request().copyWith(body = CommandBody.Tree(tree))).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `a command's getter-only collection should be filled from its body`(): Unit = runBlocking {
        gateway().execute(request("AddSkus", """{"skus":["apple","pear"]}""", wait = WaitPlan.COMMITTED)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        skus.assert().containsExactly("apple", "pear")
    }

    @Test
    fun `a body that writes a NUL character in a string or a key is malformed`(): Unit = runBlocking {
        // Finding A2-7: PostgreSQL's jsonb refuses it and MongoDB keeps it; no backend sees it now.
        val gateway = gateway()
        gateway.execute(request(body = """{"sku":"a\u0000b"}""")).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(
            request(body = """{"sku":"apple","x\u0000":1}""")
        ).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        val mapper = JsonMapper.builder().build()
        val nested = mapper.readTree("""{"sku":"apple","tags":[{"k":"\u0000"}]}""")
        gateway.execute(
            request().copyWith(body = CommandBody.Tree(nested))
        ).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        val key = mapper.readTree("""{"sku":"apple","meta":{"\u0000":1}}""")
        gateway.execute(
            request().copyWith(body = CommandBody.Tree(key))
        ).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        decided.assert().isEmpty()
        // An escaped backslash before u0000 is the text "\u0000", not the character.
        gateway.execute(request(body = """{"sku":"a\\u0000b"}""", wait = WaitPlan.COMMITTED)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        val text = mapper.readTree("""{"sku":"a\\u0000b","quantity":1}""")
        gateway.execute(request(wait = WaitPlan.COMMITTED).copyWith(body = CommandBody.Tree(text))).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        AdmissionLimits.writesNul("\\u000".toByteArray()).assert().isFalse()
    }

    @Test
    fun `a body in another encoding than UTF-8 is malformed, whatever it writes`(): Unit = runBlocking {
        // #7701: a reader detects UTF-16 and UTF-32 from their zero bytes, where the NUL scan reads UTF-8 bytes alone.
        val gateway = gateway()
        val escaped = """{"sku":"a\\u0000b"}"""
        val plain = """{"sku":"apple"}"""
        for (charset in listOf(Charsets.UTF_16BE, Charsets.UTF_16LE, Charsets.UTF_16, Charset.forName("UTF-32"))) {
            for (json in listOf(escaped, plain)) {
                val refused = gateway.execute(request().copyWith(body = CommandBody.Bytes(json.toByteArray(charset))))
                refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                refused.error!!.message.assert().isEqualTo(
                    "The body is not UTF-8: it holds a zero byte, which a command's JSON in UTF-8 never writes."
                )
            }
        }
        decided.assert().isEmpty()
        // UTF-8, its byte order mark included, as a reader may skip it.
        val marked = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + plain.toByteArray()
        gateway.execute(request(wait = WaitPlan.COMMITTED).copyWith(body = CommandBody.Bytes(marked))).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `an id longer than 256 characters is malformed`(): Unit = runBlocking {
        // Finding A3-10: PostgreSQL's index refused it, and the append was answered as unknown, retried for ever.
        val gateway = gateway()
        val long = "x".repeat(AdmissionLimits.MAX_ID_LENGTH + 1)
        val requestId = gateway.execute(request(requestId = long))
        requestId.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        // Each message names its id, the sentence reading alike whatever the name.
        requestId.error!!.message.assert().isEqualTo("The request id is at most 256 characters; this one has 257.")
        gateway.execute(request(aggregateId = long)).error!!.message.assert()
            .isEqualTo("The aggregate id is at most 256 characters; this one has 257.")
        val tenant = Caller(long, Scope("eve"), subject = "eve")
        gateway.execute(request(caller = tenant)).error!!.message.assert()
            .isEqualTo("The tenant id is at most 256 characters; this one has 257.")
        val space = Caller(TENANT, Scope("eve", long), subject = "eve")
        gateway.execute(request(caller = space)).error!!.message.assert()
            .isEqualTo("The space id is at most 256 characters; this one has 257.")
        val owner = Caller(TENANT, Scope(long, "home"), subject = "eve")
        gateway.execute(request(caller = owner)).error!!.message.assert()
            .isEqualTo("The owner id is at most 256 characters; this one has 257.")
        decided.assert().isEmpty()
        val longest = "y".repeat(AdmissionLimits.MAX_ID_LENGTH)
        gateway.execute(request(requestId = longest, aggregateId = longest, wait = WaitPlan.COMMITTED)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `an id holding an unpaired UTF-16 surrogate is malformed while a valid emoji surrogate pair succeeds`(): Unit =
        runBlocking {
            val gateway = gateway()
            listOf("\uD83D", "\uDE00", "bad-\uD83D-id", "\uDE00\uD83D").forEach { bad ->
                gateway.execute(request(requestId = bad)).also { refused ->
                    refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                    refused.error!!.message.assert().contains("request id", "unpaired UTF-16 surrogate")
                }
                gateway.execute(request(aggregateId = bad)).also { refused ->
                    refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                    refused.error!!.message.assert().contains("aggregate id", "unpaired UTF-16 surrogate")
                }
                gateway.execute(request(caller = Caller(bad, Scope("eve"), subject = "eve"))).also { refused ->
                    refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                    refused.error!!.message.assert().contains("tenant id", "unpaired UTF-16 surrogate")
                }
                gateway.execute(request(caller = Caller(TENANT, Scope(bad, "home"), subject = "eve"))).also { refused ->
                    refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                    refused.error!!.message.assert().contains("owner id", "unpaired UTF-16 surrogate")
                }
                gateway.execute(request(caller = Caller(TENANT, Scope("eve", bad), subject = "eve"))).also { refused ->
                    refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
                    refused.error!!.message.assert().contains("space id", "unpaired UTF-16 surrogate")
                }
            }
            decided.assert().isEmpty()
            val emoji = "order-😀-1"
            gateway.execute(
                request(
                    requestId = "req-😀-1",
                    aggregateId = emoji,
                    caller = Caller("tenant-😀", Scope("owner-😀", "space-😀"), subject = "eve"),
                    wait = WaitPlan.COMMITTED,
                ),
            ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        }

    @Test
    fun `an aggregate id no store keeps, or no route reaches behind a gateway, is malformed`(): Unit = runBlocking {
        // #6501: each was accepted and stored, NUL and the white space as another aggregate than the one without it.
        // #6594: and a '/', ';' or '\', which CoSec's path check refuses, or more than 512 bytes in UTF-8, past the
        // share of the gateway's path a route by id leaves its id.
        val gateway = gateway()
        mapOf(
            "a\u0000b" to "control character",
            "a\u007fb" to "control character",
            "a\u0085b" to "control character",
            " c-1" to "white space",
            "c-1\u00a0" to "white space",
            "." to "relative path segment",
            ".." to "relative path segment",
            "a/b" to "holds '/'",
            "a;b" to "holds ';'",
            "a\\b" to "holds '\\'",
            "购".repeat(171) to "171 characters, 513 bytes in UTF-8",
        ).forEach { (id, why) ->
            val refused = gateway.execute(request(aggregateId = id))
            refused.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            refused.error!!.message.assert().contains(why)
        }
        decided.assert().isEmpty()
        // A dot inside an id, a space within it, a unicode id, and the other characters a path encodes are ids of their
        // own, up to 512 bytes in UTF-8.
        listOf("a.b", "...", "a b", "购", "a%b", "q?m", "h#t", "p+s", "购".repeat(170), "😀".repeat(128)).forEach { id ->
            gateway.execute(request(aggregateId = id, wait = WaitPlan.COMMITTED)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        }
    }

    @Test
    fun `a request's ids are checked before the creation lookup reads the store for its request id`(): Unit =
        runBlocking {
            val looked = CopyOnWriteArrayList<String>()
            val committed = CommittedRequests.of(
                object : EventLog by log {
                    override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? =
                        null.also { looked += requestId }

                    override suspend fun findByRequestId(
                        type: AggregateType,
                        tenantId: String,
                        requestId: String,
                    ): EventStreamRecord? = null.also { looked += requestId }
                },
            )
            val long = "x".repeat(AdmissionLimits.MAX_ID_LENGTH + 1)
            gateway(committed = committed).execute(request(aggregateId = null, requestId = long))
                .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
            looked.assert().isEmpty()
        }

    @Test
    fun `the owner or space a lifecycle command transfers to is held to the ids' length`(): Unit = runBlocking {
        val long = "o".repeat(AdmissionLimits.MAX_ID_LENGTH + 1)
        val transfer = gateway().execute(request(command = Lifecycle.TRANSFER_OWNER, body = """{"ownerId":"$long"}"""))
        transfer.assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        transfer.error!!.message.assert().isEqualTo("The owner id is at most 256 characters; this one has 257.")
        AggregateIds.oversizedBody(TransferOwner(long)).assert()
            .isEqualTo("The owner id is at most 256 characters; this one has 257.")
        AggregateIds.oversizedBody(TransferSpace(long)).assert()
            .isEqualTo("The space id is at most 256 characters; this one has 257.")
        AggregateIds.oversizedBody(TransferOwner("o".repeat(AdmissionLimits.MAX_ID_LENGTH))).assert().isNull()
        AggregateIds.oversizedBody(AddItem("apple")).assert().isNull()
    }

    @Test
    fun `a transformer that names an aggregate id longer than 256 characters is malformed`(): Unit = runBlocking {
        val long = object : CommandTransformer {
            override val input = model.commandType(AddItem::class.java)

            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(input.type, input.body, "z".repeat(AdmissionLimits.MAX_ID_LENGTH + 1), input.headers)
        }
        gateway(transformers = listOf(long)).execute(request()).assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        decided.assert().isEmpty()
    }

    @Test
    fun `an unknown aggregate or command is unhandled`(): Unit = runBlocking {
        val gateway = gateway()
        gateway.execute(request(command = "RemoveItem")).assertRefused(FrameworkCodes.COMMAND_UNHANDLED)
        val unknown = gateway.execute(request().copyWith(aggregate = "wishlist", aggregateId = null))
        unknown.assertRefused(FrameworkCodes.COMMAND_UNHANDLED)
        unknown.ref.id.assert().isEqualTo(CommandGateway.UNADDRESSED)
        unknown.function.name.assert().isEqualTo("AddItem")
        gateway.execute(request(command = "Remove.")).function.name.assert().isEqualTo("Remove.")
        // The full model name resolves as well as the short one.
        gateway.execute(
            request(command = "shop.cart.AddItem")
        ).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    @Test
    fun `validators' violations refuse the command together`(): Unit = runBlocking {
        val positive = CommandValidator { command ->
            val body = command.body
            if ((body as AddItem).quantity > 0) emptyList() else listOf(Violation("quantity", "min", "At least 1."))
        }
        val known = CommandValidator { command ->
            val body = command.body
            if ((body as AddItem).sku == "apple") emptyList() else listOf(Violation("sku", "Known", "Unknown sku."))
        }
        val result = gateway(validators = listOf(positive, known))
            .execute(request(body = """{"sku":"kiwi","quantity":0}"""))
        result.assertRefused(FrameworkCodes.COMMAND_INVALID)
        result.error!!.violations.map { it.path }.assert().containsExactly("quantity", "sku")
        decided.assert().isEmpty()
    }

    @Test
    fun `a transformer changes the body and headers, the result is validated, and the wait is capped`(): Unit =
        runBlocking {
            val defaults = object : CommandTransformer {
                override val input = model.commandType(AddItem::class.java)

                override suspend fun transform(input: CommandInput): CommandTarget = CommandTarget(
                    input.type,
                    (input.body as AddItem).copy(quantity = 5),
                    input.aggregateId,
                    input.headers + ("App" to "web"),
                )
            }
            val validator = CommandValidator { command ->
                val body = command.body
                if ((body as AddItem).quantity == 5) emptyList() else listOf(Violation("quantity", "Five", "Not 5."))
            }
            val result = gateway(transformers = listOf(defaults), validators = listOf(validator)).execute(
                request(body = """{"sku":"apple","quantity":0}""", wait = WaitPlan.COMMITTED.within(10.minutes)),
            )
            result.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            result.transformedFrom.assert().isEqualTo(TransformedFrom("shop.cart.AddItem", "cart-1"))
            commands.single().headers.assert().isEqualTo(
                mapOf(
                    "App" to "web",
                    CommandTransformer.TRANSFORMED_FROM to "shop.cart.AddItem",
                    CommandTransformer.TRANSFORMED_FROM_ID to "cart-1",
                ),
            )
            // The wait is capped by the coordinator's maximum when the command is built.
            commands.single().wait.timeout.assert().isEqualTo(30.seconds)
        }

    @Test
    fun `a creation its caller may not send is neither looked up nor claimed, and is authorized without an id`(): Unit =
        runBlocking {
            val actions = CopyOnWriteArrayList<CommandAction>()
            val onlyAlice = CommandAuthorizer { caller, action ->
                actions += action
                if (caller == alice) Authorization.Allowed else Authorization.Denied("Only Alice opens a cart.")
            }
            val gateway = gateway(authorizer = onlyAlice, ids = drawing, committed = recording)
            repeat(3) { attempt ->
                gateway.execute(request("OpenCart", "{}", caller = bob, aggregateId = null, requestId = "bob-$attempt"))
                    .assertRefused(FrameworkCodes.AUTH_FORBIDDEN)
            }
            lookups.assert().isEmpty()
            claims.assert().isEmpty()
            actions.map { it.ref }.assert().containsOnly(model.type.ref(TENANT, CommandGateway.UNADDRESSED))
            // One that is admitted is looked up and claimed, once.
            val opened = gateway.execute(
                request("OpenCart", "{}", aggregateId = null, requestId = "alice-1", wait = WaitPlan.COMMITTED),
            )
            opened.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            lookups.assert().containsExactly("alice-1")
            claims.assert().containsExactly("alice-1")
        }

    @Test
    fun `a creation whose request was voided is refused with COMMAND_REQUEST_VOIDED, nothing claimed`(): Unit =
        runBlocking {
            log.voidRequest(model.type.ref(TENANT, "cart-voided"), "voided-1", null)
            val claimed = CopyOnWriteArrayList<String>()
            val committed = CommittedRequests.of(
                object : EventLog by log {
                    override suspend fun claimCreation(
                        type: AggregateType,
                        tenantId: String,
                        requestId: String,
                        claim: CreationClaim,
                    ): CreationClaim = claim.also { claimed += requestId }
                },
            )
            val refused = gateway(ids = drawing, committed = committed)
                .execute(request("OpenCart", "{}", aggregateId = null, requestId = "voided-1"))
            refused.assertRefused(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            refused.error!!.message.assert().contains("voided-1")
            claimed.assert().isEmpty()
        }

    @Test
    fun `a creation whose body is refused is neither looked up nor claimed`(): Unit = runBlocking {
        val gateway = gateway(ids = drawing, committed = recording)
        gateway.execute(request("OpenCart", """{"note":""", aggregateId = null, requestId = "truncated"))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        gateway.execute(request("OpenCart", """{"note":"a\u0000b"}""", aggregateId = null, requestId = "nul"))
            .assertRefused(FrameworkCodes.COMMAND_MALFORMED)
        lookups.assert().isEmpty()
        claims.assert().isEmpty()
    }

    @Test
    fun `a creation the validators refuse is looked up once and never claimed, and is validated without an id`(): Unit =
        runBlocking {
            val validated = CopyOnWriteArrayList<AggregateRef>()
            val noted = CommandValidator { command ->
                validated += command.ref
                val unnoted = (command.body as OpenCart).note.isEmpty()
                if (unnoted) listOf(Violation("note", "NotBlank", "No note.")) else emptyList()
            }
            val gateway = gateway(validators = listOf(noted), ids = drawing, committed = recording)
            gateway.execute(request("OpenCart", "{}", aggregateId = null, requestId = "unnoted"))
                .assertRefused(FrameworkCodes.COMMAND_INVALID)
            // It may be the retry of one that committed (#10852).
            lookups.assert().containsExactly("unnoted")
            claims.assert().isEmpty()
            validated.single().assert().isEqualTo(model.type.ref(TENANT, CommandGateway.UNADDRESSED))
        }

    @Test
    fun `a transformer's creation its caller may not send is refused as such, and never claimed`(): Unit = runBlocking {
        // A checkout sent without a cart opens one.
        val opening = object : CommandTransformer {
            override val input = model.commandType(Checkout::class.java)

            override suspend fun transform(input: CommandInput): CommandTarget =
                CommandTarget(model.commandType(OpenCart::class.java), OpenCart("checkout"), null)
        }
        val actions = CopyOnWriteArrayList<CommandAction>()
        val onlyAliceOpens = CommandAuthorizer { caller, action ->
            actions += action
            val bobOpens = caller == bob && action.commandIs<OpenCart>()
            if (bobOpens) Authorization.Denied("Bob opens no cart.") else Authorization.Allowed
        }
        val gateway = gateway(
            authorizer = onlyAliceOpens,
            transformers = listOf(opening),
            ids = drawing,
            committed = recording,
        )
        gateway.execute(request("Checkout", "{}", caller = bob, aggregateId = null, requestId = "bob-checkout"))
            .assertRefused(FrameworkCodes.AUTH_FORBIDDEN)
        // The transformer may have made something else of it before, so a commit of its request is looked for (#10876);
        // what is told of one is TransformedRetriesSecurityTest's.
        lookups.assert().containsExactly("bob-checkout")
        claims.assert().isEmpty()
        // Authorized as it arrived and as the creation it became, neither with an id.
        actions.map { it.type.name to it.ref.id }.assert().containsExactly(
            "shop.cart.Checkout" to CommandGateway.UNADDRESSED,
            "shop.cart.OpenCart" to CommandGateway.UNADDRESSED,
        )
        // One that is admitted is looked up again for its id, claimed once, and goes to the aggregate drawn for it.
        val opened = gateway.execute(
            request("Checkout", "{}", aggregateId = null, requestId = "alice-checkout", wait = WaitPlan.COMMITTED),
        )
        opened.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        opened.ref.assert().isEqualTo(model.type.ref(TENANT, "cart-1"))
        lookups.assert().containsExactly("bob-checkout", "alice-checkout", "alice-checkout")
        claims.assert().containsExactly("alice-checkout")
    }
}
