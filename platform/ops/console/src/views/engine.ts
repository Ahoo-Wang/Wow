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
import { ParkedSnapshotQueryClient } from "@/generated/index.ts";
import {
  isSharedViewWriter,
  isSystemViewWriter,
  type OpsCaller,
} from "@/services/caller.ts";
import { OVERVIEW, overview } from "./overview.ts";
import { parked } from "./parked.ts";

/**
 * The parked entries as the engine's source: the generated snapshot query
 * client of `ops.parked` (`POST /ops/parked/snapshot/query`), which is a
 * source as it is — paged, cursor, aggregate and describe.
 */
export function parkedSource(fetcher: Fetcher): ViewSource {
  return new ParkedSnapshotQueryClient({ fetcher });
}

/**
 * Where an operator's saved views are kept: this browser. The ops service
 * hosts no view store (D141: it aggregates the ledgers and acts on them),
 * so the views are the operator's own, on this machine; the system views
 * are the definition's and ship with the console.
 */
export function browserViewStore(): ViewStore {
  return new MemoryViewStore({
    snapshot: localStorageSnapshot("wow-ops-console:views"),
    // Nobody else reads this browser's views: nothing is shared, a saved
    // view has no link, and a copy says it stays here.
    local: true,
    permissions: (definitionId) => ({
      // The overview is the console's one board, a system board: there is
      // no page to make another, so no view is offered a board to join.
      createPersonal: definitionId !== OVERVIEW,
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
 * View store UI permissions for the ops console, derived from the signed-in
 * caller's view store roles. The view store service authorizes every write;
 * this keeps buttons aligned with what the caller is allowed to do.
 */
export function opsViewStorePermissions(
  caller: () => OpsCaller | null,
): (definitionId: string) => ViewPermissions {
  return (definitionId) => {
    const current = caller();
    const sharedWriter = isSharedViewWriter(current);
    const systemWriter = isSystemViewWriter(current);
    const createPersonal = definitionId !== OVERVIEW;
    return {
      createPersonal,
      createShared: createPersonal && sharedWriter,
      reorder: true,
      setDefault: true,
      editSystem: createPersonal && systemWriter,
      instance: (id) => {
        const editable = !isSystemInstanceId(id);
        return {
          save: editable,
          rename: editable,
          delete: editable,
          changeAudience: editable && createPersonal && sharedWriter,
        };
      },
    };
  };
}

/** Remote view store backed by the Wow view store service. */
export function createOpsViewStore(
  fetcher: Fetcher,
  caller: () => OpsCaller | null,
  basePath = "",
): ViewStore {
  return new WowViewStore({
    fetcher,
    ...(basePath ? { basePath } : {}),
    permissions: opsViewStorePermissions(caller),
  });
}

export interface OpsEngineOptions extends Omit<
  ViewEngineOptions,
  "resources" | "store"
> {
  source: ViewSource;
  store?: ViewStore;
}

/** An engine over the parked entries. */
export function createOpsEngine({
  source,
  store = browserViewStore(),
  ...options
}: OpsEngineOptions): ViewEngine {
  return new ViewEngine({
    resources: [{ definition: parked, source }, { definition: overview }],
    store,
    environment: browserRuntimeEnvironment({
      onError: ({ kind, error, context }) =>
        console.error(`[view-engine] ${kind} failed`, error, context),
    }),
    onIssue: (issue) => console.warn("[view-engine]", issue.code, issue),
    ...options,
  });
}
