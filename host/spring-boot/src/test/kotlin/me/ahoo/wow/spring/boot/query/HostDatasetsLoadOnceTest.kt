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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.URLClassLoader
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [HostDatasets.load] parses each dataset declaration file at most once at startup, preserving working-directory
 * precedence over classpath files and alphabetical order.
 */
class HostDatasetsLoadOnceTest {
    @Test
    fun `HostDatasets load should read each working-directory dataset file only once`(@TempDir root: Path) {
        val classpath = root.resolve("classes")
        writeDataset(classpath.resolve("META-INF/wow/dataset"), "bank.ledger", ledgerJson("Classpath Ledger"))
        writeDataset(classpath.resolve("META-INF/wow/dataset"), "bank.audit", ledgerJson("Audit"))
        val config = root.resolve("config")
        writeDataset(config.resolve("wow/dataset"), "bank.ledger", ledgerJson("Config Ledger"))
        writeDataset(config.resolve("wow/dataset"), "bank.notes", ledgerJson("Notes"))

        val reads = ConcurrentHashMap<String, AtomicInteger>()
        val countingConfig = CountingFileSystem(config.fileSystem, reads).wrap(config)
        URLClassLoader(arrayOf(classpath.toUri().toURL()), null).use { loader ->
            val datasets = HostDatasets.load(countingConfig, loader)
            datasets.all.map { it.name.toString() to it.title }.assert().containsExactly(
                "bank.audit" to "Audit",
                "bank.ledger" to "Config Ledger",
                "bank.notes" to "Notes",
            )
        }
        reads["bank.ledger.json"]?.get().assert().isEqualTo(1)
        reads["bank.notes.json"]?.get().assert().isEqualTo(1)
        reads.containsKey("bank.audit.json").assert().isFalse()
    }

    private fun writeDataset(dir: Path, name: String, json: String) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("$name.json"), json)
    }

    private fun ledgerJson(title: String): String = """
        {
          "title": "$title",
          "scope": { "tenant": "tenant_id" },
          "identity": "id",
          "fields": {
            "id": { "types": ["string"], "nullable": false },
            "tenant_id": { "types": ["string"], "nullable": false }
          }
        }
    """.trimIndent()

    /** Minimal delegating [FileSystem] that counts file reads per file name via [FileSystemProvider.newByteChannel]. */
    private class CountingFileSystem(
        private val delegate: FileSystem,
        private val reads: ConcurrentHashMap<String, AtomicInteger>,
    ) : FileSystem() {
        private val countingProvider = CountingProvider(this, delegate.provider(), reads)

        fun wrap(path: Path): Path = CountingPath(this, path)

        override fun provider(): FileSystemProvider = countingProvider
        override fun close() = Unit
        override fun isOpen(): Boolean = delegate.isOpen
        override fun isReadOnly(): Boolean = delegate.isReadOnly
        override fun getSeparator(): String = delegate.separator
        override fun getRootDirectories(): MutableIterable<Path> = delegate.rootDirectories.map(::wrap).toMutableList()
        override fun getFileStores(): MutableIterable<FileStore> = delegate.fileStores
        override fun supportedFileAttributeViews(): MutableSet<String> = delegate.supportedFileAttributeViews()
        override fun getPath(first: String, vararg more: String): Path = wrap(delegate.getPath(first, *more))
        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = delegate.getPathMatcher(syntaxAndPattern)
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = delegate.userPrincipalLookupService
        override fun newWatchService(): WatchService = delegate.newWatchService()
    }

    private class CountingPath(
        private val fs: CountingFileSystem,
        val delegate: Path,
    ) : Path {
        override fun getFileSystem(): FileSystem = fs
        override fun isAbsolute(): Boolean = delegate.isAbsolute
        override fun getRoot(): Path? = delegate.root?.let(fs::wrap)
        override fun getFileName(): Path? = delegate.fileName?.let(fs::wrap)
        override fun getParent(): Path? = delegate.parent?.let(fs::wrap)
        override fun getNameCount(): Int = delegate.nameCount
        override fun getName(index: Int): Path = fs.wrap(delegate.getName(index))
        override fun subpath(beginIndex: Int, endIndex: Int): Path = fs.wrap(delegate.subpath(beginIndex, endIndex))
        override fun startsWith(other: Path): Boolean = delegate.startsWith(unwrap(other))
        override fun endsWith(other: Path): Boolean = delegate.endsWith(unwrap(other))
        override fun normalize(): Path = fs.wrap(delegate.normalize())
        override fun resolve(other: Path): Path = fs.wrap(delegate.resolve(unwrap(other)))
        override fun relativize(other: Path): Path = fs.wrap(delegate.relativize(unwrap(other)))
        override fun toUri(): URI = delegate.toUri()
        override fun toAbsolutePath(): Path = fs.wrap(delegate.toAbsolutePath())
        override fun toRealPath(vararg options: LinkOption): Path = fs.wrap(delegate.toRealPath(*options))
        override fun register(
            watcher: WatchService,
            events: Array<out WatchEvent.Kind<*>>,
            vararg modifiers: WatchEvent.Modifier,
        ): WatchKey = delegate.register(watcher, events, *modifiers)

        override fun compareTo(other: Path): Int = delegate.compareTo(unwrap(other))
        override fun equals(other: Any?): Boolean = other is CountingPath && delegate == other.delegate
        override fun hashCode(): Int = delegate.hashCode()
        override fun toString(): String = delegate.toString()

        companion object {
            fun unwrap(path: Path): Path = if (path is CountingPath) path.delegate else path
        }
    }

    private class CountingProvider(
        private val fs: CountingFileSystem,
        private val delegate: FileSystemProvider,
        private val reads: ConcurrentHashMap<String, AtomicInteger>,
    ) : FileSystemProvider() {
        override fun getScheme(): String = delegate.scheme
        override fun newFileSystem(uri: URI, env: MutableMap<String, *>): FileSystem = fs
        override fun getFileSystem(uri: URI): FileSystem = fs
        override fun getPath(uri: URI): Path = fs.wrap(delegate.getPath(uri))

        override fun newByteChannel(
            path: Path,
            options: MutableSet<out OpenOption>,
            vararg attrs: FileAttribute<*>,
        ): SeekableByteChannel {
            val raw = CountingPath.unwrap(path)
            raw.fileName?.toString()?.let { name ->
                reads.computeIfAbsent(name) { AtomicInteger() }.incrementAndGet()
            }
            return delegate.newByteChannel(raw, options, *attrs)
        }

        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> {
            val stream = delegate.newDirectoryStream(CountingPath.unwrap(dir)) { filter.accept(fs.wrap(it)) }
            return object : DirectoryStream<Path> {
                override fun iterator(): MutableIterator<Path> {
                    val inner = stream.iterator()
                    return object : MutableIterator<Path> {
                        override fun hasNext(): Boolean = inner.hasNext()
                        override fun next(): Path = fs.wrap(inner.next())
                        override fun remove() = inner.remove()
                    }
                }

                override fun close() = stream.close()
            }
        }

        override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) =
            delegate.createDirectory(CountingPath.unwrap(dir), *attrs)

        override fun delete(path: Path) = delegate.delete(CountingPath.unwrap(path))
        override fun copy(source: Path, target: Path, vararg options: CopyOption) =
            delegate.copy(CountingPath.unwrap(source), CountingPath.unwrap(target), *options)

        override fun move(source: Path, target: Path, vararg options: CopyOption) =
            delegate.move(CountingPath.unwrap(source), CountingPath.unwrap(target), *options)

        override fun isSameFile(path: Path, path2: Path): Boolean =
            delegate.isSameFile(CountingPath.unwrap(path), CountingPath.unwrap(path2))

        override fun isHidden(path: Path): Boolean = delegate.isHidden(CountingPath.unwrap(path))
        override fun getFileStore(path: Path): FileStore = delegate.getFileStore(CountingPath.unwrap(path))
        override fun checkAccess(path: Path, vararg modes: AccessMode) =
            delegate.checkAccess(CountingPath.unwrap(path), *modes)

        override fun <V : FileAttributeView?> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption,
        ): V = delegate.getFileAttributeView(CountingPath.unwrap(path), type, *options)

        override fun <A : BasicFileAttributes?> readAttributes(
            path: Path,
            type: Class<A>,
            vararg options: LinkOption,
        ): A = delegate.readAttributes(CountingPath.unwrap(path), type, *options)

        override fun readAttributes(
            path: Path,
            attributes: String,
            vararg options: LinkOption,
        ): MutableMap<String, Any> = delegate.readAttributes(CountingPath.unwrap(path), attributes, *options)

        override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) =
            delegate.setAttribute(CountingPath.unwrap(path), attribute, value, *options)
    }
}
