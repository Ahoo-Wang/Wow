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
 * query cursor of the shared and personal views, or the id of the last system
 * view listed (the service answers system views whole; #10789).
 */
export type ListAt =
  | { audience: 'system'; after: string | null }
  | { audience: 'shared' | 'personal'; cursor: string | null };

/** Stable key identifying a list position within its audience. */
export function cursorKey(at: ListAt): string {
  return at.audience === 'system'
    ? `system:${at.after ?? ''}`
    : `${at.audience}:${at.cursor ?? ''}`;
}

/** Encodes UTF-8 text as base64url without `btoa`'s Latin-1 limit (#10789). */
function encodeBase64Url(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary)
    .replace(/\+/g, '-')
    .replace(/\//g, '_')
    .replace(/=+$/, '');
}

/** Decodes base64url UTF-8 text, throwing on malformed base64 or invalid UTF-8. */
function decodeBase64Url(encoded: string): string {
  const binary = atob(encoded.replace(/-/g, '+').replace(/_/g, '/'));
  const bytes = Uint8Array.from(binary, ch => ch.charCodeAt(0));
  return new TextDecoder('utf-8', { fatal: true }).decode(bytes);
}

/** A list page's cursor: {@link ListAt} as base64url JSON, opaque to the engine. */
export function listCursor(at: ListAt): string {
  return encodeBase64Url(JSON.stringify(at));
}

/** The page a cursor names; the first page without one. */
export function readListCursor(cursor: string | null | undefined): ListAt {
  if (!cursor) return { audience: 'system', after: null };
  try {
    const parsed: unknown = JSON.parse(decodeBase64Url(cursor));
    if (typeof parsed === 'object' && parsed !== null) {
      const at = parsed as Record<string, unknown>;
      if (
        (at.audience === 'shared' || at.audience === 'personal') &&
        (at.cursor === null || typeof at.cursor === 'string')
      ) {
        return { audience: at.audience, cursor: at.cursor };
      }
      if (
        at.audience === 'system' &&
        (at.after === null || (typeof at.after === 'string' && at.after !== ''))
      ) {
        return { audience: 'system', after: at.after };
      }
    }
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
