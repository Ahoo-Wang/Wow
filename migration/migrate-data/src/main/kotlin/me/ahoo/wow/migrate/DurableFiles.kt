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
import java.io.IOException
import java.io.Writer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Keeps the tool's own files durable before a run relies on them:
 *
 * - [replacing] replaces a file so that a crash leaves the old content or the new one whole, never an empty or a
 *   partial file: the new content goes to a temporary file of its own beside the file, which is forced to the disk
 *   before it is moved over the file atomically, and the directory is forced after the move;
 * - [created] forces the name of a file just created into its directory, as its synced content is on the disk.
 *
 * A directory is forced where the platform opens one as a channel (not Windows); a force that fails fails the write.
 * [force] forces a channel opened on the path it is given to the disk.
 */
internal class DurableFiles(
    private val force: (Path, FileChannel) -> Unit = { _, channel -> channel.force(true) },
) {
    /** A replacement of [file]: write the new content to its [Replacement.writer], then [Replacement.commit]. */
    fun replacing(file: Path): Replacement {
        val temporary = Files.createTempFile(file.parent, "${file.fileName}.", ".tmp")
        return Replacement(file, temporary, FileChannel.open(temporary, StandardOpenOption.WRITE))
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
            channel.close()
            Files.deleteIfExists(temporary)
        }
    }

    /** Forces the entry of [file], which was just created, into its directory: its name outlives a crash. */
    fun created(file: Path) {
        forceDirectory(file.toAbsolutePath().parent)
    }

    /**
     * Forces [directory]'s entries, a move or a file created in it included, to the disk; not every platform opens a
     * directory. Only opening it is passed over: a force that fails is the write's failure.
     */
    private fun forceDirectory(directory: Path) {
        val channel = try {
            FileChannel.open(directory, StandardOpenOption.READ)
        } catch (_: IOException) {
            // Windows does not open a directory as a channel; the entry is as durable as the platform makes it.
            return
        }
        channel.use { force(directory, it) }
    }
}
