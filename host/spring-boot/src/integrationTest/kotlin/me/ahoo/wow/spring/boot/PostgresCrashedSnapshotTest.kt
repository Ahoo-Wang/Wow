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

package me.ahoo.wow.spring.boot

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.github.dockerjava.api.model.ExposedPort
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.testcontainers.postgresql.PostgreSQLContainer
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Statement
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** How PostgreSQL goes down under the node. */
enum class PostgresCrash {
    /** One backend killed: the server stops every other and recovers, without a restart of its own. */
    BACKEND_KILLED,

    /** The server killed and started again at once. */
    SERVER_KILLED,

    /** The server killed, and started again once the node has given up its partitions. */
    OUTAGE_PAST_LEASE,
}

/**
 * The application's `DataSource`, whose pool a test swaps for one of the PostgreSQL started again, on another port.
 *
 * It can be frozen: every statement, commit and connection the node asks for then waits, so that nothing of the node
 * flushes PostgreSQL's WAL. [freezeOnce] freezes it as the node commits a snapshot without waiting for its flush, which
 * leaves the snapshot in the WAL buffers alone, for a crash to lose.
 */
class CrashingDataSource(@Volatile private var pool: HikariDataSource) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var frozen = false
    private var armed: (() -> Boolean)? = null
    private var caught = false

    val dataSource: DataSource = proxy(DataSource::class.java, { pool }) { method, _, call ->
        if (method.name != "getConnection") return@proxy call()
        pass()
        connection(call() as Connection)
    }

    /**
     * Freezes at the first commit without a flush after which [committed] holds. It asks PostgreSQL, not the statement:
     * a partition that starts again offers snapshots it wrote before, and a freeze at one of those would hold the
     * commit the test waits for.
     */
    fun freezeOnce(committed: () -> Boolean) = lock.withLock { armed = committed }

    /** Waits until [freezeOnce] froze it; false when it did not [within] that long. */
    fun awaitFrozen(within: Duration): Boolean = lock.withLock {
        var left = within.inWholeNanoseconds
        while (!caught && left > 0) left = changed.awaitNanos(left)
        caught
    }

    fun freeze() = lock.withLock { frozen = true }

    fun thaw() = lock.withLock {
        frozen = false
        caught = false
        armed = null
        changed.signalAll()
    }

    /** Goes on with [next], and closes the pool before it. */
    fun swap(next: HikariDataSource) {
        val before = pool
        pool = next
        before.close()
    }

    fun close() {
        thaw()
        pool.close()
    }

    /** Waits while it is frozen. */
    private fun pass() = lock.withLock { while (frozen) changed.await() }

    private fun connection(target: Connection): Connection {
        // Whether the transaction under way commits without waiting for its flush.
        var unflushed = false
        return proxy(Connection::class.java, { target }) { method, args, call ->
            when (method.name) {
                "commit" -> {
                    pass()
                    call().also { if (unflushed) committed() }
                    unflushed = false
                }

                "prepareStatement" -> {
                    if ("synchronous_commit = off" in args[0] as String) unflushed = true
                    statement(PreparedStatement::class.java, call() as PreparedStatement)
                }

                "createStatement" -> statement(Statement::class.java, call() as Statement)
                else -> call()
            }
        }
    }

    /** Frozen while it asks, so that nothing flushes the commit meanwhile; and from then on, when it is the one. */
    private fun committed() {
        val asked = lock.withLock {
            // Two that commit at once ask one after the other: neither may be the one and go unasked.
            pass()
            armed?.also { frozen = true }
        } ?: return
        val holds = asked()
        lock.withLock {
            frozen = holds
            caught = holds
            changed.signalAll()
        }
    }

    private fun <S : Statement> statement(type: Class<S>, target: S): S =
        proxy(type, { target }) { method, _, call ->
            if (method.name.startsWith("execute")) pass()
            call()
        }

    private fun <T : Any> proxy(
        type: Class<T>,
        target: () -> T,
        handle: (method: Method, args: Array<out Any?>, call: () -> Any?) -> Any?,
    ): T = type.cast(
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
            val args = arguments.orEmpty()
            handle(method, args) {
                try {
                    method.invoke(target(), *args)
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            }
        },
    )

    companion object {
        /** The one the host under test takes, which its test sets before it starts it. */
        @Volatile
        lateinit var current: CrashingDataSource
    }
}

@Configuration(proxyBeanMethods = false)
class CrashingPostgresConfiguration {
    // Closed by the test: the host's store is not its owner.
    @Bean(destroyMethod = "")
    fun dataSource(): DataSource = CrashingDataSource.current.dataSource
}

/**
 * #10968 on a whole node: a snapshot PostgreSQL loses in a crash, while the node lives on, is written again with no new
 * command. The bank's context is all on one PostgreSQL, so its snapshots commit without waiting for their flush, which
 * the checkpoint saved after them carries.
 *
 * What makes a round certain: the node is frozen ([CrashingDataSource]) as it commits version 2's snapshot, and the
 * round goes on only when PostgreSQL has not written that commit out of its buffers, the WAL writer slowed to 10 s; else
 * it takes another account. After the crash, still before the node reads anything, the snapshot is back at version 1:
 * lost. Then the node goes on, and no command is sent.
 *
 * `-Dwow-test.crash.rounds=10` runs ten rounds of each crash, two by default.
 */
class PostgresCrashedSnapshotTest {
    private val postgres = PostgreSQLContainer(WowContainers.POSTGRES_IMAGE)
        .withCommand("postgres", "-c", "wal_writer_delay=10s", "-c", "autovacuum=off")

    /** How many times the node told a partition started again since its store crashed. */
    private val restarts = AtomicInteger()

    @ParameterizedTest
    @EnumSource(PostgresCrash::class)
    fun `a snapshot lost in a crash is written again by the node that lives on, with no new command`(
        crash: PostgresCrash,
    ) {
        postgres.use {
            postgres.start()
            val source = CrashingDataSource(pool())
            CrashingDataSource.current = source
            try {
                host(crash).use { host ->
                    host.builtIndexes()
                    countRestarts()
                    val attempts = (1..ROUNDS).sumOf { round -> host.round(crash, source, round) }
                    LoggerFactory.getLogger(javaClass).info(
                        "{}: {} of {} rounds lost version 2 and wrote it again, in {} attempts; {} restarts told.",
                        crash,
                        ROUNDS,
                        ROUNDS,
                        attempts,
                        restarts.get(),
                    )
                }
            } finally {
                source.close()
            }
        }
    }

    /** Counts in [restarts] from now on, the host started: Spring Boot takes every appender off as it starts one. */
    private fun countRestarts() {
        val told = object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                if ("recovered from a crash since partitions" in event.formattedMessage) restarts.incrementAndGet()
            }
        }
        told.start()
        (LoggerFactory.getLogger(SubscriptionRuntime::class.java) as Logger).addAppender(told)
    }

    private fun host(crash: PostgresCrash): Host {
        // Leases that outlast a crash, so the node keeps its partitions through it, or that an outage outlasts.
        val leases = if (crash == PostgresCrash.OUTAGE_PAST_LEASE) {
            emptyArray()
        } else {
            arrayOf("wow.cluster.lease-ttl" to "20s", "wow.cluster.member-ttl" to "20s")
        }
        return startHost(
            "wow.log.partitions" to 2,
            *leases,
            sources = listOf(HostTestApp::class.java, CrashingPostgresConfiguration::class.java),
        )
    }

    /** One loss and what the node made of it; how many accounts it took to lose a snapshot. */
    private fun Host.round(crash: PostgresCrash, source: CrashingDataSource, round: Int): Int {
        for (attempt in 1..ATTEMPTS) {
            val id = "${crash.name.lowercase()}-$round-$attempt"
            send("/bank/account/$id/open-account", """{"owner":"$id"}""")
            eventually("version 1 of $id durable") { snapshotVersion(id) == 1 && !unwritten(insertedTo()) }
            source.freezeOnce { snapshotVersion(id) == 2 }
            send("/bank/account/$id/deposit", """{"amount":7}""")
            check(source.awaitFrozen(WAIT)) { "The snapshot of $id@2 was not committed." }
            if (snapshotVersion(id) != 2 || !unwritten(insertedTo())) {
                // Something else flushed the WAL first, as a lease renewed: nothing to lose.
                source.thaw()
                continue
            }
            val told = restarts.get()
            crash(crash, source)
            val lost = snapshotVersion(id)
            source.thaw()
            if (lost == 2) continue
            lost.assert().isEqualTo(1)
            eventually("version 2 of $id written again") { snapshotVersion(id) == 2 }
            listedBalance(id).assert().isEqualTo(7)
            if (crash != PostgresCrash.OUTAGE_PAST_LEASE) {
                // The node kept its partitions: its checkpoint was refused, and so they started again.
                restarts.get().assert().isGreaterThan(told)
            }
            return attempt
        }
        error("No attempt of $ATTEMPTS lost a snapshot.")
    }

    /** Crashes PostgreSQL as [crash] says, [source] frozen before and after; it answers again once this returns. */
    private fun Host.crash(crash: PostgresCrash, source: CrashingDataSource) {
        val before = recoveries()
        when (crash) {
            PostgresCrash.BACKEND_KILLED -> admin { victim ->
                val pid = victim.createStatement().use { statement ->
                    statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                        rows.next()
                        rows.getInt(1)
                    }
                }
                postgres.execInContainer("kill", "-9", "$pid").exitCode.assert().isZero()
            }

            PostgresCrash.SERVER_KILLED -> {
                kill()
                start()
            }

            PostgresCrash.OUTAGE_PAST_LEASE -> {
                kill()
                // The node meets the outage: its calls fail, its leases run out, and it stops its partitions.
                source.thaw()
                val subscriptions = node.context(BANK).subscriptions
                eventually("the partitions given up") { subscriptions.partitions.isEmpty() }
                source.freeze()
                start()
            }
        }
        eventually("PostgreSQL recovered") { recoveries() > before }
        eventually("PostgreSQL answering") { runCatching { insertedTo() }.isSuccess }
        if (crash != PostgresCrash.BACKEND_KILLED) source.swap(pool())
    }

    private fun kill() {
        postgres.dockerClient.killContainerCmd(postgres.containerId).exec()
    }

    private fun start() {
        postgres.dockerClient.startContainerCmd(postgres.containerId).exec()
    }

    /** How many times PostgreSQL has recovered from its WAL. */
    private fun recoveries(): Int = RECOVERY.findAll(postgres.logs).count()

    /** Where PostgreSQL listens now: Docker gives its port another host port as it starts again. */
    private fun url(): String {
        val port = postgres.dockerClient.inspectContainerCmd(postgres.containerId).exec()
            .networkSettings.ports.bindings.getValue(ExposedPort.tcp(PostgreSQLContainer.POSTGRESQL_PORT))
            .first().hostPortSpec
        return "jdbc:postgresql://${postgres.host}:$port/${postgres.databaseName}"
    }

    private fun pool() = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = url()
            username = postgres.username
            password = postgres.password
            maximumPoolSize = 8
            connectionTimeout = 1.seconds.inWholeMilliseconds
            validationTimeout = 500.milliseconds.inWholeMilliseconds
            initializationFailTimeout = WAIT.inWholeMilliseconds
        },
    )

    /** Runs [block] on a connection of the test's own, which no freeze holds. */
    private fun <T> admin(block: (Connection) -> T): T =
        DriverManager.getConnection(url(), postgres.username, postgres.password).use(block)

    private fun text(sql: String, vararg parameters: String): String? = admin { connection ->
        connection.prepareStatement(sql).use { query ->
            parameters.forEachIndexed { index, value -> query.setString(index + 1, value) }
            query.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    private fun snapshotVersion(id: String): Int? =
        text("SELECT version::text FROM wow_snapshot__bank__account WHERE aggregate_id = ?", id)?.toInt()

    /** How far PostgreSQL has inserted its WAL: past every record committed so far. */
    private fun insertedTo(): String = checkNotNull(text("SELECT pg_current_wal_insert_lsn()::text"))

    /** Whether PostgreSQL has not written its WAL up to [lsn] out of its buffers, which a crash loses. */
    private fun unwritten(lsn: String): Boolean =
        text("SELECT (pg_current_wal_lsn() < ?::pg_lsn)::text", lsn) == "true"

    private fun Host.send(path: String, body: String) {
        val headers = mapOf(WowHeaders.WAIT to "committed", WowHeaders.REQUEST_ID to path)
        // A node that has just been through a crash may refuse the first: sent again, it commits once.
        eventually("$path committed") { post(path, body, headers).status == OK }
    }

    /** The balance the snapshot query answers for the account whose owner is [id]. */
    private fun Host.listedBalance(id: String): Long? = post(
        "/bank/account/snapshot/query",
        """{"kind":"list","filter":{"op":"eq","field":"state.owner","value":"$id"}}""",
    ).body?.get("list")?.values()?.single()?.get("state")?.get("balance")?.asLong()

    private fun eventually(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + WAIT.inWholeNanoseconds
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Not within $WAIT: $what." }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        val ROUNDS: Int = Integer.getInteger("wow-test.crash.rounds", 2)
        const val ATTEMPTS = 10
        const val OK = 200
        const val POLL_MILLIS = 20L
        val WAIT = 60.seconds
        val RECOVERY = Regex("database system was not properly shut down; automatic recovery in progress")
    }
}
