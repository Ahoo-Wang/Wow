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

import { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import { Fetcher } from "@ahoo-wang/fetcher";
import {
  invalidateDatasetDirectoryCache,
  type DashboardDefinition,
  type DatasetWordingStore,
} from "@ahoo-wang/wow-view-engine";
import {
  createWowViewApp,
  type WowViewApp,
} from "@ahoo-wang/wow-view-engine/ui/workbench";
import { WowDatasetWordings, WowViewStore } from "@ahoo-wang/wow-view-store";
import {
  callerHeaders,
  ConsoleCallerStore,
  DEFAULT_CONSOLE_CONFIG,
  forgetOnChange,
  REQUEST_TIMEOUT,
  withCoSec,
  type ConsoleCaller,
  type ConsoleConfig,
} from "@ahoo-wang/wow-console-kit";

export const INSIGHTS_DASHBOARD_ID = "insights.boards";
export const INSIGHTS_CALLER_STORAGE_KEY =
  "wow-analytics-insights-console.caller";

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

/** One caller's view application; retired and replaced when another caller is in force. */
export interface InsightsSession {
  readonly id: number;
  readonly app: WowViewApp;
}

export interface InsightsSessionStore {
  get(): InsightsSession | null;
  subscribe(listener: () => void): () => void;
}

export interface InsightsServices {
  readonly callers: ConsoleCallerStore;
  /** The session of the caller in force; `null` while nobody is signed in. */
  readonly session: InsightsSessionStore;
  readonly fetcher: Fetcher;
  readonly config: ConsoleConfig;
  dispose(): void;
}

export interface CreateInsightsServicesOptions {
  readonly fetcher?: Fetcher;
  readonly config?: ConsoleConfig;
  readonly storage?: Storage;
  readonly tokens?: TokenStorage;
}

function insightsApp(
  caller: ConsoleCaller,
  fetcher: Fetcher,
  config: ConsoleConfig,
  storage?: Storage,
): WowViewApp {
  const viewStoreBasePath = config.viewStore.basePath || undefined;
  const namespace = `wow-insights:${JSON.stringify([caller.tenant, caller.user])}`;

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
          namespace,
          fallback: "local",
          ...(storage ? { storage: () => storage } : {}),
        }
      : {
          kind: "local",
          namespace,
          ...(storage ? { storage: () => storage } : {}),
        },
  });

  return app;
}

function retire(current: InsightsSession | null): void {
  if (!current) return;
  // Reject queued writes before disposing so none leaves under the next
  // caller's credentials.
  current.app.engine.forgetCaller();
  current.app.datasets?.forgetCaller();
  current.app.dispose();
}

/**
 * Assembles the Wow Insights view application over the same-origin federated
 * dataset BFF (`/wow/dataset`) and optional view-store relay (`/view-store`).
 * Every request carries the caller in force (a CoSec access token or
 * development caller headers); a 401 signs out and retires the session.
 */
export function createInsightsServices(
  options: CreateInsightsServicesOptions = {},
): InsightsServices {
  const config = options.config ?? DEFAULT_CONSOLE_CONFIG;
  const fetcher =
    options.fetcher ?? new Fetcher({ baseURL: "", timeout: REQUEST_TIMEOUT });
  const tokens = options.tokens ?? new TokenStorage();
  const callers = new ConsoleCallerStore(
    { storageKey: INSIGHTS_CALLER_STORAGE_KEY },
    options.storage,
    tokens,
  );
  withCoSec(fetcher, tokens, (exchange) => callers.refused(exchange));
  fetcher.interceptors.request.use(callerHeaders(callers.get));

  let made = 0;
  let disposed = false;
  const listeners = new Set<() => void>();

  const open = (): InsightsSession | null => {
    if (disposed) return null;
    const caller = callers.get();
    return caller
      ? {
          id: ++made,
          app: insightsApp(caller, fetcher, config, options.storage),
        }
      : null;
  };

  let current = open();

  const unfollow = forgetOnChange(callers, {
    forgetCaller() {
      retire(current);
      invalidateDatasetDirectoryCache(fetcher);
      current = open();
      for (const listener of [...listeners]) listener();
    },
  });

  const session: InsightsSessionStore = {
    get: () => current,
    subscribe(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };

  return {
    callers,
    session,
    fetcher,
    config,
    dispose() {
      if (disposed) return;
      disposed = true;
      unfollow();
      retire(current);
      current = null;
      listeners.clear();
      if (!options.tokens) tokens.destroy();
    },
  };
}
