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

import type { TokenStorage } from "@ahoo-wang/cosec-fetcher";
import {
  ConsoleCallerStore,
  DEFAULT_TENANT,
  hasRole,
  tokenCaller as readTokenCaller,
  type ConsoleCaller,
} from "@ahoo-wang/wow-console-kit";

export {
  DEFAULT_TENANT,
  VIEW_STORE_SHARED_WRITER_ROLE,
  VIEW_STORE_SYSTEM_WRITER_ROLE,
  callerHeaders,
  callerKey,
  forgetOnChange,
  hasRole,
  isSharedViewWriter,
  isSystemViewWriter,
  parseRoles,
  readCaller,
  type SignedOut,
} from "@ahoo-wang/wow-console-kit";

/** Who calls the analytics catalog. */
export type CatalogCaller = ConsoleCaller;

/** The catalog's roles (`AnalyticsCatalogRoles`, D251 ②). */
export const ADMIN_ROLE = "analytics.catalog.admin";
export const APPROVER_ROLE = "analytics.catalog.approver";
export const EDITOR_ROLE = "analytics.catalog.editor";
export const VIEWER_ROLE = "analytics.catalog.viewer";

const STORAGE_KEY = "wow-analytics-catalog-console.caller";

/** Whether `caller` runs an analyst's work (drafts, revises, publishes), as the service decides it. */
export function isEditor(caller: CatalogCaller | null): boolean {
  return hasRole(caller, EDITOR_ROLE) || hasRole(caller, ADMIN_ROLE);
}

/** Whether `caller` approves (reviews, sensitivity, sources and publications). */
export function isApprover(caller: CatalogCaller | null): boolean {
  return hasRole(caller, APPROVER_ROLE);
}

/** Whether `caller` holds any of the catalog's roles: without one it reads nothing. */
export function isReader(caller: CatalogCaller | null): boolean {
  return [ADMIN_ROLE, APPROVER_ROLE, EDITOR_ROLE, VIEWER_ROLE].some((role) =>
    hasRole(caller, role),
  );
}

/**
 * The caller of the CoSec token `tokens` holds, or `null` without one that is
 * still valid; without a tenant, the catalog's.
 */
export function tokenCaller(tokens: TokenStorage | null): CatalogCaller | null {
  return readTokenCaller(tokens, DEFAULT_TENANT);
}

/** Analytics catalog caller store persisted under the catalog console storage key. */
export class CallerStore extends ConsoleCallerStore {
  constructor(storage?: Storage | null, tokens?: TokenStorage | null) {
    super(
      { storageKey: STORAGE_KEY, tokenDefaultTenant: DEFAULT_TENANT },
      storage,
      tokens,
    );
  }
}
