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

package me.ahoo.wow.http.matrix

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.ReservedTargets
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.AddItem
import me.ahoo.wow.http.CONTEXT
import me.ahoo.wow.http.TENANT
import me.ahoo.wow.http.callRoutes
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.cartModel
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.test.aggregateSpec
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList

/** The service a service-mode client calls as, which the internal port resolves in [TENANT]. */
const val SERVICE = "matrix"

/**
 * The service a service-mode client sending as [sender] calls as: the service [sender] is, when it is a service
 * identity, since a service asserts a root that is a service only when that service is itself; else [SERVICE].
 */
fun serviceOf(sender: Caller): String = sender.takeIf { it.service }?.let(DeclaredServices::serviceOf) ?: SERVICE

/**
 * The Kotlin client sending [case]'s command to the node over HTTP, in user mode ([user]: the case's caller as the
 * credential it forwards, the target as `Wow-Scope`) or in service mode (on the internal port as the service
 * [serviceOf] names, the case's caller and target asserted as the call's root in `Wow-Call`), the node's Manifest as
 * the contract it sends by.
 */
fun kotlinClient(case: EntryCase, user: Boolean): EntryAnswer {
    val node = matrixNode(case)
    InternalServer(node.routes).use { public ->
        InternalServer(callRoutes(node.manifest, node.gateway, DeclaredServices.resolver(TENANT))).use { internal ->
            val endpoints = EndpointResolver.of(
                mapOf(CONTEXT to URI.create("http://${public.address}")),
                mapOf(CONTEXT to URI.create("http://${internal.address}")),
            )
            val contracts = listOf(contractOf(node.manifest))
            val client = if (user) {
                WowClient.openUser(
                    UserCredential { mapOf(MatrixCallers.HEADER to case.caller) },
                    endpoints,
                    contracts = contracts,
                )
            } else {
                WowClient.openService(serviceOf(case.sender), endpoints, contracts = contracts)
            }
            val request = CommandRequest.builder(AddItem("apple")).aggregateId(CART).type(cartModel.type)
                .let { builder -> case.target?.let { builder.targetScope(it) } ?: builder }.build()
            return try {
                runBlocking { client.commands.of(case.sender).wait(request) }
                EntryAnswer.admitted(node.commands.single())
            } catch (rejected: CommandRejectedException) {
                EntryAnswer.Refused(rejected.code, rejected.error.message)
            } catch (refused: WowProblemException) {
                EntryAnswer.Refused(refused.code, detailOf(refused))
            }
        }
    }
}

/**
 * The detail of a peer's problem [refused], as the client words it: "<what> was answered HTTP <status> <code>:
 * <detail>". A problem worded otherwise fails, naming the client's wording, rather than being read as a detail.
 */
fun detailOf(refused: WowProblemException): String {
    val message = refused.message.orEmpty()
    val marker = "${refused.code}: "
    if (marker !in message) {
        throw AssertionError("The client no longer words a peer's problem as \"... $marker<detail>\"", refused)
    }
    return message.substringAfter(marker)
}

/** [manifest] as a peer's api jar carries it: the cart's `AddItem` carries its class in `x-wow-class`. */
fun contractOf(manifest: Manifest): ManifestFragment = ManifestFragment(
    CONTEXT,
    manifest.copyWith(
        contexts = manifest.contexts.map { context ->
            context.copyWith(
                aggregates = context.aggregates.map { aggregate ->
                    aggregate.copyWith(
                        commands = aggregate.commands.map {
                            val schema = Manifest.schemaRef("${context.name}.${aggregate.name}.${it.name}")
                            if (it.name == "AddItem") it.copyWith(schema = schema) else it
                        },
                    )
                },
            )
        },
        defs = manifest.defs + manifest.contexts.flatMap { context ->
            context.aggregates.map { aggregate ->
                "${context.name}.${aggregate.name}.AddItem" to mapOf(
                    "type" to "object",
                    CLASS_KEYWORD to AddItem::class.java.name,
                )
            }
        },
    ),
)

/** The DSL's refusal of a command, as `AggregateSpec` words it: the gateway's code and message, then advice. */
private val SPEC_REFUSAL = Regex(
    "^The gateway refuses \\S+ from (?:this caller|an anonymous caller, as a request without one is), " +
        "([a-z0-9.-]+): (.*?) A specification sends only what admission takes",
)

/** The DSL's rejection of a command the kernel decided, as `AggregateSpec` words it: its code and message. */
private val SPEC_REJECTION = Regex("The command was rejected ([a-z0-9.-]+): (.*?), which the scenario does not check")

/**
 * The test DSL's aggregate specification sending [case]'s command as its caller, reserving [RESERVED] and passing the
 * target to `whenCommand`, which admits it by the kernel's rule (`CallerAdmission.admit`): the cart model records the
 * command it decides, so the answer is what the specification admitted.
 */
@OptIn(ExperimentalWowApi::class)
fun aggregateSpecOf(case: EntryCase): EntryAnswer {
    val recorded = CopyOnWriteArrayList<Command<*>>()
    val target = case.target
    return try {
        aggregateSpec(
            cartModel(recorded, ownership = case.ownership, idSource = case.idSource),
            id = CART,
            caller = case.sender,
            fixedTenant = case.fixedTenant,
            policy = case.access,
            tenantId = target?.tenantId ?: case.fixedTenant ?: case.sender.tenantId,
        ) {
            reserve(ReservedTargets.of(RESERVED))
            if (target != null) {
                whenCommand(AddItem("apple"), target = target) {}
            } else {
                whenCommand(AddItem("apple")) {}
            }
        }
        EntryAnswer.admitted(recorded.single())
    } catch (refused: IllegalArgumentException) {
        val answer = SPEC_REFUSAL.find(refused.message.orEmpty()) ?: throw refused
        EntryAnswer.Refused(answer.groupValues[1], answer.groupValues[2])
    } catch (rejected: AssertionError) {
        // The kernel rejected what the specification admitted: answered as the rejection it is, not a failure.
        // The specification quotes its message inside a sentence, without its full stop: given back here.
        val answer = SPEC_REJECTION.find(rejected.message.orEmpty()) ?: throw rejected
        EntryAnswer.Refused(answer.groupValues[1], answer.groupValues[2] + ".")
    }
}
