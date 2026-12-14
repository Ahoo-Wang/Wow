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

package me.ahoo.wow.example.eshop.e2e.cluster

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration

/** Verifies [Kube.run] bounds the whole process tree and waits for it to end before reading output (#9171). */
@Suppress("FunctionNaming")
class KubeTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `run returns stdout and stderr when the command finishes within its bound`() {
        val kube = Kube({}, executable = "sh")
        val run = kube.run("-c", "echo hello; echo warn >&2", timeout = Duration.ofSeconds(5))
        run.ok.assert().isTrue()
        run.out.assert().isEqualTo("hello\n")
        run.err.assert().isEqualTo("warn\n")
    }

    @Test
    fun `run ends the command and its child processes at the bound before returning`() {
        val pids = File(directory, "pids")
        val kube = Kube({}, executable = "sh")
        val run = kube.run(
            "-c",
            "echo \$\$ > '${pids.absolutePath}'; sleep 30 & echo \$! >> '${pids.absolutePath}'; echo started; wait",
            timeout = Duration.ofSeconds(1),
        )
        run.exit.assert().isEqualTo(Kube.TIMED_OUT)
        run.out.assert().contains("started")
        run.err.assert().contains("timed out after")
        val recorded = pids.readLines().map(String::toLong)
        recorded.assert().hasSize(2)
        val deadline = System.currentTimeMillis() + 2_000L
        var alive = recorded.filter { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
        while (alive.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            alive = recorded.filter { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }
        }
        alive.assert().isEmpty()
    }
}
