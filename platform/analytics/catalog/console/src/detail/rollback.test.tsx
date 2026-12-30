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

import { screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { WowProblemError } from "@ahoo-wang/wow-client";
import { MemoryViewStore } from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { describe, expect, it } from "vitest";
import {
  catalogEngine,
  DATASET_ROWS,
  EDITOR,
  FIRST_RENDER,
  renderConsole,
} from "@/app/testing.tsx";
import { createCatalogEngine } from "@/views/engine.ts";

const MISMATCH = new WowProblemError({
  type: "about:blank",
  title: "Precondition Failed",
  status: 412,
  detail: "The aggregate is at version 10, not 9.",
  code: "wow.aggregate.version-mismatch",
});

const TIMEOUT = new WowProblemError({
  type: "urn:wow:error:wow.wait.timeout",
  title: "Wait timed out",
  status: 504,
  detail: "Timed out waiting for snapshot.",
  code: "wow.wait.timeout",
});

/**
 * A rollback makes the version current again only when its definition compiles
 * as it was published; otherwise the catalog publishes the definition as the
 * next version, or asks an approver. The detail says which, from the dataset
 * as it reads afterwards. The dataset awaits an approver already, for another
 * revision: what it says comes from what the rollback changed.
 */
describe("a rollback's outcome", () => {
  const { aggregateId: ID, version: VERSION } = DATASET_ROWS[2];

  async function rollBack(change: (state: { current: number }) => void) {
    const rows = structuredClone(DATASET_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(ID)}`,
      engine: catalogEngine([], rows),
    });
    commands.rollback.mockImplementation(async () => {
      change(rows[2].state);
      return {};
    });
    const versions = await screen.findByRole(
      "region",
      { name: "Versions" },
      FIRST_RENDER,
    );
    await userEvent.click(
      within(versions).getByRole("button", { name: "Roll back to v1" }),
    );
    const asked = within(versions).getByRole("form", {
      name: "Roll back to v1",
    });
    expect(asked).toHaveTextContent(
      "v1 becomes the current version again if its definition compiles today as it was published",
    );
    await userEvent.click(
      within(asked).getByRole("button", { name: "Roll back" }),
    );
    await waitFor(() =>
      expect(commands.rollback).toHaveBeenCalledWith(
        ID,
        1,
        VERSION,
        expect.any(String),
      ),
    );
    return versions;
  }

  it("says the version is current again when it is", async () => {
    const versions = await rollBack((state) => {
      state.current = 1;
    });
    expect(
      await within(versions).findByText("Switched back to v1."),
    ).toBeVisible();
  });

  it("says the definition is published as the next version when it compiles otherwise", async () => {
    const versions = await rollBack((state) => {
      state.current = 3;
    });
    expect(
      await within(versions).findByText(
        /v1's definition no longer compiles as it was published: it is published as v3/,
      ),
    ).toBeVisible();
  });

  it("says the definition awaits an approver when publishing it takes one", async () => {
    const versions = await rollBack(() => {});
    expect(
      await within(versions).findByText(
        "Publishing v1's definition takes an approver: it awaits one.",
      ),
    ).toBeVisible();
  });

  it("is sent over the version its question was asked over", async () => {
    const rows = structuredClone(DATASET_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(ID)}`,
      engine: catalogEngine([], rows),
    });
    // Another command of the reader's reads the dataset again meanwhile.
    commands.publish.mockImplementation(async () => {
      rows[2].version = VERSION + 1;
      rows[2].state.title = "Renamed since";
      return {};
    });
    await userEvent.click(
      await screen.findByRole(
        "button",
        { name: "Roll back to v1" },
        FIRST_RENDER,
      ),
    );
    await userEvent.click(screen.getByRole("button", { name: "Publish" }));
    const dialogs = await screen.findAllByRole("dialog");
    await userEvent.click(
      within(dialogs[dialogs.length - 1]).getByRole("button", {
        name: "Publish",
      }),
    );
    await screen.findAllByText("Renamed since");
    await userEvent.click(
      within(
        screen.getByRole("form", { name: "Roll back to v1" }),
      ).getByRole("button", { name: "Roll back" }),
    );
    await waitFor(() =>
      expect(commands.rollback).toHaveBeenCalledWith(
        ID,
        1,
        VERSION,
        expect.any(String),
      ),
    );
  });

  it("is read again when refused over an older version, and goes over the new one when pressed again", async () => {
    const rows = structuredClone(DATASET_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(ID)}`,
      engine: catalogEngine([], rows),
    });
    commands.rollback.mockImplementationOnce(async () => {
      rows[2].version = VERSION + 1;
      rows[2].state.title = "Renamed since";
      throw MISMATCH;
    });
    const press = async () => {
      await userEvent.click(
        await screen.findByRole(
          "button",
          { name: "Roll back to v1" },
          FIRST_RENDER,
        ),
      );
      await userEvent.click(
        within(
          screen.getByRole("form", { name: "Roll back to v1" }),
        ).getByRole("button", { name: "Roll back" }),
      );
    };
    await press();
    expect(
      await screen.findByText(/This record changed since it was read/),
    ).toBeVisible();
    await screen.findAllByText("Renamed since");
    await press();
    await waitFor(() =>
      expect(commands.rollback).toHaveBeenLastCalledWith(
        ID,
        1,
        VERSION + 1,
        expect.any(String),
      ),
    );
    // Refused, so known: pressed again, it is another request.
    const [[, , , first], [, , , second]] = commands.rollback.mock.calls;
    expect(second).not.toBe(first);
  });

  it("says it is not known whether it was carried out, and goes as the same request when pressed again", async () => {
    const rows = structuredClone(DATASET_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(ID)}`,
      engine: catalogEngine([], rows),
    });
    commands.rollback.mockRejectedValueOnce(TIMEOUT);
    commands.rollback.mockImplementationOnce(async () => {
      rows[2].state.current = 1;
      return {};
    });
    const press = async () => {
      await userEvent.click(
        await screen.findByRole(
          "button",
          { name: "Roll back to v1" },
          FIRST_RENDER,
        ),
      );
      await userEvent.click(
        within(
          screen.getByRole("form", { name: "Roll back to v1" }),
        ).getByRole("button", { name: "Roll back" }),
      );
    };
    await press();
    expect(
      await screen.findByText(
        /Whether this was carried out is unknown.*wow\.wait\.timeout/,
      ),
    ).toBeVisible();
    expect(screen.queryByText("Switched back to v1.")).toBeNull();
    await press();
    expect(await screen.findByText("Switched back to v1.")).toBeVisible();
    const [first, second] = commands.rollback.mock.calls;
    expect(first).toEqual([ID, 1, VERSION, expect.any(String)]);
    expect(second).toEqual(first);
  });

  it("claims nothing from where the dataset went since when the earlier request had been taken", async () => {
    const rows = structuredClone(DATASET_ROWS);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(ID)}`,
      engine: catalogEngine([], rows),
    });
    commands.rollback.mockRejectedValueOnce(TIMEOUT);
    // The lost one was carried out, and others published up to v4 since.
    commands.rollback.mockImplementationOnce(async () => {
      rows[2].version = VERSION + 3;
      rows[2].state.current = 4;
      rows[2].state.title = "Moved on";
      return { version: VERSION + 1, duplicate: true };
    });
    const press = async () => {
      await userEvent.click(
        await screen.findByRole(
          "button",
          { name: "Roll back to v1" },
          FIRST_RENDER,
        ),
      );
      await userEvent.click(
        within(
          screen.getByRole("form", { name: "Roll back to v1" }),
        ).getByRole("button", { name: "Roll back" }),
      );
    };
    await press();
    await screen.findByText(/Whether this was carried out is unknown/);
    await press();
    // Read again at v4, which this press did not publish.
    await screen.findAllByText("Moved on");
    expect(
      screen.getByText(/The earlier request had already been taken/),
    ).toHaveAttribute("role", "alert");
    expect(screen.queryByText(/it is published as v4/)).toBeNull();
    expect(screen.queryByText("Switched back to v1.")).toBeNull();
    await press();
    await waitFor(() => expect(commands.rollback).toHaveBeenCalledTimes(3));
    const [first, second, third] = commands.rollback.mock.calls;
    expect(second[3]).toBe(first[3]);
    expect(third).toEqual([ID, 1, VERSION + 3, expect.any(String)]);
    expect(third[3]).not.toBe(first[3]);
  });
});

describe("a detail opened from a list that is behind", () => {
  it("edits from the version of the record read whole, not of the list's row", async () => {
    const { aggregateId, version } = DATASET_ROWS[2];
    const moved = structuredClone(DATASET_ROWS);
    moved[2].version = version + 1;
    const older = memorySource(DATASET_ROWS);
    const newer = memorySource(moved);
    const { commands } = renderConsole(EDITOR, {
      path: `/datasets?id=${encodeURIComponent(aggregateId)}`,
      engine: createCatalogEngine({
        sources: memorySource([]),
        datasets: {
          ...older,
          // The detail reads one record; the list a page.
          paged: (query, ...rest) =>
            (query.pagination?.size === 1 ? newer : older).paged!(
              query,
              ...rest,
            ),
        },
        store: new MemoryViewStore(),
      }),
    });
    await userEvent.type(
      await screen.findByRole("textbox", { name: "Title" }, FIRST_RENDER),
      " 2",
    );
    await userEvent.click(
      within(screen.getByRole("form", { name: "Definition" })).getByRole(
        "button",
        { name: "Save" },
      ),
    );
    await waitFor(() =>
      expect(commands.reviseDataset.mock.lastCall?.[3]).toBe(version + 1),
    );
  });
});
