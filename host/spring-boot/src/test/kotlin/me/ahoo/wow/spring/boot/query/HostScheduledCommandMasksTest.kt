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

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.read.NodeQueryApi
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostQueryFixtures.ACCOUNT
import me.ahoo.wow.spring.boot.HostQueryFixtures.openAccount
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.hostProperties
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.core.io.DefaultResourceLoader
import tools.jackson.databind.JsonNode
import java.io.File
import java.net.URLClassLoader

/**
 * A schedule's command whose type a peer's contract lists without its definition (#7666), on the host as it is wired:
 * the node holds no schema of it, so the events query and the trace answer the command `null`, and the in-process
 * typed read answers the schedule's event with no body, as it answers an event masked whole.
 */
class HostScheduledCommandMasksTest {
    @TempDir
    lateinit var directory: File

    /** A host of the bank beside the contract of `notice`, which lists `SendLetter` without its definition. */
    private fun start(): Host {
        File(directory, PeerContracts.RESOURCE).apply { parentFile.mkdirs() }.writeText(CONTRACT)
        val classLoader = URLClassLoader(arrayOf(directory.toURI().toURL()), javaClass.classLoader)
        return Host(
            SpringApplicationBuilder(HostTestApp::class.java)
                .resourceLoader(DefaultResourceLoader(classLoader))
                .properties(hostProperties + ("wow.contexts.include" to BANK))
                .run(),
        )
    }

    /** Appends to [id]'s log, after its opening, a commit that schedules a letter holding [SECRET]. */
    private fun Host.scheduleLetter(id: String) = runBlocking {
        val log = node.context(BANK).backends.log
        val opened = log.read(ACCOUNT.ref(Caller.DEFAULT_TENANT, id)).toList().single()
        val body = """{"key":"letter","rule":{"type":"after","millis":60000},""" +
            """"target":{"type":{"context":"notice","name":"letter"},""" +
            """"tenantId":"${Caller.DEFAULT_TENANT}","id":"l-1"},""" +
            """"commandType":"notice.letter.SendLetter","command":{"phone":"$SECRET"}}"""
        val scheduled = opened.copyWith(
            version = 2,
            commandId = "letter-2",
            requestId = "letter-2",
            events = listOf(EventRecord(Schedules.SCHEDULE_SET, 1, body)),
        )
        log.append(scheduled).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `the events query and the trace answer the command null`() {
        start().use { host ->
            val id = host.openAccount("mona")
            host.scheduleLetter(id)
            val answer = host.post(
                "/bank/account/events/query",
                """{"kind":"list","filter":{"op":"id","value":"$id"}}""",
            )
            answer.status.assert().isEqualTo(200)
            answer.body.toString().assert().doesNotContain(SECRET)
            val scheduled = answer.body!!["list"][1]["events"][0]
            scheduled["name"].asString().assert().isEqualTo(Schedules.SCHEDULE_SET)
            scheduled["body"]["commandType"].asString().assert().isEqualTo("notice.letter.SendLetter")
            scheduled["body"]["command"].isNull.assert().isTrue()
            val trace = host.get("/bank/account/$id/state/trace")
            trace.status.assert().describedAs("${trace.body}").isEqualTo(200)
            trace.body.toString().assert().doesNotContain(SECRET)
            trace.body!!["commits"][1]["events"][0]["body"]["command"].isNull.assert().isTrue()
        }
    }

    @Test
    fun `the in-process typed read answers the schedule's event with no body`() {
        start().use { host ->
            val id = host.openAccount("mona")
            host.scheduleLetter(id)
            val api = host.context.getBean(NodeQueryApi::class.java)
            val streams = runBlocking { api.trusted().events(ACCOUNT).list(ListQuery(AggregateIdFilter(id))).toList() }
            val scheduled = streams[1].events.single()
            scheduled.name.assert().isEqualTo(Schedules.SCHEDULE_SET)
            (scheduled.body as JsonNode).isNull.assert().isTrue()
        }
    }

    private companion object {
        const val SECRET = "s3cr3t-6222021234567890"

        /** The contract of `notice`: it lists `SendLetter`, and its `$defs` hold no schema of it. */
        val CONTRACT = """{"format":1,"contexts":[{"name":"notice","aggregates":[{"name":"letter",""" +
            """"state":{"schema":"#/${'$'}defs/notice.Letter"},"snapshot":{"enabled":false},""" +
            """"commands":[{"name":"SendLetter","schema":"#/${'$'}defs/notice.SendLetter","creation":"required"}],""" +
            """"events":[]}]}],"${'$'}defs":{}}"""
    }
}
