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

import type { Fetcher } from "@ahoo-wang/fetcher";
import { WaitPlan } from "@ahoo-wang/wow-client";
import { OpsClient, OpsContract } from "@/generated/index.ts";
import { fromSnapshots, type TopologyRecord } from "./topologyGraph.ts";

/** Reads active bounded-context topologies from `ops.topology` and lets operators remove decommissioned ones. */
export interface TopologyService {
  list(): Promise<TopologyRecord[]>;
  remove(contextName: string, reason?: string): Promise<unknown>;
}

const WAIT_SNAPSHOT = { wait: WaitPlan.of(OpsContract.Wait.snapshot()) };

export function topologyService(fetcher: Fetcher): TopologyService {
  const client = new OpsClient({ fetcher }).topology;
  return {
    async list() {
      const snapshots = await client.snapshots.list({
        filter: { op: "eq", field: "state.status", value: "active" },
      });
      return fromSnapshots(snapshots.list);
    },
    async remove(contextName, reason) {
      const trimmed = reason?.trim();
      return client.commands.removeTopology(
        contextName,
        trimmed ? { reason: trimmed } : {},
        WAIT_SNAPSHOT,
      );
    },
  };
}
