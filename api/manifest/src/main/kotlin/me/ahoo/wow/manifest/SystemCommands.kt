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

package me.ahoo.wow.manifest

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.ScheduleJobs

/**
 * The framework's [system][CommandManifest.system] commands as a Manifest lists them, with their routes
 * ([CommandRoutes]): each named by its full system name, its body the schema of [Manifest.defs] keyed by that name.
 *
 * - an aggregate's lifecycle commands ([lifecycle]), those its model handles;
 * - an aggregate's snapshot rebuild ([rebuild]), when it keeps snapshots;
 * - a context's schedule job commands ([jobs]), when a subscription of it runs a job.
 */
object SystemCommands {
    /** The prefix of the lifecycle commands' names. */
    const val LIFECYCLE_PREFIX: String = Lifecycle.NAMESPACE + "."

    /** The lifecycle command routed as `DELETE` of the aggregate ([CommandRoutes.deleteRoute]). */
    const val DELETE_AGGREGATE: String = Lifecycle.DELETE_AGGREGATE

    /**
     * The rebuild of an aggregate type's snapshots, the ids in its body. It equals `SnapshotRebuilds.REBUILD_SNAPSHOT`
     * of `:spi`, beside the command's class, which `:manifest` does not see; `SchemaIntrospectorTest` of
     * `:manifest-tools` holds that.
     */
    const val REBUILD_SNAPSHOT: String = "wow.snapshot.RebuildSnapshot"

    /** The name of a context's built-in job aggregate. */
    internal const val JOB_AGGREGATE: String = ScheduleJobs.AGGREGATE

    /** The commands of a context's schedule jobs, each to the job its route's id names. */
    @InternalWowApi
    val JOBS: List<String> = listOf(ScheduleJobs.ENABLE_JOB, ScheduleJobs.RESCHEDULE_JOB, ScheduleJobs.DISABLE_JOB)

    /**
     * The lifecycle command [name] (`wow.lifecycle.RestoreAggregate`) of [aggregate] in [context]; of an aggregate
     * whose id is its owner's ([owned]), also by no id, the caller's own.
     */
    @InternalWowApi
    fun lifecycle(context: String, aggregate: String, name: String, owned: Boolean = false): CommandManifest {
        val byId = if (name == DELETE_AGGREGATE) {
            CommandRoutes.deleteRoute(context, aggregate)
        } else {
            RouteManifest(CommandRoutes.POST, CommandRoutes.byIdPath(context, aggregate, name))
        }
        if (!owned) {
            return system(name, byId)
        }
        val own = if (name == DELETE_AGGREGATE) {
            CommandRoutes.ownDeleteRoute(context, aggregate)
        } else {
            CommandRoutes.unaddressed(context, aggregate, name)
        }
        return system(name, byId, own)
    }

    /** The snapshot rebuild of [aggregate] in [context]: `POST /{context}/{aggregate}/wow.snapshot.rebuild-snapshot`. */
    @InternalWowApi
    fun rebuild(context: String, aggregate: String): CommandManifest =
        system(REBUILD_SNAPSHOT, CommandRoutes.unaddressed(context, aggregate, REBUILD_SNAPSHOT))

    /** The schedule job commands of [context]: `POST /{context}/schedule/{id}/wow.schedule.enable-job`, ... */
    @InternalWowApi
    fun jobs(context: String): List<CommandManifest> = JOBS.map { system(it, CommandRoutes.jobRoute(context, it)) }

    private fun system(name: String, vararg routes: RouteManifest): CommandManifest =
        CommandManifest(name = name, schema = Manifest.schemaRef(name), routes = routes.toList(), system = true)
}
