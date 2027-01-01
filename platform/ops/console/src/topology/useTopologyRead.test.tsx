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

import type { ReadFreshness } from "@ahoo-wang/wow-client";
import { act, renderHook, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import type { TopologyRecord } from "./topologyGraph.ts";
import type { TopologyRead, TopologyService } from "./topologyService.ts";
import { useTopologyRead } from "./useTopologyRead.ts";

function context(name: string): TopologyRecord {
  return {
    service: `${name}-service`,
    version: "1.0.0",
    syncedAt: "100",
    name,
    description: null,
    published: [],
    aggregates: [],
    subscriptions: [],
  } as unknown as TopologyRecord;
}

/** One read a test answers when it wants: with the contexts of `names`, told `freshness` first when given. */
interface HeldRead {
  answer(names: string[], freshness?: ReadFreshness): void;
  fail(): void;
}

function renderRead() {
  const held: HeldRead[] = [];
  const list = vi.fn(
    (
      _signal?: AbortSignal,
      onFreshness?: (freshness: ReadFreshness) => void,
    ) =>
      new Promise<TopologyRead>((resolve, reject) => {
        held.push({
          answer(names, freshness) {
            if (freshness !== undefined) onFreshness?.(freshness);
            resolve({ records: names.map(context), cut: false });
          },
          fail: () => reject(new Error("storage down")),
        });
      }),
  );
  const reads = vi.fn(async () => [
    { context: "ctx-a", lastReadAt: 1, failure: null },
  ]);
  const topology: TopologyService = { list, reads, remove: vi.fn() };
  const failed = vi.fn();
  const hook = renderHook(() => useTopologyRead(topology, failed));
  return { ...hook, held, failed };
}

const names = (records: readonly TopologyRecord[]) =>
  records.map((record) => record.name);

describe("useTopologyRead", () => {
  it.each(["current", "unknown", "behind", "rebuilding"] as const)(
    "holds what the read says of the snapshots beside the contexts' own reads (%s)",
    async (freshness) => {
      const { result, held } = renderRead();
      expect(result.current.reads.snapshot).toBeUndefined();

      await act(async () => held[0].answer(["ctx-a"], freshness));

      expect(result.current.reads.snapshot).toBe(freshness);
      expect([...result.current.reads]).toEqual([
        { context: "ctx-a", lastReadAt: 1, failure: null },
      ]);
      expect(names(result.current.records)).toEqual(["ctx-a"]);
      expect(result.current.readFailed).toBe(false);
    },
  );

  it("ignores what a read a newer one took the place of answers", async () => {
    const { result, held } = renderRead();
    act(() => void result.current.load());
    await waitFor(() => expect(held).toHaveLength(2));

    await act(async () => held[1].answer(["ctx-new"], "current"));
    await act(async () => held[0].answer(["ctx-old"], "rebuilding"));

    expect(result.current.reads.snapshot).toBe("current");
    expect(names(result.current.records)).toEqual(["ctx-new"]);
  });

  it("keeps the contexts and their freshness of the read before one that fails", async () => {
    const { result, held, failed } = renderRead();
    await act(async () => held[0].answer(["ctx-a"], "behind"));
    act(() => void result.current.load());
    await waitFor(() => expect(held).toHaveLength(2));

    await act(async () => held[1].fail());

    expect(result.current.readFailed).toBe(true);
    expect(names(result.current.records)).toEqual(["ctx-a"]);
    expect(result.current.reads.snapshot).toBe("behind");
    expect(failed).toHaveBeenLastCalledWith(
      expect.stringContaining("storage down"),
    );
  });

  it.each([
    ["rebuilding", true],
    ["behind", true],
    ["current", false],
    ["unknown", false],
    [undefined, false],
  ] as const)(
    "takes no context found in snapshots that are %s for an unknown estate: %s",
    async (freshness, unknownEstate) => {
      const { result, held, failed } = renderRead();

      await act(async () => held[0].answer([], freshness));
      expect(result.current.readFailed).toBe(unknownEstate);
      expect(result.current.loading).toBe(false);
      expect(failed).toHaveBeenLastCalledWith(null);

      // Read again: the first read and a later one judge alike.
      act(() => void result.current.load());
      await waitFor(() => expect(held).toHaveLength(2));
      await act(async () => held[1].answer([], freshness));
      expect(result.current.readFailed).toBe(unknownEstate);
    },
  );
});
