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
import type { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import {
  MemoryViewStore,
  type DataViewDefinition,
  type DatasetResource,
} from "@ahoo-wang/wow-view-engine";
import { memorySource } from "@ahoo-wang/wow-view-engine/testing";
import { render } from "@testing-library/react";
import { createMemoryRouter, RouterProvider } from "react-router";
import { vi } from "vitest";
import type {
  DatasetApproval,
  DatasetDistribution,
  SourceColumn,
} from "@/generated/index.ts";
import { I18nProvider, type Locale } from "@/i18n.tsx";
import { ROUTES } from "@/router.tsx";
import { CallerStore, type CatalogCaller } from "@/services/caller.ts";
import {
  followSettings,
  ServingStore,
  type CatalogServices,
} from "@/services/catalog.ts";
import { SettingsStore, type CatalogSettings } from "@/services/settings.ts";
import type { CatalogCommands } from "@/views/catalogCommands.ts";
import { createCatalogEngine } from "@/views/engine.ts";
import type { ReferenceActions } from "@/views/referenceActions.ts";
import { ServicesProvider } from "./services.tsx";

export const SOURCE_ROWS = [
  {
    aggregateId: "default:shop:orders",
    version: 3,
    state: {
      connection: "default",
      database: "shop",
      table: "orders",
      engine: "clickhouse",
      tableEngine: "MergeTree",
      tableUuid: "u-1",
      kind: "ANALYST",
      status: "DRAFT",
      approved: false,
      missing: false,
      tenantless: false,
      tenantColumn: "tenant_id",
      columns: [
        { name: "id", type: "String" },
        { name: "tenant_id", type: "String" },
        { name: "buyer", type: "String" },
        { name: "customer_id", type: "String" },
      ],
      references: [
        { path: "customer_id", context: "crm", aggregate: "customer" },
      ],
      sensitivity: [{ path: "buyer", level: "display", keepPrefix: 1 }],
      claimed: [],
      pending: [],
      refusals: [],
      governedBy: [],
      enrichmentLost: false,
    },
  },
  {
    aggregateId: "default:wow:orders_state",
    version: 4,
    state: {
      connection: "default",
      database: "wow",
      table: "orders_state",
      engine: "clickhouse",
      tableEngine: "ReplacingMergeTree",
      tableUuid: "u-2",
      kind: "WOW",
      status: "ADOPTED",
      approved: true,
      missing: false,
      tenantless: false,
      tenantColumn: "tenant_id",
      columns: [],
      references: [],
      sensitivity: [
        { event: "OrderCreated", path: "address", level: "confidential" },
        {
          event: "OrderCreated",
          revision: 1,
          path: "phone",
          level: "confidential",
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "email",
          level: "confidential",
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "token",
          level: "display",
          strategy: "maskToken",
        },
      ],
      claimed: [
        { event: "OrderCreated", path: "address", level: "confidential" },
        {
          event: "OrderCreated",
          revision: 1,
          path: "email",
          level: "display",
          keepPrefix: 1,
          keepSuffix: 2,
        },
        {
          event: "OrderCreated",
          revision: 1,
          path: "token",
          level: "display",
          keepPrefix: 0,
          keepSuffix: 4,
        },
      ],
      pending: [
        "phone@OrderCreated#1",
        "email@OrderCreated#1",
        "token@OrderCreated#1",
      ],
      refusals: [],
      governedBy: [
        "The wow_catalog row of moved_sink says the access policy of shop.order decides the rows.",
      ],
      enrichmentLost: false,
      enrichment: {
        context: "shop",
        aggregate: "order",
        writer: "wow_sink",
        writtenAt: "2026-10-01T08:00:00Z",
        fingerprint: "f",
        ownership: "TENANT",
        role: "STATE",
        service: "order-service",
      },
    },
  },
];

export const DEFINITION = {
  subject: "o",
  sources: [{ alias: "o", sourceId: "default:shop:orders" }],
  columns: [{ name: "id", from: "o.id" }],
  identity: "id",
};

/** What a version records of the source columns it reads. */
const SOURCE_COLUMNS: SourceColumn[] = [
  { name: "default:shop:orders/id", type: "String" },
];

/** A distribution that pins nothing, as the catalog holds one from the draft on. */
const UNPINNED: DatasetDistribution = {
  targets: { apps: [], contexts: [], tags: [], catalogHosted: true },
  channels: {},
  appOverrides: {},
};

export const DATASET_ROWS = [
  {
    aggregateId: "shop.order_wide",
    version: 5,
    state: {
      context: "shop",
      name: "order_wide",
      title: "Orders",
      status: "NEEDS_REVISION",
      current: 1,
      stillServing: true,
      dropped: false,
      distribution: UNPINNED,
      definition: DEFINITION,
      problems: ["default:shop:orders lost its column id."],
      requestReasons: [],
      sources: ["default:shop:orders"],
      versions: [
        {
          definition: DEFINITION,
          artifact: {
            context: "shop",
            name: "order_wide",
            database: "wow_datasets",
            view: "ds_shop_order_wide_b33b301849_v1",
            version: 1,
            ddl: "CREATE VIEW wow_datasets.ds_shop_order_wide_b33b301849_v1 AS SELECT o.id AS id FROM shop.orders AS o",
            sources: ["default:shop:orders"],
            sourceColumns: SOURCE_COLUMNS,
            scope: { tenant: "tenant_id" },
            fields: [
              {
                name: "id",
                reference: { context: "shop", aggregate: "order" },
              },
            ],
          },
        },
      ],
    },
  },
  {
    aggregateId: "shop.draft_wide",
    version: 2,
    state: {
      context: "shop",
      name: "draft_wide",
      status: "DRAFT",
      current: 0,
      stillServing: false,
      dropped: false,
      distribution: UNPINNED,
      definition: DEFINITION,
      requested: DEFINITION,
      problems: [],
      requestReasons: [],
      sources: [],
      versions: [],
    },
  },
  {
    aggregateId: "shop.customer_contacts",
    version: 9,
    state: {
      context: "shop",
      name: "customer_contacts",
      title: "Customer contacts",
      status: "PUBLISHED",
      current: 2,
      stillServing: false,
      dropped: false,
      distribution: UNPINNED,
      definition: DEFINITION,
      // Revised to compute from a sensitive value: it awaits an approver.
      requested: DEFINITION,
      requestTitle: "Customer contacts",
      problems: [],
      requestReasons: [
        {
          kind: "sensitive-read",
          use: "COLUMN",
          name: "masked_phone",
          values: [{ ref: "c.phone", level: "display" }],
        },
      ] as DatasetApproval[],
      sources: ["default:shop:orders"],
      versions: [1, 2].map((version) => ({
        definition: DEFINITION,
        artifact: {
          context: "shop",
          name: "customer_contacts",
          database: "wow_datasets",
          view: `ds_shop_customer_contacts_4196a76295_v${version}`,
          version,
          ddl: `CREATE VIEW wow_datasets.ds_shop_customer_contacts_4196a76295_v${version} AS SELECT o.id AS id FROM shop.orders AS o`,
          sources: ["default:shop:orders"],
          sourceColumns: SOURCE_COLUMNS,
          scope: { tenant: "tenant_id" },
          fields: [{ name: "id" }],
        },
      })),
    },
  },
];

/** A served dataset's definition, as `DatasetResources` registers one. */
export const ORDER_ROWS: DataViewDefinition = {
  id: "shop.order_wide",
  kind: "data",
  source: "shop.order_wide",
  title: "Orders",
  recordNoun: "order",
  fields: [
    { name: "id", label: "Order", kind: "string", sortable: true },
    { name: "city", label: "City", kind: "string", sortable: true },
    { name: "customer", label: "Customer", kind: "string", sortable: true },
  ],
  record: { rowKey: "id", paging: "paged", layouts: ["table"] },
  views: [
    {
      id: "all",
      title: "All orders",
      config: {
        kind: "record",
        filter: { op: "and", children: [] },
        filterMode: "simple",
        refresh: { interval: null },
        sort: [{ field: "id", direction: "asc" }],
        pageSize: 20,
        layout: "table",
        summaries: [],
        table: {
          columns: [{ field: "id" }, { field: "city" }, { field: "customer" }],
        },
        card: { title: "id", fields: ["city"] },
      },
    },
  ],
};

/** The row actions of the served orders: a customer the order refers to may be suspended. */
export const ORDER_ACTIONS: ReferenceActions = {
  dataset: "shop.order_wide",
  fields: [
    {
      field: "customer",
      context: "crm",
      aggregate: "customer",
      commands: [
        {
          name: "SuspendCustomer",
          description: "Suspend the customer.",
          inputs: [
            { name: "reason", type: "string", required: true },
            { name: "days", type: "integer", required: false },
          ],
        },
      ],
    },
  ],
};

export function commandsStub(): {
  [K in keyof CatalogCommands]: ReturnType<typeof vi.fn>;
} & CatalogCommands {
  const done = () => vi.fn(async () => ({}));
  return {
    draftSource: done(),
    reviseSource: done(),
    reviewSensitivity: done(),
    markReviewed: done(),
    approveSource: done(),
    approveSensitivityChange: done(),
    draftDataset: done(),
    reviseDataset: done(),
    publish: done(),
    approvePublication: done(),
    refusePublication: done(),
    rollback: done(),
    retire: done(),
  };
}

/** A catalog of the defaults but for one: a source takes an approver; its roles decide. */
export const SETTINGS: CatalogSettings = {
  connection: "default",
  requireSourceApproval: true,
  requirePublicationApproval: false,
  rolesDecide: true,
};

export const EDITOR: CatalogCaller = {
  user: "alice",
  tenant: "(platform)",
  roles: ["analytics.catalog.editor"],
};

export const APPROVER: CatalogCaller = {
  user: "bob",
  tenant: "(platform)",
  roles: ["analytics.catalog.approver"],
};

/**
 * The console's engine over memory sources, with the orders dataset when one
 * is `served`; its datasets and sources are `datasets` and `sources`, which a
 * test may change between queries.
 */
export function catalogEngine(
  served: readonly DatasetResource[] = [],
  datasets: readonly (typeof DATASET_ROWS)[number][] = DATASET_ROWS,
  sources: readonly (typeof SOURCE_ROWS)[number][] = SOURCE_ROWS,
) {
  const engine = createCatalogEngine({
    sources: memorySource(sources),
    datasets: memorySource(datasets),
    store: new MemoryViewStore(),
  });
  if (served.length)
    engine.register({
      definition: ORDER_ROWS,
      source: memorySource([
        { id: "o-1", city: "Hangzhou", customer: "c-1" },
        { id: "o-2", city: "Shanghai", customer: null },
      ]),
    });
  return engine;
}

/**
 * How long to wait for the console's first render of a page
 * (`renderConsole`), past testing-library's one second. Nothing in it is slow
 * to answer: the memory sources answer the list and the record at once. What
 * takes the time is mounting the whole console in jsdom: about 230 ms for a
 * test file's first mount under coverage on a laptop, and over a second on a
 * busy CI runner.
 */
export const FIRST_RENDER = { timeout: 5_000 } as const;

/** The console over memory sources, as `caller`, on `path`. */
export function renderConsole(
  caller: CatalogCaller | null,
  {
    locale = "en" as Locale,
    path = "/sources",
    tokens = null as TokenStorage | null,
    served = [] as DatasetResource[],
    engine = catalogEngine(served),
    settings = SETTINGS as CatalogSettings | null,
    // What the catalog's settings are read with, in place of answering `settings`.
    readSettings = async (): Promise<CatalogSettings> => {
      // `null`: a catalog that does not say (an older one, or a failure).
      if (settings === null) throw new Error("No settings route.");
      return settings;
    },
    // What the actions of a dataset's rows are read with.
    readActions = async (dataset: string): Promise<ReferenceActions> => {
      if (dataset !== ORDER_ACTIONS.dataset) throw new Error("No row actions.");
      return ORDER_ACTIONS;
    },
    serving = true as boolean | null,
  } = {},
) {
  const callers = new CallerStore(null, tokens);
  if (caller) callers.set(caller);
  const commands = commandsStub();
  const refresh = vi.fn(async () => ({
    datasets: served,
    duplicates: [],
    missing: [],
  }));
  const referenceActionsOf = vi.fn(readActions);
  const send = vi.fn(async () => ({ status: "succeeded" }));
  const settingsStore = new SettingsStore(readSettings);
  followSettings(settingsStore, engine, memorySource(SOURCE_ROWS));
  const servingStore = new ServingStore();
  if (serving !== null) servingStore.set(serving);
  const services: CatalogServices = {
    callers,
    fetcher: new Fetcher({ baseURL: "" }),
    commands,
    engine,
    settings: settingsStore,
    serving: servingStore,
    datasets: { refresh },
    references: { actions: referenceActionsOf, send },
  };
  const router = createMemoryRouter(ROUTES, { initialEntries: [path] });
  render(
    <I18nProvider initial={locale}>
      <ServicesProvider services={services}>
        <RouterProvider router={router} />
      </ServicesProvider>
    </I18nProvider>,
  );
  return { callers, commands, router, refresh, send, engine };
}
