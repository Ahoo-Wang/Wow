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

package me.ahoo.wow.gradle

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The Helm a build renders with ([HelmService]): found only when asked for, fetched once into the Gradle user home and
 * checked against the plugin's digests, a local binary only at the pinned version, and every failure naming
 * [HelmService.MIRROR_PROPERTY] and [HelmService.EXECUTABLE_PROPERTY]. Archives are served by a server of the test.
 */
class HelmServiceTest {
    @TempDir
    lateinit var directory: File

    private val requests = AtomicInteger()
    private val served = mutableMapOf<String, ByteArray>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests.incrementAndGet()
            val body = served[exchange.requestURI.path.removePrefix("/")]
            exchange.sendResponseHeaders(if (body == null) 404 else 200, body?.size?.toLong() ?: -1)
            body?.let { exchange.responseBody.use { out -> out.write(it) } }
            exchange.close()
        }
        start()
    }
    private val mirror = "http://127.0.0.1:${server.address.port}/"
    private val project: Project by lazy {
        ProjectBuilder.builder().withProjectDir(
            File(directory, "project")
        ).withGradleUserHomeDir(File(directory, "home"))
            .build()
    }
    private var services = 0

    @AfterEach
    fun stop() = server.stop(0)

    /** A service of the test's own [platform], [digests], cache and properties. */
    private fun service(
        platform: String? = "linux-amd64",
        digests: Map<String, String> = emptyMap(),
        offline: Boolean = false,
        executable: String? = null,
        cache: File = File(directory, "cache"),
        mirror: String? = this.mirror,
        versionTimeout: Duration? = null,
    ): HelmService = project.gradle.sharedServices.registerIfAbsent("helm${services++}", HelmService::class.java) {
        it.parameters.cache.set(cache)
        it.parameters.offline.set(offline)
        it.parameters.mirror.set(mirror)
        it.parameters.executable.set(executable)
        it.parameters.platform.set(platform)
        it.parameters.digests.set(digests)
        it.parameters.versionTimeout.set(versionTimeout)
    }.get()

    @Test
    fun `the platform should be Helm's name of the JVM's, and the table should cover six`() {
        HelmRelease.platformOf("Linux", "amd64").assert().isEqualTo("linux-amd64")
        HelmRelease.platformOf("Linux", "aarch64").assert().isEqualTo("linux-arm64")
        HelmRelease.platformOf("Mac OS X", "x86_64").assert().isEqualTo("darwin-amd64")
        HelmRelease.platformOf("Mac OS X", "aarch64").assert().isEqualTo("darwin-arm64")
        HelmRelease.platformOf("Darwin", "arm64").assert().isEqualTo("darwin-arm64")
        HelmRelease.platformOf("Windows 11", "amd64").assert().isEqualTo("windows-amd64")
        HelmRelease.platformOf("Linux", "s390x").assert().isEqualTo("linux-s390x")
        HelmRelease.platformOf("FreeBSD", "amd64").assert().isNull()
        HelmRelease.DIGESTS.keys.assert().containsExactlyInAnyOrder(
            "linux-amd64",
            "linux-arm64",
            "darwin-amd64",
            "darwin-arm64",
            "windows-amd64",
            "windows-arm64",
        )
        HelmRelease.DIGESTS.values.forEach { it.assert().matches("[0-9a-f]{64}") }
        HelmRelease.archiveOf("linux-arm64").assert().isEqualTo("helm-v4.3.1-linux-arm64.tar.gz")
        HelmRelease.archiveOf("windows-arm64").assert().isEqualTo("helm-v4.3.1-windows-arm64.zip")
    }

    @Test
    fun `registering and creating the service should fetch nothing`() {
        HelmService.register(project).get().parameters.let {
            it.cache.get().asFile.assert()
                .isEqualTo(File(directory, "home/wow/helm/${HelmRelease.VERSION}").canonicalFile)
            it.offline.get().assert().isFalse()
            it.platform.orNull.assert()
                .isEqualTo(HelmRelease.platformOf(System.getProperty("os.name"), System.getProperty("os.arch")))
        }
        service(digests = mapOf("linux-amd64" to "0".repeat(64)))
        requests.get().assert().isEqualTo(0)
        File(directory, "home/wow").exists().assert().isFalse()
        File(directory, "cache").exists().assert().isFalse()
    }

    @Test
    fun `a fetched archive of the digest should be kept, and fetched once`() {
        val archive = tarGz("linux-amd64", "helm", SCRIPT)
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        val binary = service(digests = mapOf("linux-amd64" to sha256(archive))).executable()
        binary.assert().isEqualTo(File(directory, "cache/linux-amd64/helm"))
        binary.readText().assert().isEqualTo(SCRIPT)
        binary.canExecute().assert().isTrue()
        // The same build asks again: the same binary, nothing looked up again.
        val same = service(digests = mapOf("linux-amd64" to sha256(archive)))
        same.executable().assert().isEqualTo(same.executable())
        // Another build, the same cache: nothing fetched again.
        service(digests = mapOf("linux-amd64" to sha256(archive))).executable().assert().isEqualTo(binary)
        requests.get().assert().isEqualTo(1)
        File(directory, "cache/linux-amd64").list()!!.toList().assert().containsExactly("helm")
    }

    @Test
    fun `a tar archive should be read whatever its entries' less common shapes`() {
        // A prefixed name, a link of the binary's name before it, an empty size field and no closing blocks.
        val archive = tarGz("linux-amd64", "helm", SCRIPT, unusual = true)
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        service(digests = mapOf("linux-amd64" to sha256(archive))).executable().readText().assert().isEqualTo(SCRIPT)
    }

    @Test
    fun `an archive cut short inside the binary should fail, and nothing be kept`() {
        val archive = tarGz("linux-amd64", "helm", SCRIPT, truncated = true)
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        assertThrows<java.io.IOException> { service(digests = mapOf("linux-amd64" to sha256(archive))).executable() }
            .message.assert().contains("ended inside an entry")
        File(directory, "cache/linux-amd64").list()!!.toList().assert().isEmpty()
    }

    @Test
    fun `a Windows archive should be unzipped`() {
        val archive = zip("windows-amd64", "helm.exe", SCRIPT)
        served["helm-v4.3.1-windows-amd64.zip"] = archive
        service(platform = "windows-amd64", digests = mapOf("windows-amd64" to sha256(archive))).executable()
            .readText().assert().isEqualTo(SCRIPT)
        val empty = zip("windows-arm64", "README.md", "not helm")
        served["helm-v4.3.1-windows-arm64.zip"] = empty
        assertThrows<GradleException> {
            service(platform = "windows-arm64", digests = mapOf("windows-arm64" to sha256(empty))).executable()
        }.message.assert().contains("holds no windows-arm64/helm.exe")
    }

    @Test
    fun `a mirror that cannot be reached should fail naming the remedy`() {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        assertThrows<GradleException> {
            service(digests = mapOf("linux-amd64" to "0".repeat(64)), mirror = "http://127.0.0.1:$closed")
                .executable()
        }.message.assert().contains(
            "Cannot fetch Helm v4.3.1 from http://127.0.0.1:$closed/helm-v4.3.1-linux-amd64.tar.gz",
            HelmService.MIRROR_PROPERTY,
            HelmService.EXECUTABLE_PROPERTY,
        )
    }

    @Test
    fun `an archive of another digest should be refused, and nothing kept`() {
        val archive = tarGz("linux-amd64", "helm", SCRIPT)
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        val expected = "1".repeat(64)
        assertThrows<GradleException> { service(digests = mapOf("linux-amd64" to expected)).executable() }
            .message.assert().contains(
                "helm-v4.3.1-linux-amd64.tar.gz is not Helm v4.3.1's archive",
                sha256(archive),
                expected,
                HelmService.MIRROR_PROPERTY,
                HelmService.EXECUTABLE_PROPERTY,
            )
        File(directory, "cache/linux-amd64").list()!!.toList().assert().isEmpty()
    }

    @Test
    fun `an archive without the binary, or a mirror that has none, should fail naming the remedy`() {
        val archive = tarGz("linux-amd64", "README.md", "not helm")
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        assertThrows<GradleException> { service(digests = mapOf("linux-amd64" to sha256(archive))).executable() }
            .message.assert().contains("holds no linux-amd64/helm")
        assertThrows<GradleException> {
            service(platform = "darwin-arm64", digests = mapOf("darwin-arm64" to "0".repeat(64))).executable()
        }.message.assert().contains("HTTP 404", HelmService.MIRROR_PROPERTY, HelmService.EXECUTABLE_PROPERTY)
    }

    @Test
    fun `offline without a cached binary should fail naming both properties, and fetch nothing`() {
        listOf(mirror, null).forEach { mirror ->
            assertThrows<GradleException> {
                service(digests = mapOf("linux-amd64" to "0".repeat(64)), offline = true, mirror = mirror).executable()
            }.message.assert().contains("offline", HelmService.MIRROR_PROPERTY, HelmService.EXECUTABLE_PROPERTY)
        }
        requests.get().assert().isEqualTo(0)
    }

    @Test
    fun `a platform without a digest should be told to set the executable`() {
        listOf(null, "linux-s390x").forEach { platform ->
            assertThrows<GradleException> { service(platform = platform).executable() }
                .message.assert().contains("fetches no Helm for this machine", HelmService.EXECUTABLE_PROPERTY)
        }
    }

    @Test
    fun `a local binary should be used at the pinned version only, and nothing fetched`() {
        val pinned = script("pinned", "v4.3.1")
        service(executable = pinned.path).executable().assert().isEqualTo(pinned)
        val other = script("other", "v3.22.1")
        assertThrows<GradleException> { service(executable = other.path).executable() }
            .message.assert().contains("Helm v3.22.1", "Helm v4.3.1 exactly", HelmService.EXECUTABLE_PROPERTY)
        assertThrows<GradleException> { service(executable = File(directory, "none").path).executable() }
            .message.assert().contains("no executable file")
        val broken = File(directory, "broken").apply {
            writeText("#!/bin/sh\nexit 3\n")
            setExecutable(true)
        }
        assertThrows<GradleException> { service(executable = broken.path).executable() }
            .message.assert().contains("did not answer")
        requests.get().assert().isEqualTo(0)
    }

    @Test
    fun `a local binary that hangs on stdin or sleeps should be refused within the bound and destroyed`() {
        val catPid = File(directory, "cat.pid")
        val catScript = executableScript(
            "hanging-cat",
            "#!/bin/sh\necho \$\$ > '${catPid.path}'\nexec cat\n",
        )
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                assertThrows<GradleException> {
                    service(executable = catScript.path, versionTimeout = Duration.ofSeconds(1)).executable()
                }.message.assert().contains("did not answer \"version\"", HelmService.EXECUTABLE_PROPERTY)
            }
            awaitTerminated(catPid)
        } finally {
            killIfAlive(catPid)
        }

        val childPid = File(directory, "child.pid")
        val partialScript = executableScript(
            "hanging-partial",
            "#!/bin/sh\necho 'starting probe'\nsleep 60 &\necho \$! > '${childPid.path}'\nwait\n",
        )
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                assertThrows<GradleException> {
                    service(executable = partialScript.path, versionTimeout = Duration.ofSeconds(1)).executable()
                }.message.assert()
                    .contains("did not answer \"version\"", HelmService.EXECUTABLE_PROPERTY, "starting probe")
            }
            awaitTerminated(childPid)
        } finally {
            killIfAlive(childPid)
        }
    }

    @Test
    fun `a local binary whose child keeps stdout open after exit should be refused within the bound`() {
        val grandchildPid = File(directory, "grandchild.pid")
        // Writes > 64 KiB after forking `sleep 60 &` so the reader is actively draining the pipe before exit;
        // exiting non-zero ensures both reader-first and processExited-first interleavings throw the same refusal.
        val leakingScript = executableScript(
            "leaking-stdout",
            "#!/bin/sh\nsleep 60 &\necho \$! > '${grandchildPid.path}'\n" +
                "awk 'BEGIN { s = sprintf(\"%1024s\", \"\"); gsub(/ /, \"x\", s); for (i = 0; i < 128; i++) print s }'\n" +
                "exit 1\n",
        )
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                val message = assertThrows<GradleException> {
                    service(executable = leakingScript.path, versionTimeout = Duration.ofSeconds(1)).executable()
                }.message!!
                message.assert().contains("did not answer \"version\"", HelmService.EXECUTABLE_PROPERTY)
                (message.length <= 65 * 1024).assert().isTrue()
            }
        } finally {
            killIfAlive(grandchildPid)
        }
    }

    @Test
    fun `a local binary that writes more than 64 KiB before failing should drain without deadlocking and cap output`() {
        val noisyScript = executableScript(
            "noisy-fail",
            "#!/bin/sh\nawk 'BEGIN { s = sprintf(\"%1024s\", \"\"); gsub(/ /, \"x\", s); for (i = 0; i < 128; i++) print s }'\nexit 1\n",
        )
        assertTimeoutPreemptively(Duration.ofSeconds(15)) {
            val message = assertThrows<GradleException> {
                service(executable = noisyScript.path, versionTimeout = Duration.ofSeconds(10)).executable()
            }.message!!
            message.assert().contains("did not answer \"version\"", HelmService.EXECUTABLE_PROPERTY)
            (message.length <= 65 * 1024).assert().isTrue()
        }
    }

    @Test
    fun `downloading an archive closes its HttpClient on success and failure`() {
        fun httpClientThreads(): Set<Thread> =
            Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("HttpClient-") }.toSet()

        val before = httpClientThreads()

        // HttpClient.close() returns once shutdown is initiated; its cached Worker threads can finish exiting shortly after.
        fun awaitNoLeakedThreads(description: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var leaked = httpClientThreads() - before
            while (leaked.isNotEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20)
                leaked = httpClientThreads() - before
            }
            leaked.assert().describedAs(description).isEmpty()
        }

        val archive = tarGz("linux-amd64", "helm", SCRIPT)
        served["helm-v4.3.1-linux-amd64.tar.gz"] = archive
        service(digests = mapOf("linux-amd64" to sha256(archive)), cache = File(directory, "cache-ok"))
            .executable()
            .readText().assert().isEqualTo(SCRIPT)
        awaitNoLeakedThreads("leaked after success")

        assertThrows<GradleException> {
            service(
                platform = "darwin-arm64",
                digests = mapOf("darwin-arm64" to "0".repeat(64)),
                cache = File(directory, "cache-404"),
            ).executable()
        }
        awaitNoLeakedThreads("leaked after HTTP 404")

        val closed = java.net.ServerSocket(0).use { it.localPort }
        assertThrows<GradleException> {
            service(
                digests = mapOf("linux-amd64" to "0".repeat(64)),
                mirror = "http://127.0.0.1:$closed",
                cache = File(directory, "cache-io"),
            ).executable()
        }
        awaitNoLeakedThreads("leaked after IOException")
    }

    @Test
    fun `interrupting a hanging local binary probe should destroy its process tree and preserve the interrupt flag`() {
        val readyPid = File(directory, "interrupt.pid")
        val tmpPid = File(directory, "interrupt.pid.tmp")
        val hanging = executableScript(
            "interrupt-hanging",
            "#!/bin/sh\necho \$\$ > '${tmpPid.path}'\nmv '${tmpPid.path}' '${readyPid.path}'\nexec sleep 60\n",
        )
        try {
            val service = service(executable = hanging.path, versionTimeout = Duration.ofSeconds(60))
            val failure = AtomicReference<Throwable?>()
            val interruptedAfter = AtomicBoolean(false)
            val worker = Thread {
                try {
                    service.executable()
                } catch (thrown: Throwable) {
                    failure.set(thrown)
                    interruptedAfter.set(Thread.currentThread().isInterrupted)
                }
            }
            worker.start()
            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!readyPid.isFile && System.nanoTime() < waitDeadline) {
                Thread.onSpinWait()
            }
            readyPid.isFile.assert().isTrue()
            worker.interrupt()
            worker.join(TimeUnit.SECONDS.toMillis(5))
            worker.isAlive.assert().isFalse()
            (failure.get() is InterruptedException).assert().isTrue()
            interruptedAfter.get().assert().isTrue()
            awaitTerminated(readyPid)
        } finally {
            killIfAlive(readyPid)
        }
    }

    private fun executableScript(name: String, content: String): File =
        File(directory, name).apply {
            writeText(content)
            setExecutable(true)
        }

    private fun awaitTerminated(pidFile: File) {
        pidFile.isFile.assert().isTrue()
        val pid = checkNotNull(pidFile.readText().trim().toLongOrNull())
        ProcessHandle.of(pid).ifPresent { handle ->
            handle.onExit().get(5, TimeUnit.SECONDS)
            handle.isAlive.assert().isFalse()
        }
    }

    private fun killIfAlive(pidFile: File) {
        if (!pidFile.isFile) return
        val pid = pidFile.readText().trim().toLongOrNull() ?: return
        ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
    }

    private fun script(name: String, version: String): File =
        File(directory, name).apply {
            writeText("#!/bin/sh\necho $version\n")
            setExecutable(true)
        }

    private companion object {
        const val SCRIPT = "#!/bin/sh\necho v4.3.1\n"

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /**
         * A gzipped ustar archive as Helm's: the platform's directory, a license, then [name] with [content]. [unusual]:
         * the binary named by the prefix field after a link of its name, an entry with an empty size field, and no
         * closing blocks. [truncated]: the archive ends inside the binary.
         */
        fun tarGz(
            platform: String,
            name: String,
            content: String,
            unusual: Boolean = false,
            truncated: Boolean = false,
        ): ByteArray {
            val tar = ByteArrayOutputStream()
            fun entry(path: String, type: Char, data: ByteArray, prefix: String = "", size: Boolean = true) {
                val header = ByteArray(512)
                fun put(offset: Int, value: String) = value.toByteArray().copyInto(header, offset)
                put(0, path)
                put(100, "0000755\u0000")
                if (size) put(124, "%011o\u0000".format(data.size))
                put(345, prefix)
                header[156] = type.code.toByte()
                put(257, "ustar\u000000")
                put(148, "        ")
                put(148, "%06o\u0000 ".format(header.sumOf { it.toInt() and 0xff }))
                tar.write(header)
                tar.write(data)
                tar.write(ByteArray((512 - data.size % 512) % 512))
            }
            entry("$platform/", '5', ByteArray(0), size = !unusual)
            entry("$platform/LICENSE", '0', "Apache License 2.0, and some more text.".toByteArray())
            if (unusual) {
                entry("$platform/$name", '2', ByteArray(0))
                entry(name, '0', content.toByteArray(), prefix = platform)
            } else {
                entry("$platform/$name", '0', content.toByteArray())
            }
            if (!unusual) tar.write(ByteArray(1024))
            if (truncated) {
                val whole = tar.toByteArray()
                tar.reset()
                tar.write(whole, 0, whole.size - 1024 - 512 + 4)
            }
            return ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(tar.toByteArray()) } }
                .toByteArray()
        }

        fun zip(platform: String, name: String, content: String): ByteArray =
            ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry("$platform/LICENSE"))
                    zip.write("Apache License 2.0".toByteArray())
                    zip.putNextEntry(ZipEntry("$platform/$name"))
                    zip.write(content.toByteArray())
                }
            }.toByteArray()
    }
}
