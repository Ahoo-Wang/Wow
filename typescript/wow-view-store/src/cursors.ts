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

import { ViewStoreError } from '@ahoo-wang/wow-view-engine';

/**
 * Where a list page starts: the audience being read, and its own cursor: a
 * query cursor of the shared and personal views, the offset into the system
 * views, which the service answers whole.
 */
export interface ListAt {
  audience: 'system' | 'shared' | 'personal';
  cursor: string | null;
}

/** A list page's cursor: {@link ListAt} as base64url JSON, opaque to the engine. */
export function listCursor(at: ListAt): string {
  return btoa(JSON.stringify(at))
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
}

/** The page a cursor names; the first page without one. */
export function readListCursor(cursor: string | null | undefined): ListAt {
  if (!cursor) return { audience: 'system', cursor: null };
  try {
    const at = JSON.parse(
      atob(cursor.replace(/-/g, '+').replace(/_/g, '/')),
    ) as ListAt;
    if (
      ['shared', 'personal'].includes(at.audience) ||
      (at.audience === 'system' &&
        (at.cursor === null || /^[1-9]\d{0,14}$/.test(String(at.cursor))))
    )
      return at;
  } catch {
    // Read as the malformed cursor below.
  }
  throw new ViewStoreError('INVALID', `Not a view list cursor: ${cursor}`);
}

/** Throws UNAVAILABLE if a cursor loop repeats a cursor instead of advancing (#9889). */
export function advanceCursor(
  seen: Set<string>,
  key: string,
  message: string,
): void {
  if (seen.has(key)) throw new ViewStoreError('UNAVAILABLE', message);
  seen.add(key);
}
