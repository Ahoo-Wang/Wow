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

package me.ahoo.wow.mongo.query

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.mongodb.event.CommandListener
import com.mongodb.event.CommandStartedEvent
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonArray
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * A client of the test replica set configured as a host may be given one, reading from secondaries and writing
 * acknowledged by one member, that records every command it sends ([sent]).
 */
internal class RecordingClient : AutoCloseable {
    /** One command sent: its name, the collection it names, its read preference, write concern, bound and indexes. */
    data class Sent(
        val name: String,
        val collection: String?,
        val readPreference: String?,
        val w: String?,
        val maxTimeMs: Long?,
        val indexes: List<String>,
        val readConcern: String? = null,
    )

    val sent = ConcurrentLinkedQueue<Sent>()

    val client: MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(WowContainers.mongoUrl))
            .readPreference(ReadPreference.secondaryPreferred())
            .writeConcern(WriteConcern.W1)
            .addCommandListener(
                object : CommandListener {
                    override fun commandStarted(event: CommandStartedEvent) {
                        val command = event.command
                        val target = command[event.commandName]
                        sent += Sent(
                            event.commandName,
                            target?.takeIf { it.isString }?.asString()?.value,
                            command.getDocument("\$readPreference", null)?.getString("mode")?.value,
                            command.getDocument("writeConcern", null)?.get("w")?.let { w ->
                                if (w.isString) w.asString().value else w.asNumber().intValue().toString()
                            },
                            command["maxTimeMS"]?.asNumber()?.longValue(),
                            command.getArray("indexes", BsonArray()).map { it.asDocument().getString("name").value },
                            command.getDocument("readConcern", null)?.getString("level")?.value,
                        )
                    }
                },
            )
            .build(),
    )

    override fun close() = client.close()
}
