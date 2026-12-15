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

package me.ahoo.wow.benchmark.load

/** A remote server process sampled via `/proc/<pid>/stat` and `/proc/<pid>/status` over SSH (`<name>:<user@host>:<pid>`). */
data class RemoteProcess(val name: String, val target: String, val pid: Long) {
    init {
        require(name.isNotBlank()) { "Remote process name must not be blank." }
        require(target.isNotBlank()) { "Remote process target must not be blank." }
        require(pid > 0) { "Remote process pid must be positive, got $pid." }
    }

    companion object {
        /** Parses `<name>:<user@host>:<pid>`, e.g. `node-1:wowbench@10.128.0.22:12345`. */
        fun parse(spec: String): RemoteProcess {
            val firstColon = spec.indexOf(':')
            val lastColon = spec.lastIndexOf(':')
            require(firstColon > 0 && lastColon > firstColon && lastColon < spec.length - 1) {
                "Invalid remote pid '$spec': expected <name>:<user@host>:<pid>."
            }
            val name = spec.substring(0, firstColon).trim()
            val target = spec.substring(firstColon + 1, lastColon).trim()
            val pid = spec.substring(lastColon + 1).trim().toLongOrNull()
                ?: throw IllegalArgumentException("Invalid pid in remote pid '$spec'.")
            return RemoteProcess(name, target, pid)
        }
    }
}

/** A remote Docker container sampled over SSH (`<name>:<user@host>:<container>`). */
data class RemoteContainer(val name: String, val target: String, val container: String) {
    init {
        require(name.isNotBlank()) { "Remote container logical name must not be blank." }
        require(target.isNotBlank()) { "Remote container target must not be blank." }
        require(container.isNotBlank()) { "Remote container name must not be blank." }
    }

    companion object {
        /** Parses `<name>:<user@host>:<container>`, e.g. `postgres:wowbench@10.128.0.24:wow-bench-store`. */
        fun parse(spec: String): RemoteContainer {
            val firstColon = spec.indexOf(':')
            val lastColon = spec.lastIndexOf(':')
            require(firstColon > 0 && lastColon > firstColon && lastColon < spec.length - 1) {
                "Invalid remote container '$spec': expected <name>:<user@host>:<container>."
            }
            val name = spec.substring(0, firstColon).trim()
            val target = spec.substring(firstColon + 1, lastColon).trim()
            val container = spec.substring(lastColon + 1).trim()
            return RemoteContainer(name, target, container)
        }
    }
}

/** A remote store or bus container (`<user@host>:<container>`). */
data class RemoteStore(val target: String, val container: String) {
    init {
        require(target.isNotBlank()) { "Remote store target must not be blank." }
        require(container.isNotBlank()) { "Remote store container must not be blank." }
    }

    companion object {
        /** Parses `<user@host>:<container>`, e.g. `wowbench@10.128.0.24:wow-bench-store`. */
        fun parse(spec: String): RemoteStore {
            val colon = spec.lastIndexOf(':')
            require(colon > 0 && colon < spec.length - 1) {
                "Invalid remote store '$spec': expected <user@host>:<container>."
            }
            return RemoteStore(spec.substring(0, colon).trim(), spec.substring(colon + 1).trim())
        }
    }
}

/** SSH command builder configured from `--remote-ssh-opts`. */
data class SshConfig(val options: List<String> = emptyList()) {
    /** Builds `ssh [options...] <target> <remoteCommand>`. */
    fun command(target: String, remoteCommand: String): List<String> =
        listOf("ssh") + options + listOf(target, remoteCommand)

    companion object {
        val EMPTY = SshConfig()

        /** Detects whether `docker` is accessible directly or requires `sudo docker` on the remote host. */
        const val DOCKER_DETECT = "if [ -w /var/run/docker.sock ]; then DKR=docker; else DKR='sudo docker'; fi"

        /**
         * Splits `--remote-ssh-opts` on whitespace while preserving single- or double-quoted arguments
         * (e.g. `-i /home/wowbench/.ssh/id_ed25519 -o BatchMode=yes -o StrictHostKeyChecking=no`).
         */
        fun parse(raw: String?): SshConfig {
            if (raw.isNullOrBlank()) return EMPTY
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var quote: Char? = null
            var hasToken = false
            for (ch in raw) {
                when {
                    quote != null -> if (ch == quote) {
                        quote = null
                    } else {
                        current.append(ch)
                    }
                    ch == '\'' || ch == '"' -> {
                        quote = ch
                        hasToken = true
                    }
                    ch.isWhitespace() -> if (hasToken) {
                        tokens += current.toString()
                        current.setLength(0)
                        hasToken = false
                    }
                    else -> {
                        current.append(ch)
                        hasToken = true
                    }
                }
            }
            if (hasToken) tokens += current.toString()
            return SshConfig(tokens)
        }

        /** Safely quotes [value] as a single POSIX shell word. */
        fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

        /** Builds a remote shell script that reads `/proc/<pid>/stat` and `/proc/<pid>/status` (`VmRSS`) for [processes]. */
        fun procScript(processes: List<RemoteProcess>): String = buildString {
            append(
                "echo \"meta|\$(getconf CLK_TCK 2>/dev/null || echo 100)|\$(getconf PAGESIZE 2>/dev/null || echo 4096)\"; "
            )
            for (proc in processes) {
                val qName = shellQuote(proc.name)
                val pid = proc.pid
                append("if [ -r /proc/$pid/stat ]; then printf 'stat|%s|%s\\n' $qName \"\$(cat /proc/$pid/stat)\"; ")
                append("else printf 'missing|%s|/proc/$pid/stat could not be read\\n' $qName; fi; ")
                append(
                    "rss=\$(sed -n 's/^VmRSS:[[:space:]]*\\([0-9]*\\).*/\\1/p' /proc/$pid/status 2>/dev/null | head -1); "
                )
                append("[ -n \"\$rss\" ] && printf 'vmrss|%s|%s\\n' $qName \"\$rss\"; ")
            }
        }.trim()

        /**
         * Builds a remote shell script that prints the host's epoch-ms timestamp, reads cgroup v2/v1 CPU & memory
         * counters (falling back to `docker stats --no-stream`) for [containers], and optionally executes the
         * PostgreSQL or MongoDB one-shot counter query.
         */
        fun edgeScript(
            containers: List<RemoteContainer>,
            postgres: RemoteStore? = null,
            postgresDatabase: String = Resources.DEFAULT_DATABASE,
            postgresQuery: String? = null,
            mongo: RemoteStore? = null,
            mongoPort: String = "27017",
            mongoQuery: String? = null,
        ): String = buildString {
            append("$DOCKER_DETECT; ")
            append("t=\$(date +%s%3N 2>/dev/null); [ \"\${#t}\" -ne 13 ] && t=\"\$(date +%s)000\"; echo \"time|\$t\"; ")
            for (rc in containers) {
                val qName = shellQuote(rc.name)
                val qContainer = shellQuote(rc.container)
                append("id=\$(\$DKR inspect -f '{{.Id}}' $qContainer 2>/dev/null | tr -d '\\r\\n'); ")
                append("if [ -n \"\$id\" ]; then ")
                append("printf 'cid|%s|%s\\n' $qName \"\$id\"; ")
                append("d=\$(find /sys/fs/cgroup -maxdepth 5 -type d -name \"*\$id*\" 2>/dev/null | head -1); ")
                append("u=''; m=''; p='-1'; ")
                append("if [ -n \"\$d\" ] && [ -r \"\$d/cpu.stat\" ]; then ")
                append("u=\$(sed -n 's/^usage_usec //p' \"\$d/cpu.stat\" 2>/dev/null); ")
                append("m=\$(cat \"\$d/memory.current\" 2>/dev/null); ")
                append("p=\$(cat \"\$d/memory.peak\" 2>/dev/null || echo -1); ")
                append("elif [ -n \"\$d\" ] && [ -r \"\$d/cpuacct.usage\" ]; then ")
                append("ns=\$(cat \"\$d/cpuacct.usage\" 2>/dev/null); [ -n \"\$ns\" ] && u=\$((ns / 1000)); ")
                append("m=\$(cat \"\$d/memory.usage_in_bytes\" 2>/dev/null); ")
                append("p=\$(cat \"\$d/memory.max_usage_in_bytes\" 2>/dev/null || echo -1); ")
                append("fi; ")
                append("if [ -n \"\$u\" ] && [ -n \"\$m\" ]; then ")
                append("printf 'cgroup|%s|%s|%s|%s\\n' \"\$id\" \"\$u\" \"\$m\" \"\${p:--1}\"; ")
                append("else ")
                val statsFmt = shellQuote("dstats|${rc.name}|{{.CPUPerc}}|{{.MemUsage}}|{{.NetIO}}|{{.BlockIO}}")
                append("\$DKR stats --no-stream --format $statsFmt $qContainer 2>/dev/null; ")
                append("fi; ")
                append("fi; ")
            }
            if (postgres != null && postgresQuery != null) {
                append("printf '%s\\n' ${shellQuote(postgresQuery)} | ")
                append("\$DKR exec -i ${shellQuote(postgres.container)} ")
                append(
                    "sh -c 'PGPASSWORD=\"\${POSTGRES_PASSWORD:-}\" psql -h 127.0.0.1 -U postgres -d \"\$1\" -XqtA' _ ${shellQuote(
                        postgresDatabase
                    )}; "
                )
            }
            if (mongo != null && mongoQuery != null) {
                append("\$DKR exec ${shellQuote(mongo.container)} ")
                append("mongosh --quiet --port ${shellQuote(mongoPort)} --eval ${shellQuote(mongoQuery)}; ")
            }
        }.trim()

        /** Builds a streaming remote shell script for `settle` that prints `@<epochMs>,<name>=<usage_usec>,…` every second. */
        fun usageScript(containers: List<RemoteContainer>): String = buildString {
            append("$DOCKER_DETECT; pairs=''; ")
            for (rc in containers) {
                val qName = shellQuote(rc.name)
                val qContainer = shellQuote(rc.container)
                append("id=\$(\$DKR inspect -f '{{.Id}}' $qContainer 2>/dev/null | tr -d '\\r\\n'); ")
                append("if [ -n \"\$id\" ]; then ")
                append("d=\$(find /sys/fs/cgroup -maxdepth 5 -type d -name \"*\$id*\" 2>/dev/null | head -1); ")
                append("n=$qName; [ -n \"\$d\" ] && pairs=\"\$pairs \$n=\$d\"; ")
                append("fi; ")
            }
            append("while :; do ")
            append("ms=\$(date +%s%3N 2>/dev/null); [ \"\${#ms}\" -ne 13 ] && ms=\"\$(date +%s)000\"; ")
            append("line=\"@\$ms\"; ")
            append("for pair in \$pairs; do ")
            append("n=\"\${pair%%=*}\"; d=\"\${pair#*=}\"; ")
            append("u=\$(sed -n 's/^usage_usec //p' \"\$d/cpu.stat\" 2>/dev/null); ")
            append(
                "if [ -z \"\$u\" ] && [ -r \"\$d/cpuacct.usage\" ]; then ns=\$(cat \"\$d/cpuacct.usage\" 2>/dev/null); [ -n \"\$ns\" ] && u=\$((ns / 1000)); fi; "
            )
            append("[ -n \"\$u\" ] && line=\"\$line,\$n=\$u\"; ")
            append("done; echo \"\$line\" || exit 0; sleep 1; done")
        }

        /** Builds a streaming `docker stats` command for remote containers on one host (diagnostic mode). */
        fun dockerStatsScript(containers: List<RemoteContainer>): String {
            val format = "{{.Name}}\\t{{.CPUPerc}}\\t{{.MemUsage}}\\t{{.NetIO}}\\t{{.BlockIO}}"
            val names = containers.joinToString(" ") { shellQuote(it.container) }
            return "$DOCKER_DETECT; exec \$DKR stats --format ${shellQuote(format)} $names"
        }

        /**
         * Builds a streaming `psql` command in a named sidecar container beside a remote PostgreSQL container
         * (`<store>-<role>`, `--network container:<store>`) so sampler CPU stays outside the store's cgroup and
         * [removeContainerScript] stops the session deterministically (stdin carries the SQL and `\watch`).
         */
        fun postgresStreamScript(store: RemoteStore, database: String, role: String = "published"): String {
            val sidecar = "${store.container}-$role"
            val qSidecar = shellQuote(sidecar)
            val qStore = shellQuote(store.container)
            return "$DOCKER_DETECT; " +
                "\$DKR rm -f $qSidecar >/dev/null 2>&1 || true; " +
                "img=\$(\$DKR inspect --format='{{.Config.Image}}' $qStore); " +
                "pw=\$(\$DKR inspect --format='{{range .Config.Env}}{{println .}}{{end}}' $qStore | " +
                "sed -n 's/^POSTGRES_PASSWORD=//p' | head -n 1); " +
                "exec \$DKR run --rm --init -i --name $qSidecar " +
                "--network ${shellQuote("container:${store.container}")} " +
                "-e \"PGPASSWORD=\$pw\" --entrypoint psql \"\$img\" " +
                "-h 127.0.0.1 -U postgres -d ${shellQuote(database)} -XqtA"
        }

        /**
         * Builds a streaming `mongosh` command in a named sidecar container beside a remote MongoDB container
         * (`<store>-<role>`, `--network container:<store>`) so sampler CPU stays outside the store's cgroup and
         * [removeContainerScript] stops the session deterministically.
         */
        fun mongoStreamScript(
            store: RemoteStore,
            port: String,
            database: String?,
            evalScript: String,
            role: String = "published",
        ): String = buildString {
            val sidecar = "${store.container}-$role"
            val qSidecar = shellQuote(sidecar)
            val qStore = shellQuote(store.container)
            append("$DOCKER_DETECT; ")
            append("\$DKR rm -f $qSidecar >/dev/null 2>&1 || true; ")
            append("img=\$(\$DKR inspect --format='{{.Config.Image}}' $qStore); ")
            append("exec \$DKR run --rm --init --name $qSidecar ")
            append("--network ${shellQuote("container:${store.container}")} ")
            append("--entrypoint mongosh \"\$img\" --quiet --port ${shellQuote(port)}")
            if (database != null) append(" ${shellQuote(database)}")
            append(" --eval ${shellQuote(evalScript)}")
        }

        /** Removes a remote sidecar container if present (idempotent; ignores missing containers). */
        fun removeContainerScript(container: String): String =
            "$DOCKER_DETECT; \$DKR rm -f ${shellQuote(container)} >/dev/null 2>&1 || true"

        /** Inspects the image of a remote Kafka container. */
        fun kafkaInspectScript(store: RemoteStore): String =
            "$DOCKER_DETECT; \$DKR inspect -f '{{.Image}}' ${shellQuote(store.container)}"

        /** Runs `kafka-get-offsets` beside a remote Kafka container (same network, no CPU charged to Kafka's cgroup). */
        fun kafkaOffsetsScript(store: RemoteStore, image: String): String {
            val offsetsName = "${store.container}-offsets"
            return "$DOCKER_DETECT; \$DKR rm -f ${shellQuote(offsetsName)} >/dev/null 2>&1 || true; " +
                "\$DKR run --rm --init --name ${shellQuote(offsetsName)} " +
                "--network ${shellQuote("container:${store.container}")} " +
                "--entrypoint kafka-get-offsets ${shellQuote(image)} --bootstrap-server localhost:9092"
        }
    }
}

/** Remote telemetry targets configured for a multi-VM benchmark run (`--jmx-targets`, `--remote-*`). */
data class RemoteTargets(
    val jmxTargets: List<Allocations.JmxTarget> = emptyList(),
    val processes: List<RemoteProcess> = emptyList(),
    val containers: List<RemoteContainer> = emptyList(),
    val postgres: RemoteStore? = null,
    val mongo: RemoteStore? = null,
    val kafka: RemoteStore? = null,
    val ssh: SshConfig = SshConfig.EMPTY,
) {
    val isEmpty: Boolean
        get() = jmxTargets.isEmpty() && processes.isEmpty() && containers.isEmpty() &&
            postgres == null && mongo == null && kafka == null

    companion object {
        val EMPTY = RemoteTargets()
    }
}

/** Tracks remote sidecar containers (`target to containerName`) and removes them over SSH on stop/complete. */
internal class RemoteSidecars(
    private val ssh: SshConfig,
    private val runCommand: (List<String>, Long) -> CommandOutcome,
) {
    private val all = mutableSetOf<Pair<String, String>>()
    private val published = mutableSetOf<Pair<String, String>>()

    fun track(target: String, container: String, isPublished: Boolean = false) {
        synchronized(this) {
            val entry = target to container
            all += entry
            if (isPublished) published += entry
        }
    }

    fun removePublished(timeoutSeconds: Long) {
        val entries = synchronized(this) {
            published.toList().also { list ->
                published.clear()
                all.removeAll(list.toSet())
            }
        }
        removeEntries(entries, timeoutSeconds)
    }

    fun removeAll(timeoutSeconds: Long) {
        val entries = synchronized(this) {
            all.toList().also {
                all.clear()
                published.clear()
            }
        }
        removeEntries(entries, timeoutSeconds)
    }

    private fun removeEntries(entries: List<Pair<String, String>>, timeoutSeconds: Long) {
        entries.forEach { (target, container) ->
            runCommand(ssh.command(target, SshConfig.removeContainerScript(container)), timeoutSeconds)
        }
    }
}
