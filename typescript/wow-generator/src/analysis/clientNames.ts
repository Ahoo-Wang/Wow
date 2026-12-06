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

import { GeneratorError } from '../api/errors';
import { camelCase, isIdentifier } from '../naming/naming';
import type { Operation } from '@ahoo-wang/fetcher-openapi';

/** Operation extension naming the method an operation generates. */
export const OPERATION_METHOD_NAME_KEY = 'x-fetcher-method';

/**
 * The names no method of a generated API client takes, whichever source
 * names it: the members every client holds, and those the language calls on
 * the client without its caller naming them, whether the language or the
 * decorators call them.
 *
 * - `constructor` and `apiMetadata`: the constructor `addApiMetadataCtor`
 *   writes, and the property it declares, which the decorators read on every
 *   call;
 * - `beforeExecute`, `afterExecute`: hooks the decorators call on the client
 *   before and after every request, so a method of that name would run on
 *   every call of every other one;
 * - `requestExecutors`: where `@ahoo-wang/fetcher-decorator` 5.x, the floor
 *   of the peer range, keeps each method's executor: every call reads it on
 *   the client and caches a `Map` there, so a method of that name would make
 *   every other one throw. 6.x and 8.x read it nowhere;
 * - `then`: `await client` would call the API, and never settle;
 * - `toString`, `valueOf`, `toJSON`, `toLocaleString`: converting the client
 *   to a string or to JSON would call the API (`String(client)`,
 *   `JSON.stringify(client)`).
 *
 * A name is the user's to choose (`apiClients[tag].methodNames`), so one of
 * these is refused rather than suffixed: the API client's counterpart of the
 * Manifest clients' reserved members.
 */
export const API_CLIENT_MEMBERS: readonly string[] = [
  'constructor',
  'apiMetadata',
  'beforeExecute',
  'afterExecute',
  'requestExecutors',
  'then',
  'toString',
  'valueOf',
  'toJSON',
  'toLocaleString',
];

/**
 * Names the method an operation generates.
 *
 * The name depends on the operation alone, so adding an operation never
 * renames an existing method:
 *
 * 1. a name configured for the operationId (`apiClients[tag].methodNames`);
 * 2. else the operation's `x-fetcher-method` extension;
 * 3. else the last dot-separated segment of the operationId, camel-cased:
 *    `getUserById` → `getUserById`, `delete_user_by_id` → `deleteUserById`,
 *    `getUser_1` → `getUser1`, `users.list` → `list`,
 *    `example.cart.add_cart_item` → `addCartItem`; a name starting with a
 *    digit is prefixed with `_`.
 *
 * Two operations of one client that arrive at the same name, or one that
 * arrives at a name of {@link API_CLIENT_MEMBERS}, are an error the caller
 * reports; the first source resolves it.
 *
 * @param operation - The OpenAPI operation
 * @param configured - The name configured for its operationId, if any
 * @returns The method name, or undefined for an operation without an operationId
 * @throws GeneratorError when a configured or extension name is not a valid method name
 */
export function resolveMethodName(
  operation: Operation,
  configured?: string,
): string | undefined {
  const explicit = configured ?? operation[OPERATION_METHOD_NAME_KEY];
  if (explicit !== undefined) {
    if (typeof explicit !== 'string' || !isMethodName(explicit)) {
      throw new GeneratorError(
        'specification',
        `${OPERATION_METHOD_NAME_KEY} of ${operation.operationId ?? 'an operation'} is ${JSON.stringify(explicit)}, which is not a valid method name.`,
      );
    }
    return explicit;
  }
  if (!operation.operationId) {
    return undefined;
  }
  const lastSegment = operation.operationId.split('.').pop()!;
  const name = camelCase(lastSegment) || '_';
  return /^\p{N}/u.test(name) ? `_${name}` : name;
}

/**
 * Tells whether a name can name a method. Unlike a variable, a method may be
 * named by a reserved word: `delete()` is fine. The names of
 * {@link API_CLIENT_MEMBERS} are valid here and refused by the caller.
 */
function isMethodName(name: string): boolean {
  return isIdentifier(name) || /^[a-z]+$/.test(name);
}
