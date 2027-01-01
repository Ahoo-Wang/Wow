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

import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import { WowProblemError } from "@ahoo-wang/wow-client";
import { act, cleanup, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it } from "vitest";
import { accessToken } from "@ahoo-wang/wow-console-kit/testing";
import { pendingSettings } from "@/services/testing.ts";
import { DATASETS } from "@/views/datasets.ts";
import { SOURCES } from "@/views/sources.ts";
import {
  APPROVER,
  catalogEngine,
  DATASET_ROWS,
  EDITOR,
  renderConsole,
  SETTINGS,
  SOURCE_ROWS,
} from "./testing.tsx";

describe("the console", () => {
  afterEach(() => localStorage.clear());

  it("asks for a caller first, then lists the sources", async () => {
    const { callers } = renderConsole(null);
    expect(screen.getByText(/Sign in to read the catalog/)).toBeVisible();
    await userEvent.type(screen.getByLabelText("User"), "alice");
    await userEvent.click(
      screen.getByRole("button", { name: "Use this caller" }),
    );
    expect(callers.get()).toEqual(EDITOR);
    const table = await screen.findByRole("table", { name: "All" });
    expect(await within(table).findByText("orders_state")).toBeVisible();
    expect(screen.getByRole("link", { name: "Caller: alice" })).toBeVisible();
  });

  it("signs in with a CoSec access token, and out again", async () => {
    const { callers, router } = renderConsole(null, {
      tokens: new TokenStorage(),
    });
    const token = screen.getByLabelText("Access token");
    await userEvent.type(token, "not-a-token");
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(
      await screen.findByText(/This is not a CoSec access token/),
    ).toBeVisible();
    expect(callers.get()).toBeNull();

    await userEvent.clear(token);
    await userEvent.type(
      token,
      `Bearer ${accessToken({ sub: "alice", roles: ["analytics.catalog.editor"] })}`,
    );
    await userEvent.click(screen.getByRole("button", { name: "Sign in" }));
    expect(callers.get()).toMatchObject({ ...EDITOR, via: "cosec" });

    await router.navigate("/caller");
    expect(
      await screen.findByText("Signed in as alice with a CoSec access token."),
    ).toBeVisible();
    await userEvent.click(screen.getByRole("button", { name: "Sign out" }));
    expect(callers.get()).toBeNull();
    expect(router.state.location.pathname).toBe("/sources");
  });

  it("says a caller who neither edits nor approves only reads", async () => {
    renderConsole({
      user: "victor",
      tenant: "(platform)",
      roles: ["analytics.catalog.viewer"],
    });
    expect(
      await screen.findByText(/This caller only reads the catalog/),
    ).toBeVisible();
    expect(screen.queryByTestId("no-role")).toBeNull();
  });

  it("says a caller with none of the catalog's roles reads nothing", async () => {
    renderConsole({ user: "mallory", tenant: "(platform)", roles: [] });
    expect(await screen.findByTestId("no-role")).toHaveTextContent(
      "the catalog shows it nothing",
    );
    expect(screen.queryByText(/This caller only reads/)).toBeNull();
  });

  it("says why it signed out", async () => {
    const { callers } = renderConsole(EDITOR);
    await screen.findByRole("table", { name: "All" });
    // A deployment does not read a caller of headers: it answers 401.
    callers.refused();
    expect(await screen.findByTestId("signed-out")).toHaveTextContent(
      "This catalog is not a development run",
    );
  });

  it("names an approver's role in the bar", async () => {
    renderConsole({ ...EDITOR, roles: ["analytics.catalog.approver"] });
    expect(await screen.findByText("analytics.catalog.approver")).toBeVisible();
  });

  it("speaks Chinese", async () => {
    renderConsole(EDITOR, { locale: "zh-CN" });
    expect(await screen.findByRole("table", { name: "全部" })).toBeVisible();
    expect(screen.getAllByText("数据源").length).toBeGreaterThan(0);
  });

  it("sends an unknown page, and the home page, to the sources", async () => {
    const { router } = renderConsole(EDITOR, { path: "/nowhere" });
    await waitFor(() =>
      expect(router.state.location.pathname).toBe("/sources"),
    );
    await router.navigate("/");
    await waitFor(() =>
      expect(router.state.location.pathname).toBe("/sources"),
    );
  });

  it("lists the datasets, those that need revision among them", async () => {
    renderConsole(EDITOR, { path: "/datasets" });
    const table = await screen.findByRole("table", { name: "All" });
    expect(await within(table).findByText("Orders")).toBeVisible();
    expect(within(table).getByText("shop.draft_wide")).toBeVisible();
    expect(screen.getByRole("link", { name: "Datasets" })).toHaveAttribute(
      "aria-current",
      "page",
    );
  });

  it("offers an action the caller's roles rule out disabled, with why", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: `/sources?id=${encodeURIComponent(SOURCE_ROWS[0].aggregateId)}`,
    });
    const press = await screen.findByRole("button", { name: "Mark reviewed" });
    await waitFor(() => expect(press).toHaveAttribute("aria-disabled", "true"));
    expect(press).toHaveAccessibleDescription(
      "Takes the role analytics.catalog.approver or analytics.catalog.admin.",
    );
    // Pressed, it asks nothing: the detail is the one dialog open.
    await userEvent.click(press);
    expect(screen.getAllByRole("dialog")).toHaveLength(1);
    expect(commands.markReviewed).not.toHaveBeenCalled();
  });

  it.each([
    ["CoSec's policies decide", { ...SETTINGS, rolesDecide: false }],
    ["the settings could not be read", null],
  ])(
    "offers by the caller's roles also where %s (#9972)",
    async (_where, settings) => {
      const path = `/sources?id=${encodeURIComponent(SOURCE_ROWS[0].aggregateId)}`;
      renderConsole(EDITOR, { path, settings });
      const held = await screen.findByRole("button", { name: "Mark reviewed" });
      expect(held).toHaveAttribute("aria-disabled", "true");
      cleanup();
      renderConsole(APPROVER, { path, settings });
      const press = await screen.findByRole("button", {
        name: "Mark reviewed",
      });
      expect(press).toHaveAttribute("aria-disabled", "false");
    },
  );

  it("says over the page that the settings could not be read, and reads them again", async () => {
    let down = true;
    renderConsole(EDITOR, {
      readSettings: async () => {
        if (!down) return SETTINGS;
        throw new WowProblemError({
          type: "about:blank",
          title: "Service Unavailable",
          status: 503,
          detail: "The store is down.",
          code: "wow.storage.unavailable",
        });
      },
    });
    const alert = await screen.findByTestId("settings-error");
    expect(alert).toHaveTextContent(
      "The catalog's settings could not be read, so every view is shown",
    );
    expect(alert).toHaveTextContent("The store is down.");
    // The page goes on below it.
    expect(await screen.findByRole("table", { name: "All" })).toBeVisible();

    down = false;
    await userEvent.click(
      within(alert).getByRole("button", { name: "Try again" }),
    );
    expect(await screen.findByRole("table", { name: "All" })).toBeVisible();
    expect(screen.queryByTestId("settings-error")).toBeNull();
  });

  it("waits for no other caller's settings, and says no other caller's failure", async () => {
    const { reads, read } = pendingSettings();
    const { callers } = renderConsole(EDITOR, { readSettings: read });
    expect(reads).toHaveLength(1);
    // Straight from one caller to the other, whose settings are read anew.
    act(() => callers.set(APPROVER));
    expect(reads).toHaveLength(2);
    await act(async () => reads[0].reject(new Error("not for alice")));
    expect(screen.queryByTestId("settings-error")).toBeNull();
    await act(async () => reads[1].resolve(SETTINGS));
    expect(await screen.findByRole("table", { name: "All" })).toBeVisible();
    expect(screen.queryByTestId("settings-error")).toBeNull();
  });

  it("says nothing over a page of a catalog that has no settings route", async () => {
    renderConsole(EDITOR, {
      readSettings: async () => {
        throw new WowProblemError({
          type: "about:blank",
          title: "Not Found",
          status: 404,
        });
      },
    });
    expect(await screen.findByRole("table", { name: "All" })).toBeVisible();
    expect(screen.queryByTestId("settings-error")).toBeNull();
  });

  it("marks a draft source reviewed through the engine's action", async () => {
    const { commands } = renderConsole(APPROVER, {
      path: `/sources?id=${encodeURIComponent(SOURCE_ROWS[0].aggregateId)}`,
    });
    await userEvent.click(
      await screen.findByRole("button", { name: "Mark reviewed" }),
    );
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Mark reviewed" }),
    );
    await waitFor(() =>
      expect(commands.markReviewed).toHaveBeenCalledWith(
        SOURCE_ROWS[0].aggregateId,
        SOURCE_ROWS[0].version,
      ),
    );
  });

  it("approves from the sources' list the values the row shows pending, and says when it changed", async () => {
    const { commands } = renderConsole(APPROVER, { path: "/sources" });
    commands.approveSensitivityChange.mockRejectedValue(
      new WowProblemError({
        type: "about:blank",
        title: "Precondition Failed",
        status: 412,
        code: "wow.aggregate.version-mismatch",
      }),
    );
    const { aggregateId, version, state } = SOURCE_ROWS[1];
    await userEvent.click(
      await screen.findByRole("button", { name: `Actions for ${aggregateId}` }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: "Approve lower protection" }),
    );
    const dialog = await screen.findByRole("alertdialog");
    expect(dialog).toHaveTextContent(
      "phone@OrderCreated#1: confidential → none",
    );
    expect(dialog).toHaveTextContent(
      "email@OrderCreated#1: confidential → display (keep first 1, last 2)",
    );
    expect(dialog).toHaveTextContent(
      "token@OrderCreated#1: display (strategy maskToken) → display (keep first 0, last 4)",
    );
    await userEvent.click(
      within(dialog).getByRole("button", {
        name: "Approve lower protection",
      }),
    );
    await waitFor(() =>
      expect(commands.approveSensitivityChange).toHaveBeenCalledWith(
        aggregateId,
        state.pending,
        version,
      ),
    );
    expect(
      (await screen.findAllByText(/The record changed since it was read/))[0],
    ).toBeVisible();
  });

  it("publishes a dataset through the engine's action", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(DATASET_ROWS[0].aggregateId)}`,
    });
    await userEvent.click(
      await screen.findByRole("button", { name: "Publish" }),
    );
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Publish" }),
    );
    await waitFor(() =>
      expect(commands.publish).toHaveBeenCalledWith(
        DATASET_ROWS[0].aggregateId,
        DATASET_ROWS[0].version,
      ),
    );
    // A publication may only await an approver: the outcome says so.
    expect(
      (await screen.findAllByText(/published, or awaiting an approver/))[0],
    ).toBeVisible();
  });

  it("lists the publications awaiting an approver", async () => {
    renderConsole(APPROVER, {
      path: `/datasets?view=${encodeURIComponent(`system:${DATASETS}:awaiting-approval`)}`,
    });
    const table = await screen.findByRole("table", {
      name: "Awaiting approval",
    });
    expect(await within(table).findByText("Customer contacts")).toBeVisible();
    expect(within(table).queryByText("Orders")).toBeNull();
  });

  it("shows requested title rather than working title in Awaiting approval (#10483)", async () => {
    const rows = structuredClone(DATASET_ROWS);
    rows[2].state.title = "Orders draft";
    rows[2].state.requestTitle = "Orders v1";
    const untitled = structuredClone(DATASET_ROWS[2]);
    untitled.aggregateId = "shop.untitled_rollback";
    untitled.state.name = "untitled_rollback";
    untitled.state.title = "Hidden working title";
    (untitled.state as { requestTitle?: string | null }).requestTitle = null;
    rows.push(untitled);
    renderConsole(APPROVER, {
      path: `/datasets?view=${encodeURIComponent(`system:${DATASETS}:awaiting-approval`)}`,
      engine: catalogEngine([], rows),
    });
    const table = await screen.findByRole("table", {
      name: "Awaiting approval",
    });
    expect(await within(table).findByText("Orders v1")).toBeVisible();
    expect(within(table).queryByText("Orders draft")).toBeNull();
    expect(within(table).queryByText("Hidden working title")).toBeNull();
  });

  it("approves from a list over the version the list read, whichever columns it shows", async () => {
    const { commands } = renderConsole(APPROVER, {
      path: `/datasets?view=${encodeURIComponent(`system:${DATASETS}:awaiting-approval`)}`,
    });
    const { aggregateId, version } = DATASET_ROWS[2];
    const table = await screen.findByRole("table", {
      name: "Awaiting approval",
    });
    await userEvent.click(
      await within(table).findByRole("button", {
        name: `Actions for ${aggregateId}`,
      }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", { name: "Approve publication" }),
    );
    const dialog = await screen.findByRole("dialog");
    await userEvent.click(
      within(dialog).getByRole("button", { name: "Approve publication" }),
    );
    await waitFor(() =>
      expect(commands.approvePublication).toHaveBeenCalledWith(
        aggregateId,
        version,
      ),
    );
  });

  it("offers the sources awaiting an approver only where a source takes one", async () => {
    const views = (engine: ReturnType<typeof renderConsole>["engine"]) =>
      engine.definitions.get(SOURCES)?.views?.map((view) => view.id);
    const { engine } = renderConsole(EDITOR);
    await screen.findByRole("table", { name: "All" });
    expect(views(engine)).toContain("unapproved");
    localStorage.clear();
    document.body.innerHTML = "";
    const without = renderConsole(EDITOR, {
      settings: { ...SETTINGS, requireSourceApproval: false },
    });
    await screen.findByRole("table", { name: "All" });
    expect(views(without.engine)).not.toContain("unapproved");
  });

  it("says plainly that a node without a dataset backend serves no datasets", async () => {
    renderConsole(EDITOR, { path: "/rows", serving: false });
    expect(await screen.findByTestId("not-served")).toHaveTextContent(
      "This node serves no datasets",
    );
  });

  it("names the page in its language", async () => {
    renderConsole(EDITOR, { locale: "zh-CN" });
    await screen.findByRole("table", { name: "全部" });
    expect(document.documentElement.lang).toBe("zh-CN");
    expect(document.title).toBe("Wow 数据目录");
  });
});
