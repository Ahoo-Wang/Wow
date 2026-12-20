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

import type { WritePayload, WriteState } from '@ahoo-wang/wow-view-engine';

/**
 * A pending write as a `resolve_conflict` confirmation shows it: what a
 * retry or an overwrite sends again (the write's own payload, not the
 * draft), and what the store holds now when the write met a conflict.
 */
export interface ShownWrite {
  /** The write's handle id: the one the confirmed call settles. */
  readonly id: string;
  readonly kind: WriteState['kind'];
  readonly action: WritePayload['action'];
  /** The saved view the write is to, when it is to one. */
  readonly viewId: string | null;
  readonly title?: string;
  readonly audience?: string;
  readonly scope?: string;
  readonly definitionId?: string;
  readonly defaultInstanceId?: string | null;
  /** The stored view the conflict reported, as title and revision. */
  readonly stored: { readonly title: string; readonly revision: string } | null;
}

/** What `state`, the pending write `id`, is and sends. */
export function shownWrite(id: string, state: WriteState): ShownWrite {
  const payload = state.payload;
  const remote = state.kind === 'conflict' ? state.remote : null;
  const stored =
    remote !== null && 'title' in remote
      ? { title: remote.title, revision: remote.revision }
      : null;
  const base = { id, kind: state.kind, action: payload.action, stored };
  switch (payload.action) {
    case 'create':
      return {
        ...base,
        viewId: null,
        title: payload.input.title,
        scope: payload.input.scope,
        definitionId: payload.input.definitionId,
      };
    case 'rename':
      return { ...base, viewId: payload.id, title: payload.title };
    case 'changeAudience':
      return { ...base, viewId: payload.id, audience: payload.audience };
    case 'preferences':
      return {
        ...base,
        viewId: null,
        definitionId: payload.definitionId,
        defaultInstanceId: payload.next.defaultInstanceId,
      };
    case 'delete':
    case 'save':
      return { ...base, viewId: payload.id };
  }
}

/** The pending write in the user's words: what it does and what it met. */
export function describeWrite(
  write: ShownWrite,
  say: (text: string) => string,
): string {
  const quoted = (text: string) => `"${say(text)}"`;
  const does =
    write.action === 'create'
      ? `create ${quoted(write.title ?? '')} (${write.scope}) in ${write.definitionId}`
      : write.action === 'rename'
        ? `rename to ${quoted(write.title ?? '')}`
        : write.action === 'changeAudience'
          ? `change the audience to ${write.audience}`
          : write.action === 'preferences'
            ? `set the default view of ${write.definitionId} to ${write.defaultInstanceId ?? 'none'}`
            : write.action === 'delete'
              ? 'delete'
              : 'save the view as it was saved';
  return `${does} (${write.kind})`;
}

/** What the store holds now, as the conflict reported it. */
export function describeStored(
  write: ShownWrite,
  say: (text: string) => string,
): string | undefined {
  return write.stored === null
    ? undefined
    : `"${say(write.stored.title)}" (revision ${write.stored.revision})`;
}
