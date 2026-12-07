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

package me.ahoo.wow.migrate

import java.io.Closeable
import java.io.Writer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * Keeps the tool's own files durable before a run relies on them:
 *
 * - [replacing] replaces a file so that a crash leaves the old content or the new one whole, never an empty or a
 *   partial file: the new content goes to a temporary file of its own beside the file, which is forced to the disk
 *   before it is moved over the file atomically, and the directory is forced after the move;
 * - [write] writes a file's whole content by [replacing] it, the file keeping its permissions;
 * - [named] forces the name of a file into its directory, as its synced content is on the disk.
 *
 * A directory is forced where the platform opens one as a channel ([opensDirectories], every platform but Windows):
 * there a directory that does not open, as a force that fails, fails the write. [force] forces a channel opened on
 * the path it is given to the disk.
 */
internal class DurableFiles(
    private val opensDirectories: Boolean = OPENS_DIRECTORIES,
    private val openWrite: (Path) -> FileChannel = { FileChannel.open(it, StandardOpenOption.WRITE) },
    private val force: (Path, FileChannel) -> Unit = { _, channel -> channel.force(true) },
) {
    /**
     * A replacement of [file]: write the new content to its [Replacement.writer], then [Replacement.commit]. The new
     * file is its owner's alone (`rw-------` on POSIX), whatever the file had: a checkpoint holds the keys of the
     * reservations it imported.
     */
    fun replacing(file: Path): Replacement =
        replacement(file, Files.createTempFile(file.parent, "${file.fileName}.", ".tmp"))

    private fun replacement(file: Path, temporary: Path): Replacement {
        val channel = try {
            openWrite(temporary)
        } catch (@Suppress("TooGenericExceptionCaught") failed: Throwable) {
            runCatching { Files.deleteIfExists(temporary) }.onFailure(failed::addSuppressed)
            throw failed
        }
        return Replacement(file, temporary, channel)
    }

    /**
     * The new content of [file], written to [temporary] through [writer]; [commit] puts it in the file's place, and
     * [close] deletes what a replacement left uncommitted.
     */
    inner class Replacement internal constructor(
        private val file: Path,
        private val temporary: Path,
        private val channel: FileChannel,
    ) : Closeable {
        val writer: Writer = Channels.newWriter(channel, Charsets.UTF_8)

        /** Forces the new content to the disk, moves it over the file, then forces the move. */
        fun commit() {
            writer.flush()
            force(temporary, channel)
            channel.close()
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            forceDirectory(file.parent)
        }

        override fun close() {
            try {
                channel.close()
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }

    /**
     * Writes [text] as the whole content of [file], replacing it as [replacing] does: the old content or the new. A
     * file that was there keeps its POSIX permissions (its owner and group are the run's); one that was not gets what a
     * plain create gives, by the umask. A symbolic link at [file] is replaced by the file itself, its target left as
     * it was, the file taking the target's permissions.
     */
    fun write(file: Path, text: String) {
        val temporary = Files.createFile(file.resolveSibling("${file.fileName}.${UUID.randomUUID()}.tmp"))
        replacement(file, temporary).use { replacement ->
            if (Files.exists(file) && POSIX in file.fileSystem.supportedFileAttributeViews()) {
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(file))
            }
            replacement.writer.write(text)
            replacement.commit()
        }
    }

    /** Forces the entry of [file] into its directory, a file created in it included: its name outlives a crash. */
    fun named(file: Path) {
        forceDirectory(file.toAbsolutePath().parent)
    }

    /**
     * Forces [directory]'s entries, a move or a file created in it included, to the disk, where the platform opens a
     * directory ([opensDirectories]). There a directory that does not open, such as one the run may write in but not
     * read, fails the write as a force that fails does.
     */
    private fun forceDirectory(directory: Path) {
        if (!opensDirectories) {
            // Windows does not open a directory as a channel; the entry is as durable as the platform makes it.
            return
        }
        FileChannel.open(directory, StandardOpenOption.READ).use { force(directory, it) }
    }
}

private const val POSIX = "posix"

/** Whether this platform opens a directory as a channel ([opensDirectories]). */
private val OPENS_DIRECTORIES = opensDirectories(System.getProperty("os.name"))

/** Whether the platform named [osName] (`os.name`) opens a directory as a channel to force it: every one but Windows. */
internal fun opensDirectories(osName: String): Boolean = !osName.startsWith("Windows")
