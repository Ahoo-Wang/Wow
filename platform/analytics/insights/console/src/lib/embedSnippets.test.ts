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

import { describe, expect, it } from "vitest";
import { generateEmbedSnippet } from "./embedSnippets.ts";

describe("generateEmbedSnippet", () => {
  it.each(["quick-analysis", "quick-table", "view-host", "view-app"] as const)(
    "gives the fetcher of %s a timeout",
    (mode) => {
      const code = generateEmbedSnippet({
        mode,
        datasetName: "orders.sales_summary",
        height: 480,
        interactive: true,
        locale: "en",
        rolePreset: "viewer",
      });
      expect(code).toContain("new Fetcher({ baseURL: '', timeout: 30_000 })");
    },
  );

  it("generates QuickAnalysis snippet with height, interaction, and locale", () => {
    const code = generateEmbedSnippet({
      mode: "quick-analysis",
      datasetName: "orders.sales_summary",
      height: 480,
      interactive: true,
      locale: "zh-CN",
      rolePreset: "analyst",
    });

    expect(code).toContain("@ahoo-wang/wow-view-engine/ui/embed");
    expect(code).toContain("<QuickAnalysis");
    expect(code).toContain('dataset={"orders.sales_summary"}');
    expect(code).toContain("height: 480");
    expect(code).toContain('interaction="interactive"');
    expect(code).toContain('locale="zh-CN"');
    expect(code).toContain("messages={zhCN}");
  });

  it("generates static QuickTable snippet in English", () => {
    const code = generateEmbedSnippet({
      mode: "quick-table",
      datasetName: "inventory.stock_ledger",
      height: 360,
      interactive: false,
      locale: "en",
      rolePreset: "viewer",
    });

    expect(code).toContain("<QuickTable");
    expect(code).toContain('dataset={"inventory.stock_ledger"}');
    expect(code).toContain('interaction="static"');
    expect(code).toContain('locale="en"');
    expect(code).toContain("messages={en}");
  });

  it("generates ViewHost workbench snippet carrying rolePreset", () => {
    const code = generateEmbedSnippet({
      mode: "view-host",
      datasetName: "orders.sales_summary",
      height: 620,
      interactive: true,
      locale: "en",
      rolePreset: "viewer",
    });

    expect(code).toContain("@ahoo-wang/wow-view-engine/ui/workbench");
    expect(code).toContain('rolePreset="viewer"');
    expect(code).toContain(
      '<DataWorkbench definitionId={"orders.sales_summary"} />',
    );
  });

  it("generates one-stop createWowViewApp snippet with auto store fallback", () => {
    const code = generateEmbedSnippet({
      mode: "view-app",
      datasetName: "orders.sales_summary",
      height: 480,
      interactive: true,
      locale: "zh-CN",
      rolePreset: "admin",
    });

    expect(code).toContain("createWowViewApp");
    expect(code).toContain("WowViewStore");
    expect(code).toContain("fallback: 'local'");
    expect(code).not.toContain("bindEntity");
    expect(code).toContain('rolePreset="admin"');
  });

  it.each([
    [360.9, "height: 360 "],
    [Number.NaN, "height: 480 "],
    [Number.POSITIVE_INFINITY, "height: 480 "],
  ])("writes the height %s as a whole number", (height, written) => {
    for (const mode of ["quick-analysis", "quick-table"] as const)
      expect(
        generateEmbedSnippet({
          mode,
          datasetName: "orders.sales_summary",
          height,
          interactive: true,
          locale: "en",
          rolePreset: "viewer",
        }),
      ).toContain(written);
  });

  it.each(["quick-analysis", "quick-table", "view-host", "view-app"] as const)(
    "escapes untrusted datasetName via JSON.stringify in JSX expression for %s",
    (mode) => {
      const malicious = 'orders" onClick={alert(1)} x="\n\\';
      const code = generateEmbedSnippet({
        mode,
        datasetName: malicious,
        height: 480,
        interactive: true,
        locale: "en",
        rolePreset: "viewer",
      });
      expect(code).toContain(`{${JSON.stringify(malicious)}}`);
      expect(code).not.toContain(`"${malicious}"`);
    },
  );
});
