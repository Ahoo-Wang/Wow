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

import { fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { DatasetApproval } from "@/generated/index.ts";
import type { Locale } from "@/i18n.tsx";
import {
  APPROVER,
  catalogEngine,
  DATASET_ROWS,
  FIRST_RENDER,
  renderConsole,
} from "@/app/testing.tsx";
import { DATASETS, datasetsView } from "./datasets.ts";

const SINGLE_REASON: DatasetApproval[] = [
  {
    kind: "sensitive-read",
    use: "COLUMN",
    name: "masked_phone",
    values: [{ ref: "c.phone", level: "display" }],
  },
];

const MULTIPLE_REASONS: DatasetApproval[] = [
  { kind: "policy-exempted", alias: "m", aggregate: "shop.member" },
  { kind: "every-publication" },
];

type DatasetRow = (typeof DATASET_ROWS)[number];

function rowWithReasons(
  id: string,
  title: string | null,
  requestReasons: DatasetApproval[] | null,
): DatasetRow {
  const base = DATASET_ROWS[2];
  return {
    ...base,
    aggregateId: id,
    state: {
      ...base.state,
      title,
      requestReasons,
    },
  } as DatasetRow;
}

async function renderDatasetsWithReasonsColumn(
  locale: Locale,
  layout: "table" | "card" = "table",
) {
  const rows: DatasetRow[] = [
    rowWithReasons("shop.null_reasons", null, null),
    rowWithReasons("shop.empty_reasons", "Empty reasons", []),
    rowWithReasons("shop.single_reason", "Single reason", SINGLE_REASON),
    rowWithReasons(
      "shop.multiple_reasons",
      "Multiple reasons",
      MULTIPLE_REASONS,
    ),
  ];
  const engine = catalogEngine([], rows);
  const saved = await engine.save(
    engine.create(DATASETS, {
      title: "With reasons",
      audience: "personal",
      config: datasetsView([], {
        layout,
        table: {
          columns: ["aggregateId", "state.title", "state.requestReasons"].map(
            (field) => ({ field }),
          ),
        },
        card: {
          title: "state.title",
          fields: ["state.requestReasons"],
        },
      }),
    }),
  );
  renderConsole(APPROVER, {
    locale,
    path: `/datasets?view=${saved.id}`,
    engine,
  });
  await screen.findByText("Single reason", {}, FIRST_RENDER);
}

function reasonsCellOf(rowIdentifier: string): HTMLTableCellElement {
  const row = screen.getByText(rowIdentifier).closest("tr");
  expect(row).not.toBeNull();
  const cells = within(row!).getAllByRole("cell");
  // Columns: selection checkbox (0), aggregateId (1), state.title (2), state.requestReasons (3), row actions (4)
  return cells[3] as HTMLTableCellElement;
}

describe("the optional state.requestReasons list column (#11294)", () => {
  afterEach(() => localStorage.clear());

  it("renders localized approval sentences in English instead of item counts", async () => {
    await renderDatasetsWithReasonsColumn("en");

    expect(reasonsCellOf("shop.null_reasons")).toHaveTextContent("");
    expect(reasonsCellOf("Empty reasons")).toHaveTextContent("");

    const singleText =
      "Column masked_phone computes from sensitive values (c.phone (display)).";
    const singleCell = reasonsCellOf("Single reason");
    expect(singleCell).toHaveTextContent(singleText);
    const singleSpan = within(singleCell).getByTitle(singleText);
    expect(singleSpan).toBeVisible();
    expect(singleSpan.className).toContain("truncate");
    expect(singleCell).not.toHaveTextContent(/items?/i);

    const multipleText =
      "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member. Every publication takes an approver (wow.analytics.catalog.require-publication-approval).";
    const multipleCell = reasonsCellOf("Multiple reasons");
    expect(multipleCell).toHaveTextContent(multipleText);
    expect(within(multipleCell).getByTitle(multipleText)).toBeVisible();
    expect(multipleCell).not.toHaveTextContent(/items?/i);
  });

  it("renders localized approval sentences in Chinese instead of item counts", async () => {
    await renderDatasetsWithReasonsColumn("zh-CN");

    expect(reasonsCellOf("shop.null_reasons")).toHaveTextContent("");
    expect(reasonsCellOf("Empty reasons")).toHaveTextContent("");

    const singleText = "列 masked_phone 基于敏感值计算（c.phone (脱敏显示)）。";
    const singleCell = reasonsCellOf("Single reason");
    expect(singleCell).toHaveTextContent(singleText);
    expect(within(singleCell).getByTitle(singleText)).toBeVisible();
    expect(singleCell).not.toHaveTextContent(/项/);

    const multipleText =
      "连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。 此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。";
    const multipleCell = reasonsCellOf("Multiple reasons");
    expect(multipleCell).toHaveTextContent(multipleText);
    expect(within(multipleCell).getByTitle(multipleText)).toBeVisible();
    expect(multipleCell).not.toHaveTextContent(/项/);
  });

  it("uses card clamping for requestReasons and preserves card null-title fallback to aggregateId", async () => {
    await renderDatasetsWithReasonsColumn("en", "card");

    // Null title card falls back to aggregateId despite ViewHost cellRenderers being registered.
    expect(screen.getByText("shop.null_reasons")).toBeVisible();

    const singleText =
      "Column masked_phone computes from sensitive values (c.phone (display)).";
    const cardSpan = screen.getByTitle(singleText);
    expect(cardSpan).toBeVisible();
    expect(cardSpan.className).toContain("line-clamp-3");
    expect(cardSpan.className).toContain("whitespace-pre-wrap");
    expect(cardSpan.className).not.toContain("truncate");
  });

  async function exportCsvText(locale: Locale): Promise<string> {
    const blobs: Blob[] = [];
    const createObjectURL = vi.fn((blob: Blob) => {
      blobs.push(blob);
      return "blob:datasets";
    });
    const revokeObjectURL = vi.fn();
    Object.assign(URL, { createObjectURL, revokeObjectURL });

    await renderDatasetsWithReasonsColumn(locale);
    const exportLabel = locale === "zh-CN" ? "导出" : "Export";
    fireEvent.click(screen.getByRole("button", { name: exportLabel }));
    const dialog = await screen.findByRole("dialog");
    fireEvent.click(within(dialog).getByRole("button", { name: exportLabel }));
    await waitFor(() => expect(blobs).toHaveLength(1));
    return await blobs[0].text();
  }

  it("exports localized English approval sentences in CSV instead of item counts (#11319)", async () => {
    const csv = await exportCsvText("en");
    const lines = csv.replace(/^\uFEFF/, "").split("\r\n");

    expect(lines.slice(1, 5)).toEqual([
      "shop.empty_reasons,Empty reasons,",
      "shop.multiple_reasons,Multiple reasons,The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member. Every publication takes an approver (wow.analytics.catalog.require-publication-approval).",
      "shop.null_reasons,,",
      "shop.single_reason,Single reason,Column masked_phone computes from sensitive values (c.phone (display)).",
    ]);
    expect(csv).not.toMatch(/\d+\s+items?/i);
  });

  it("exports localized Chinese approval sentences in CSV instead of item counts (#11319)", async () => {
    const csv = await exportCsvText("zh-CN");
    const lines = csv.replace(/^\uFEFF/, "").split("\r\n");

    expect(lines.slice(1, 5)).toEqual([
      "shop.empty_reasons,Empty reasons,",
      "shop.multiple_reasons,Multiple reasons,连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。 此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。",
      "shop.null_reasons,,",
      "shop.single_reason,Single reason,列 masked_phone 基于敏感值计算（c.phone (脱敏显示)）。",
    ]);
    expect(csv).not.toMatch(/\d+\s*项/);
  });
});
