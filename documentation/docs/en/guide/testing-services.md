---
title: Test a Service
description: Test a whole service in its JVM over HTTP, with its topics in memory, against real stores in containers, and against its committed Manifest.
outline: deep
---

# Test a Service

Unit tests prove your domain logic ([Test Domain Code](./testing)), but production incidents hide in wiring, HTTP serialization, cross-service contracts, and real database queries. `wow-test-spring-boot` boots your entire service on random loopback ports with typed clients, contract-backed peer fakes, and Testcontainers support—so you verify routes, sagas, timers, real stores, and Manifest compatibility before shipping. This page tests the eShop's ordering service at three levels.

| Level | Runs | Proves |
| --- | --- | --- |
| In process | The service in the test's JVM, on the memory backend, topics in memory | The assembly, the routes, the sagas, the waits, the timers |
| On real stores | The same, on PostgreSQL and ClickHouse in containers | The schema, the queries, the sinks |
| The contract | The build's merged Manifest against the committed baseline | No change breaks a client, and the baseline records every change |

## Run the service in the test

A service test starts the application with `wowServer<App>(profiles…)` from `wow-test-spring-boot`, on random ports and loopback addresses, and talks to it over HTTP through its `http` client:

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#start -->

```kotlin
private val server = wowServer<OrderingServer>(
    "dev",
    properties = mapOf(
        "wow.timers.poll-interval" to "200ms",
        "eshop.ordering.payment-grace-period" to "2s",
    ),
)
```

- The fixture binds both ports on the loopback interface at free ports. That states nothing of development: a test server runs as its profiles say, as a deployment does. In a development profile (`dev`, as above) and without a store bean, the node runs on the memory backend, which serves the snapshot and events queries from memory unless `wow.query.memory.enabled` is `false`. Without one, it refuses what a deployment refuses: no durable backend, no `CallerResolver`, [nothing saying who authorizes](../operate/security#say-who-authorizes), topics in memory.
- It shortens the timeouts a node waits on at its close (`wow.cluster.drain-timeout`, `wow.subscription.stop-timeout`), so the shutdown between test classes is quick, and sets `wow.wait.max-timeout` to 15 seconds (`TEST_PROPERTIES`), so a command waiting on a longer chain of sagas answers `wow.wait.timeout` after 15 seconds unless `properties` raises it; `properties` also add the test's own, here `wow.timers.poll-interval=200ms`, which fires scheduled commands promptly.
- The application's own settings shorten what the test waits for: here the payment grace period, two seconds instead of thirty minutes.

The ordering's sagas send the inventory's commands, so the node needs a command transport. A test server in a development profile needs nothing for it: `wow.transport=auto` keeps its command topics and published streams in its JVM unless the application configures a transport. The kit adds no profile of its own: a server started without one has no topics in memory. A test that writes to the topics before the node starts, such as another context's published stream a saga reads from its beginning, or servers that share topics, gives them with `topics`:

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TestTopicsTest.kt#topics -->

```kotlin
@Test
fun `servers given the same topics should share them, which outlive each`() {
    val topics = InMemoryTopics(4)
    wowServer<BankServer>("dev", topics = topics).use { first ->
        first.bean<InMemoryTopics>().assert().isSameAs(topics)
        runBlocking { first.commands(Caller.ANONYMOUS).wait(OpenAccount("Bea"), "bea") }
        wowServer<BankServer>("dev", topics = topics).use { second ->
            second.bean<SourceTopics>().source.assert().isSameAs(topics)
        }
    }
    eventually("the account's stream published") { topics.messages(ACCOUNTS).size == 1 }
}
```

- The node takes the topics it is given in place of its own, with `wow.transport=memory`, and leaves them open when it closes, so they outlive each server that shares them. Topics in memory are a development node's alone: a server given `topics` without a development profile refuses to start, naming `wow.dev-profiles`; the kit adds no profile by itself.
- `server.bean<InMemoryTopics>()` is a node's topics, given or its own, to read what its sagas sent and its streams published.

A test then drives the service with its typed clients ([Send and read as a caller](#send-and-read-as-a-caller)): it waits to the end of a saga's chain where a wait plan reaches it, and polls for what none does. An order whose stock is confirmed and that is not paid cancels itself when its scheduled command is due:

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#grace -->

```kotlin
@Test
fun `an order not paid within its grace period should cancel itself`() {
    submit("order-unpaid")
    confirm("order-unpaid", "mug", "cap")
    order("order-unpaid").status.assert().isEqualTo(OrderStatus.STOCK_CONFIRMED)
    // The order cancels itself by a scheduled command of its own, which no command of the test's waits for.
    eventually("order-unpaid cancelled") { order("order-unpaid").status == OrderStatus.CANCELLED }
    order("order-unpaid").cancelReason.assert().contains("payment grace period")
    assertRejected { orders().wait(PayOrder("p-2", BigDecimal("29.00")), "order-unpaid") }
        .code.assert().isEqualTo("eshop-ordering.order.wrong-status")
}
```

## Send and read as a caller

The server's typed clients send commands from your api module and read states as a caller without hand-writing URL paths or JSON payloads:

- **Public port:** `commands(caller)` returns a `CommandClient` and `queries(caller)` returns `Queries`, both backed by `wow-client` in user mode.
- **Internal port:** `serviceCommands(serviceName, caller)` and `serviceQueries(serviceName, caller)` call the internal port as another service, subject to `wow.callers.<service>`.
- **Development identity headers:** The caller travels via `Wow-User`, `Wow-Owner`, `Wow-Roles`, `Wow-Tenant`, and `Wow-App` (`UserCredential.DEVELOPMENT`), which the host accepts in a development profile (such as `dev`) when no `CallerResolver` or CoSec is active ([Who the caller is](./http#who-the-caller-is)).

The quickstart's bank service, tested this way:

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TypedClientsTest.kt#typed-clients -->

```kotlin
@Test
fun `the typed clients should send commands and read states as the caller`() {
    val alice = Caller.owner("alice")
    val commands = server.commands(alice)
    runBlocking {
        // wait answers only a result that succeeded: a rejection is thrown.
        commands.wait(OpenAccount("Alice"), "alice")
        commands.wait(Deposit(100), "alice").version.assert().isEqualTo(2)

        val account = server.queries(alice).snapshots<AccountState>().state("alice")!!
        account.state.balance.assert().isEqualTo(100L)
        account.operator!!.id.assert().isEqualTo("alice")
    }
    assertRejected { commands.wait(Withdraw(150), "alice") }
        .code.assert().isEqualTo("bank.account.insufficient-balance")
}
```

- `wait` answers with the result the command's wait plan ends with, which may wait to the end of a saga's chain. A rejection, by the aggregate or at admission (an invalid or unknown command, a forbidden caller), is a `CommandRejectedException` with its error code; any other problem a `WowProblemException`. A test expects a rejection with `assertRejected { … }`, which answers it and fails when the command was answered otherwise; its block may call the clients' `suspend` functions.
- A system command goes the same way, by its class, to the aggregate type the request names: a lifecycle command (`DeleteAggregate().toCommandRequest(id) { type(…) }`), a snapshot rebuild (`RebuildSnapshot.of(ids)`), a job's command (`DisableJob`, to `<context>.schedule` by the job's name).
- A server that authenticates its callers otherwise, behind CoSec or with a `CallerResolver` of its own, takes the credential it reads: `commands(caller, credential)` and `queries(caller, credential)`, a `UserCredential` that writes the caller as that server's headers. Behind the CoSec gateway (`wow.cosec.mode: gateway`) that is the identity the gateway forwards, which `wow-cosec`'s `CoSecIdentity` writes as CoSec documents it: `UserCredential { caller -> CoSecIdentity(caller.subject!!, listOf("buyer"), tenant = caller.tenantId).headers() }`, which carries the caller it is given: its subject and tenant, and its app and space (`app = caller.app.orEmpty()`, `space = caller.scope.spaceId.orEmpty()`) for a caller that has them. It is experimental with the module (`@OptIn(ExperimentalWowApi::class)`).
- What no wait plan sees, a scheduled command that fires or a call another service received, a test polls with `eventually("what") { condition }`, every 100 milliseconds for at most 20 seconds by default. A condition that throws, an assertion among them, has not held yet; the failure says what was not reached, with the `detail` given (the services' output, say) and the condition's last failure as its cause.
- `server.http` stays for the wire itself: a route's shape, a header, a problem's members. A request names its caller as the typed clients do (`server.http.post(path, json, caller = alice)`, the development identity headers). `Answer.problem` reads an `application/problem+json` answer as a typed `Problem`: its status, code and violations, the rejected command's result, the aggregate's version, and what a retry may do; `Answer.result` reads a command's result, a success's or a problem's.

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/TypedClientsTest.kt#problem -->

```kotlin
@Test
fun `a problem the server answered should be typed`() {
    server.http.post("/bank/account/carol/open-account", """{"owner":"Carol"}""").status.assert().isEqualTo(200)
    val invalid = server.http.post("/bank/account/carol/deposit", """{"amount":0}""").problem!!
    invalid.status.assert().isEqualTo(400)
    invalid.code.assert().isEqualTo("wow.command.invalid")
    val violation = invalid.violations.single()
    violation.path.assert().isEqualTo("amount")
    violation.code.assert().isEqualTo("positive")

    val rejected = server.http.post("/bank/account/carol/withdraw", """{"amount":1}""").problem!!
    rejected.status.assert().isEqualTo(409)
    rejected.code.assert().isEqualTo("bank.account.insufficient-balance")
    rejected.result!!.status.assert().isEqualTo(CommandResult.Status.REJECTED)
    rejected.version.assert().isEqualTo(1)
    rejected.retry.assert().isEqualTo(RetryAdvice.NONE)
}
```

## Fake the services it calls

A saga that calls another service synchronously, a command to that service's internal port, is tested without the service: `fakePeer(context)` stands in for it, built from the contract its api module carries on the test's class path, and `wowServer(…, peers = listOf(peer))` points the server at it (`wow.peers.<context>.url`). The fake records each call it takes: the command, decoded to its class, the service that sent it, and the root command the call acts for, with its tenant, scope and operator. The basket's checkout calls the ordering so:

<!-- sample: fragment -->

```kotlin
fakePeer("eshop-ordering").use { ordering ->
    wowServer<BasketServer>("dev", peers = listOf(ordering)).use { basket ->
        val alice = Caller.owner("alice")
        runBlocking { basket.commands(alice).wait(CheckoutBasket, "alice") }
        val call = ordering.called<SubmitOrder>()
        call.service.assert().isEqualTo("eshop-basket-service")
        call.operator!!.id.assert().isEqualTo("alice")
        call.scope.assert().isEqualTo(Scope(ownerId = "alice"))
        (call.command as SubmitOrder).items.single().productId.assert().isEqualTo("mug")
    }
}
```

- `called<C>()` takes the first call of the command class `C` that it has not given back yet, waiting at most 20 seconds; `calls` lists them all.
- The fake answers each call as `answer { call -> … }` says. `PeerAnswer.succeeded(id, version, results)`, the default, commits the command at version 1 to the call's aggregate, or to a new one for a creation that names none, with the values its decision answered. `PeerAnswer.rejected(code, message, status, violations, extensions)` answers with the status the peer's contract gives the code: its error tables, else 422 for a domain rejection. `PeerAnswer.failed(code, message)` answers a failure of the peer's node, a code of the error catalog with its status and what a retry may do. `PeerAnswer.timedOut()` answers 504 `wow.wait.timeout`, which the caller may send again with the same request id.
- It refuses a request that names no service (`Wow-Service`) or no root command (`Wow-Call`) with 403 `wow.auth.forbidden`, as a peer's internal port does.
- It refuses a command the calling service may not send, as the peer's internal port does: 403 `wow.call.command-forbidden`, the call not recorded. What each service may send is the peer's `wow.callers.<service>.commands`, given as `fakePeer(context, callers = mapOf("eshop-basket-service" to listOf("wow.lifecycle.DeleteAggregate")))`. With none, the default, every domain command is taken and every system command (`wow.*`, a lifecycle command among them) is refused: a saga that calls a peer's system command states the peer's permit, as the peer's configuration must.
- It refuses a body that is not JSON, gives a property twice, or does not read as its command's class with 400 `wow.command.malformed`, as the peer does. It checks none of the command's constraints: a body the peer refuses as `wow.command.invalid` is taken.

## Answer as the peer would {#answer-as-the-peer-would}

Code that calls another service handles three answers: a success, whose values its decision answered (`CommandResult.results`); a rejection, a `CommandRejectedException` with its code and the fields the command broke (`violations`); and a failure, a `WowProblemException` that says whether a retry may get past it. A test gives each by name, without opting into Wow's internals, from either fake.

In a unit test, the code takes the `CommandClient` it calls the peer with, and the test gives it an `answeringCommandClient` of `wow-test` ([Testing](./testing#service-routes)):

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/PeerAnswersTest.kt#code -->

```kotlin
/** Reserves [sku] at the inventory and says how it went: the code under test, which calls a peer. */
suspend fun reserve(inventory: CommandClient, sku: String): String = try {
    val result = inventory.wait(Reserve(sku).toCommandRequest(to = STOCK.ref("acme", sku)))
    "reserved as ${result.results["reservationId"]}"
} catch (rejected: CommandRejectedException) {
    "refused: ${rejected.code} at ${rejected.violations.map { it.path }}"
} catch (problem: WowProblemException) {
    if (problem.retryable) "try again later" else throw problem
}
```

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/PeerAnswersTest.kt#answers -->

```kotlin
val inventory = answeringCommandClient { call ->
    when ((call.request.command as Reserve).sku) {
        "mug" -> call.committed(results = mapOf("reservationId" to "R-1"))
        "x" -> call.rejected(
            "inventory.stock.unknown-sku",
            violations = listOf(Violation.of("sku", "unknown", "No product has this SKU.")),
        )
        else -> call.failed(FrameworkCodes.STORAGE_UNAVAILABLE)
    }
}
runBlocking { reserve(inventory, "mug") }.assert().isEqualTo("reserved as R-1")
runBlocking { reserve(inventory, "x") }.assert().isEqualTo("refused: inventory.stock.unknown-sku at [sku]")
runBlocking { reserve(inventory, "cup") }.assert().isEqualTo("try again later")
```

- `call.committed(version, ref, results)` is the success, with its values.
- `call.rejected(code, message, ref, violations, extensions)` is thrown from `send` and `wait` as the `CommandRejectedException` a real client throws.
- `call.failed(code, message)` is thrown from `send` and `wait` as the `WowProblemException` of a call that failed, which a retry with the same request id may get past. To give another status or retry, the lambda throws a `WowProblemException` of its own.
- `stream` emits each answer as a result, whatever its status, rejected and failed ones included, as a real client's stream emits every status.
- `call.requestId` is the request id the call was sent under. A call a decide function sends without one takes the id a node's client derives for it: the same at every attempt of the command, and a call that changes at a later attempt fails the command, as on a node ([Undo an outside act](./aggregates#undo-an-outside-act)). A call sent elsewhere keeps its own, or none. The two exceptions name that id too (`requestId`), or none, where a client over HTTP names the one it drew: give the request an id to test a retry under it.

Against the server, `fakePeer` answers the same three over HTTP, as the peer's routes would, and the server's client reads them back:

<!-- sample: test/test-spring-boot/src/test/kotlin/me/ahoo/wow/test/server/FakePeerTest.kt#answers -->

```kotlin
shipping.answer { PeerAnswer.succeeded(results = mapOf("trackingNo" to "TN-1")) }
runBlocking { commands(alice).wait(ShipParcel("1 Main St"), "parcel-1") }
    .results["trackingNo"].assert().isEqualTo("TN-1")

shipping.answer {
    PeerAnswer.rejected(
        "shipping.parcel.no-address",
        violations = listOf(Violation.of("address", "unknown", "No such street.")),
    )
}
assertRejected { commands(alice).wait(ShipParcel("9 Nowhere"), "parcel-2") }
    .violations.single().path.assert().isEqualTo("address")

shipping.answer { PeerAnswer.failed(FrameworkCodes.STORAGE_UNAVAILABLE) }
val failed = assertThrows<WowProblemException> {
    runBlocking { commands(alice).wait(ShipParcel("1 Main St"), "parcel-3") }
}
failed.retryable.assert().isTrue()
```

## Run it on real stores

The memory backend answers the snapshot and events queries from memory, by the in-memory engine, and writes no warehouse. A test of a store's schema, of its own query engine and of the warehouse runs the service on the stores themselves, started by Testcontainers. `me.ahoo.wow.service` registers a test suite of its own for them, `integrationTest`, which `check` does not run, so the unit tests stay fast and need no Docker: its sources go under `src/integrationTest/kotlin`, and `./gradlew integrationTest` runs them. The suite runs on JUnit Jupiter, against the module's classes and everything `testImplementation` gives; the plugin adds nothing else, so the build script declares what the tests need, Testcontainers among them:

```kotlin
testing {
    suites {
        named<JvmTestSuite>("integrationTest") {
            dependencies {
                implementation(platform("org.testcontainers:testcontainers-bom:2.0.5"))
                implementation("org.testcontainers:testcontainers-postgresql")
            }
        }
    }
}
```

The build script runs after its plugins, so it configures their suite (`named`) instead of registering one: a second suite of that name fails the build. A build that sets up its integration tests before the plugin applies, as a suite or a source set named `integrationTest` (from a convention plugin applied first, or from the root build), keeps them as they are, and the plugin registers nothing.

The tests start the containers and run the service on them:

<!-- sample: examples/eshop/ordering/ordering-server/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingAnalyticsTest.kt#containers -->

```kotlin
private val postgres = PostgreSQLContainer("postgres:17-alpine").also { it.start() }
private val clickhouse = ClickHouseContainer(DockerImageName.parse(CLICKHOUSE_IMAGE)).also { it.start() }
private val server = wowServer<OrderingServer>(
    "postgres",
    "clickhouse",
    "dev",
    properties = mapOf(
        "spring.datasource.url" to postgres.jdbcUrl,
        "spring.datasource.username" to postgres.username,
        "spring.datasource.password" to postgres.password,
        "wow.clickhouse.endpoint" to clickhouse.httpUrl,
        "wow.clickhouse.username" to clickhouse.username,
        "wow.clickhouse.password" to clickhouse.password,
        "wow.log.partitions" to 4,
    ),
)
```

- The application's `postgres` profile defines its `DataSource`, so the host chooses PostgreSQL; the `clickhouse` profile turns the warehouse on.
- The stores create their schemas when they start (`wow.ddl: auto`), so a fresh container needs nothing else.
- `wow.log.partitions=4` keeps a small log: a test does not need 64 partitions.

## Check the contract

The Gradle plugin `me.ahoo.wow.service` merges the service's Manifest from its modules and compares it with the committed baseline, `manifest/baseline.json`, in `checkWowManifest`, part of `check`. A change that breaks a client within the baseline's compatibility line, the service's major version, fails the build, listing each breaking change and its path, and so does a change the baseline does not record yet, or a missing baseline (without `CI` set, `checkWowManifest` writes the missing file and still fails so you review, commit it and run again; with `CI` set it fails without writing). A change that leaves the service's own stored history unreadable, such as an event removed without being retired, fails on every line and version. After an intended change, `updateWowManifestBaseline` records the new baseline, with the line instead of the version; it refuses a break within the line, and an unreadable change on any version unless `-Pwow.manifest.discardHistory` says that history is given up; a change to [what a stored event reads](./event-evolution#a-field-given-up-or-renamed) it refuses all the same. Commit it with the change, so its review shows what the clients will see. [The Manifest](../concepts/contract#compatibility) explains what counts as breaking.

## Test across services

Services that call each other are tested together the same way: start each in the test's JVM, point one at the other's internal port, and drive the flow. The eShop's `:eshop-e2e` module runs two services at a time so; its suite of all five runs each service in a JVM of its own, on PostgreSQL, Kafka and ClickHouse in containers.
