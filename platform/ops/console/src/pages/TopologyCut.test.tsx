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
import { MemoryViewStore } from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { render, screen, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { createMemoryRouter, RouterProvider } from "react-router";
import { describe, expect, it, vi } from "vitest";
import { ServicesProvider } from "@/app/services.tsx";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { CallerStore } from "@/services/caller.ts";
import type { OpsServices } from "@/services/ops.ts";
import type { TopologyRecord } from "@/topology/topologyGraph.ts";
import type {
  TopologyRead,
  TopologyService,
} from "@/topology/topologyService.ts";
import { createOpsEngine } from "@/views/engine.ts";

/*
 * The topology page reads the estate in pages (#9105). When the read stops at
 * its bound, the map, the inspector's counts and search say they hold the
 * first contexts by name; a read that fails shows its failure, not a part of
 * the estate; leaving the page stops the read.
 */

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

const RECORDS = [context("ctx-a"), context("ctx-b")];

function renderTopology(
  list: TopologyService["list"],
  locale: Locale = "en",
) {
  const callers = new CallerStore(null, null);
  callers.set({ user: "alice", tenant: "(platform)", roles: ["ops.viewer"] });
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
      source: memorySource([]),
      store: new MemoryViewStore(),
    }),
    history: vi.fn(async () => ({ streams: [], cut: false })),
    topology: { list, remove: vi.fn(async () => ({})) },
  };
  const router = createMemoryRouter(ROUTES, { initialEntries: ["/topology"] });
  return render(
    <I18nProvider initial={locale}>
      <ServicesProvider services={services}>
        <RouterProvider router={router} />
      </ServicesProvider>
    </I18nProvider>,
  );
}

describe("the topology page's read of a large estate", () => {
  it("says the map, the inspector's counts and search hold the first contexts by name when the read was cut", async () => {
    renderTopology(async () => ({ records: RECORDS, cut: true }));
    expect(await screen.findByTestId("topology-cut")).toHaveTextContent(
      "The map shows the first 2 active contexts by name: the estate holds more than one read takes, and the rest are not shown.",
    );
    expect(screen.getByTestId("inspector-of-first")).toHaveTextContent(
      "Of the first 2 contexts by name",
    );
    await userEvent.type(
      screen.getByPlaceholderText(
        "Search contexts, aggregates, commands, events, sagas...",
      ),
      "ctx",
    );
    expect(
      await screen.findAllByText("Of the first 2 contexts by name"),
    ).toHaveLength(2);
  });

  it("says so in Chinese too", async () => {
    renderTopology(async () => ({ records: RECORDS, cut: true }), "zh-CN");
    expect(await screen.findByTestId("topology-cut")).toHaveTextContent(
      "地图只显示按名称排序的前 2 个活跃上下文",
    );
    expect(screen.getByTestId("inspector-of-first")).toHaveTextContent(
      "仅含按名称排序的前 2 个上下文",
    );
  });

  it("says nothing of a cut when it read the whole estate", async () => {
    renderTopology(async () => ({ records: RECORDS, cut: false }));
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(screen.queryByTestId("topology-cut")).toBeNull();
    expect(screen.queryByTestId("inspector-of-first")).toBeNull();
  });

  it("shows a read that fails as a failure, with no map and no empty guidance, even after failed import or leaving preview (#10660)", async () => {
    const list = vi
      .fn<() => Promise<TopologyRead>>()
      .mockRejectedValueOnce(new Error("storage down"))
      .mockResolvedValue({ records: [], cut: false });
    renderTopology(list);
    const alert = await screen.findByText("Could not load static topology");
    expect(alert).toBeVisible();
    expect(screen.getByText("storage down")).toBeVisible();
    expect(screen.queryByTestId("topology-l1-canvas")).toBeNull();
    expect(screen.queryByTestId("topology-cut")).toBeNull();
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();
    expect(screen.getByTestId("topology-unknown")).toBeVisible();
    expect(screen.getByText("Contexts").nextSibling).toHaveTextContent("—");

    // Failed import replaces the error banner, but the estate is still unknown.
    const file = document.querySelector<HTMLInputElement>('input[type="file"]')!;
    await userEvent.upload(
      file,
      new File(["{}"], "empty.json", { type: "application/json" }),
    );
    expect(await screen.findByText("Could not import manifest")).toBeVisible();
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();

    // Importing and exiting local preview clears the error banner, still unknown.
    await userEvent.upload(
      file,
      new File([JSON.stringify({ contexts: [{ name: "x" }] })], "x.json", {
        type: "application/json",
      }),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Exit local preview" }),
    );
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();

    // A succeeding empty refresh brings the empty guidance and 0 count back.
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    expect(
      await screen.findByText("No bounded contexts loaded yet"),
    ).toBeVisible();
    expect(screen.getByText("Contexts").nextSibling).toHaveTextContent("0");
  });

  it("removes empty guidance when a refresh after a good empty read fails (#10660)", async () => {
    const list = vi
      .fn<() => Promise<TopologyRead>>()
      .mockResolvedValueOnce({ records: [], cut: false })
      .mockRejectedValue(new Error("down"));
    renderTopology(list);
    expect(
      await screen.findByText("No bounded contexts loaded yet"),
    ).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByText("Could not load static topology")).toBeVisible();
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();
    expect(screen.getByTestId("topology-unknown")).toBeVisible();
  });

  it("keeps the last known map beside the error banner when a refresh after a non-empty read fails (#10660)", async () => {
    const list = vi
      .fn<() => Promise<TopologyRead>>()
      .mockResolvedValueOnce({ records: RECORDS, cut: false })
      .mockRejectedValue(new Error("refresh failed"));
    renderTopology(list);
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Refresh" }));
    expect(await screen.findByText("Could not load static topology")).toBeVisible();
    expect(screen.getByTestId("topology-l1-canvas")).toBeVisible();
    expect(screen.queryByTestId("topology-unknown")).toBeNull();
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();
  });

  it("does not take no context found in snapshots that are rebuilding for an empty estate", async () => {
    renderTopology(async (_signal, onFreshness) => {
      onFreshness?.("rebuilding");
      return { records: [], cut: false };
    });
    expect(await screen.findByTestId("topology-unknown")).toHaveTextContent(
      "which contexts there are is not known",
    );
    expect(
      screen.getByTestId("topology-snapshot-freshness"),
    ).toHaveTextContent("The topology snapshots are being rebuilt");
    expect(screen.queryByText("No bounded contexts loaded yet")).toBeNull();
  });

  it("draws the map of snapshots that are behind under a notice that says so", async () => {
    renderTopology(async (_signal, onFreshness) => {
      onFreshness?.("behind");
      return { records: RECORDS, cut: false };
    });
    expect(await screen.findByTestId("topology-l1-canvas")).toBeVisible();
    expect(
      screen.getByTestId("topology-snapshot-freshness"),
    ).toHaveTextContent("The topology snapshots are behind");
  });

  it("stops the read when the page is left", async () => {
    const signals: AbortSignal[] = [];
    const { unmount } = renderTopology(
      (signal) =>
        new Promise<TopologyRead>(() => {
          if (signal) signals.push(signal);
        }),
    );
    expect(
      await within(document.body).findByText("Loading static topology…"),
    ).toBeVisible();
    expect(signals).toHaveLength(1);
    expect(signals[0].aborted).toBe(false);
    unmount();
    expect(signals[0].aborted).toBe(true);
  });
});
