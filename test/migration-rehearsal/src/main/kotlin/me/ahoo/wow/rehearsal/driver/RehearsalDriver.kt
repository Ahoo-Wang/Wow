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

package me.ahoo.wow.rehearsal.driver

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.File
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.system.exitProcess

/** An order of the rehearsal: its id, its tenant and its owner, as both versions address it. */
data class OrderRef(val id: String, val tenant: String, val owner: String)

/** Where the driver left an order: its status and its last version, one line of the order book. */
data class BookedOrder(val ref: OrderRef, val status: String, val version: Int, val total: Int) {
    fun line(): String = listOf(ref.id, ref.tenant, ref.owner, status, version, total).joinToString("\t")

    /**
     * What two workers' answers about one order say of it together, whichever came first: the higher version, and the
     * status further on, since an order never goes back and a tag is booked with the status its worker last saw.
     */
    fun latest(other: BookedOrder): BookedOrder = copy(
        status = maxOf(status, other.status, compareBy(::statusRank)),
        version = maxOf(version, other.version),
    )

    companion object {
        /** The statuses an order goes through, in their order; `NONE` was never created. */
        private val STATUSES = listOf("NONE", "CREATED", "PAID", "SHIPPED", "RECEIVED")

        /** How far on [status] is: the higher, the later an order reaches it. */
        fun statusRank(status: String): Int = STATUSES.indexOf(status)

        fun parse(line: String): BookedOrder = line.split('\t').let {
            BookedOrder(OrderRef(it[0], it[1], it[2]), it[3], it[4].toInt(), it[5].toInt())
        }
    }
}

/**
 * The load driver of the blue-green rehearsal (.1), against the 9.x example-server or the rehearsal host:
 *
 * ```text
 * driver seed    --version=9x|v10 --base=<url> --book=<file> --orders=N [--carts=M] [--tenants=T] [--concurrency=C]
 * driver traffic --version=9x|v10 --base=<url> --book=<file> --seconds=S [--touched=<file>] [--create=K] [--concurrency=C]
 * driver await   --base=<v10 url> --touched=<file> [--timeout=S]
 * driver states  --version=9x|v10 --base=<url> --book=<file> --out=<file> [--sample=N] [--query-concurrency=C]
 * driver access  --base=<v10 url> --book=<file> [--tenant=t0] [--sample=N] [--query-concurrency=C]
 * driver compare <states a> <states b>
 * driver hostile --base=<v10 view store url> --expected=<file> --store=mongo|postgres  (see HostileRows)
 * driver views …  (the view store's part, see ViewsDriver)
 * ```
 *
 * - `seed` creates N orders, each taken through a lifecycle drawn from its index (some only created, some with a
 *   changed address, some paid, shipped and received), and M carts; the order book records where each order stands.
 *   Half the orders are tagged, before any address change, with a region and teams (9.x's tags command); some are
 *   tagged again with another region and no team, some cleared.
 * - `traffic` moves existing orders on by one step at a time for S seconds, and adds to carts; with `--create`, it
 *   creates K new orders instead, and nothing else, and fails unless the host takes all K. Some of its steps tag an
 *   order again. It records each order it wrote and its version in the touched file. It fails too when the host
 *   confirmed no order at a higher version, since `await` would then wait for nothing, and when a command on an order is
 *   applied without a higher version or answered of another order, or any is refused for anything but a race that very
 *   command can lose to another worker, of which `--concurrency=1` has none (`unexpected`; `failed` counts the lost
 *   races as well). A refusal for the order's status is such a race only if the run ends with the order past it.
 * - `await` waits until the rehearsal host holds every touched order at its version: the tail's lag behind 9.x.
 * - `states` reads every N-th order's state; `compare` compares two such files (of orders, or of views), numbers by
 *   value, and exits with 3 when one differs. It leaves out, on both sides, the instances either file lists as stale
 *   (`views states` on 9.x), and counts them.
 * - `access` reads a tenant's orders under the access policy, once the access walk has stamped them: a caller of the
 *   region most of them are tagged with reads every N-th order's state, and its streams, when it is of that region,
 *   and neither otherwise; and no stream of another order is among the events it finds: `leaked` counts those of
 *   another region or tenant, `unread` those of an order whose own state read failed, whose region is not known.
 *
 * `states` and `access` ask at most `--query-concurrency` reads at once, [DEFAULT_QUERY_CONCURRENCY] or `--concurrency`
 * when that is lower: a host's store runs few queries at once and refuses the rest (429), so a load meant for commands
 * would measure those refusals.
 *
 * Each command prints one JSON line of its numbers, which rehearse.sh copies into the report.
 *
 * Each worker of `traffic` draws its commands from its own `randomOf`: others in every run, the same ones in a test.
 */
class RehearsalDriver internal constructor(private val args: List<String>, private val randomOf: (Int) -> Random) {
    constructor(args: List<String>) : this(args, { worker -> Random(worker * WORKER_SEED + System.nanoTime()) })

    private val options: Map<String, String> = args.filter { it.startsWith("--") }.associate { option ->
        option.removePrefix("--").split('=', limit = 2).let { it[0] to it.getOrElse(1) { "true" } }
    }
    private val concurrency = options["concurrency"]?.toInt() ?: DEFAULT_CONCURRENCY
    private val queryConcurrency =
        options["query-concurrency"]?.toInt() ?: minOf(concurrency, DEFAULT_QUERY_CONCURRENCY)

    init {
        require(concurrency >= 1) { "--concurrency is at least 1, not $concurrency." }
        require(queryConcurrency >= 1) { "--query-concurrency is at least 1, not $queryConcurrency." }
    }

    fun run(): Int = when (args.firstOrNull()) {
        "seed" -> seed()
        "traffic" -> traffic()
        "await" -> await()
        "states" -> states()
        "access" -> access()
        "compare" -> compare(File(args[1]), File(args[2]))
        "hostile" -> HostileRows(
            ViewEndpoints.of("v10", required("base")),
            File(required("expected")),
            required("store"),
        ).run()
        "views" -> ViewsDriver(args.drop(1), concurrency).run()
        else -> {
            System.err.println(
                "Usage: driver seed|traffic|await|states|access|compare|hostile|views … (see RehearsalDriver)",
            )
            USAGE
        }
    }

    private fun required(name: String): String = options[name] ?: throw IllegalArgumentException("--$name is required.")

    private fun endpoints(): Endpoints = Endpoints.of(required("version"), required("base"))

    private fun seed(): Int {
        val endpoints = endpoints()
        val orders = required("orders").toInt()
        val carts = options["carts"]?.toInt() ?: (orders / 2)
        val tenants = options["tenants"]?.toInt() ?: DEFAULT_TENANTS
        val stats = Stats()
        val book = ConcurrentHashMap<String, BookedOrder>()
        val thrown = parallel(0 until orders, concurrency, stats::countFailure) { index ->
            val random = Random(index)
            val ref =
                OrderRef(
                    "o-%08d".format(Locale.ROOT, index),
                    "t${index % tenants}",
                    "c-%06d".format(Locale.ROOT, index % carts.coerceAtLeast(1)),
                )
            book[ref.id] = lifecycle(endpoints, ref, random, Random(index + TAG_SEED), stats)
        } + parallel(0 until carts, concurrency, stats::countFailure) { index ->
            val customer = "c-%06d".format(Locale.ROOT, index)
            repeat(1 + index % 3) { line ->
                stats.count(
                    endpoints.addCartItem(
                        customer,
                        """{"productId":"p${(index + line) % PRODUCTS}","quantity":${1 + line}}"""
                    )
                )
            }
        }
        File(
            required("book")
        ).writeText(book.values.sortedBy { it.ref.id }.joinToString("\n", postfix = "\n") { it.line() })
        println(
            stats.json(
                "seed",
                "\"orders\":${book.size},\"carts\":$carts,\"tenants\":$tenants,\"tags\":${stats.tags.get()}"
            )
        )
        return if (thrown == 0L && stats.failed.get() == 0L) OK else FAILED
    }

    /** Creates [ref] and takes it as far through its lifecycle as [random] draws, tagging it as [tagging] draws. */
    private fun lifecycle(
        endpoints: Endpoints,
        ref: OrderRef,
        random: Random,
        tagging: Random,
        stats: Stats
    ): BookedOrder {
        val quantity = 1 + random.nextInt(MAX_QUANTITY)
        val total = quantity * PRICE
        var booked = BookedOrder(ref, "NONE", 0, total)
        fun step(status: String, outcome: Outcome): Boolean {
            stats.count(outcome)
            if (outcome.ok) {
                booked = booked.copy(status = status, version = outcome.version ?: (booked.version + 1))
            }
            return outcome.ok
        }
        val created = step("CREATED", endpoints.createOrder(ref, createBody(random, quantity)))
        if (!created) return booked
        // Before the address changes: 9.x's tags extractor then keeps the former province among the order's tags.
        for ((region, teams) in tagsOf(tagging)) {
            if (!step("CREATED", endpoints.tagOrder(ref, region, teams))) return booked
            stats.tags.incrementAndGet()
        }
        if (random.nextInt(PERCENT) < ADDRESS_CHANGED && !step("CREATED", endpoints.changeAddress(ref, addressBody(random)))) {
            return booked
        }
        if (random.nextInt(PERCENT) >= PAID || !step("PAID", endpoints.payOrder(ref, payBody(ref, total)))) return booked
        if (random.nextInt(PERCENT) >= SHIPPED || !step("SHIPPED", endpoints.shipOrder(ref))) return booked
        if (random.nextInt(PERCENT) < RECEIVED) step("RECEIVED", endpoints.receiptOrder(ref))
        return booked
    }

    private fun traffic(): Int {
        val toCreate = options["create"]?.toLong() ?: 0
        require(toCreate >= 0) { "--create must be at least 0, not $toCreate." }
        val bookFile = File(required("book"))
        val run = Traffic(
            endpoints(),
            bookFile.readLines().filter { it.isNotBlank() }.map(BookedOrder::parse),
            toCreate,
        )
        val deadline = System.nanoTime() + required("seconds").toLong() * NANOS_PER_SECOND
        val thrown = parallel(0 until concurrency, concurrency, run.stats::countFailure) { worker ->
            val random = randomOf(worker)
            while (System.nanoTime() < deadline && run.next(random)) {
                // Each call sends one command.
            }
        }
        run.countUnexplained()
        bookFile.writeText(run.book.values.sortedBy { it.ref.id }.joinToString("\n", postfix = "\n") { it.line() })
        options["touched"]?.let { path ->
            File(
                path
            ).writeText(run.touched.values.sortedBy { it.ref.id }.joinToString("\n", postfix = "\n") { it.line() })
        }
        val unexpected = run.stats.unexpected.get()
        println(
            run.stats.json(
                "traffic",
                "\"touched\":${run.touched.size},\"created\":${run.createdCount()},\"unexpected\":$unexpected",
            )
        )
        // Not whether any command succeeded: a cart's touches no order, and leaves `await` nothing to wait for.
        val moved = if (run.toCreate > 0) run.createdCount() == run.toCreate else run.touched.isNotEmpty()
        return if (thrown == 0L && unexpected == 0L && moved) OK else FAILED
    }

    /**
     * One run of `traffic` over [orders]: either it creates [toCreate] orders and nothing else, or it moves orders on
     * and fills carts.
     */
    private inner class Traffic(val endpoints: Endpoints, orders: List<BookedOrder>, val toCreate: Long) {
        val book = ConcurrentHashMap(orders.associateBy { it.ref.id })
        val touched = ConcurrentHashMap<String, BookedOrder>()
        val stats = Stats(allowConflicts = concurrency > 1)

        /** The orders refused a step for their status, each with the status it was booked at when the step was sent. */
        private val statusConflicts = ConcurrentHashMap.newKeySet<Pair<String, String>>()
        private val asked = AtomicLong()
        private val ids = book.keys.sorted()

        /** The orders the host took of those it was to create: a run that creates touches no other. */
        fun createdCount(): Long = if (toCreate > 0) touched.size.toLong() else 0

        /** Sends one command; false once there is nothing left to send. */
        fun next(random: Random): Boolean = when {
            toCreate > 0 -> asked.incrementAndGet().let { number ->
                if (number <= toCreate) {
                    create(
                        random,
                        number
                    )
                } else {
                    false
                }
            }
            random.nextInt(PERCENT) < CART_SHARE -> addToCart(random)
            else -> advance(random)
        }

        private fun create(random: Random, number: Long): Boolean {
            val ref = OrderRef(
                "n-%s-%06d".format(Locale.ROOT, endpoints.javaClass.simpleName.lowercase(), number),
                "t0",
                "c-000000",
            )
            val quantity = 1 + random.nextInt(MAX_QUANTITY)
            val outcome = endpoints.createOrder(ref, createBody(random, quantity))
            stats.countVersioned(outcome, before = 0)?.let { booked(BookedOrder(ref, "CREATED", it, quantity * PRICE)) }
            return true
        }

        private fun addToCart(random: Random): Boolean {
            val customer = "c-%06d".format(Locale.ROOT, random.nextInt(ids.size / 2 + 1))
            stats.count(
                endpoints.addCartItem(customer, """{"productId":"p${random.nextInt(PRODUCTS)}","quantity":1}""")
            )
            return true
        }

        /**
         * Moves a random order on by one step, or tags it again; one already received is only tagged. Only a version
         * the host answers of this very order, above the one before, is progress ([Stats.countVersioned]).
         */
        private fun advance(random: Random): Boolean {
            val order = book[ids[random.nextInt(ids.size)]] ?: return true
            val (status, outcome) = if (random.nextInt(PERCENT) < TAG_SHARE) {
                order.status to endpoints.tagOrder(order.ref, REGIONS[random.nextInt(REGIONS.size)], teamsOf(random))
            } else {
                when (order.status) {
                    "CREATED" -> "PAID" to endpoints.payOrder(order.ref, payBody(order.ref, order.total))
                    "PAID" -> "SHIPPED" to endpoints.shipOrder(order.ref)
                    "SHIPPED" -> "RECEIVED" to endpoints.receiptOrder(order.ref)
                    else -> return true
                }
            }
            // A run of one worker has already counted it as unexpected: it has no other to lose a race to.
            if (outcome.statusConflict && concurrency > 1) statusConflicts += order.ref.id to order.status
            stats.countVersioned(outcome, order.version, target = order.ref.id)
                ?.let { booked(order.copy(status = status, version = it)) }
            return true
        }

        /**
         * Once every worker is done, counts as unexpected each status conflict no worker's answer explains: the order
         * was refused a step from a status that nobody took it past, so nobody won the race.
         */
        fun countUnexplained() = statusConflicts.forEach { (id, expected) ->
            val status = book.getValue(id).status
            if (BookedOrder.statusRank(status) <= BookedOrder.statusRank(expected)) {
                stats.countUnexpected("unexplained-status-conflict $id still $status")
            }
        }

        /** Books [order], unless another worker's answer about it came first and says more ([BookedOrder.latest]). */
        private fun booked(order: BookedOrder) {
            book.merge(order.ref.id, order, BookedOrder::latest)
            touched.merge(order.ref.id, order, BookedOrder::latest)
        }
    }

    private fun await(): Int {
        val endpoints = Endpoints.of("v10", required("base"))
        val touched = File(required("touched")).readLines().filter { it.isNotBlank() }.map(BookedOrder::parse)
        val started = System.nanoTime()
        val deadline = started + (options["timeout"]?.toLong() ?: DEFAULT_AWAIT_SECONDS) * NANOS_PER_SECOND
        var waiting = touched
        while (waiting.isNotEmpty() && System.nanoTime() < deadline) {
            waiting = waiting.filter { order -> (endpoints.orderState(order.ref)?.first ?: 0) < order.version }
            if (waiting.isNotEmpty()) Thread.sleep(POLL_MILLIS)
        }
        val millis = (System.nanoTime() - started) / NANOS_PER_MILLI
        println("""{"command":"await","orders":${touched.size},"behind":${waiting.size},"caughtUpMillis":$millis}""")
        return if (waiting.isEmpty()) OK else FAILED
    }

    private fun states(): Int {
        val endpoints = endpoints()
        val every = options["sample"]?.toInt() ?: 1
        val orders = File(required("book")).readLines().filter { it.isNotBlank() }.map(BookedOrder::parse)
            .filterIndexed { index, _ -> index % every == 0 }
        val states = ConcurrentHashMap<String, JsonNode>()
        val thrown = parallel(orders.indices, queryConcurrency) { index ->
            val order = orders[index]
            endpoints.orderState(order.ref)?.let { (_, state) -> states[order.ref.id] = normalized(state) }
        }
        val out = Endpoints.MAPPER.createObjectNode()
        states.toSortedMap().forEach { (id, state) -> out.set(id, state) }
        File(required("out")).writeText(Endpoints.MAPPER.writeValueAsString(out))
        println("""{"command":"states","sampled":${orders.size},"read":${states.size},"failed":$thrown}""")
        return if (thrown == 0L && states.size == orders.size) OK else FAILED
    }

    private fun access(): Int {
        val endpoints = Endpoints.V10(URI.create(required("base")))
        val tenant = options["tenant"] ?: "t0"
        val every = options["sample"]?.toInt() ?: 1
        val orders = File(required("book")).readLines().filter { it.isNotBlank() }.map(BookedOrder::parse)
            .filter { it.ref.tenant == tenant }
        // Each order's version and region, read by a caller of the whole tenant.
        val read = ConcurrentHashMap<String, Pair<Int, String?>>()
        val readFailed = parallel(orders.indices, queryConcurrency) { index ->
            val ref = orders[index].ref
            endpoints.accessState(ref)?.let { (version, state) ->
                read[ref.id] = version to state.get("region")?.takeUnless { it.isNull }?.asString()
            }
        }
        val region = read.values.mapNotNull { it.second }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        if (region == null) {
            println(
                """{"command":"access","tenant":"$tenant","orders":${orders.size},"read":${read.size},""" +
                    """"tagged":0,"failed":$readFailed}"""
            )
            return FAILED
        }
        val sampled = orders.filterIndexed { index, _ -> index % every == 0 }.filter { read.containsKey(it.ref.id) }
        val visible = AtomicLong()
        val streams = AtomicLong()
        val wrongStates = AtomicLong()
        val wrongStreams = AtomicLong()
        val probeFailed = parallel(sampled.indices, queryConcurrency) { index ->
            val ref = sampled[index].ref
            val (version, tagged) = read.getValue(ref.id)
            val sees = tagged == region
            if (sees) {
                visible.incrementAndGet()
                streams.addAndGet(version.toLong())
            }
            if (endpoints.stateStatus(ref, region) != if (sees) Endpoints.OK else Endpoints.NOT_FOUND) {
                wrongStates.incrementAndGet()
            }
            if (endpoints.streams(ref, region) != if (sees) version.toLong() else 0L) wrongStreams.incrementAndGet()
        }
        val failed = readFailed + probeFailed
        val listed = endpoints.streamOrders(tenant, region, LIST_LIMIT)
        val (leaked, unread) = listedAnomalies(listed, orders, read, region)
        println(
            """{"command":"access","tenant":"$tenant","region":"$region","orders":${orders.size},"read":${read.size},""" +
                """"sampled":${sampled.size},"visible":${visible.get()},"streams":${streams.get()},""" +
                """"wrongStates":${wrongStates.get()},"wrongStreams":${wrongStreams.get()},""" +
                """"listed":${listed.size},"leaked":$leaked,"unread":$unread,"failed":$failed}""",
        )
        val wrong = wrongStates.get() + wrongStreams.get() + leaked + unread + failed
        return if (read.size == orders.size && listed.isNotEmpty() && wrong == 0L) OK else FAILED
    }

    /**
     * Classifies [listed] ids from an events query for [region] into `(leaked, unread)`: an order whose own state read
     * failed has no known region (counted as `unread`, failing the step without a false leak report, #11482); an order
     * not in [orders] or read in another region is counted as `leaked`.
     */
    private fun listedAnomalies(
        listed: List<String>,
        orders: List<BookedOrder>,
        read: Map<String, Pair<Int, String?>>,
        region: String,
    ): Pair<Int, Int> {
        val orderIds = orders.mapTo(HashSet()) { it.ref.id }
        val leaked = listed.count { id -> id !in orderIds || read[id]?.let { it.second != region } == true }
        val unread = listed.count { id -> id in orderIds && id !in read }
        return leaked to unread
    }

    private fun compare(left: File, right: File): Int {
        val a = Endpoints.MAPPER.readTree(left)
        val b = Endpoints.MAPPER.readTree(right)
        val stale = listOf(a, b).flatMap { it.get(Endpoints.STALE)?.propertyNames().orEmpty() }.toSet()
        val ids = (a.propertyNames() + b.propertyNames()).filter { it != Endpoints.STALE && it !in stale }.toSortedSet()
        val differing = ids.filter { id -> a.get(id) == null || b.get(id) == null || !same(a.get(id), b.get(id)) }
        differing.take(MAX_PRINTED).forEach { System.err.println("DIFFERS $it: ${a.get(it)} / ${b.get(it)}") }
        println("""{"command":"compare","instances":${ids.size},"differing":${differing.size},"stale":${stale.size}}""")
        return if (differing.isEmpty()) OK else DIFFERS
    }

    /** [state] without what one version derives and the other keeps elsewhere: 9.x's `id`, which V10's ref holds. */
    private fun normalized(state: JsonNode): JsonNode = (state.deepCopy() as ObjectNode).apply { remove("id") }

    private fun same(left: JsonNode, right: JsonNode): Boolean = when {
        left.isNumber && right.isNumber -> left.decimalValue().compareTo(right.decimalValue()) == 0
        left.isObject && right.isObject -> left.propertyNames().toSet() == right.propertyNames().toSet() &&
            left.propertyNames().all { same(left.get(it), right.get(it)) }

        left.isArray && right.isArray -> left.size() == right.size() && (0 until left.size()).all {
            same(left.get(it), right.get(it))
        }
        else -> left == right
    }

    private fun createBody(random: Random, quantity: Int): String =
        """{"items":[{"productId":"p${random.nextInt(PRODUCTS)}","price":$PRICE,"quantity":$quantity}],""" +
            """"address":${addressBody(random, field = false)},"fromCart":${random.nextInt(PERCENT) < FROM_CART}}"""

    private fun addressBody(random: Random, field: Boolean = true): String {
        val address = """{"country":"China","province":"P${random.nextInt(PROVINCES)}","city":"C${random.nextInt(PROVINCES)}",""" +
            """"district":"D${random.nextInt(PROVINCES)}","detail":"${random.nextInt(DETAILS)}"}"""
        return if (field) """{"shippingAddress":$address}""" else address
    }

    private fun payBody(ref: OrderRef, total: Int): String = """{"paymentId":"pay-${ref.id}","amount":$total}"""

    /**
     * The tags of an order, in the order they are applied, each a region (none for null) and teams: none for half the
     * orders; else a region and teams, then for some another region and no team (a key the replace removes), or for
     * some nothing (a clear, 9.x's empty map).
     */
    private fun tagsOf(random: Random): List<Pair<String?, List<String>>> {
        if (random.nextInt(PERCENT) >= TAGGED) {
            return emptyList()
        }
        val first = REGIONS[random.nextInt(REGIONS.size)]
        val tags = mutableListOf<Pair<String?, List<String>>>(first to teamsOf(random))
        val again = random.nextInt(PERCENT)
        when {
            again < RETAGGED -> tags += REGIONS.filter { it != first }[random.nextInt(REGIONS.size - 1)] to emptyList()
            again < RETAGGED + CLEARED -> tags += null to emptyList()
        }
        return tags
    }

    /** One team or more. */
    private fun teamsOf(random: Random): List<String> =
        TEAMS.filter { random.nextBoolean() }.ifEmpty { listOf(TEAMS[random.nextInt(TEAMS.size)]) }

    private companion object {
        const val OK = 0
        const val FAILED = 1
        const val USAGE = 2
        const val DIFFERS = 3
        const val DEFAULT_CONCURRENCY = 32

        /** Below the reads a host's store runs or queues at once: on PostgreSQL 2 to 5 run and 8 wait. */
        const val DEFAULT_QUERY_CONCURRENCY = 8
        const val DEFAULT_TENANTS = 4
        const val DEFAULT_AWAIT_SECONDS = 300L
        const val PRICE = 10
        const val PRODUCTS = 20
        const val PROVINCES = 30
        const val DETAILS = 1000
        const val MAX_QUANTITY = 5
        const val PERCENT = 100
        const val ADDRESS_CHANGED = 30
        const val PAID = 70
        const val SHIPPED = 60
        const val RECEIVED = 50
        const val CART_SHARE = 20
        const val TAGGED = 50
        const val RETAGGED = 30
        const val CLEARED = 10

        /** The share of traffic steps that tag an order again. */
        const val TAG_SHARE = 10
        const val TAG_SEED = 104_729
        const val LIST_LIMIT = 1000
        val REGIONS = listOf("east", "west", "north", "south")
        val TEAMS = listOf("a", "b", "c")

        /** The share of orders placed from the customer's cart, which the cart saga then empties of their products. */
        const val FROM_CART = 10
        const val WORKER_SEED = 7919
        const val POLL_MILLIS = 200L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

fun main(args: Array<String>) {
    exitProcess(RehearsalDriver(args.toList()).run())
}
