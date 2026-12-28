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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName

/**
 * A standalone `mongod` with authorization on, for the tests of an account's grants: the shared replica-set container
 * runs without it, and a role is enforced only with it. Started by [start], stopped by [close].
 *
 * One daemon from the start (#11279, #11338): given `MONGO_INITDB_ROOT_*`, the image starts a first daemon to create
 * the root user, stops it and starts the real one, which now and then finds the port still taken and exits with code
 * 48. Here `mongod --auth` runs alone, and its root user is created through MongoDB's localhost exception, which lets a
 * connection from the container itself create the first user.
 */
internal class MongoAuthContainer : AutoCloseable {
    private val container: GenericContainer<*> = GenericContainer(DockerImageName.parse(WowContainers.MONGO_IMAGE))
        .withCommand("mongod", "--auth", "--bind_ip_all")
        .withExposedPorts(PORT)
        .waitingFor(Wait.forLogMessage("(?i).*waiting for connections.*", 1))

    /** The host and the port a client on this machine reaches the server at. */
    val address: String get() = "${container.host}:${container.getMappedPort(PORT)}"

    /** Starts the server and creates its root user; a server that has none, whatever failed, is stopped again. */
    fun start(): MongoAuthContainer = apply {
        runCatching {
            container.start()
            createRoot()
        }.onFailure { container.stop() }.getOrThrow()
    }

    private fun createRoot() {
        val root = Document("user", ROOT).append("pwd", ROOT_PASSWORD)
            .append("roles", listOf(Document("role", "root").append("db", ADMIN)))
        val script = "db.getSiblingDB('$ADMIN').createUser(${root.toJson()})"
        val result = container.execInContainer("mongosh", "--quiet", "--eval", script)
        check(result.exitCode == 0) {
            "The root user of the MongoDB container was not created (exit ${result.exitCode}): " +
                "${result.stdout}\n${result.stderr}"
        }
    }

    /** A client of the root user, for its caller to close. */
    fun adminClient(): MongoClient = client(ROOT, ROOT_PASSWORD, ADMIN)

    /** A client of the account [user], which the database [authSource] holds, for its caller to close. */
    fun client(user: String, password: String, authSource: String): MongoClient =
        MongoClients.create("mongodb://$user:$password@$address/?authSource=$authSource")

    override fun close() = container.stop()

    private companion object {
        const val PORT = 27017
        const val ADMIN = "admin"
        const val ROOT = "root"
        const val ROOT_PASSWORD = "root-test-only"
    }
}
