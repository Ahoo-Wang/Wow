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

import type { TopoSubscription } from "./topologyGraph.ts";

/** What a handler runs on and what it sends, a line for each it has. */
export function TopologyHandlerFacts({
  handler: h,
}: {
  handler: TopoSubscription;
}) {
  return (
    <>
      {h.job ? (
        <div className="text-[var(--chart-5)]">
          ⏱ @OnSchedule({h.job.name} · {h.job.cron} {h.job.timeZone})
        </div>
      ) : null}
      {h.source.context && !h.job ? (
        <div>
          <span className="text-muted-foreground">OnEvent: </span>
          {h.source.context}.{h.source.aggregates.join(",") || "*"} [
          {h.source.events.join(", ") || "*"}]
        </div>
      ) : null}
      {h.committed ? (
        <div className="text-[var(--chart-2)]">
          ✓ @OnCommitted: {h.committed.join(", ") || "*"}
        </div>
      ) : null}
      {h.rejected ? (
        <div className="text-destructive">
          ✕ @OnRejected: {h.rejected.join(", ") || "*"}
        </div>
      ) : null}
      {h.derives.length > 0 ? (
        <div className="text-[var(--chart-1)]">
          ➤ derives: {h.derives.join(", ")}
        </div>
      ) : null}
      {h.calls.length > 0 ? (
        <div className="text-[var(--chart-5)]">⚡ calls: {h.calls.join(", ")}</div>
      ) : null}
      {h.schedules.length > 0 ? (
        <div className="text-[var(--chart-5)]">
          ⏱ schedules: {h.schedules.join(", ")}
        </div>
      ) : null}
    </>
  );
}
