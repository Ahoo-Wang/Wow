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
import type { RecordRow } from "@ahoo-wang/wow-view-engine";
import { MemoryViewStore } from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import type { ReactNode } from "react";
import { createMemoryRouter, RouterProvider } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { ServicesProvider } from "@/app/services.tsx";
import { I18nProvider } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { CallerStore } from "@/services/caller.ts";
import type { OpsServices } from "@/services/ops.ts";
import { createOpsEngine } from "@/views/engine.ts";
import type { HistoryRead } from "./entryHistory.ts";
import { ParkedHistory } from "./ParkedHistory.tsx";
import { ParkedReading } from "./ParkedReading.tsx";

/**
 * The rule of the parked entry's detail panel: the panel is one instance
 * across entries, and steps to another entry in place (「Next record」, J and
 * K). What it shows under an entry is that entry's own: nothing it read or
 * did for the entry it left stands under the entry it steps to, while the
 * entry it shows keeps what it has until a fresh reading answers.
 */

const AT = Date.parse("2026-10-01T08:00:00Z");
const FIRST = "payment-service:Saga.onEvent:shop.payment:(0):p-1";
const SECOND = "payment-service:Saga.onEvent:shop.payment:(0):p-2";

/** One history step of entry `id`, whose reason is `reason`. */
function historyOf(id: string, reason: string): HistoryRead {
  return {
    cut: false,
    streams: [
      {
        aggregateId: id,
        tenantId: "(0)",
        version: 1,
        commitTime: AT,
        commandId: `c-${id}`,
        requestId: `r-${id}`,
        commandType: "ops.parked.RecordParked",
        events: [
          {
            name: "ops.parked.ParkedRecorded",
            revision: 1,
            body: {
              entry: {
                service: "payment-service",
                context: "shop",
                subscription: "Saga.onEvent",
                aggregate: {
                  context: "shop",
                  name: "payment",
                  tenantId: "(0)",
                  id,
                },
                parkingId: `park-${id}`,
                fromVersion: 2,
                reason,
                failedAt: AT,
                recordedAt: AT,
                retries: 0,
                retrySpec: {
                  maxRetries: 3,
                  initialBackoff: "PT1M",
                  claimTtl: "PT2M",
                },
                recoverable: "unknown",
                status: "exhausted",
              },
            },
          },
        ],
      } as unknown as EventStream,
    ],
  };
}

/** A promise and the hands that settle it, for a reading that answers when the row says. */
function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (error: unknown) => void;
  const promise = new Promise<T>((yes, no) => {
    resolve = yes;
    reject = no;
  });
  return { promise, resolve, reject };
}

function inEnglish(children: ReactNode) {
  return <I18nProvider initial="en">{children}</I18nProvider>;
}

function rowOf(id: string, reason: string): RecordRow {
  return {
    key: id,
    data: { aggregateId: id, state: { subscription: "Saga.onEvent", reason } },
  } as RecordRow;
}

type HistoryRow = {
  name: string;
  /** The panel shows the first entry, then `then`: its id and revision. */
  then: { id: string; revision: number };
  /**
   * What settles after the step: nothing (the next reading is pending), the
   * next reading with steps or a failure, or the first entry's own reading,
   * which then answers late.
   */
  next: "pending" | "answered" | "failed" | "first-late";
  shows: string | RegExp;
  hides?: string;
};

const HISTORY_ROWS: HistoryRow[] = [
  {
    name: "#7917 a step to an entry whose history is being read shows the reading hint, not the first entry's steps",
    then: { id: SECOND, revision: 1 },
    next: "pending",
    shows: "Reading the entry's history…",
    hides: "the history of the first entry",
  },
  {
    name: "a step to an entry whose history answered shows that entry's steps",
    then: { id: SECOND, revision: 1 },
    next: "answered",
    shows: "the history of the second entry",
    hides: "the history of the first entry",
  },
  {
    name: "a step to an entry whose history fails shows the failure alone",
    then: { id: SECOND, revision: 1 },
    next: "failed",
    shows: /could not be read|refused/i,
    hides: "the history of the first entry",
  },
  {
    name: "the first entry's late answer after a step lands nowhere",
    then: { id: SECOND, revision: 1 },
    next: "first-late",
    shows: "Reading the entry's history…",
    hides: "the history of the first entry",
  },
  {
    name: "the same entry read again keeps its steps while it is read",
    then: { id: FIRST, revision: 2 },
    next: "pending",
    shows: "the history of the first entry",
  },
];

describe("the parked entry's detail panel, stepping between entries", () => {
  it.each(HISTORY_ROWS)("$name", async (row) => {
    const first = deferred<HistoryRead>();
    const firstAgain = deferred<HistoryRead>();
    const second = deferred<HistoryRead>();
    let firstReads = 0;
    const source = vi.fn((id: string) => {
      if (id !== FIRST) return second.promise;
      firstReads += 1;
      return firstReads === 1 ? first.promise : firstAgain.promise;
    });
    const { rerender } = render(
      inEnglish(<ParkedHistory id={FIRST} revision={1} source={source} />),
    );
    const timeline = screen.getByTestId("parked-history");
    // The first entry's history answers before the step, except where the
    // row has it answer late, after the step.
    if (row.next !== "first-late") {
      first.resolve(historyOf(FIRST, "the history of the first entry"));
      await within(timeline).findByText("the history of the first entry");
    }

    rerender(
      inEnglish(
        <ParkedHistory
          id={row.then.id}
          revision={row.then.revision}
          source={source}
        />,
      ),
    );
    await act(async () => {
      if (row.next === "answered")
        second.resolve(historyOf(SECOND, "the history of the second entry"));
      if (row.next === "failed") second.reject(new Error("403 refused"));
      if (row.next === "first-late")
        first.resolve(historyOf(FIRST, "the history of the first entry"));
    });

    await waitFor(() => expect(timeline).toHaveTextContent(row.shows));
    if (row.hides) expect(timeline).not.toHaveTextContent(row.hides);
  });

  it("a step back to an entry, read again, keeps its own steps when the entry left answers late", async () => {
    const first = deferred<HistoryRead>();
    const firstAgain = deferred<HistoryRead>();
    const second = deferred<HistoryRead>();
    let firstReads = 0;
    const source = vi.fn((id: string) => {
      if (id !== FIRST) return second.promise;
      firstReads += 1;
      return firstReads === 1 ? first.promise : firstAgain.promise;
    });
    const panel = (id: string) =>
      inEnglish(<ParkedHistory id={id} revision={1} source={source} />);
    const { rerender } = render(panel(FIRST));
    const timeline = screen.getByTestId("parked-history");
    await act(async () =>
      first.resolve(historyOf(FIRST, "the history of the first entry")),
    );
    rerender(panel(SECOND));
    rerender(panel(FIRST));
    await act(async () =>
      firstAgain.resolve(historyOf(FIRST, "the first entry read again")),
    );
    await act(async () =>
      second.resolve(historyOf(SECOND, "the history of the second entry")),
    );
    expect(timeline).toHaveTextContent("the first entry read again");
    expect(timeline).not.toHaveTextContent("the history of the second entry");
  });

  it.each([
    {
      name: "a step after a copy does not say the next entry's cause was copied",
      to: rowOf(SECOND, "java.io.IOException: the second cause"),
      copied: false,
    },
    {
      name: "a step after a copy to an entry of the same cause does not say it was copied",
      to: rowOf(SECOND, "java.net.ConnectException: the first cause"),
      copied: false,
    },
    {
      name: "the entry read again with its cause unchanged still says it was copied",
      to: rowOf(FIRST, "java.net.ConnectException: the first cause"),
      copied: true,
    },
  ])("$name", async ({ to, copied }) => {
    const writeText = vi.fn(async () => {});
    Object.defineProperty(navigator, "clipboard", {
      value: { writeText },
      configurable: true,
    });
    const { rerender } = render(
      inEnglish(
        <ParkedReading
          row={rowOf(FIRST, "java.net.ConnectException: the first cause")}
        />,
      ),
    );
    const button = () => screen.getByRole("button", { name: "Copy the cause" });
    await userEvent.click(button());
    await waitFor(() =>
      expect(button().querySelector(".lucide-check")).not.toBeNull(),
    );
    rerender(inEnglish(<ParkedReading row={to} />));
    expect(button().querySelector(".lucide-check") !== null).toBe(copied);
  });

  it("#8195 copy clears its timer on unmount, on a newer copy, and when unmounted before clipboard resolves", async () => {
    vi.useFakeTimers();
    try {
      const pending = deferred<void>();
      let calls = 0;
      const writeText = vi.fn(() => {
        calls += 1;
        return calls === 4 ? pending.promise : Promise.resolve();
      });
      Object.defineProperty(navigator, "clipboard", {
        value: { writeText },
        configurable: true,
      });

      const view = render(
        inEnglish(
          <ParkedReading
            row={rowOf(FIRST, "java.net.ConnectException: the first cause")}
          />,
        ),
      );
      const button = () =>
        screen.getByRole("button", { name: "Copy the cause" });

      // First copy starts a 1500 ms timer.
      await act(async () => {
        fireEvent.click(button());
        await Promise.resolve();
      });
      expect(button().querySelector(".lucide-check")).not.toBeNull();
      expect(vi.getTimerCount()).toBe(1);

      // A newer copy at 1000 ms replaces the timer, so at 2000 ms the mark still stands and clears at 2500 ms.
      act(() => {
        vi.advanceTimersByTime(1000);
      });
      await act(async () => {
        fireEvent.click(button());
        await Promise.resolve();
      });
      expect(vi.getTimerCount()).toBe(1);
      act(() => {
        vi.advanceTimersByTime(1000);
      });
      expect(button().querySelector(".lucide-check")).not.toBeNull();
      act(() => {
        vi.advanceTimersByTime(500);
      });
      expect(button().querySelector(".lucide-check")).toBeNull();
      expect(vi.getTimerCount()).toBe(0);

      // Unmounting while a copy timer is active clears it.
      await act(async () => {
        fireEvent.click(button());
        await Promise.resolve();
      });
      expect(vi.getTimerCount()).toBe(1);
      view.unmount();
      expect(vi.getTimerCount()).toBe(0);

      // Unmounting before clipboard resolves schedules no timer when it resolves later.
      const secondView = render(
        inEnglish(
          <ParkedReading
            row={rowOf(FIRST, "java.net.ConnectException: the first cause")}
          />,
        ),
      );
      fireEvent.click(button());
      secondView.unmount();
      await act(async () => {
        pending.resolve();
        await Promise.resolve();
      });
      expect(vi.getTimerCount()).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });

  it("#7917 through the panel's own step control, as an operator steps", async () => {
    const user = userEvent.setup();
    const state = (id: string, reason: string, failedAt: number) => ({
      service: "payment-service",
      context: "shop",
      subscription: "Saga.onEvent",
      aggregate: { context: "shop", name: "payment", tenantId: "(0)", id },
      parkingId: `park-${id}`,
      fromVersion: 2,
      reason,
      errorType: reason,
      failedAt,
      recordedAt: failedAt,
      retries: 3,
      retrySpec: { maxRetries: 3, initialBackoff: "PT1M", claimTtl: "PT2M" },
      recoverable: "unknown",
      status: "exhausted",
    });
    const entries = [
      {
        aggregateId: FIRST,
        state: state("p-1", "java.net.ConnectException", AT),
      },
      {
        aggregateId: SECOND,
        state: state("p-2", "the cause of the second entry", AT + 3_600_000),
      },
    ];
    // The first entry's history answers; the second one's is being read.
    const history = vi.fn((id: string) =>
      id === FIRST
        ? Promise.resolve(historyOf(FIRST, "the history of the first entry"))
        : new Promise<HistoryRead>(() => {}),
    );
    const callers = new CallerStore(null);
    callers.set({
      user: "alice",
      tenant: "(platform)",
      roles: ["ops.operator"],
    });
    const services: OpsServices = {
      callers,
      fetcher: new Fetcher({ baseURL: "" }),
      commands: {
        retry: vi.fn(async () => ({})),
        skip: vi.fn(async () => ({})),
        markRecoverable: vi.fn(async () => ({})),
        applyRetrySpec: vi.fn(async () => ({})),
      },
      engine: createOpsEngine({
        source: memorySource(entries),
        store: new MemoryViewStore(),
      }),
      history,
      topology: {
        list: vi.fn(async () => ({ records: [], cut: false })),
        remove: vi.fn(async () => ({})),
      },
    };
    const router = createMemoryRouter(ROUTES, {
      initialEntries: [`/parked?id=${encodeURIComponent(FIRST)}`],
    });
    render(
      inEnglish(
        <ServicesProvider services={services}>
          <RouterProvider router={router} />
        </ServicesProvider>,
      ),
    );
    const timeline = await screen.findByTestId("parked-history");
    await within(timeline).findByText("the history of the first entry");
    let step: HTMLElement | undefined;
    await waitFor(() => {
      step = ["Next record", "Previous record"].flatMap((name) =>
        screen.queryAllByRole("button", { name }),
      )[0];
      expect(step).toBeDefined();
    });
    await user.click(step!);
    await waitFor(() =>
      expect(screen.getByTestId("parked-failure")).toHaveTextContent(
        "the cause of the second entry",
      ),
    );
    expect(history).toHaveBeenCalledWith(SECOND, expect.any(AbortSignal));
    const now = screen.getByTestId("parked-history");
    expect(now).toHaveTextContent("Reading the entry's history…");
    expect(now).not.toHaveTextContent("the history of the first entry");
  });
});
