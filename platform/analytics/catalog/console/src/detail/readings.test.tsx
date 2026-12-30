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

import { WowProblemError } from "@ahoo-wang/wow-client";
import {
  act,
  fireEvent,
  screen,
  waitFor,
  within,
} from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it } from "vitest";
import type { Locale } from "@/i18n.tsx";
import {
  APPROVER,
  catalogEngine,
  DATASET_ROWS,
  EDITOR,
  FIRST_RENDER,
  renderConsole,
  SETTINGS,
  SOURCE_ROWS,
} from "@/app/testing.tsx";

const open = (page: string, id: string) =>
  `/${page}?id=${encodeURIComponent(id)}`;

describe("a detail read by a caller who edits nothing", () => {
  afterEach(() => localStorage.clear());

  it("holds a source's forms off, saying the role they take (#9972)", async () => {
    const { commands } = renderConsole(APPROVER, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    const scope = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    const sensitivity = screen.getByRole("form", { name: "Sensitivity" });
    for (const form of [scope, sensitivity]) {
      for (const field of [
        ...within(form).queryAllByRole("combobox"),
        ...within(form).queryAllByRole("checkbox"),
        ...within(form).queryAllByRole("spinbutton"),
      ])
        expect(field).toBeDisabled();
      const save = within(form).getByRole("button", { name: "Save" });
      expect(save).toBeDisabled();
      expect(save).toHaveAccessibleDescription(
        "Takes the role analytics.catalog.editor or analytics.catalog.admin.",
      );
    }
    // Read, and scrolled, by every caller; revised by an editor.
    expect(
      within(scope).getByRole("textbox", { name: "References" }),
    ).toHaveAttribute("readonly");
    for (const form of [scope, sensitivity]) fireEvent.submit(form);
    expect(commands.reviseSource).not.toHaveBeenCalled();
    expect(commands.reviewSensitivity).not.toHaveBeenCalled();
  });

  it("holds the forms off once the caller in force is another, who is no editor", async () => {
    const { callers } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    const scope = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    expect(within(scope).getByRole("button", { name: "Save" })).toBeEnabled();
    act(() => callers.set(APPROVER));
    await waitFor(() =>
      expect(
        within(screen.getByRole("form", { name: "Scope" })).getByRole(
          "button",
          { name: "Save" },
        ),
      ).toBeDisabled(),
    );
  });

  it("shows a dataset's definition to read, not to revise, and the way back to a version held off (#9972)", async () => {
    const { commands } = renderConsole(APPROVER, {
      path: open("datasets", DATASET_ROWS[2].aggregateId),
      settings: { ...SETTINGS, rolesDecide: false },
    });
    const form = await screen.findByRole(
      "form",
      { name: "Definition" },
      FIRST_RENDER,
    );
    const definition = within(form).getByRole("textbox", {
      name: "Definition",
    });
    expect(definition).toHaveAttribute("readonly");
    expect(within(form).getByRole("button", { name: "Save" })).toBeDisabled();
    fireEvent.submit(form);
    expect(commands.reviseDataset).not.toHaveBeenCalled();
    const back = screen.getByRole("button", { name: /^Roll back to/ });
    expect(back).toBeDisabled();
    expect(back).toHaveAccessibleDescription(
      "Rolling back takes the role analytics.catalog.editor or analytics.catalog.admin.",
    );
  });

  it("offers an editor the way back, whoever decides commands", async () => {
    renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[2].aggregateId),
      settings: { ...SETTINGS, rolesDecide: false },
    });
    expect(
      await screen.findByRole(
        "button",
        { name: /^Roll back to/ },
        FIRST_RENDER,
      ),
    ).toBeEnabled();
  });
});

describe("a source's detail", () => {
  afterEach(() => localStorage.clear());

  it("revises an analyst's table's scope and references", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    const form = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    const owner = within(form).getByRole("combobox", { name: "Owner column" });
    await userEvent.type(owner, "buyer");
    const references = within(form).getByRole("textbox", {
      name: "References",
    });
    expect(references).toHaveValue("customer_id=crm.customer");
    await userEvent.type(references, "\nbroken");
    expect(within(form).getByRole("alert")).toHaveTextContent("Line 2");
    expect(within(form).getByRole("button", { name: "Save" })).toBeDisabled();
    await userEvent.clear(references);
    await userEvent.type(references, "customer_id=crm.customer");
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(commands.reviseSource).toHaveBeenCalledWith(
        SOURCE_ROWS[0].aggregateId,
        {
          tenantColumn: "tenant_id",
          ownerColumn: "buyer",
          spaceColumn: null,
          tenantless: false,
          references: [
            { path: "customer_id", context: "crm", aggregate: "customer" },
          ],
        },
        // The version the form was opened from.
        3,
        expect.any(String),
      ),
    );
    expect(await within(form).findByRole("status")).toHaveTextContent("Saved.");
  });

  it("declares a shared dimension without scope columns", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    const form = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    await userEvent.click(
      within(form).getByRole("checkbox", { name: "Shared dimension" }),
    );
    expect(
      within(form).getByRole("combobox", { name: "Tenant column" }),
    ).toBeDisabled();
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(commands.reviseSource).toHaveBeenCalledWith(
        SOURCE_ROWS[0].aggregateId,
        expect.objectContaining({ tenantless: true, tenantColumn: null }),
        3,
        expect.any(String),
      ),
    );
  });

  it("reviews the columns' protection: what changed, and every column not reviewed yet", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    const form = await screen.findByRole(
      "form",
      { name: "Sensitivity" },
      FIRST_RENDER,
    );
    expect(within(form).getAllByText("Not reviewed")).toHaveLength(3);
    expect(
      within(form).getByRole("spinbutton", { name: "Keep first id" }),
    ).toBeDisabled();
    await userEvent.selectOptions(
      within(form).getByRole("combobox", { name: "Level id" }),
      "confidential",
    );
    const suffix = within(form).getByRole("spinbutton", {
      name: "Keep last buyer",
    });
    await userEvent.clear(suffix);
    await userEvent.type(suffix, "4");
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(commands.reviewSensitivity).toHaveBeenCalledWith(
        SOURCE_ROWS[0].aggregateId,
        [
          { path: "id", level: "confidential" },
          { path: "tenant_id", level: null },
          { path: "buyer", level: "display", keepPrefix: 1, keepSuffix: 4 },
          { path: "customer_id", level: null },
        ],
        3,
        expect.any(String),
      ),
    );
    expect(await within(form).findByRole("status")).toHaveTextContent("Saved.");
  });

  it("says the catalog's refusal of an edit", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    commands.reviseSource.mockRejectedValue(
      new WowProblemError({
        type: "about:blank",
        title: "Bad Request",
        status: 400,
        detail: "nothing is not a column.",
      }),
    );
    const form = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent(
      "nothing is not a column.",
    );
  });

  it("says an edit over another editor's was refused, and offers to reload (#9971)", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
    });
    commands.reviseSource.mockRejectedValue(
      new WowProblemError({
        type: "urn:wow:error:wow.aggregate.version-mismatch",
        title: "Version mismatch",
        status: 412,
        code: "wow.aggregate.version-mismatch",
      }),
    );
    const form = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    expect(await within(form).findByRole("alert")).toHaveTextContent(
      "This record changed after the form was opened",
    );
    expect(commands.reviseSource).toHaveBeenCalledWith(
      SOURCE_ROWS[0].aggregateId,
      expect.anything(),
      3,
      expect.any(String),
    );
    expect(
      within(form).getByRole("button", { name: "Reload" }),
    ).toBeInTheDocument();
  });

  it("sends a form's edit from the version another form's save left (#9971)", async () => {
    const rows = structuredClone(SOURCE_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[0].aggregateId),
      engine: catalogEngine([], DATASET_ROWS, rows),
    });
    commands.reviseSource.mockImplementation(async () => {
      rows[0].version = 4;
      return { version: 4 };
    });
    const scope = await screen.findByRole(
      "form",
      { name: "Scope" },
      FIRST_RENDER,
    );
    await userEvent.click(within(scope).getByRole("button", { name: "Save" }));
    expect(await within(scope).findByRole("status")).toHaveTextContent(
      "Saved.",
    );
    const sensitivity = screen.getByRole("form", { name: "Sensitivity" });
    await userEvent.selectOptions(
      within(sensitivity).getByRole("combobox", { name: "Level id" }),
      "confidential",
    );
    await userEvent.click(
      within(sensitivity).getByRole("button", { name: "Save" }),
    );
    await waitFor(() =>
      expect(commands.reviewSensitivity).toHaveBeenCalledWith(
        SOURCE_ROWS[0].aggregateId,
        expect.anything(),
        4,
        expect.any(String),
      ),
    );
  });

  it("edits one revision of an event's value, and sends that one", async () => {
    const at = (revision: number, level: string) => ({
      event: "OrderCreated",
      path: "address",
      revision,
      level,
    });
    const wow = {
      ...SOURCE_ROWS[1],
      state: {
        ...SOURCE_ROWS[1].state,
        sensitivity: [at(1, "display"), at(2, "confidential")],
      },
    } as unknown as (typeof SOURCE_ROWS)[number];
    const { commands } = renderConsole(EDITOR, {
      path: open("sources", wow.aggregateId),
      engine: catalogEngine([], DATASET_ROWS, [wow]),
    });
    const form = await screen.findByRole(
      "form",
      { name: "Sensitivity" },
      FIRST_RENDER,
    );
    const levelOf = (revision: number) =>
      within(form).getByRole("combobox", {
        name: `Level address@OrderCreated#${revision}`,
      });
    expect(levelOf(1)).toHaveValue("display");
    expect(levelOf(2)).toHaveValue("confidential");
    await userEvent.selectOptions(levelOf(1), "confidential");
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(commands.reviewSensitivity).toHaveBeenCalledWith(
        wow.aggregateId,
        [at(1, "confidential")],
        wow.version,
        expect.any(String),
      ),
    );
  });

  it("reads a Wow table as its catalog row declares it, and its pending protection", async () => {
    renderConsole(EDITOR, {
      path: open("sources", SOURCE_ROWS[1].aggregateId),
    });
    expect(
      await screen.findByText(
        /A Wow table: its wow_catalog row declares its scope/,
        undefined,
        FIRST_RENDER,
      ),
    ).toBeVisible();
    expect(screen.queryByRole("form", { name: "Scope" })).toBeNull();
    expect(
      screen.getByText("phone@OrderCreated#1: confidential → none"),
    ).toBeVisible();
    expect(
      screen.getByText(
        "email@OrderCreated#1: confidential → display (keep first 1, last 2)",
      ),
    ).toBeVisible();
    expect(
      screen.getByText(
        "token@OrderCreated#1: display (strategy maskToken) → display (keep first 0, last 4)",
      ),
    ).toBeVisible();
    expect(screen.getByText(/row of moved_sink says/)).toBeVisible();
    expect(screen.getByText("shop.order")).toBeVisible();
    const form = screen.getByRole("form", { name: "Sensitivity" });
    expect(within(form).getByText("address@OrderCreated#0")).toBeVisible();
    expect(within(form).getByText("Strategy: maskToken")).toBeVisible();
    expect(
      within(form).queryByRole("spinbutton", {
        name: "Keep first token@OrderCreated#1",
      }),
    ).toBeNull();
    expect(
      within(form).queryByRole("spinbutton", {
        name: "Keep last token@OrderCreated#1",
      }),
    ).toBeNull();
  });
});

describe("a dataset's detail", () => {
  afterEach(() => localStorage.clear());

  it("says why it needs revision, and revises its definition", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[0].aggregateId),
    });
    expect(
      await screen.findByText(
        "default:shop:orders lost its column id.",
        undefined,
        FIRST_RENDER,
      ),
    ).toBeVisible();
    const form = screen.getByRole("form", { name: "Definition" });
    const editor = within(form).getByRole("textbox", { name: "Definition" });
    await userEvent.clear(editor);
    await userEvent.type(editor, "{{");
    expect(within(form).getByRole("alert")).toHaveTextContent(
      "The definition is not JSON",
    );
    await userEvent.clear(editor);
    await userEvent.type(
      editor,
      '{{"subject":"o","sources":[[],"columns":[[]}',
    );
    const title = within(form).getByRole("textbox", { name: "Title" });
    await userEvent.clear(title);
    await userEvent.click(within(form).getByRole("button", { name: "Save" }));
    await waitFor(() =>
      expect(commands.reviseDataset).toHaveBeenCalledWith(
        DATASET_ROWS[0].aggregateId,
        { subject: "o", sources: [], columns: [] },
        undefined,
        // The version the form was opened from.
        5,
        expect.any(String),
      ),
    );
  });

  it("lists the versions published, the current one open with its DDL", async () => {
    renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[0].aggregateId),
    });
    const versions = await screen.findByRole(
      "region",
      { name: "Versions" },
      FIRST_RENDER,
    );
    expect(within(versions).getByText("Current")).toBeVisible();
    expect(within(versions).getByText("→ shop.order")).toBeVisible();
    expect(
      within(versions).getByText(
        /CREATE VIEW wow_datasets.ds_shop_order_wide_b33b301849_v1/,
      ),
    ).toBeVisible();
  });

  it("lists the current version first, and switches back to another", async () => {
    const { commands } = renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[2].aggregateId),
    });
    const versions = await screen.findByRole(
      "region",
      { name: "Versions" },
      FIRST_RENDER,
    );
    const listed = Array.from(versions.querySelectorAll("summary"));
    expect(listed.map((summary) => summary.textContent)).toEqual([
      expect.stringMatching(/^v2 .*Current$/),
      expect.stringMatching(/^v1 /),
    ]);
    // Only the other one offers the way back to it.
    expect(
      within(versions).getAllByRole("button", { name: /Roll back to/ }),
    ).toHaveLength(1);
    await userEvent.click(
      within(versions).getByRole("button", { name: "Roll back to v1" }),
    );
    const asked = within(versions).getByRole("form", {
      name: "Roll back to v1",
    });
    expect(asked).toHaveTextContent("v1 becomes the current version again");
    await userEvent.click(
      within(asked).getByRole("button", { name: "Roll back" }),
    );
    // What came of it is read from the dataset afterwards (rollback.test.tsx).
    await waitFor(() =>
      expect(commands.rollback).toHaveBeenCalledWith(
        DATASET_ROWS[2].aggregateId,
        1,
        DATASET_ROWS[2].version,
        expect.any(String),
      ),
    );
  });

  it("holds the way back off for a caller whose roles rule it out", async () => {
    renderConsole(
      { ...EDITOR, roles: ["analytics.catalog.viewer"] },
      { path: open("datasets", DATASET_ROWS[2].aggregateId) },
    );
    const versions = await screen.findByRole(
      "region",
      { name: "Versions" },
      FIRST_RENDER,
    );
    expect(
      within(versions).getByRole("button", { name: /Roll back to/ }),
    ).toBeDisabled();
  });

  it("says whether it still serves only while it needs revision", async () => {
    renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[0].aggregateId),
    });
    expect(
      await screen.findByText(
        "Serving while it needs revision",
        undefined,
        FIRST_RENDER,
      ),
    ).toBeVisible();
  });

  it("says nothing of serving while revised of a dataset that needs none", async () => {
    renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[2].aggregateId),
    });
    await screen.findByRole(
      "region",
      { name: "Versions" },
      FIRST_RENDER,
    );
    expect(screen.queryByText("Serving while it needs revision")).toBeNull();
  });

  type Published = (typeof DATASET_ROWS)[2]["state"];

  /** The detail of the dataset of two versions, changed as `change` says. */
  async function reading(change: (state: Published) => void, locale?: Locale) {
    const rows = structuredClone(DATASET_ROWS);
    change(rows[2].state);
    renderConsole(EDITOR, {
      path: open("datasets", rows[2].aggregateId),
      engine: catalogEngine([], rows),
      locale,
    });
    const versions = await screen.findByRole(
      "region",
      { name: locale === "zh-CN" ? "版本" : "Versions" },
      FIRST_RENDER,
    );
    const facts = versions.parentElement!.querySelector("dl")!;
    return {
      /** What the detail says of `label`; undefined when it has no such row. */
      fact: (label: string) =>
        Array.from(facts.querySelectorAll("dt")).find(
          (each) => each.textContent === label,
        )?.nextElementSibling?.textContent,
      /** The approval reasons shown when a publication awaits an approver. */
      requestReasons: () =>
        within(versions.parentElement!).queryByRole("region", {
          name:
            locale === "zh-CN" ? "需要审批的原因" : "Why it takes an approver",
        })?.textContent,
      page: versions.parentElement!,
    };
  }

  it.each<[string, (state: Published) => void]>([
    ["is retired", (state) => (state.status = "RETIRED")],
    [
      "needs revision and serves no more",
      (state) => {
        state.status = "NEEDS_REVISION";
        state.stillServing = false;
        state.problems = ["default:shop:orders lost its column id."];
      },
    ],
    [
      "pins stable to an earlier version",
      (state) => (state.distribution.channels = { stable: 1 }),
    ],
  ])(
    "says no version is served of a dataset that %s (#10657)",
    async (_what, change) => {
      const { fact, page } = await reading(change);
      expect(fact("Current version")).toBe("v2");
      expect(within(page).getByText("Current")).toBeVisible();
      expect(within(page).queryByText("Serving")).toBeNull();
    },
  );

  it("names the versions pinned, only where one is", async () => {
    const { fact } = await reading((state) => {
      state.distribution.channels = { canary: 2, stable: 1 };
      state.distribution.appOverrides = { shop: 2 };
    });
    expect(fact("Pinned versions")).toBe("stable v1, canary v2, app shop v2");
  });

  it("names the versions pinned in Chinese", async () => {
    const { fact } = await reading((state) => {
      state.distribution.channels = { stable: 1 };
      state.distribution.appOverrides = { shop: 2 };
    }, "zh-CN");
    expect(fact("当前版本")).toBe("v2");
    expect(fact("固定的版本")).toBe("stable v1, 应用 shop v2");
  });

  it("says nothing of pins on a dataset with none", async () => {
    const { fact } = await reading(() => {});
    expect(fact("Pinned versions")).toBeUndefined();
  });

  it("renders structured approval reasons in English and Chinese", async () => {
    const en = await reading(() => {});
    expect(en.requestReasons()).toContain(
      "Column masked_phone computes from sensitive values (c.phone (display)).",
    );
    const zh = await reading(() => {}, "zh-CN");
    expect(zh.requestReasons()).toContain(
      "列 masked_phone 基于敏感值计算（c.phone (脱敏显示)）。",
    );
  });

  it("shows working title and requested title distinctly when a pending rollback differs from the working title", async () => {
    const { fact, page } = await reading((state) => {
      state.title = "Working draft";
      state.requestTitle = "Customer contacts v1";
    });
    expect(fact("Title")).toBe("Working draft");
    expect(fact("Requested title")).toBe("Customer contacts v1");
    expect(within(page).getByLabelText("Title")).toHaveValue(
      "Customer contacts v1",
    );
  });

  it("shows requested title in Chinese", async () => {
    const { fact } = await reading((state) => {
      state.title = "草稿标题";
      state.requestTitle = "历史版标题";
    }, "zh-CN");
    expect(fact("标题")).toBe("草稿标题");
    expect(fact("申请标题")).toBe("历史版标题");
  });

  it("keeps a null requested title distinct from the working title without falling back", async () => {
    const { fact, page } = await reading((state) => {
      state.title = "Orders draft";
      (state as { requestTitle?: string | null }).requestTitle = null;
    });
    expect(fact("Title")).toBe("Orders draft");
    expect(fact("Requested title")).toBe("—");
    expect(within(page).getByLabelText("Title")).toHaveValue("");
  });

  it("says what awaits an approver", async () => {
    renderConsole(EDITOR, {
      path: open("datasets", DATASET_ROWS[1].aggregateId),
    });
    expect(
      await screen.findByText("Awaiting approval", undefined, FIRST_RENDER),
    ).toBeVisible();
    expect(screen.queryByRole("region", { name: "Versions" })).toBeNull();
  });
});
