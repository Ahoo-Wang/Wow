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
import type { FieldSensitivity, SourceState } from "@/generated/index.ts";
import {
  datasetOf,
  definitionText,
  notJsonAt,
  parseDefinition,
  versionsInOrder,
} from "./datasetRecord.ts";
import {
  changedSensitivity,
  keyOf,
  parseReferences,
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

  it("lists the version serving first, then the newest first", () => {
    const at = (version: number) => ({ artifact: { version } });
    const state = datasetOf({
      state: { current: 2, versions: [at(1), at(2), at(3), at(4)] },
    });
    expect(
      versionsInOrder(state).map(({ artifact }) => artifact.version),
    ).toEqual([2, 4, 3, 1]);
  });
});
