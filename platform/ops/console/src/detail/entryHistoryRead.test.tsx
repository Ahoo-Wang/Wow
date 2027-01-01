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

import { Fetcher } from "@ahoo-wang/fetcher";
import type { EventStream } from "@ahoo-wang/wow-client";
import { render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { I18nProvider } from "@/i18n.tsx";
import { ParkedHistory } from "./ParkedHistory.tsx";
import {
  HISTORY_LIMIT,
  HISTORY_MAX_READS,
  historyOf,
  historySource,
} from "./entryHistory.ts";

/*
 * An entry's history is read whole, newest first, each request past the
 * oldest version the one before read, until the service says no more
 * matched (#9106); past its bound the timeline says its earlier steps are
 * not shown, and the oldest record read is not read against one that was
 * not.
 */

const AT = Date.parse("2026-10-01T08:00:00Z");

function stream(version: number, name: string, body: unknown): EventStream {
  return {
    aggregateId: "entry-1",
    tenantId: "(0)",
    version,
    commitTime: AT + version * 60_000,
    commandId: `c-${version}`,
    requestId: `r-${version}`,
    commandType: "ops.parked.RecordParked",
    events: [{ name: `ops.parked.${name}`, revision: 1, body }],
  } as EventStream;
}

/** A record of the entry, its service's `retries`-th retry recorded. */
function recorded(version: number, retries: number): EventStream {
  return stream(version, "ParkedRecorded", {
    entry: {
      service: "payment-service",
      context: "shop",
      subscription: "Saga.onEvent",
      aggregate: { context: "shop", name: "payment", tenantId: "(0)", id: "p-1" },
      parkingId: "park-1",
      fromVersion: 2,
      reason: "java.net.ConnectException",
      failedAt: `${AT}`,
      recordedAt: `${AT}`,
      retries,
      retrySpec: { maxRetries: 3, initialBackoff: "PT1M", claimTtl: "PT2M" },
      recoverable: "unknown",
      status: "exhausted",
    },
  });
}

/** `total` streams: recorded, each retry recorded, and resolved at the newest. */
function ledger(total: number): EventStream[] {
  return Array.from({ length: total }, (_, index) =>
    index === total - 1
      ? stream(total, "ParkedResolved", { outcome: "skipped" })
      : recorded(index + 1, index),
  );
}

type Query = {
  filter: { op: string; operands?: { op: string; value: unknown }[] };
  sort?: { field: string; direction: string }[];
  limit: number;
};

/**
 * The events query model over `streams`, as the service answers a list: the
 * streams below the filter's `lt` version, by version descending, at most
 * `limit`, `limited` when more matched. Each request's query is kept.
 */
function service(streams: EventStream[], fail?: (request: number) => boolean) {
  const queries: Query[] = [];
  const fetchMock = vi.fn(async (_url: string, init?: RequestInit) => {
    const query = JSON.parse(String(init?.body)) as Query;
    queries.push(query);
    if (fail?.(queries.length))
      return new Response(
        JSON.stringify({ title: "Internal error", status: 500, detail: "storage down" }),
        { status: 500, headers: { "Content-Type": "application/problem+json" } },
      );
    const before = query.filter.operands?.find((child) => child.op === "lt")
      ?.value as number | undefined;
    const matched = streams
      .filter((s) => before === undefined || s.version < before)
      .sort((a, b) => b.version - a.version);
    return new Response(
      JSON.stringify({
        list: matched.slice(0, query.limit),
        limited: matched.length > query.limit,
      }),
      { status: 200, headers: { "Content-Type": "application/json" } },
    );
  });
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, queries };
}

const read = (signal?: AbortSignal) =>
  historySource(new Fetcher({ baseURL: "http://ops.test" }))("entry-1", signal);

afterEach(() => vi.unstubAllGlobals());

describe("the entry history's read", () => {
  it("shows the resolution of an entry with more streams than one request reads (#9106)", async () => {
    const total = HISTORY_LIMIT + 1;
    const { queries } = service(ledger(total));
    const { streams, cut } = await read();
    expect(streams).toHaveLength(total);
    expect(cut).toBe(false);
    const items = historyOf(streams, cut);
    expect(items[0]?.version).toBe(total);
    expect(items[0]?.kind).toBe("resolved");
    expect(items.at(-1)?.kind).toBe("parked");
    // Newest first, the second request past the oldest version the first read.
    expect(queries.map((query) => query.sort)).toEqual([
      [{ field: "version", direction: "desc" }],
      [{ field: "version", direction: "desc" }],
    ]);
    expect(queries[1].filter.operands).toContainEqual(
      expect.objectContaining({ op: "lt", field: "version", value: 2 }),
    );
  });

  it("reads a history that fits one request in one request", async () => {
    const { fetchMock } = service(ledger(3));
    const { streams, cut } = await read();
    expect(streams.map((s) => s.version)).toEqual([3, 2, 1]);
    expect(cut).toBe(false);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("reads a full answer that says more matched, then an empty one, as the whole history", async () => {
    const answers = [
      { list: ledger(HISTORY_LIMIT).reverse(), limited: true },
      { list: [], limited: false },
    ];
    const fetchMock = vi.fn(
      async () =>
        new Response(JSON.stringify(answers.shift()), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
    );
    vi.stubGlobal("fetch", fetchMock);
    const { streams, cut } = await read();
    expect(streams).toHaveLength(HISTORY_LIMIT);
    expect(cut).toBe(false);
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("says it is cut when an answer says more matched and holds none to start past", async () => {
    const fetchMock = vi.fn(
      async () =>
        new Response(JSON.stringify({ list: [], limited: true }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
    );
    vi.stubGlobal("fetch", fetchMock);
    expect(await read()).toEqual({ streams: [], cut: true });
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("stops at its bound with the newest streams, and reads the oldest of them against nothing unread", async () => {
    const bound = HISTORY_LIMIT * HISTORY_MAX_READS;
    const { fetchMock } = service(ledger(bound + 5));
    const { streams, cut } = await read();
    expect(fetchMock).toHaveBeenCalledTimes(HISTORY_MAX_READS);
    expect(cut).toBe(true);
    expect(streams).toHaveLength(bound);
    const items = historyOf(streams, cut);
    expect(items[0]?.kind).toBe("resolved");
    // The oldest record read follows ones that were not read: not "parked".
    expect(items.at(-1)).toMatchObject({ version: 6, kind: "recorded" });
    expect(items.at(-2)).toMatchObject({ version: 7, kind: "retried" });
  });

  it("fails the whole read when a later request fails, as one request does", async () => {
    service(ledger(HISTORY_LIMIT + 1), (request) => request === 2);
    await expect(read()).rejects.toThrow();
  });

  it("sends no further request once its signal is aborted", async () => {
    const controller = new AbortController();
    const { fetchMock } = service(ledger(HISTORY_LIMIT + 1));
    fetchMock.mockImplementationOnce(async () => {
      controller.abort();
      return new Response(
        JSON.stringify({ list: ledger(HISTORY_LIMIT).reverse(), limited: true }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    });
    await expect(read(controller.signal)).rejects.toThrow();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});

describe("an entry's timeline read cut", () => {
  it("says its earlier steps are not shown and how many records it shows, in Chinese too", async () => {
    const streams = ledger(4).reverse().slice(0, 3);
    for (const [locale, text] of [
      ["en", "Only the newest 3 records of this entry are shown: its earlier steps are not."],
      ["zh-CN", "只显示该条目最新的 3 条记录：更早的步骤未显示。"],
    ] as const) {
      const { unmount } = render(
        <I18nProvider initial={locale}>
          <ParkedHistory id="entry-1" source={async () => ({ streams, cut: true })} />
        </I18nProvider>,
      );
      const section = screen.getByTestId("parked-history");
      expect(await within(section).findByTestId("parked-history-cut")).toHaveTextContent(text);
      const steps = within(section).getAllByRole("listitem");
      expect(steps.at(-1)).toHaveTextContent(
        locale === "en" ? "Recorded (the steps before it were not read)" : "已记录（之前的步骤未读取）",
      );
      unmount();
    }
  });

  it("says nothing of a cut when it read the whole history", async () => {
    render(
      <I18nProvider initial="en">
        <ParkedHistory id="entry-1" source={async () => ({ streams: ledger(2), cut: false })} />
      </I18nProvider>,
    );
    const section = screen.getByTestId("parked-history");
    expect(await within(section).findAllByRole("listitem")).toHaveLength(2);
    expect(within(section).queryByTestId("parked-history-cut")).toBeNull();
  });
});
