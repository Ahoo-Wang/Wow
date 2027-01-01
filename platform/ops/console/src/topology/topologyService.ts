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
import { WaitPlan, type ReadFreshness } from "@ahoo-wang/wow-client";
import { filter } from "@ahoo-wang/wow-client/dsl";
import { OpsClient, OpsContract } from "@/generated/index.ts";
import { readPages } from "@/services/readPages.ts";
import { fromSnapshots, type TopologyRecord } from "./topologyGraph.ts";

/**
 * The most pages the estate is read in: 5,000 contexts at the service's
 * default page size (100). Past it the page says the map is cut.
 */
export const TOPOLOGY_MAX_READS = 50;

/** The active contexts, and whether the read stopped at its bound before the last. */
export interface TopologyRead {
  records: TopologyRecord[];
  /** The records are the first ones by aggregate id, the context's name, not the whole estate. */
  cut: boolean;
}

/** In-memory Manifest read freshness of one context reported by `GET /ops/topology-reads`. */
export interface TopologyContextRead {
  context: string;
  /** Epoch milliseconds of the last good read on the answering ops node, or `null` before first read since restart. */
  lastReadAt: number | null;
  /** Stable failure code (`unreachable`, `refused`, `invalid`, `not-served`, `not-recorded`) when the latest read failed. */
  failure: string | null;
}

/** The Manifest reads of the contexts, and how fresh the topology snapshots the map is drawn from were read. */
export type TopologyReads = readonly TopologyContextRead[] & {
  readonly snapshot?: ReadFreshness;
};

/** From the freshness that says the least is missing to the one that says the most is. */
const FRESHNESS_PRECEDENCE: readonly ReadFreshness[] = [
  "current",
  "unknown",
  "behind",
  "rebuilding",
];

function worseFreshness(
  a: ReadFreshness | undefined,
  b: ReadFreshness,
): ReadFreshness {
  return a !== undefined &&
    FRESHNESS_PRECEDENCE.indexOf(a) > FRESHNESS_PRECEDENCE.indexOf(b)
    ? a
    : b;
}

/** Reads active bounded-context topologies from `ops.topology` and lets operators remove decommissioned ones. */
export interface TopologyService {
  /** Tells `onFreshness` once, when the whole read succeeded, the worst freshness of its pages. */
  list(
    signal?: AbortSignal,
    onFreshness?: (freshness: ReadFreshness) => void,
  ): Promise<TopologyRead>;
  reads?(signal?: AbortSignal): Promise<TopologyContextRead[]>;
  remove(contextName: string, reason?: string): Promise<unknown>;
}

const WAIT_SNAPSHOT = { wait: WaitPlan.of(OpsContract.Wait.snapshot()) };

export function topologyService(fetcher: Fetcher): TopologyService {
  const ops = new OpsClient({ fetcher });
  const client = ops.topology;
  return {
    /**
     * Every active context, page by page through the service's cursor, by
     * aggregate id (the context's name) ascending: the service orders and
     * compares the ids, and names no page size, so its default decides (#9105).
     */
    async list(signal, onFreshness) {
      let worst: ReadFreshness | undefined;
      const observe = (reported: ReadFreshness) => {
        worst = worseFreshness(worst, reported);
      };
      const read = await readPages(
        async (cursor: string | undefined, signal?: AbortSignal) => {
          const page = await client.snapshots.cursor(
            {
              filter: filter.eq("state.status", "active"),
              sort: [{ field: "aggregateId", direction: "asc" }],
              ...(cursor === undefined ? {} : { cursor }),
            },
            { ...(signal ? { signal } : {}), onFreshness: observe },
          );
          return { rows: page.list, next: page.nextCursor ?? undefined };
        },
        TOPOLOGY_MAX_READS,
        signal,
      );
      const records = fromSnapshots(read.rows);
      onFreshness?.(worst ?? "unknown");
      return { records, cut: read.cut };
    },
    async reads(signal) {
      const result = await ops.routes.topologyReads(
        signal ? { signal } : undefined,
      );
      return result.contexts.map((item) => {
        const parsed =
          item.lastReadAt != null && item.lastReadAt !== ""
            ? Number(item.lastReadAt)
            : Number.NaN;
        return {
          context: item.context,
          lastReadAt: Number.isFinite(parsed) ? parsed : null,
          failure: item.failure ?? null,
        };
      });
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

export interface TopologyFreshness {
  readonly readByContext: ReadonlyMap<string, TopologyContextRead> | null;
  readonly readsUnavailable: boolean;
  readonly failingReads: readonly TopologyContextRead[];
  /** How fresh the snapshots the map is drawn from were read; none before the first read, or of an imported one. */
  readonly snapshot?: ReadFreshness;
}

export const EMPTY_FRESHNESS: TopologyFreshness = {
  readByContext: null,
  readsUnavailable: false,
  failingReads: [],
  snapshot: undefined,
};

export function topologyFreshnessOf(
  imported: boolean,
  reads: TopologyReads,
  readsUnavailable: boolean,
): TopologyFreshness {
  if (imported) return EMPTY_FRESHNESS;
  return {
    readByContext:
      reads.length === 0 && !readsUnavailable
        ? null
        : new Map(reads.map((read) => [read.context, read])),
    readsUnavailable,
    failingReads: reads.filter((read) => read.failure !== null),
    snapshot: reads.snapshot,
  };
}
