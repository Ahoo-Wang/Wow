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

package me.ahoo.wow.benchmark.transfer.raw

/**
 * What Wow's own run reads of the store around its measured deposits, told by ComponentRun's onMeasure ([onMeasure])
 * when they start and when they have ended, none in flight then. At the start, once the warm-up's snapshots have
 * landed ([settle]): the [edge] read `Before`, the [counters] ([before]) and [from], then [watch] starts. At the end:
 * the watch stops as the deposits end, its figures in [diagnostics]; once their snapshots, saved behind their commits,
 * have landed ([settle]): [to], the [counters] ([after]) and the edge read `After`. So an edge read (a layout scan on
 * PostgreSQL) runs beside no measured write, and the counters' growth holds none of it.
 */
internal class WowRunReads(
    private val settle: () -> Unit,
    private val counters: () -> Map<String, Double>,
    private val edge: (String) -> Map<String, Double>,
    private val watch: () -> () -> Map<String, Double>,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var before: Map<String, Double> = emptyMap()
        private set
    var after: Map<String, Double> = emptyMap()
        private set
    var from = 0L
        private set
    var to = 0L
        private set
    var diagnostics: Map<String, Double> = emptyMap()
        private set
    private var edgeBefore: Map<String, Double> = emptyMap()
    private var watched: () -> Map<String, Double> = { emptyMap() }

    fun onMeasure(starting: Boolean) {
        if (starting) {
            settle()
            edgeBefore = edge(EDGE_BEFORE)
            before = counters()
            from = clock()
            watched = watch()
        } else {
            // The watch covers the measured deposits alone, not the settling after them.
            val stopped = watched()
            settle()
            to = clock()
            after = counters()
            diagnostics = stopped + edgeBefore + edge(EDGE_AFTER)
        }
    }
}
