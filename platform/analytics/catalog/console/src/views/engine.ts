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
import {
  isSystemInstanceId,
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
import {
  isSharedViewWriter,
  isSystemViewWriter,
  type CatalogCaller,
} from "@/services/caller.ts";
import type { CatalogSettings } from "@/services/settings.ts";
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

/**
 * Where a data owner's saved views are kept: this browser. The catalog hosts
 * no view store, so the views are the data owner's own, on this machine; the
 * system views are the definitions' and ship with the console.
 */
export function browserViewStore(): ViewStore {
  return new MemoryViewStore({
    snapshot: localStorageSnapshot("wow-analytics-catalog-console:views"),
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
  });
}

/**
 * View store UI permissions for the analytics catalog console. When the
 * catalog's roles decide (`settings()?.rolesDecide === true`), derives write
 * abilities from the caller's view store roles; otherwise leaves UI actions
 * enabled so CoSec policies and the view store service decide.
 */
export function catalogViewStorePermissions(
  caller: () => CatalogCaller | null,
  settings: () => CatalogSettings | null,
): (definitionId: string) => ViewPermissions {
  return () => {
    const rolesDecide = settings()?.rolesDecide === true;
    const current = caller();
    const sharedWriter = !rolesDecide || isSharedViewWriter(current);
    const systemWriter = !rolesDecide || isSystemViewWriter(current);
    return {
      createPersonal: true,
      createShared: sharedWriter,
      reorder: true,
      setDefault: true,
      editSystem: systemWriter,
      editDatasetWording: sharedWriter,
      instance: (id) => {
        const editable = !isSystemInstanceId(id);
        return {
          save: editable,
          rename: editable,
          delete: editable,
          changeAudience: editable && sharedWriter,
        };
      },
    };
  };
}

/** Remote view store backed by the Wow view store service. */
export function createCatalogViewStore(
  fetcher: Fetcher,
  caller: () => CatalogCaller | null,
  settings: () => CatalogSettings | null,
  basePath = "",
): ViewStore {
  return new WowViewStore({
    fetcher,
    ...(basePath ? { basePath } : {}),
    permissions: catalogViewStorePermissions(caller, settings),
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
