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
  COSEC_DEFAULT_TENANT,
  ConsoleCallerStore,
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
  isSharedViewWriter,
  isSystemViewWriter,
  parseRoles,
  readCaller,
  type SignedOut,
} from "@ahoo-wang/wow-console-kit";

/** Who calls the ops service. */
export type OpsCaller = ConsoleCaller;

/** The role that acts on the entries (`OpsRoles.OPERATOR`). */
export const OPERATOR_ROLE = "ops.operator";

/** The role that reads the entries and may not act on them (`OpsRoles.VIEWER`). */
export const VIEWER_ROLE = "ops.viewer";

const STORAGE_KEY = "wow-ops-console.caller";

/**
 * Whether `caller` holds the role that acts on the entries. The service also
 * requires the platform's tenant, where the role counts, and refuses it to a
 * caller of any other with a problem that says so.
 */
export function isOperator(caller: OpsCaller | null): boolean {
  return hasRole(caller, OPERATOR_ROLE);
}

/**
 * Whether `caller` holds a role that reads the entries: an operator reads what
 * it acts on. The service also requires the platform's tenant ({@link isOperator}).
 */
export function isReader(caller: OpsCaller | null): boolean {
  return isOperator(caller) || hasRole(caller, VIEWER_ROLE);
}

/**
 * The caller of the CoSec token `tokens` holds, or `null` without one that is
 * still valid. A token that names no tenant is of CoSec's default tenant,
 * `(0)`, whose callers the service refuses the ops roles to.
 */
export function tokenCaller(tokens: TokenStorage | null): OpsCaller | null {
  return readTokenCaller(tokens, COSEC_DEFAULT_TENANT);
}

/** Ops console caller store persisted under the ops console storage key. */
export class CallerStore extends ConsoleCallerStore {
  constructor(storage?: Storage | null, tokens?: TokenStorage | null) {
    super(
      { storageKey: STORAGE_KEY, tokenDefaultTenant: COSEC_DEFAULT_TENANT },
      storage,
      tokens,
    );
  }
}
