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
import type {
  DashboardDefinition,
  DatasetWordingStore,
} from "@ahoo-wang/wow-view-engine";
import {
  createWowViewApp,
  type WowViewApp,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import { WowDatasetWordings, WowViewStore } from "@ahoo-wang/wow-view-store";
import { DEFAULT_CONSOLE_CONFIG, type ConsoleConfig } from "@ahoo-wang/wow-console-kit";

export const INSIGHTS_DASHBOARD_ID = "insights.boards";

/** Catalog definition for multi-widget dashboards managed in Dashboard Space. */
export const insightsDashboardDefinition: DashboardDefinition = {
  id: INSIGHTS_DASHBOARD_ID,
  title: "insights.boards.title",
  kind: "dashboard",
  views: [
    {
      id: "overview",
      title: "insights.boards.defaultTitle",
      config: {
        kind: "dashboard",
        columns: 24,
        fixed: { op: "and", children: [] },
        tabs: [],
        fields: [],
        panels: [],
        refresh: { interval: null },
      },
    },
  ],
};

export interface InsightsServices {
  readonly app: WowViewApp;
  readonly fetcher: Fetcher;
  readonly config: ConsoleConfig;
  dispose(): void;
}

export interface CreateInsightsServicesOptions {
  readonly fetcher?: Fetcher;
  readonly config?: ConsoleConfig;
  readonly storage?: Storage;
}

/**
 * Assembles the Wow Insights view application over the same-origin federated
 * dataset BFF (`/wow/dataset`) and optional view-store relay (`/view-store`).
 */
export function createInsightsServices(
  options: CreateInsightsServicesOptions = {},
): InsightsServices {
  const config = options.config ?? DEFAULT_CONSOLE_CONFIG;
  const fetcher = options.fetcher ?? new Fetcher({ baseURL: "" });
  const viewStoreBasePath = config.viewStore.basePath || undefined;

  const remoteStore = config.viewStore.enabled
    ? new WowViewStore({
        fetcher,
        ...(viewStoreBasePath ? { basePath: viewStoreBasePath } : {}),
      })
    : undefined;

  const remoteWordings = config.viewStore.enabled
    ? new WowDatasetWordings({
        fetcher,
        ...(viewStoreBasePath ? { basePath: viewStoreBasePath } : {}),
      })
    : undefined;

  // When the view-store capabilities probe falls back to the local browser
  // store, no remote view-store service is available to read wordings from.
  const wordings: DatasetWordingStore | undefined = remoteWordings
    ? {
        list: (readOptions) =>
          app.engine.store.local
            ? Promise.resolve(new Map())
            : remoteWordings.list(readOptions),
        set: (dataset, wording, revision, writeOptions) =>
          remoteWordings.set(dataset, wording, revision, writeOptions),
      }
    : undefined;

  const app = createWowViewApp({
    fetcher,
    resources: [{ definition: insightsDashboardDefinition }],
    datasets: {
      ...(wordings ? { wordings } : {}),
      route: (dataset, instanceId) => {
        const params = new URLSearchParams({ dataset: dataset.id });
        if (instanceId) params.set("view", instanceId);
        return `/explore?${params.toString()}`;
      },
    },
    store: remoteStore
      ? {
          kind: "auto",
          remote: remoteStore,
          namespace: "wow-insights",
          portable: true,
          fallback: "local",
          ...(options.storage ? { storage: () => options.storage! } : {}),
        }
      : {
          kind: "local",
          namespace: "wow-insights",
          portable: true,
          ...(options.storage ? { storage: () => options.storage! } : {}),
        },
  });

  return {
    app,
    fetcher,
    config,
    dispose: () => app.dispose(),
  };
}
