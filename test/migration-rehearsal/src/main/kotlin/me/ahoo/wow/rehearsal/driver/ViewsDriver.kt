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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/** Where the driver left a view: its owner after any share or claim, its title and version, whether it is deleted. */
data class BookedView(val ref: ViewRef, val title: String, val version: Int, val deleted: Boolean) {
    fun line(): String = listOf(ref.id, ref.tenant, ref.owner, title, version, if (deleted) 1 else 0).joinToString("\t")

    companion object {
        fun parse(line: String): BookedView = line.split('\t').let {
            BookedView(ViewRef(it[0], it[1], it[2]), it[3], it[4].toInt(), it[5] == "1")
        }
    }
}

/** One user's preferences for a definition, or (owner `(shared)`, definition the dataset) a tenant's wording. */
data class BookedSetting(
    val tenant: String,
    val owner: String,
    val definition: String,
    val version: Int,
    val cleared: Boolean
) {
    fun line(): String = listOf(tenant, owner, definition, version, if (cleared) 1 else 0).joinToString("\t")

    companion object {
        fun parse(line: String): BookedSetting = line.split('\t').let {
            BookedSetting(it[0], it[1], it[2], it[3].toInt(), it[4] == "1")
        }
    }
}

/**
 * The view store's part of the rehearsal (`driver views …`), against the 9.x view store the example-server embeds or
 * the V10 view store service:
 *
 * ```text
 * driver views seed     --base=<9.x url> --book=<file> --settings=<file> --views=N [--tenants=T] [--users=U]
 * driver views traffic --version=9x|v10 --base=<url> --book=<file> --seconds=S [--touched=<file>] [--create=K]
 * driver views await   --base=<v10 url> --touched=<file> [--timeout=S]
 * driver views states  --version=9x|v10 --base=<url> --book=<file> --out=<file> [--sample=N]
 * driver views verify   --base=<9.x url> --touched=<file>
 * driver views settings --version=9x|v10 --base=<url> --settings=<file>
 * ```
 *
 * - `seed` creates N views in 9.x, each taken through what its index draws: saved, renamed, shared (its owner becomes
 *   `(shared)`) and claimed by another user (a 9.x `ViewAudienceChanged`, an owner transfer), or deleted; each user's
 *   preferences for a definition; each tenant's wording of three datasets, one of them cleared again.
 * - `traffic` renames personal views for S seconds; with `--create`, it creates K views instead (on V10 a
 *   `ViewCreated` at revision 2, which 9.x cannot read), and nothing else, and fails unless the host takes all K. It
 *   fails too when the host confirmed no rename at a higher version, a book without a personal view included, since
 *   `await` and `verify` would then check nothing, and when any command is refused, applied without a higher version or
 *   answered of another view (`unexpected`): one worker at a time renames a view, so no refusal is a lost race.
 * - `await` waits until V10 holds every touched view at its version; `states` reads every N-th view that is not
 *   deleted, its version and its state without what one version derives (`id`, V10's `kind`), for `driver compare`.
 *   Both fail on a view the host does not show, and print what it answered: absent, deleted, or a read that failed
 *   (`unread`), which says nothing of the view ([ViewState]). `states` reads nothing of a book that names a view twice.
 *   9.x is read from its snapshots, the only state its view store serves. 9.x saves one after each command and
 *   acknowledges the command's state event whether the save succeeds or not, so a save that fails (a MongoDB
 *   connection reset, say) is dropped, and the view's snapshot stays at the version before until its next command:
 *   9.x's events still hold the version, and loading the view reads them. So a 9.x view whose snapshot is older than
 *   its booked version is read again for a while; one that stays older is printed `STALE` and left out of the file,
 *   listed under `$stale` with its snapshot's version and its booked one, and `compare` leaves it out on both sides
 *   and counts it. The migration's own check of that snapshot is `migrate-data compare`'s, at the snapshot's version.
 * - `verify` renames, in 9.x after the rollback, every view V10 touched, and checks that 9.x applies it on the version
 *   V10 left: 9.x reads what export wrote back.
 * - `settings` sets again every booked preferences and every wording not cleared, and checks that each lands on the
 *   version after the booked one: on V10 after the cut-over, that its derived ids find what was imported (an id
 *   derived otherwise starts an empty aggregate at version 1); on 9.x after the rollback, that 9.x reads what export
 *   wrote back.
 */
class ViewsDriver(private val args: List<String>, private val concurrency: Int) {
    private val options: Map<String, String> = args.filter { it.startsWith("--") }.associate { option ->
        option.removePrefix("--").split('=', limit = 2).let { it[0] to it.getOrElse(1) { "true" } }
    }

    fun run(): Int = when (args.firstOrNull()) {
        "seed" -> seed()
        "traffic" -> traffic()
        "await" -> await()
        "states" -> states()
        "verify" -> verify()
        "settings" -> settings()
        else -> {
            System.err.println("Usage: driver views seed|traffic|await|states|verify|settings … (see ViewsDriver)")
            USAGE
        }
    }

    private fun required(name: String): String = options[name] ?: throw IllegalArgumentException("--$name is required.")

    private fun book(): List<BookedView> = readViews(File(required("book")))

    private fun seed(): Int {
        val endpoints = ViewEndpoints.of("9x", required("base"))
        val views = required("views").toInt()
        val tenants = options["tenants"]?.toInt() ?: DEFAULT_TENANTS
        val users = options["users"]?.toInt() ?: (views / VIEWS_PER_USER).coerceAtLeast(1)
        val stats = Stats()
        val book = ConcurrentHashMap<String, BookedView>()
        val viewsFailed = parallel(0 until views, concurrency, stats::countFailure) { index ->
            lifecycle(endpoints, index, tenants, users, stats)?.let { book[it.ref.id] = it }
        }
        val settings = ConcurrentHashMap<String, BookedSetting>()
        val preferencesFailed = parallel(0 until users, concurrency, stats::countFailure) { index ->
            val setting = BookedSetting(tenant(index, tenants), user(index), definition(index), 0, false)
            val outcome = endpoints.setPreferences(
                setting.tenant,
                setting.owner,
                setting.definition,
                preferences(index, 0)
            )
            stats.count(outcome)
            if (outcome.ok) settings[setting.key()] = setting.copy(version = outcome.version ?: 1)
        }
        val wordingsFailed = parallel(0 until tenants, concurrency, stats::countFailure) { index ->
            DATASETS.forEach { dataset ->
                val setting = BookedSetting("t$index", ViewEndpoints.SHARED, dataset, 0, false)
                val outcome = endpoints.setWording(setting.tenant, dataset, wording(setting.tenant, dataset, 0))
                stats.count(outcome)
                if (outcome.ok) settings[setting.key()] = setting.copy(version = outcome.version ?: 1)
            }
            val cleared = endpoints.clearWording("t$index", DATASETS.last())
            stats.count(cleared)
            settings.computeIfPresent(
                BookedSetting("t$index", ViewEndpoints.SHARED, DATASETS.last(), 0, false).key()
            ) { _, wording ->
                wording.copy(version = cleared.version ?: (wording.version + 1), cleared = cleared.ok)
            }
        }
        val thrown = viewsFailed + preferencesFailed + wordingsFailed
        writeSettings(File(required("settings")), settings.values)
        writeViews(File(required("book")), book.values)
        val deleted = book.values.count { it.deleted }
        val shared = book.values.count { it.ref.owner == ViewEndpoints.SHARED }
        println(
            stats.json(
                "views-seed",
                "\"views\":${book.size},\"shared\":$shared,\"deleted\":$deleted,\"preferences\":$users," +
                    "\"wordings\":${tenants * DATASETS.size}",
            )
        )
        return if (thrown == 0L && stats.failed.get() == 0L) OK else FAILED
    }

    /** Creates view [index] and takes it through what its index draws; null when it could not be created. */
    private fun lifecycle(endpoints: ViewEndpoints, index: Int, tenants: Int, users: Int, stats: Stats): BookedView? {
        val random = Random(index)
        val owner = user(index % users)
        val kind = KINDS[index % KINDS.size]
        val title = "View $index"
        val created = endpoints.create(
            tenant(index % users, tenants),
            owner,
            """{"definitionId":"${definition(index)}","title":"$title","config":${config(kind, index)}}""",
        )
        stats.count(created)
        val id = created.id ?: return null
        var booked = BookedView(ViewRef(id, tenant(index % users, tenants), owner), title, created.version ?: 1, false)
        fun step(outcome: Outcome, next: (BookedView) -> BookedView): Boolean {
            stats.count(outcome)
            if (outcome.ok) booked = next(booked).copy(version = outcome.version ?: (booked.version + 1))
            return outcome.ok
        }
        if (random.nextInt(PERCENT) < SAVED) step(endpoints.save(booked.ref, config(kind, index + 1))) { it }
        if (random.nextInt(PERCENT) < RENAMED) {
            val renamed = "$title renamed"
            step(endpoints.rename(booked.ref, renamed)) { it.copy(title = renamed) }
        }
        when (random.nextInt(PERCENT)) {
            in 0 until SHARED -> if (step(endpoints.share(booked.ref)) {
                    it.copy(ref = it.ref.copy(owner = ViewEndpoints.SHARED))
                } &&
                random.nextInt(PERCENT) < CLAIMED
            ) {
                val claimer = user((index + 1) % users)
                step(endpoints.claim(booked.ref, claimer)) { it.copy(ref = it.ref.copy(owner = claimer)) }
            }

            in SHARED until SHARED + DELETED -> step(endpoints.delete(booked.ref)) { it.copy(deleted = true) }
        }
        return booked
    }

    private fun traffic(): Int {
        val toCreate = options["create"]?.toInt() ?: 0
        require(toCreate >= 0) { "--create must be at least 0, not $toCreate." }
        val endpoints = ViewEndpoints.of(required("version"), required("base"))
        val bookFile = File(required("book"))
        val run = Traffic(endpoints, readViews(bookFile))
        val thrown = if (toCreate > 0) run.create(toCreate) else run.rename(required("seconds").toLong())
        val created = if (toCreate > 0) run.touched.size else 0
        writeViews(bookFile, run.book.values)
        options["touched"]?.let { writeViews(File(it), run.touched.values) }
        val unexpected = run.stats.unexpected.get()
        println(
            run.stats.json(
                "views-traffic",
                "\"touched\":${run.touched.size},\"created\":$created,\"unexpected\":$unexpected",
            )
        )
        val moved = if (toCreate > 0) created == toCreate else run.touched.isNotEmpty()
        return if (thrown == 0L && unexpected == 0L && moved) OK else FAILED
    }

    /** One run of `traffic` over the booked views: it renames personal views, or creates some. */
    private inner class Traffic(val endpoints: ViewEndpoints, views: List<BookedView>) {
        val book = ConcurrentHashMap(views.associateBy { it.ref.id })
        val touched = ConcurrentHashMap<String, BookedView>()
        val stats = Stats(allowConflicts = false)
        private val personal = views.filter { !it.deleted && it.ref.owner != ViewEndpoints.SHARED }.map { it.ref.id }
            .sorted()
        private val sequence = AtomicLong()

        fun create(count: Int): Long = parallel(0 until count, concurrency, stats::countFailure) { index ->
            val owner = user(0)
            val title = "New view $index"
            val outcome = endpoints.create(
                tenant(0, 1),
                owner,
                """{"definitionId":"${definition(
                    index
                )}","title":"$title","config":${config(KINDS[index % KINDS.size], index)}}""",
            )
            val version = stats.countVersioned(outcome, before = 0) ?: return@parallel
            outcome.id?.let { booked(BookedView(ViewRef(it, tenant(0, 1), owner), title, version, false)) }
        }

        fun rename(seconds: Long): Long {
            if (personal.isEmpty()) System.err.println("The book holds no personal view to rename.")
            val deadline = System.nanoTime() + seconds * NANOS_PER_SECOND
            return parallel(0 until concurrency, concurrency, stats::countFailure) { worker ->
                val random = Random(worker * WORKER_SEED + System.nanoTime())
                while (System.nanoTime() < deadline && personal.isNotEmpty()) {
                    renameOne(personal[random.nextInt(personal.size)])
                }
            }
        }

        /**
         * Renames view [id], unless another worker is renaming it: one command at a time per view. The title is never
         * the view's own, left by an earlier run that counted from 1 too: V10 answers such a rename as unchanged. Only
         * a version the host answers of this very view, above the one before, is progress ([Stats.countVersioned]).
         */
        private fun renameOne(id: String) {
            val view = book.remove(id) ?: return
            var next = view
            try {
                val title = generateSequence { "View $id #${sequence.incrementAndGet()}" }.first { it != view.title }
                val outcome = endpoints.rename(view.ref, title)
                stats.countVersioned(outcome, view.version, target = id)?.let {
                    next = view.copy(title = title, version = it)
                    touched[id] = next
                }
            } finally {
                book[id] = next
            }
        }

        private fun booked(view: BookedView) {
            book[view.ref.id] = view
            touched[view.ref.id] = view
        }
    }

    private fun await(): Int {
        val endpoints = ViewEndpoints.of("v10", required("base"))
        val touched = readViews(File(required("touched")))
        val started = System.nanoTime()
        val deadline = started + (options["timeout"]?.toLong() ?: DEFAULT_AWAIT_SECONDS) * NANOS_PER_SECOND
        var waiting = touched
        var read = emptyMap<String, ViewState>()
        while (waiting.isNotEmpty() && System.nanoTime() < deadline) {
            read = endpoints.readStates(waiting.map { it.ref })
            waiting = waiting.filterNot { view -> read[view.ref.id].let { it is ViewState.Present && it.version >= view.version } }
            if (waiting.isNotEmpty()) Thread.sleep(POLL_MILLIS)
        }
        val millis = (System.nanoTime() - started) / NANOS_PER_MILLI
        waiting.take(MAX_PRINTED).forEach { view ->
            System.err.println("BEHIND view ${view.ref.id}, booked at v${view.version}: ${read[view.ref.id]}")
        }
        val unread = waiting.count { read[it.ref.id] is ViewState.ReadFailure }
        println(
            """{"command":"views-await","views":${touched.size},"behind":${waiting.size},"unread":$unread,""" +
                """"caughtUpMillis":$millis}"""
        )
        return if (waiting.isEmpty()) OK else FAILED
    }

    private fun states(): Int {
        val endpoints = ViewEndpoints.of(required("version"), required("base"))
        val every = options["sample"]?.toInt() ?: 1
        val booked = book()
        if (anyTwice(booked)) return FAILED
        val views = booked.filter { !it.deleted }.filterIndexed { index, _ -> index % every == 0 }
        val read = endpoints.readStates(views.map { it.ref }).toMutableMap()
        val stale = if (endpoints is ViewEndpoints.NineX) landed(endpoints, views, read) else emptyList()
        stale.forEach { (view, held) ->
            println(
                "STALE view ${view.ref.id}: 9.x's snapshot is at v${held.version}, below its " +
                    "booked v${view.version}: 9.x dropped that snapshot save, and compare leaves the view out.",
            )
        }
        val staleIds = stale.mapTo(HashSet()) { (view, _) -> view.ref.id }
        val present = sortedMapOf<String, ViewState.Present>()
        val missing = sortedMapOf<String, ViewState>()
        for ((id, held) in read) {
            if (held is ViewState.Present) {
                present[id] = held
            } else {
                missing[id] = held
            }
        }
        val out = Endpoints.MAPPER.createObjectNode()
        present.filterKeys { it !in staleIds }.forEach { (id, held) ->
            out.set(id, normalized(held.state).put("version", held.version))
        }
        if (stale.isNotEmpty()) {
            val listed = out.putObject(Endpoints.STALE)
            stale.forEach { (view, held) ->
                listed.putObject(view.ref.id).put("snapshot", held.version).put("booked", view.version)
            }
        }
        File(required("out")).writeText(Endpoints.MAPPER.writeValueAsString(out))
        // The book says that each is there: one that is absent or deleted is lost, one not read is not known.
        missing.entries.take(MAX_PRINTED).forEach { (id, held) -> System.err.println("MISSING view $id: $held") }
        val unread = missing.values.count { it is ViewState.ReadFailure }
        println(
            """{"command":"views-states","sampled":${views.size},"read":${present.size},""" +
                """"unread":$unread,"stale":${stale.size}}"""
        )
        return if (present.size == views.size && unread == 0 && missing.isEmpty()) OK else FAILED
    }

    /**
     * Whether [views], the whole book, name a view twice, each such view printed: read by id, one of the two would be
     * missing unsaid, and a sample, or a line that says it is deleted, would hide that there are two.
     */
    private fun anyTwice(views: List<BookedView>): Boolean {
        val twice = views.groupingBy { it.ref.id }.eachCount().filterValues { it > 1 }
        twice.entries.take(MAX_PRINTED).forEach { (id, times) ->
            System.err.println("DUPLICATE view $id: the book names it $times times")
        }
        return twice.isNotEmpty()
    }

    /**
     * Reads again, for up to [STALE_WAIT_SECONDS], each of [views] whose 9.x snapshot in [read] is older than its
     * booked version, putting what it reads into [read]; the views whose snapshot is still older, each with it.
     */
    private fun landed(
        endpoints: ViewEndpoints,
        views: List<BookedView>,
        read: MutableMap<String, ViewState>,
    ): List<Pair<BookedView, ViewState.Present>> {
        fun behind() = views.mapNotNull { view ->
            (read[view.ref.id] as? ViewState.Present)?.takeIf { it.version < view.version }?.let { view to it }
        }
        val deadline = System.nanoTime() + STALE_WAIT_SECONDS * NANOS_PER_SECOND
        var stale = behind()
        while (stale.isNotEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(STALE_POLL_MILLIS)
            read += endpoints.readStates(stale.map { (view, _) -> view.ref })
            stale = behind()
        }
        return stale
    }

    private fun verify(): Int {
        val endpoints = ViewEndpoints.of("9x", required("base"))
        val touched = readViews(File(required("touched")))
        val mismatched = ConcurrentHashMap<String, String>()
        val stats = Stats()
        val thrown = parallel(touched.indices, concurrency, stats::countFailure) { index ->
            val view = touched[index]
            val outcome = endpoints.rename(view.ref, "${view.title} (9.x again)")
            stats.count(outcome)
            if (outcome.version != view.version + 1) {
                mismatched[view.ref.id] = "${outcome.version ?: outcome.error} after V10's ${view.version}"
            }
        }
        mismatched.entries.take(MAX_PRINTED).forEach { (id, why) -> System.err.println("MISMATCH $id: $why") }
        println(
            stats.json("views-verify", "\"views\":${touched.size},\"mismatched\":${mismatched.size}")
        )
        return when {
            thrown > 0L -> FAILED
            mismatched.isNotEmpty() -> DIFFERS
            else -> OK
        }
    }

    private fun settings(): Int {
        val endpoints = ViewEndpoints.of(required("version"), required("base"))
        val file = File(required("settings"))
        val booked = file.readLines().filter { it.isNotBlank() }.map(BookedSetting::parse)
        val next = ConcurrentHashMap(booked.associateBy { it.key() })
        val mismatched = ConcurrentHashMap<String, String>()
        val stats = Stats()
        val live = booked.filterNot { it.cleared }
        val thrown = parallel(live.indices, concurrency, stats::countFailure) { index ->
            val setting = live[index]
            val outcome = if (setting.owner == ViewEndpoints.SHARED) {
                endpoints.setWording(
                    setting.tenant,
                    setting.definition,
                    wording(setting.tenant, setting.definition, setting.version)
                )
            } else {
                endpoints.setPreferences(
                    setting.tenant,
                    setting.owner,
                    setting.definition,
                    preferences(index, setting.version)
                )
            }
            stats.count(outcome)
            if (outcome.version != setting.version + 1) {
                mismatched[setting.key()] = "${outcome.version ?: outcome.error} after ${setting.version}"
            }
            outcome.version?.let { version -> next[setting.key()] = setting.copy(version = version) }
        }
        mismatched.entries.take(MAX_PRINTED).forEach { (key, why) -> System.err.println("MISMATCH $key: $why") }
        writeSettings(file, next.values)
        val preferences = live.count { it.owner != ViewEndpoints.SHARED }
        println(
            stats.json(
                "views-settings",
                "\"preferences\":$preferences,\"wordings\":${live.size - preferences},\"mismatched\":${mismatched.size}",
            )
        )
        return when {
            thrown > 0L -> FAILED
            mismatched.isNotEmpty() -> DIFFERS
            else -> OK
        }
    }

    /** [state] without what one version derives: 9.x's `id`, which V10's ref holds, and V10's `kind`, from `config`. */
    private fun normalized(state: JsonNode): ObjectNode = (state.deepCopy() as ObjectNode).apply {
        remove("id")
        remove("kind")
    }

    private companion object {
        const val OK = 0
        const val FAILED = 1
        const val USAGE = 2
        const val DIFFERS = 3
        const val DEFAULT_TENANTS = 4
        const val VIEWS_PER_USER = 4
        const val DEFAULT_AWAIT_SECONDS = 300L
        const val DEFINITIONS = 5
        const val PERCENT = 100
        const val SAVED = 50
        const val RENAMED = 50
        const val SHARED = 20
        const val CLAIMED = 50
        const val DELETED = 10
        const val WORKER_SEED = 7919
        const val POLL_MILLIS = 200L
        const val STALE_WAIT_SECONDS = 30L
        const val STALE_POLL_MILLIS = 1_000L
        const val NANOS_PER_MILLI = 1_000_000L
        val KINDS = listOf("record", "analysis")
        val DATASETS = listOf("orders", "carts", "payments")

        fun user(index: Int): String = "u-%04d".format(Locale.ROOT, index)

        /** A user's tenant: each user, and so each view of theirs, is in one tenant. */
        fun tenant(user: Int, tenants: Int): String = "t${user % tenants}"

        fun definition(index: Int): String = "def-${index % DEFINITIONS}"

        fun config(kind: String, seed: Int): String {
            val first = "c${seed % 7}"
            val second = "c${(seed + 3) % 7}"
            // An analysis view's column names an alias, which V10 checks and 9.x did not.
            val key = if (kind == "analysis") "alias" else "field"
            val columns = """[{"$key":"$first"},{"$key":"$second"}]"""
            return when (kind) {
                "analysis" ->
                    """{"kind":"analysis","filter":{"op":"and","children":[]},"groups":[],"metrics":[],"sort":[],"table":{"columns":$columns},"chart":{},"settings":$SETTINGS}"""
                else ->
                    """{"kind":"$kind","filter":{"op":"and","children":[]},"sort":[],"table":{"columns":$columns},"card":{"title":"$first","fields":[]},"settings":$SETTINGS}"""
            }
        }

        /**
         * Members of a config neither view store reads, so each keeps them as its JSON and its store write them:
         * decimals, a long no double holds, keys with a dot and a dollar, a null, and empty ones. 9.x's own encoding of
         * them is then in every comparison of a view; what 9.x is never sent is in the hostile rows (HostileRows).
         */
        const val SETTINGS =
            """{"rate":2.50,"small":0.0000001,"long":9007199254740993,"a.b":"dot","${'$'}c":"dollar",""" +
                """"none":null,"list":[1,null,[]],"empty":{}}"""

        /**
         * A preferences body; [after] (the version it is set after) is part of it, so a set is never one the view
         * store answers as unchanged, without an event.
         */
        fun preferences(seed: Int, after: Int): String =
            """{"order":["${definition(seed)}-a","${definition(seed)}-b"],""" +
                """"autoRun":${seed % 2 == 0},"lastTabs":{"main":"t$seed","after":"v$after"}}"""

        /** A wording body, [after] part of it as in [preferences]. */
        fun wording(tenant: String, dataset: String, after: Int): String =
            """{"title":"$dataset of $tenant after v$after",""" +
                """"recordNoun":"$dataset","fields":{"id":"Id"}}"""

        fun BookedSetting.key(): String = "$tenant/$owner/$definition"

        fun writeSettings(file: File, settings: Collection<BookedSetting>) {
            file.writeText(settings.sortedBy { it.key() }.joinToString("\n", postfix = "\n") { it.line() })
        }

        fun readViews(file: File): List<BookedView> = file.readLines().filter { it.isNotBlank() }.map(BookedView::parse)

        fun writeViews(file: File, views: Collection<BookedView>) {
            file.writeText(views.sortedBy { it.ref.id }.joinToString("\n", postfix = "\n") { it.line() })
        }
    }
}
