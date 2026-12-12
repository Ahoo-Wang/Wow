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
import { DatasetClient } from "@ahoo-wang/wow-client";
import {
  FilterOperator,
  PagingMode,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
} from "@ahoo-wang/wow-client/dsl";
import type { RecordRow } from "@ahoo-wang/wow-view-engine";
import { actionHarness } from "@ahoo-wang/wow-view-engine/testing";
import { datasetCatalogOf } from "@ahoo-wang/wow-view-store";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  referenceActions,
  referenceRoutes,
  type ReferenceActions,
} from "./referenceActions.ts";

/** A dataset's descriptor as the catalog answers it: an id, an integer reference, a string reference. */
const DESCRIPTOR = {
  model: QueryModels.DATASET,
  version: "sha256:1",
  timeZone: "UTC",
  record: { identity: "id", paging: [PagingMode.PAGED], rootOperators: [] },
  limits: {
    maxListSize: 1000,
    defaultListSize: 10,
    maxPageSize: 100,
    maxPageWindow: 10_000,
    maxFilterNodes: 256,
    maxFilterValues: 1000,
    maxSortFields: 8,
    aggregation: {
      maxGroups: 8,
      maxMetrics: 16,
      maxElements: 4,
      maxLimit: 1000,
      maxExpressionDepth: 8,
      maxExpressionNodes: 64,
    },
  },
  analysis: {
    metrics: [],
    expressions: false,
    having: { metrics: [] },
    sort: { groups: true, metrics: true },
    dense: false,
    approximate: [],
    dateUnits: [],
    dateParts: [],
    dateDiffUnits: [],
  },
  fields: [
    ["id", QueryValueTypes.STRING],
    ["member", QueryValueTypes.INTEGER],
    ["customer", QueryValueTypes.STRING],
  ].map(([path, type]) => ({
    path,
    types: [type],
    kind: QueryValueKind.SCALAR,
    nullable: true,
    project: true,
    filter: { operators: [] },
    sort: { paged: true, cursor: true },
    aliases: [],
  })),
  elements: [],
  dynamic: [],
  constraints: [],
};

/**
 * The rows as ClickHouse writes them, 64-bit integers as plain JSON numbers:
 * two references that differ by one past 2^53, a small one, a string one.
 */
const PAGE = `{"total":3,"list":[
  {"id":"o-1","member":9007199254740993,"customer":"c-1"},
  {"id":"o-2","member":9007199254740992,"customer":null},
  {"id":"o-3","member":42,"customer":null}
]}`;

const ACTIONS: ReferenceActions = {
  dataset: "shop.order_wide",
  fields: [
    {
      field: "member",
      context: "crm",
      aggregate: "member",
      commands: [{ name: "Suspend", inputs: [] }],
    },
    {
      field: "customer",
      context: "crm",
      aggregate: "customer",
      commands: [{ name: "Suspend", inputs: [] }],
    },
  ],
};

describe("a dataset's integer reference past 2^53", () => {
  afterEach(() => vi.unstubAllGlobals());

  /** The catalog: the dataset's descriptor, its page, and the relay; what reached the relay. */
  function catalog(): string[] {
    const relayed: string[] = [];
    vi.stubGlobal(
      "fetch",
      vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const request = new Request(input, init);
        const path = new URL(request.url).pathname;
        const json = (text: string) =>
          new Response(text, {
            headers: { "Content-Type": "application/json", ETag: '"sha256:1"' },
          });
        if (path === "/wow/dataset/shop/order_wide/query") {
          return json(
            request.method === "GET" ? JSON.stringify(DESCRIPTOR) : PAGE,
          );
        }
        relayed.push(path);
        return json("{}");
      }),
    );
    return relayed;
  }

  /** The rows as the console reads them: the dataset's source, described, then a page of it. */
  async function rows(fetcher: Fetcher): Promise<RecordRow[]> {
    const source = datasetCatalogOf(new DatasetClient({ fetcher })).source({
      context: "shop",
      dataset: "order_wide",
    });
    await source.describe?.();
    const page = await source.paged({
      filter: { op: FilterOperator.MATCH_ALL },
      pagination: { index: 1, size: 10 },
    } as never);
    return page.list.map(
      (data) =>
        ({ key: (data as { id: string }).id, data }) as unknown as RecordRow,
    );
  }

  it("is read as its digits, a safe one as its number, and its row action reaches that aggregate", async () => {
    const relayed = catalog();
    const fetcher = new Fetcher({ baseURL: "http://catalog.test" });
    const read = await rows(fetcher);
    // What the grid shows: the id the table holds, digit for digit; a safe
    // one the number it is.
    expect(read.map((row) => (row.data as { member: unknown }).member)).toEqual(
      ["9007199254740993", "9007199254740992", 42],
    );
    const routes = referenceRoutes(fetcher);
    const harness = actionHarness(referenceActions(ACTIONS, routes.send), read);
    for (const key of ["o-1", "o-2", "o-3"]) {
      await harness.run("member.Suspend", key, {});
    }
    await harness.run("customer.Suspend", "o-1", {});
    const prefix = "/analytics-catalog/datasets/shop.order_wide/rows";
    expect(relayed).toEqual([
      `${prefix}/member/9007199254740993/Suspend`,
      `${prefix}/member/9007199254740992/Suspend`,
      `${prefix}/member/42/Suspend`,
      `${prefix}/customer/c-1/Suspend`,
    ]);
  });

  it("offers no action on a row that already holds it as a rounded number, and says why", () => {
    const harness = actionHarness(referenceActions(ACTIONS, vi.fn()), [
      {
        key: "o-1",
        data: { member: 9007199254740992 },
      } as unknown as RecordRow,
      { key: "o-2", data: { member: 42 } } as unknown as RecordRow,
      {
        key: "o-3",
        data: { member: -9007199254740994 },
      } as unknown as RecordRow,
      // Not an integer, so no id a double rounded: sent as it reads.
      { key: "o-4", data: { member: 1.5 } } as unknown as RecordRow,
    ]);
    expect(harness.state("member.Suspend", "o-1")).toMatchObject({
      available: false,
      reason:
        "This row's id of crm.member was read as a number past 2^53, which may be another aggregate's: it is not sent.",
    });
    expect(harness.state("member.Suspend", "o-2").available).toBe(true);
    expect(harness.state("member.Suspend", "o-3").available).toBe(false);
    expect(harness.state("member.Suspend", "o-4").available).toBe(true);
  });
});
