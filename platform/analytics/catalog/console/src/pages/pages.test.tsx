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

import { act, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";
import { WowProblemError } from "@ahoo-wang/wow-client";
import {
  defaultRecordConfig,
  emptyDashboardConfig,
  type DataViewDefinition,
} from "@ahoo-wang/wow-view-engine";
import {
  APPROVER,
  catalogEngine,
  EDITOR,
  ORDER_ACTIONS,
  renderConsole,
  SETTINGS,
} from "@/app/testing.tsx";
import { pendingSettings } from "@/services/testing.ts";
import { BOARDS } from "@/views/boards.ts";

const TIMEOUT = new WowProblemError({
  type: "urn:wow:error:wow.wait.timeout",
  title: "Wait timed out",
  status: 504,
  detail: "Timed out waiting for snapshot.",
  code: "wow.wait.timeout",
});

const SERVED = [
  {
    id: "shop.order_wide",
    entry: {
      context: "shop",
      dataset: "order_wide",
      title: "Orders",
      version: "v1",
    },
    catalog: 0,
  },
];

describe("the draft page", () => {
  afterEach(() => localStorage.clear());

  it("is held off for a caller who is no editor, saying the role (#9972)", async () => {
    renderConsole(APPROVER, { path: "/draft" });
    for (const name of ["Draft a source", "Draft a dataset"]) {
      const form = await screen.findByRole("form", { name });
      for (const field of within(form).getAllByRole("textbox"))
        expect(field).toBeDisabled();
      const draft = within(form).getByRole("button", { name: "Draft" });
      expect(draft).toBeDisabled();
      expect(draft).toHaveAccessibleDescription(/analytics\.catalog\.editor/);
    }
  });

  it("drafts an analyst's table under the catalog's connection", async () => {
    const { commands } = renderConsole(EDITOR, { path: "/draft" });
    const form = await screen.findByRole("form", { name: "Draft a source" });
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Database" }),
      "shop",
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Table" }),
      "orders",
    );
    await userEvent.click(within(form).getByRole("button", { name: "Draft" }));
    await waitFor(() =>
      expect(commands.draftSource).toHaveBeenCalledWith(
        "shop",
        "orders",
        "default:shop:orders",
        expect.any(String),
      ),
    );
    // Said once, with the way to the source drafted: open on its page.
    expect(
      await within(form).findByText(/Drafted default:shop:orders/),
    ).toBeVisible();
    expect(within(form).queryByText("Saved.")).toBeNull();
    expect(within(form).getByRole("link", { name: "Open it" })).toHaveAttribute(
      "href",
      "/sources?id=default%3Ashop%3Aorders",
    );
  });

  it("claims no draft when the earlier request had been taken", async () => {
    const { commands } = renderConsole(EDITOR, { path: "/draft" });
    commands.draftSource
      .mockRejectedValueOnce(TIMEOUT)
      .mockResolvedValueOnce({ version: 1, duplicate: true });
    const form = await screen.findByRole("form", { name: "Draft a source" });
    for (const name of ["Database", "Table"])
      await userEvent.type(within(form).getByRole("textbox", { name }), "x");
    const draft = within(form).getByRole("button", { name: "Draft" });
    await userEvent.click(draft);
    await within(form).findByText(/Whether this was carried out is unknown/);
    await userEvent.click(draft);
    expect(
      await within(form).findByText(/The earlier request had already been taken/),
    ).toBeVisible();
    expect(within(form).queryByText(/Drafted/)).toBeNull();
    await userEvent.click(draft);
    expect(await within(form).findByText(/Drafted default:x:x/)).toBeVisible();
    const [first, second, third] = commands.draftSource.mock.calls;
    expect(second[3]).toBe(first[3]);
    expect(third[3]).not.toBe(first[3]);
  });

  it("keeps what was typed and sent while the settings are read again", async () => {
    const { reads, read } = pendingSettings();
    const { commands } = renderConsole(EDITOR, {
      path: "/draft",
      readSettings: read,
    });
    commands.draftSource
      .mockRejectedValueOnce(TIMEOUT)
      .mockResolvedValueOnce({ version: 1, duplicate: true });
    await act(async () => reads[0].reject(TIMEOUT));
    const alert = await screen.findByTestId("settings-error");
    const form = screen.getByRole("form", { name: "Draft a source" });
    const table = within(form).getByRole("textbox", { name: "Table" });
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Connection" }),
      "warehouse",
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Database" }),
      "shop",
    );
    await userEvent.type(table, "orders");
    const draft = within(form).getByRole("button", { name: "Draft" });
    await userEvent.click(draft);
    await within(form).findByText(/Whether this was carried out is unknown/);

    const again = within(alert).getByRole("button", { name: "Try again" });
    await userEvent.click(again);
    expect(reads).toHaveLength(2);
    // The failure is said until the answer comes, and the page is the one it was.
    expect(again).toBeDisabled();
    expect(alert).toBeInTheDocument();
    expect(table).toBeInTheDocument();
    expect(table).toHaveValue("orders");

    await act(async () => reads[1].resolve(SETTINGS));
    expect(screen.queryByTestId("settings-error")).toBeNull();
    expect(table).toBeInTheDocument();
    expect(table).toHaveValue("orders");
    // The same draft sent again is the same request, whose outcome was unknown.
    await userEvent.click(draft);
    expect(
      await within(form).findByText(/The earlier request had already been taken/),
    ).toBeVisible();
    const [first, second] = commands.draftSource.mock.calls;
    expect(second).toEqual(first);
  });

  it("starts anew for another caller, with nothing of the one before", async () => {
    const { callers, commands } = renderConsole(EDITOR, { path: "/draft" });
    commands.draftSource.mockRejectedValueOnce(TIMEOUT);
    const draft = async () => {
      const form = await screen.findByRole("form", { name: "Draft a source" });
      for (const [name, value] of [
        ["Database", "shop"],
        ["Table", "orders"],
      ]) {
        const field = within(form).getByRole("textbox", { name });
        expect(field).toHaveValue("");
        await userEvent.type(field, value);
      }
      await userEvent.click(
        within(form).getByRole("button", { name: "Draft" }),
      );
    };
    await draft();
    await screen.findByText(/Whether this was carried out is unknown/);
    // Straight from one caller to the other, never signed out between them.
    act(() => callers.set({ ...EDITOR, user: "bob" }));
    expect(
      screen.queryByText(/Whether this was carried out is unknown/),
    ).toBeNull();
    await draft();
    expect(await screen.findByText(/Drafted default:shop:orders/)).toBeVisible();
    const [alices, bobs] = commands.draftSource.mock.calls;
    expect(bobs.slice(0, 3)).toEqual(alices.slice(0, 3));
    expect(bobs[3]).not.toBe(alices[3]);
  });

  it("starts from the catalog's own connection, named by its label alone", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: "/draft",
      settings: { ...SETTINGS, connection: "warehouse" },
    });
    const form = await screen.findByRole("form", { name: "Draft a source" });
    const connection = within(form).getByRole("textbox", {
      name: "Connection",
    });
    expect(connection).toHaveValue("warehouse");
    expect(connection).toHaveAccessibleDescription(
      /The catalog's warehouse connection/,
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Database" }),
      "analytics",
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Table" }),
      "shipments",
    );
    await userEvent.click(within(form).getByRole("button", { name: "Draft" }));
    await waitFor(() =>
      expect(commands.draftSource).toHaveBeenCalledWith(
        "analytics",
        "shipments",
        "warehouse:analytics:shipments",
        expect.any(String),
      ),
    );
  });

  it("drafts a dataset from its definition, refusing one that is not JSON", async () => {
    const { commands } = renderConsole(EDITOR, { path: "/draft" });
    const form = await screen.findByRole("form", { name: "Draft a dataset" });
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Context" }),
      "shop",
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Name" }),
      "order_wide",
    );
    await userEvent.type(
      within(form).getByRole("textbox", { name: "Title" }),
      "Orders",
    );
    // Named by its label, not by the JSON it holds.
    const editor = within(form).getByRole("textbox", { name: "Definition" });
    expect(editor).toHaveAccessibleDescription(/^JSON: subject, sources/);
    await userEvent.type(editor, "x");
    const lines = String((editor as HTMLTextAreaElement).value).split("\n");
    // Where, in the console's words, whatever the browser's parser says.
    expect(within(form).getByRole("alert")).toHaveTextContent(
      `The definition is not JSON: look at line ${lines.length}, column 2.`,
    );
    await userEvent.type(editor, "{Backspace}");
    await userEvent.click(within(form).getByRole("button", { name: "Draft" }));
    await waitFor(() =>
      expect(commands.draftDataset).toHaveBeenCalledWith(
        "shop",
        "order_wide",
        expect.objectContaining({ subject: "o" }),
        "Orders",
        expect.any(String),
      ),
    );
    expect(
      await within(form).findByText(/Drafted shop.order_wide/),
    ).toBeVisible();
    expect(within(form).getByRole("link", { name: "Open it" })).toHaveAttribute(
      "href",
      "/datasets?id=shop.order_wide",
    );
  });
});

describe("the rows page", () => {
  afterEach(() => localStorage.clear());

  it("reads the rows of the first dataset served, read again for another caller", async () => {
    const { refresh, callers } = renderConsole(EDITOR, {
      path: "/rows",
      served: SERVED,
    });
    expect(await screen.findByText("Hangzhou")).toBeVisible();
    const switcher = screen.getByRole("button", { name: /^Dataset / });
    expect(switcher).toHaveTextContent("Orders");
    expect(switcher).not.toHaveTextContent("shop.order_wide");
    act(() => callers.set({ ...EDITOR, user: "bob" }));
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(2));
  });

  it("acts on the aggregate a row refers to, through the catalog", async () => {
    const { send } = renderConsole(EDITOR, {
      path: "/rows?id=o-1",
      served: SERVED,
    });
    await userEvent.click(
      await screen.findByRole("button", { name: "Actions for o-1" }),
    );
    await userEvent.click(
      await screen.findByRole("menuitem", {
        name: "SuspendCustomer · customer",
      }),
    );
    const dialog = await screen.findByRole("dialog");
    expect(
      within(dialog).getByText("SuspendCustomer · customer on 1 row?"),
    ).toBeVisible();
    await userEvent.type(within(dialog).getByLabelText(/reason/), "spam");
    await userEvent.click(
      within(dialog).getByRole("button", {
        name: "SuspendCustomer · customer",
      }),
    );
    await waitFor(() =>
      expect(send).toHaveBeenCalledWith(
        "shop.order_wide",
        "customer",
        "c-1",
        "SuspendCustomer",
        { reason: "spam" },
      ),
    );
  });

  it("names the dataset whose row actions could not be read, and reads them again", async () => {
    let down = true;
    renderConsole(EDITOR, {
      path: "/rows",
      served: SERVED,
      readActions: async () => {
        if (down) throw TIMEOUT;
        return ORDER_ACTIONS;
      },
    });
    const alert = await screen.findByTestId("reference-actions-error");
    expect(alert).toHaveTextContent(
      "The row actions of shop.order_wide could not be read",
    );
    // The rows are read all the same.
    expect(await screen.findByText("Hangzhou")).toBeVisible();

    down = false;
    await userEvent.click(
      within(alert).getByRole("button", { name: "Try again" }),
    );
    await waitFor(() =>
      expect(screen.queryByTestId("reference-actions-error")).toBeNull(),
    );
    await userEvent.click(
      await screen.findByRole("button", { name: "Actions for o-1" }),
    );
    expect(
      await screen.findByRole("menuitem", {
        name: "SuspendCustomer · customer",
      }),
    ).toBeVisible();
  });

  it.each([
    ["a catalog without the route", undefined],
    ["a dataset it does not serve", "analytics-catalog.dataset.not-served"],
  ])("takes %s for rows that offer nothing, and says nothing", async (_, code) => {
    const readActions = vi.fn(async () => {
      throw new WowProblemError({
        type: "about:blank",
        title: "Not Found",
        status: 404,
        ...(code ? { code } : {}),
      });
    });
    renderConsole(EDITOR, { path: "/rows", served: SERVED, readActions });
    expect(await screen.findByText("Hangzhou")).toBeVisible();
    await waitFor(() => expect(readActions).toHaveBeenCalled());
    await act(async () => {});
    expect(screen.queryByTestId("reference-actions-error")).toBeNull();
  });

  it("says when no dataset is served", async () => {
    renderConsole(EDITOR, { path: "/rows" });
    expect(await screen.findByText("No dataset yet")).toBeVisible();
  });
});

describe("the boards page", () => {
  afterEach(() => localStorage.clear());

  it("shows a board whose panels name views of the datasets served", async () => {
    const engine = catalogEngine(SERVED);
    const view = await engine.save(
      engine.create("shop.order_wide", {
        title: "All orders, saved",
        audience: "personal",
        config: defaultRecordConfig(
          engine.definitions.get("shop.order_wide") as DataViewDefinition,
        ),
      }),
    );
    const board = await engine.save(
      engine.create(BOARDS, {
        title: "Orders board",
        audience: "personal",
        config: {
          ...emptyDashboardConfig(),
          panels: [
            {
              id: "orders",
              kind: "view",
              instanceId: view.id,
              bindings: [],
              layout: { x: 0, y: 0, w: 12, h: 4 },
            },
          ],
        },
      }),
    );
    renderConsole(EDITOR, {
      path: `/boards?view=${encodeURIComponent(board.id)}`,
      served: SERVED,
      engine,
    });
    expect((await screen.findAllByText("Orders board")).length).toBeGreaterThan(
      0,
    );
    expect(
      (await screen.findAllByText("All orders, saved")).length,
    ).toBeGreaterThan(0);
    expect(screen.getByRole("link", { name: "Dashboards" })).toHaveAttribute(
      "aria-current",
      "page",
    );
  });
});
