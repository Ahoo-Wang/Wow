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

package me.ahoo.wow.tck.containers

import com.github.dockerjava.api.command.InspectContainerResponse
import org.testcontainers.clickhouse.ClickHouseContainer
import org.testcontainers.containers.ContainerLaunchException
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.elasticsearch.ElasticsearchContainer
import org.testcontainers.kafka.ConfluentKafkaContainer
import org.testcontainers.mongodb.MongoDBContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration

/**
 * The containers the integration tests run against: one image per backend, so every module tests
 * the versions the others do.
 *
 * The properties are shared: started on first use and kept for the rest of the JVM (Testcontainers removes them when
 * it exits), so the TCK specs and fixtures of one module run on one container each. A `new*` function builds a
 * container that is not started, for a test that owns its lifecycle: one that stops it, or configures it first.
 *
 * The images are fields, not constants: a caller reads the tag this jar carries, so a patch that bumps one reaches
 * callers compiled against an earlier one. The PostgreSQL, MongoDB, and Kafka image tags can be overridden via
 * `-Dwow-test.postgres.image=...`, `-Dwow-test.mongo.image=...`, and `-Dwow-test.kafka.image=...` (forwarded to every
 * `integrationTest` task in the root build) to run the suites against older supported server versions.
 */
@Suppress("MayBeConst") // a constant would be inlined into its callers
object WowContainers {
    @JvmField
    val POSTGRES_IMAGE: String = imageOverride(POSTGRES_IMAGE_PROPERTY, "postgres:17-alpine")

    /** The MongoDB image. */
    @JvmField
    val MONGO_IMAGE: String = imageOverride(MONGO_IMAGE_PROPERTY, "mongo:8.0.38")

    @JvmField
    val KAFKA_IMAGE: String = imageOverride(KAFKA_IMAGE_PROPERTY, "confluentinc/cp-kafka:7.4.0")

    @JvmField
    val CLICKHOUSE_IMAGE: String = "clickhouse/clickhouse-server:25.3.14.14-alpine"

    /**
     * The Elasticsearch image: a patch of the minor of the Java client the Spring Boot BOM manages, as that client is
     * supported only against a server of its own or a later minor.
     */
    @JvmField
    val ELASTICSEARCH_IMAGE: String = "docker.elastic.co/elasticsearch/elasticsearch:9.5.6"

    val postgres: PostgreSQLContainer by lazy { newPostgres().also { it.start() } }

    /** A single-node replica set: the MongoDB backend writes in transactions. */
    val mongo: MongoDBContainer by lazy { newMongo().also { it.start() } }

    /**
     * The MongoDB the integration tests connect to: the cluster the system property [MONGO_URL] names when set, a
     * replica set of three or a sharded cluster (`test/mongo-cluster/cluster.sh`), else [mongo].
     */
    val mongoUrl: String by lazy { System.getProperty(MONGO_URL)?.takeIf(String::isNotBlank) ?: mongo.replicaSetUrl }

    /**
     * A non-direct MongoDB replica-set connection string (`replicaSet=...`, without `directConnection=true`): uses
     * [MONGO_URL] when it already names a non-direct replica set (such as `test/mongo-cluster/cluster.sh rs`), else
     * starts a shared single-node replica set whose advertised member address (`localhost:<port>`) matches its mapped
     * host port so the MongoDB driver uses replica-set discovery (`MULTIPLE` mode) and honors read preferences (#8909).
     */
    val mongoReplicaSetUrl: String by lazy {
        nonDirectReplicaSetUrl(System.getProperty(MONGO_URL)) ?: mongoReplicaSet.url
    }

    private val mongoReplicaSet: MongoReplicaSet by lazy { startMongoReplicaSet() }

    val kafka: ConfluentKafkaContainer by lazy { newKafka().also { it.start() } }

    val clickHouse: ClickHouseContainer by lazy { newClickHouse().also { it.start() } }

    /** A shared two-node ClickHouse cluster (`two_shards` across `ch1` + `ch2`, `one_shard` on `ch2` alone). */
    val clickHouseCluster: ClickHouseCluster by lazy { ClickHouseCluster.start() }

    /** A single node without security: connect over plain HTTP to its `httpHostAddress`. */
    val elasticsearch: ElasticsearchContainer by lazy { newElasticsearch().also { it.start() } }

    fun newPostgres(): PostgreSQLContainer = PostgreSQLContainer(POSTGRES_IMAGE)

    /** A single-node replica set, not started; connect through its `replicaSetUrl`. */
    fun newMongo(): MongoDBContainer = MongoDBContainer(MONGO_IMAGE).withReplicaSet()

    /**
     * A single-node KRaft Kafka broker, not started. Retries startup because Testcontainers' starter-script copy can
     * race with its wait loop and exit with code 126 (#8533), and attaches captured container logs to the thrown
     * [ContainerLaunchException] when all attempts fail.
     */
    fun newKafka(): ConfluentKafkaContainer =
        RetryingConfluentKafkaContainer(KAFKA_IMAGE).withStartupAttempts(KAFKA_STARTUP_ATTEMPTS)

    fun newClickHouse(): ClickHouseContainer = ClickHouseContainer(DockerImageName.parse(CLICKHOUSE_IMAGE))

    /** A single node without security (plain HTTP, no password) and a small heap, not started. */
    fun newElasticsearch(): ElasticsearchContainer =
        ElasticsearchContainer(DockerImageName.parse(ELASTICSEARCH_IMAGE))
            .withEnv("xpack.security.enabled", "false")
            .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
            .waitingFor(Wait.forHttp("/_cluster/health?wait_for_status=yellow").forPort(ELASTICSEARCH_PORT))
            .withStartupTimeout(Duration.ofMinutes(5))

    /** The system property naming a MongoDB cluster for [mongoUrl]. */
    const val MONGO_URL = "wow-test.mongo.url"

    private const val POSTGRES_IMAGE_PROPERTY = "wow-test.postgres.image"
    private const val MONGO_IMAGE_PROPERTY = "wow-test.mongo.image"
    private const val KAFKA_IMAGE_PROPERTY = "wow-test.kafka.image"
    private const val ELASTICSEARCH_PORT = 9200
    private const val KAFKA_STARTUP_ATTEMPTS = 3
    private const val MONGO_RS_STARTUP_ATTEMPTS = 3
    private const val MONGO_RS_NAME = "rs0"
    private const val MAX_CAPTURED_LOG_CHARS = 16_384

    internal fun imageOverride(property: String, default: String): String =
        System.getProperty(property)?.trim()?.takeIf(String::isNotEmpty) ?: default

    internal fun nonDirectReplicaSetUrl(configured: String?): String? =
        configured?.takeIf { it.isNotBlank() && "replicaSet=" in it && "directConnection=true" !in it }

    internal class MongoReplicaSet(
        @Suppress("unused") // Kept referenced so Ryuk retains the container for the JVM lifetime.
        val container: MongoReplicaSetContainer,
        val url: String,
    )

    internal fun startMongoReplicaSet(
        pickPort: () -> Int = { ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort } },
        create: (Int) -> MongoReplicaSetContainer = { MongoReplicaSetContainer(MONGO_IMAGE, it) },
    ): MongoReplicaSet {
        var lastFailure: Throwable? = null
        repeat(MONGO_RS_STARTUP_ATTEMPTS) {
            val port = pickPort()
            val container = create(port)
            try {
                container.start()
                return MongoReplicaSet(container, "mongodb://localhost:$port/?replicaSet=$MONGO_RS_NAME")
            } catch (failure: RuntimeException) {
                lastFailure = failure
                runCatching { container.stop() }
            }
        }
        throw IllegalStateException("Failed to start non-direct MongoDB replica set container.", lastFailure)
    }

    internal class MongoReplicaSetContainer(
        image: String,
        private val port: Int,
    ) : GenericContainer<MongoReplicaSetContainer>(DockerImageName.parse(image)) {
        init {
            addFixedExposedPort(port, port)
            withCommand("mongod", "--replSet", MONGO_RS_NAME, "--port", port.toString(), "--bind_ip_all")
            waitingFor(Wait.forLogMessage(".*Waiting for connections.*", 1))
        }

        public override fun containerIsStarted(containerInfo: InspectContainerResponse) {
            val initScript = """
                rs.initiate({_id: '$MONGO_RS_NAME', members: [{_id: 0, host: 'localhost:$port'}]});
                for (let i = 0; i < 120; i++) {
                    if (db.hello().isWritablePrimary) quit(0);
                    sleep(250);
                }
                quit(1);
            """.trimIndent()
            val result = execInContainer("mongosh", "--quiet", "--port", port.toString(), "--eval", initScript)
            if (result.exitCode != 0) {
                throw ContainerLaunchException(
                    "Failed to initiate MongoDB replica set on port $port (exit=${result.exitCode}): " +
                        "${result.stdout}\n${result.stderr}",
                )
            }
        }
    }

    internal fun formatFailedStartupLogs(
        attemptLogs: List<String>,
        maxCharsPerAttempt: Int = MAX_CAPTURED_LOG_CHARS,
    ): String {
        val nonEmpty = attemptLogs.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
        if (nonEmpty.isEmpty()) return ""
        return nonEmpty.mapIndexed { index, raw ->
            val truncated =
                if (raw.length > maxCharsPerAttempt) {
                    "...(truncated)\n${raw.takeLast(maxCharsPerAttempt)}"
                } else {
                    raw
                }
            "Kafka container logs (attempt ${index + 1}):\n$truncated"
        }.joinToString("\n\n")
    }

    private class RetryingConfluentKafkaContainer(image: String) : ConfluentKafkaContainer(image) {
        @Volatile
        private var starting: Boolean = false
        private val failedAttemptLogs = mutableListOf<String>()

        override fun start() {
            failedAttemptLogs.clear()
            starting = true
            try {
                super.start()
            } catch (e: RuntimeException) {
                val formattedLogs = formatFailedStartupLogs(failedAttemptLogs)
                if (formattedLogs.isNotEmpty()) {
                    logger().error("Kafka container failed to start after retries;\n{}", formattedLogs)
                    throw ContainerLaunchException("${e.message}\n$formattedLogs", e)
                }
                throw e
            } finally {
                starting = false
                failedAttemptLogs.clear()
            }
        }

        override fun stop() {
            if (starting && containerId != null) {
                runCatching { logs }.getOrNull()?.trim()?.takeIf(String::isNotEmpty)?.let { captured ->
                    failedAttemptLogs.add(captured)
                }
            }
            super.stop()
        }
    }
}
