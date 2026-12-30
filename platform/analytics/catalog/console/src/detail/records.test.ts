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
import type {
  DatasetApproval,
  FieldSensitivity,
  SourceState,
} from "@/generated/index.ts";
import {
  approvalText,
  datasetOf,
  definitionText,
  notJsonAt,
  parseDefinition,
  pinsOf,
  requestReasonsText,
  versionsInOrder,
} from "./datasetRecord.ts";
import {
  changedSensitivity,
  keyOf,
  parseReferences,
  pendingLines,
  protectionWords,
  referencesText,
  sensitivityRows,
  sourceOf,
} from "./sourceRecord.ts";

describe("a source's record", () => {
  it("writes and reads references a line each", () => {
    const references = [
      { path: "customer_id", context: "crm", aggregate: "customer" },
      { path: "order_id", context: "shop", aggregate: "order" },
    ];
    const text = referencesText(references);
    expect(text).toBe("customer_id=crm.customer\norder_id=shop.order");
    expect(parseReferences(`${text}\n\n`)).toEqual({ references });
    expect(parseReferences(" a = b.c ")).toEqual({
      references: [{ path: "a", context: "b", aggregate: "c" }],
    });
    expect(parseReferences("a=b.c\nnot a reference")).toEqual({ line: 2 });
    expect(parseReferences("a=b")).toEqual({ line: 1 });
  });

  it("keys an event's value by its path, event and revision, as the catalog does, another by its column", () => {
    expect(keyOf({ path: "buyer" })).toBe("buyer");
    expect(
      keyOf({ event: "OrderCreated", path: "address", revision: 2 }),
    ).toBe("address@OrderCreated#2");
    expect(keyOf({ event: "OrderCreated", path: "address" })).toBe(
      "address@OrderCreated#0",
    );
  });

  it("shows each revision of an event's value with its own protection, and edits that one", () => {
    const at = (revision: number, level: FieldSensitivity["level"]) =>
      ({
        event: "CustomerChanged",
        path: "state.phone",
        revision,
        level,
      }) as FieldSensitivity;
    const rows = sensitivityRows({
      kind: "WOW",
      sensitivity: [at(1, "display"), at(2, "confidential")],
    } as SourceState);
    expect(rows.map((row) => [row.key, row.field.level])).toEqual([
      ["state.phone@CustomerChanged#1", "display"],
      ["state.phone@CustomerChanged#2", "confidential"],
    ]);
    expect(
      changedSensitivity(rows, { [rows[0].key]: at(1, "confidential") }),
    ).toEqual([at(1, "confidential")]);
  });

  it("reviews each column of an analyst's table, each value of a Wow table", () => {
    const analyst = {
      kind: "ANALYST",
      columns: [
        { name: "id", type: "String" },
        { name: "buyer", type: "String" },
      ],
      sensitivity: [{ path: "buyer", level: "display", keepPrefix: 1 }],
    } as SourceState;
    const rows = sensitivityRows(analyst);
    expect(rows.map((row) => [row.key, row.type, row.field.level])).toEqual([
      ["id", "String", null],
      ["buyer", "String", "display"],
    ]);
    expect(
      sensitivityRows({
        kind: "WOW",
        sensitivity: [{ event: "E", path: "p", level: "confidential" }],
      } as SourceState).map((row) => row.key),
    ).toEqual(["p@E#0"]);
    expect(sensitivityRows({} as SourceState)).toEqual([]);
  });

  it("sends the protection a review changes, and every column not reviewed yet", () => {
    const rows = sensitivityRows({
      kind: "ANALYST",
      columns: [
        { name: "id", type: "String" },
        { name: "buyer", type: "String" },
      ],
      sensitivity: [{ path: "buyer", level: "display", keepPrefix: 1 }],
    } as SourceState);
    expect(rows.map((row) => row.reviewed)).toEqual([false, true]);
    expect(changedSensitivity(rows, {})).toEqual([{ path: "id", level: null }]);
    expect(
      changedSensitivity(rows, {
        buyer: {
          path: "buyer",
          level: "display",
          keepPrefix: 1,
          keepSuffix: 0,
        },
      }),
    ).toEqual([{ path: "id", level: null }]);
    expect(
      changedSensitivity(rows, {
        id: { path: "id", level: "confidential" },
        buyer: { path: "buyer", level: "display", keepPrefix: 2 },
      }),
    ).toEqual([
      { path: "id", level: "confidential" },
      { path: "buyer", level: "display", keepPrefix: 2 },
    ]);
    const reviewed = sensitivityRows({
      kind: "ANALYST",
      columns: [{ name: "buyer", type: "String" }],
      sensitivity: [{ path: "buyer", level: "display", keepPrefix: 1 }],
    } as SourceState);
    expect(changedSensitivity(reviewed, {})).toEqual([]);
  });

  it("says of a redacted value that nothing of it is shown, and takes redaction for a protection of its own", () => {
    const secret: FieldSensitivity = {
      path: "secret",
      level: "confidential",
      redact: true,
    };
    const masked: FieldSensitivity = { ...secret, redact: false };
    expect(protectionWords(secret, "en")).toBe(
      "confidential (redacted, nothing shown)",
    );
    expect(protectionWords({ ...secret, level: "display" }, "zh-CN")).toBe(
      "脱敏显示（已隐去，不显示任何内容）",
    );
    // The level alone would read `confidential → confidential`.
    expect(
      pendingLines(
        { pending: ["secret"], sensitivity: [secret], claimed: [masked] },
        "en",
      ),
    ).toEqual(["secret: confidential (redacted, nothing shown) → confidential"]);
    const rows = sensitivityRows({
      kind: "WOW",
      sensitivity: [masked],
    } as SourceState);
    expect(changedSensitivity(rows, { secret })).toEqual([secret]);
    expect(
      changedSensitivity(rows, {
        secret: { path: "secret", level: "confidential" },
      }),
    ).toEqual([]);
  });

  it("is the record's state, or an empty one", () => {
    expect(sourceOf({})).toEqual({});
    expect(datasetOf({ state: { name: "n" } })).toEqual({ name: "n" });
  });
});

describe("a dataset's definition", () => {
  it("is written as indented JSON, and read back", () => {
    const definition = { subject: "o", sources: [], columns: [] };
    expect(definitionText(null)).toBe("");
    expect(parseDefinition(definitionText(definition))).toEqual({ definition });
  });

  it("is refused when it is not a JSON object", () => {
    expect(parseDefinition("[]")).toEqual({ error: { kind: "object" } });
    expect(parseDefinition("null")).toEqual({ error: { kind: "object" } });
    expect(parseDefinition("{")).toMatchObject({ error: { kind: "json" } });
  });

  it("says where it stops being JSON, in the console's words", () => {
    const where = (text: string) => parseDefinition(text);
    expect(where('{\n  "subject": "o",\n  "columns": [}\n}')).toEqual({
      error: { kind: "json", line: 3, column: 15 },
    });
    expect(where("")).toEqual({ error: { kind: "json", line: 1, column: 1 } });
    expect(where('{"a": 1,}')).toEqual({
      error: { kind: "json", line: 1, column: 9 },
    });
    expect(where('{"a": "b}')).toEqual({
      error: { kind: "json", line: 1, column: 10 },
    });
    expect(where('{"a": tru}')).toEqual({
      error: { kind: "json", line: 1, column: 7 },
    });
    expect(where("{} x")).toEqual({
      error: { kind: "json", line: 1, column: 4 },
    });
    expect(where(String.raw`{"a": "\x"}`)).toEqual({
      error: { kind: "json", line: 1, column: 9 },
    });
    expect(where(String.raw`{"a": "C:\Users"}`)).toEqual({
      error: { kind: "json", line: 1, column: 11 },
    });
    expect(where(String.raw`{"a": "\u123g"}`)).toEqual({
      error: { kind: "json", line: 1, column: 13 },
    });
    expect(where(String.raw`{"a": "\u12"}`)).toEqual({
      error: { kind: "json", line: 1, column: 12 },
    });
    expect(where('{"a": "\\')).toEqual({
      error: { kind: "json", line: 1, column: 9 },
    });
    // Deeply nested invalid JSON never overflows the JS call stack.
    expect(notJsonAt("[".repeat(5000))).toBe(5000);
    expect(where("[".repeat(5000))).toEqual({
      error: { kind: "json", line: 1, column: 5001 },
    });
    expect(where('{"a":'.repeat(5000))).toEqual({
      error: { kind: "json", line: 1, column: 25001 },
    });
    // What it reads as JSON is what the browser reads as JSON.
    for (const text of [
      '{"a": [1, -2.5e3, "\\"x\\"", "\\/\\b\\f\\n\\r\\t\\u0041", true, null, {}]}',
      " [] ",
      `${"[".repeat(5000)}${"]".repeat(5000)}`,
    ])
      expect(notJsonAt(text)).toBeNull();
  });

  it("lists the current version first, then the newest first", () => {
    const at = (version: number) => ({ artifact: { version } });
    const state = datasetOf({
      state: { current: 2, versions: [at(1), at(2), at(3), at(4)] },
    });
    expect(
      versionsInOrder(state).map(({ artifact }) => artifact.version),
    ).toEqual([2, 4, 3, 1]);
  });

  it("names the pins: stable, the other channels, then the applications", () => {
    const pins = (distribution?: unknown) =>
      pinsOf(datasetOf({ state: { distribution } })).map(
        ({ kind, name, version }) => `${kind} ${name} ${version}`,
      );
    expect(
      pins({
        channels: { canary: 3, beta: 2, stable: 1 },
        appOverrides: { shop: 2, "10": 1 },
      }),
    ).toEqual([
      "channel stable 1",
      "channel beta 2",
      "channel canary 3",
      "app 10 1",
      "app shop 2",
    ]);
    expect(pins({ channels: { canary: 2 }, appOverrides: {} })).toEqual([
      "channel canary 2",
    ]);
    expect(pins({ channels: null, appOverrides: null })).toEqual([]);
    expect(pins({ channels: {}, appOverrides: {} })).toEqual([]);
    expect(pins({})).toEqual([]);
    // A list's row holds none.
    expect(pins()).toEqual([]);
  });

  it("renders every DatasetApproval kind and SensitiveRead use in English and Chinese", () => {
    const phone = [{ ref: "o.phone", level: "display" as const }];
    const card = [{ ref: "m.card", level: "confidential" as const }];
    const cases: [DatasetApproval, string, string][] = [
      [
        { kind: "sensitive-read", use: "JOIN_KEY", name: "m", values: phone },
        "The join of m keys on sensitive values (o.phone (display)).",
        "连接 m 使用了敏感值作为连接键（o.phone (脱敏显示)）。",
      ],
      [
        { kind: "sensitive-read", use: "GROUP_KEY", name: "k", values: phone },
        "groupBy k reads sensitive values (o.phone (display)).",
        "分组键 k 读取了敏感值（o.phone (脱敏显示)）。",
      ],
      [
        {
          kind: "sensitive-read",
          use: "GROUP_KEY",
          name: "k",
          rollup: "p",
          values: phone,
        },
        "Rollup p groupBy k reads sensitive values (o.phone (display)).",
        "预聚合 p 的分组键 k 读取了敏感值（o.phone (脱敏显示)）。",
      ],
      [
        { kind: "sensitive-read", use: "COLUMN", name: "p", values: phone },
        "Column p computes from sensitive values (o.phone (display)).",
        "列 p 基于敏感值计算（o.phone (脱敏显示)）。",
      ],
      [
        { kind: "sensitive-read", use: "METRIC", name: "m1", values: card },
        "Metric m1 aggregates sensitive values (m.card (confidential)).",
        "指标 m1 聚合了敏感值（m.card (机密)）。",
      ],
      [
        {
          kind: "sensitive-read",
          use: "METRIC",
          name: "m1",
          rollup: "r",
          values: card,
        },
        "Rollup r metric m1 aggregates sensitive values (m.card (confidential)).",
        "预聚合 r 的指标 m1 聚合了敏感值（m.card (机密)）。",
      ],
      [
        { kind: "sensitive-read", use: "FILTER", name: "1", values: card },
        "Filter 1 reads sensitive values (m.card (confidential)).",
        "过滤条件 1 读取了敏感值（m.card (机密)）。",
      ],
      [
        {
          kind: "sensitive-read",
          use: "FILTER",
          name: "1",
          rollup: "r",
          values: card,
        },
        "Rollup r filter 1 reads sensitive values (m.card (confidential)).",
        "预聚合 r 的过滤条件 1 读取了敏感值（m.card (机密)）。",
      ],
      [
        { kind: "sensitive-read", use: "UNNEST", name: "u", values: card },
        "Unnest u expands sensitive values (m.card (confidential)).",
        "展开 u 展开了敏感值（m.card (机密)）。",
      ],
      [
        {
          kind: "sensitive-read",
          use: "UNNEST",
          name: "u",
          rollup: "r",
          values: card,
        },
        "Rollup r unnest u expands sensitive values (m.card (confidential)).",
        "预聚合 r 的展开 u 展开了敏感值（m.card (机密)）。",
      ],
      [
        {
          kind: "protection-lowered",
          column: "phone",
          given: { level: null },
          lineage: { level: "confidential" },
        },
        "Column phone is given none, lower than its lineage's confidential.",
        "列 phone 的保护级别为无，低于其血缘的机密。",
      ],
      [
        {
          kind: "protection-lowered",
          column: "phone",
          given: { level: "display", keepPrefix: 4, keepSuffix: 2 },
          lineage: { level: "display", keepPrefix: 3, keepSuffix: 0 },
        },
        "Column phone keeps more characters (4/2) than its lineage's (3/0).",
        "列 phone 保留的字符数（前 4/后 2）多于其血缘（前 3/后 0）。",
      ],
      [
        {
          kind: "protection-lowered",
          column: "phone",
          given: { level: "display", keepPrefix: 3 },
          lineage: { level: "display", redact: true },
        },
        "Column phone shows a mask of a value its lineage redacts.",
        "列 phone 显示了其血缘要求隐去的值的掩码。",
      ],
      [
        { kind: "policy-exempted", alias: "m", aggregate: "shop.member" },
        "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member.",
        "连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。",
      ],
      [
        { kind: "rollup-keys-omitted", alias: "w", keys: ["phone", "region"] },
        "The join of w omits rollup groupBy keys (phone, region), repeating subject rows.",
        "连接 w 省略了预聚合分组键（phone, region），会重复主体行。",
      ],
      [
        { kind: "every-publication" },
        "Every publication takes an approver (wow.analytics.catalog.require-publication-approval).",
        "此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。",
      ],
    ];
    for (const [approval, en, zh] of cases) {
      expect(approvalText(approval, "en")).toBe(en);
      expect(approvalText(approval, "zh-CN")).toBe(zh);
    }
  });

  it("formats requestReasons arrays cleanly across empty, single, and multiple reasons in both locales", () => {
    expect(requestReasonsText(null, "en")).toBe("");
    expect(requestReasonsText(undefined, "en")).toBe("");
    expect(requestReasonsText([], "en")).toBe("");
    expect(requestReasonsText("not-an-array", "en")).toBe("");
    expect(requestReasonsText([{ kind: "future-approval" }], "en")).toBe(
      "future-approval",
    );
    expect(requestReasonsText([{}], "en")).toBe("");

    const single: DatasetApproval[] = [
      { kind: "policy-exempted", alias: "m", aggregate: "shop.member" },
    ];
    expect(requestReasonsText(single, "en")).toBe(
      "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member.",
    );
    expect(requestReasonsText(single, "zh-CN")).toBe(
      "连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。",
    );

    const multiple: DatasetApproval[] = [
      ...single,
      { kind: "every-publication" },
    ];
    expect(requestReasonsText(multiple, "en")).toBe(
      "The join of m exempts row-level access policy (REFERENCE_ONLY) on shop.member. Every publication takes an approver (wow.analytics.catalog.require-publication-approval).",
    );
    expect(requestReasonsText(multiple, "zh-CN")).toBe(
      "连接 m 豁免了 shop.member 的行级访问策略（REFERENCE_ONLY）。 此目录的每次发布都需要审批（wow.analytics.catalog.require-publication-approval）。",
    );
  });
});
