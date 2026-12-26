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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch._types.ElasticsearchException
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse
import jakarta.json.JsonArray
import jakarta.json.JsonNumber
import jakarta.json.JsonObject
import jakarta.json.JsonString
import jakarta.json.JsonValue
import kotlinx.coroutines.CancellationException
import me.ahoo.wow.elasticsearch.ElasticsearchFailures
import me.ahoo.wow.elasticsearch.awaitElasticsearch

/** How the `_update_by_query` task of a rewrite stands ([ElasticsearchRewriteOutcomes]). */
internal sealed interface RewriteOutcome {
    data object Running : RewriteOutcome

    /** It indexed every earlier document again, whichever node of the service reads it. */
    data object Clean : RewriteOutcome

    /** It ended early, or is gone, and a run again may end otherwise: [why]. */
    class Unclean(val why: String) : RewriteOutcome

    /** It stopped at a document whose value does not fit the mapping, which every run would meet again: [why]. */
    class Refused(val why: String) : RewriteOutcome
}

/** Reads how a rewrite's task stands from the cluster's tasks API, which any node of the service may ask. */
internal class ElasticsearchRewriteOutcomes(private val client: ElasticsearchAsyncClient) {
    /** How [task] stands. Fails when the cluster does not say: that tells nothing of the task. */
    suspend fun of(task: String): RewriteOutcome {
        val status = read(task) ?: return RewriteOutcome.Unclean("its task [$task] is gone")
        return if (status.completed()) endOf(status) else RewriteOutcome.Running
    }

    /** The task [task] as the cluster reports it; null when the cluster does not know it: its result is gone. */
    @Suppress("TooGenericExceptionCaught") // A task the cluster does not know is answered; the caller takes the rest.
    private suspend fun read(task: String): GetTasksResponse? = try {
        client.tasks().get { it.taskId(task) }.awaitElasticsearch()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        if (!gone(failure)) throw failure
        null
    }

    /** How the task [status] reports ended. */
    private fun endOf(status: GetTasksResponse): RewriteOutcome {
        status.error()?.let { return RewriteOutcome.Unclean("failed (${it.type()})") }
        val response = status.response()?.toJson()?.asJsonObject()
            ?: return RewriteOutcome.Unclean("ended with no response")
        // A sliced task reports each slice's cancellation in the slice: one cancelled alone leaves the top unmarked.
        val slices = (response["slices"] as? JsonArray).orEmpty().map { it as? JsonObject }
        (listOf(response) + slices).firstNotNullOfOrNull { it?.getString("canceled", null)?.takeIf(String::isNotEmpty) }
            ?.let { return RewriteOutcome.Unclean("was cancelled ($it)") }
        // A search timeout ends the task early, with no failure: the documents after it were not reached.
        if (response.getBoolean("timed_out", false)) return RewriteOutcome.Unclean("timed out")
        val failures = response.getJsonArray("failures")
        if (failures == null || failures.isEmpty()) return RewriteOutcome.Clean
        // A document refused as it is, a bulk failure (one naming its document) with a 400, is refused by every run;
        // anything else may pass the next one: a rejection, a block, a search failure (a scroll lost with its node).
        val refused = failures.firstOrNull { failure ->
            (failure as? JsonObject)?.get("id") is JsonString && statusOf(failure) == ElasticsearchFailures.BAD_REQUEST
        } ?: return RewriteOutcome.Unclean("failed on ${failures.size} documents (${describe(failures.first())})")
        return RewriteOutcome.Refused("failed on ${failures.size} documents, the first refused ${describe(refused)}")
    }

    /**
     * One failure of a rewrite's response: a bulk failure's document id, or a search failure's index and shard, its
     * status and its cause's type, never Elasticsearch's free-form reason, which quotes a preview of the value
     * ([me.ahoo.wow.elasticsearch.ElasticsearchFailures]).
     */
    private fun describe(failure: JsonValue): String {
        val fields = failure as? JsonObject ?: return "an unreadable failure"
        val id = (fields["id"] as? JsonString)?.string
        val where = if (id != null) {
            "document [$id]"
        } else {
            "shard [${fields["shard"]}] of [${(fields["index"] as? JsonString)?.string}]"
        }
        val cause = (fields["cause"] ?: fields["reason"]) as? JsonObject
        val type = (cause?.get("type") as? JsonString)?.string
        return "$where (status ${statusOf(failure)}, $type)"
    }

    private fun statusOf(failure: JsonValue): Int =
        ((failure as? JsonObject)?.get("status") as? JsonNumber)?.intValue() ?: 0

    /** Whether [failure] says the task is not known to the cluster: its result is gone, or it never was. */
    private fun gone(failure: Throwable): Boolean = hasStatus(failure, ElasticsearchFailures.NOT_FOUND)

    /** Whether [failure] says the account lacks permission (e.g. cluster privilege `monitor`) to read the task. */
    fun forbidden(failure: Throwable): Boolean = hasStatus(failure, FORBIDDEN)

    private fun hasStatus(failure: Throwable, status: Int): Boolean =
        generateSequence(failure) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is ElasticsearchException && it.status() == status }

    private companion object {
        const val MAX_CAUSES = 8
        const val FORBIDDEN = 403
    }
}
