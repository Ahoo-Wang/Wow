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

import type { Fetcher } from "@ahoo-wang/fetcher";
import { consoleViewStorePermissions } from "@ahoo-wang/wow-console-kit";
import {
  localStorageSnapshot,
  MemoryViewStore,
  ViewEngine,
  type ViewEngineOptions,
  type ViewPermissions,
  type ViewSource,
  type ViewStore,
} from "@ahoo-wang/wow-view-engine";
import { browserRuntimeEnvironment } from "@ahoo-wang/wow-view-engine/react";
import { WowViewStore } from "@ahoo-wang/wow-view-store";
import {
  DatasetSnapshotQueryClient,
  SourceSnapshotQueryClient,
} from "@/generated/index.ts";
import type { CatalogCaller } from "@/services/caller.ts";
import { boards } from "./boards.ts";
import { datasets } from "./datasets.ts";
import { sources } from "./sources.ts";

/**
 * The catalog's sources and datasets as the engine's sources: the generated
 * snapshot query clients of `analytics-catalog.source` and
 * `analytics-catalog.dataset`, each a source as it is.
 */
export function catalogSources(fetcher: Fetcher): {
  sources: ViewSource;
  datasets: ViewSource;
} {
  return {
    sources: new SourceSnapshotQueryClient({ fetcher }),
    datasets: new DatasetSnapshotQueryClient({ fetcher }),
  };
}

const BROWSER_VIEWS_KEY = "wow-analytics-catalog-console:views";

/** Per-person storage partition key: isolates callers by tenant and user while preserving views across role updates. */
function storageCallerKey(caller: CatalogCaller): string {
  return JSON.stringify([caller.tenant, caller.user]);
}

/**
 * Where a data owner's saved views are kept: this browser. The catalog hosts
 * no view store, so the views are the data owner's own, on this machine; the
 * system views are the definitions' and ship with the console.
 *
 * Each `caller` has views of their own there (keyed by tenant and user): who
 * is in force is asked at every call, so nobody reads or overwrites what
 * another kept in the same browser, and role changes keep a person's saved
 * views intact. While nobody is signed in, or without a `caller` to ask,
 * views last as long as the page and nothing is written.
 */
export function browserViewStore(
  caller?: () => CatalogCaller | null,
): ViewStore {
  let held: { key: string | null; store: MemoryViewStore } | null = null;
  const forgetCaller = () => {
    held?.store.dispose();
    held = null;
  };
  const views = (): MemoryViewStore => {
    const current = caller?.() ?? null;
    const key = current && storageCallerKey(current);
    if (held?.key !== key) forgetCaller();
    held ??= {
      key,
      store: new MemoryViewStore(
        key === null
          ? {}
          : { snapshot: localStorageSnapshot(`${BROWSER_VIEWS_KEY}:${key}`) },
      ),
    };
    return held.store;
  };
  return {
    // Nobody else reads this browser's views: nothing is shared, a saved
    // view has no link, and a copy says it stays here.
    local: true,
    permissions: () => ({
      createPersonal: true,
      createShared: false,
      reorder: true,
      setDefault: true,
      instance: () => ({
        save: true,
        rename: true,
        delete: true,
        changeAudience: false,
      }),
    }),
    list: (definitionId, options) => views().list(definitionId, options),
    get: (id, options) => views().get(id, options),
    create: (input, options) => views().create(input, options),
    save: (id, config, revision, options) =>
      views().save(id, config, revision, options),
    rename: (id, title, revision, options) =>
      views().rename(id, title, revision, options),
    delete: (id, revision, options) => views().delete(id, revision, options),
    getPreferences: (definitionId, options) =>
      views().getPreferences(definitionId, options),
    setPreferences: (definitionId, preferences, options) =>
      views().setPreferences(definitionId, preferences, options),
    forgetCaller,
  };
}

/**
 * View store UI permissions for the analytics catalog console, derived from
 * the caller's view store roles. The view store service authorizes every
 * write; this offers only what the caller's token says it may do.
 */
export function catalogViewStorePermissions(
  caller: () => CatalogCaller | null,
): (definitionId: string) => ViewPermissions {
  return consoleViewStorePermissions(caller);
}

/** Remote view store backed by the Wow view store service. */
export function createCatalogViewStore(
  fetcher: Fetcher,
  caller: () => CatalogCaller | null,
  basePath = "",
): ViewStore {
  return new WowViewStore({
    fetcher,
    ...(basePath ? { basePath } : {}),
    permissions: catalogViewStorePermissions(caller),
  });
}

export interface CatalogEngineOptions extends Omit<
  ViewEngineOptions,
  "resources" | "store"
> {
  sources: ViewSource;
  datasets: ViewSource;
  store?: ViewStore;
}

/**
 * An engine over the catalog's sources and datasets; the datasets it serves
 * register beside them (`DatasetResources`), each by its own name.
 */
export function createCatalogEngine({
  sources: sourceSource,
  datasets: datasetSource,
  store = browserViewStore(),
  ...options
}: CatalogEngineOptions): ViewEngine {
  return new ViewEngine({
    resources: [
      { definition: sources, source: sourceSource },
      { definition: datasets, source: datasetSource },
      { definition: boards },
    ],
    store,
    environment: browserRuntimeEnvironment({
      onError: ({ kind, error, context }) =>
        console.error(`[view-engine] ${kind} failed`, error, context),
    }),
    onIssue: (issue) => console.warn("[view-engine]", issue.code, issue),
    ...options,
  });
}
