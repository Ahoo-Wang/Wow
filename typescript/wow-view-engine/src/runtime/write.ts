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

import {
  isNamedError,
  type Issue,
  type ViewAudience,
  type ViewConfig,
  type ViewInstance,
  type ViewPreferences,
} from '../model/index.js';

/**
 * The body of a write, kept as it was sent. A retry and an overwrite replay
 * this, not the current draft, so the user's intent survives whatever they
 * edited while the request was in flight.
 *
 * The expected `revision` travels with it for the same reason: a retry is the
 * same logical write, so it carries the same expectation, and only an
 * overwrite moves it forward to the revision the conflict reported.
 */
export type WritePayload =
  | { action: 'preferences'; definitionId: string; next: ViewPreferences }
  | {
      action: 'create';
      input: Omit<ViewInstance, 'id' | 'revision'>;
      /** `first-save` binds the source runtime to the new instance; `save-as` leaves it alone. */
      intent: 'first-save' | 'save-as';
      /**
       * A board panel's view saved as a view of its own: the panel (`id`)
       * then shows the new view, if it still shows what was saved — the
       * view it owns (`shows: null`) or the saved view `shows`.
       */
      panel?: { id: string; shows: string | null };
    }
  | {
      action: 'save';
      id: string;
      revision: string;
      config: ViewConfig;
      /** A board saved with this one panel added (放进仪表盘); see `addToDashboard`. */
      addedPanel?: string;
    }
  | { action: 'rename'; id: string; revision: string; title: string }
  // 设为共享／设为个人 (D18 item 10): the audience it goes to, which a retry
  // and an overwrite ask for again whatever the view holds by then.
  | {
      action: 'changeAudience';
      id: string;
      revision: string;
      audience: ViewAudience;
    }
  // The definition travels with a delete because nothing else in the body
  // names it, and the list that loses this row has to be told which one it is
  // — on the first attempt and on every replay of it.
  | { action: 'delete'; id: string; definitionId: string; revision: string };

/**
 * Which write a pending write is: a save, a create, a rename, a change of
 * audience, a delete or the preferences.
 * @experimental
 */
export type WriteAction = WritePayload['action'];

/**
 * An outcome that is not success. A successful write advances the baseline and
 * clears this field instead.
 *
 * `unknown` is the one that matters: the request left, and nothing came back.
 * It is neither a failure nor a success, and the only safe move is to replay
 * the same `requestId` and let the server deduplicate. Its `issue`, when it
 * has one, says what is known of why: the browser's storage would not keep
 * the write (`view.write.storage`), which a retry writes again once there is
 * room.
 */
export type WriteState = { requestId: string; payload: WritePayload } & (
  | { kind: 'conflict'; remote: ViewInstance | ViewPreferences }
  | { kind: 'rejected'; issue: Issue }
  | { kind: 'unknown'; issue?: Issue }
);

/**
 * Addresses a write that no open runtime owns, such as renaming a view from
 * the list. Its outcome lives in `engine.pendingWrites()`.
 */
export interface WriteHandle {
  readonly id: string;
}

/**
 * How every write command rejects. It carries the outcome and its handle, so
 * a caller acts on its own command instead of guessing which entry of
 * `pendingWrites()` belongs to it.
 * @experimental
 */
export class ViewWriteError extends Error {
  readonly handle: WriteHandle;
  readonly state: WriteState;

  constructor(state: WriteState) {
    super(`View write ${state.payload.action} ended as ${state.kind}`);
    this.name = 'ViewWriteError';
    this.state = state;
    this.handle = { id: state.requestId };
  }
}

/**
 * By name, as every guard of the engine's errors (`isViewStoreError`).
 * @experimental
 */
export function isViewWriteError(error: unknown): error is ViewWriteError {
  return (
    isNamedError(error, 'ViewWriteError') &&
    typeof (error as { state?: unknown }).state === 'object'
  );
}

/**
 * A command the engine refused before dispatching it: a missing definition, an
 * empty title, a permission the user does not hold, a config that still has an
 * error. Nothing was sent, so there is no outcome to retry.
 * @experimental
 */
export class ViewCommandError extends Error {
  readonly issue: Issue;

  constructor(issue: Issue) {
    super(`View command refused: ${issue.code}`);
    this.name = 'ViewCommandError';
    this.issue = issue;
  }
}

/**
 * By name, as every guard of the engine's errors (`isViewStoreError`).
 * @experimental
 */
export function isViewCommandError(error: unknown): error is ViewCommandError {
  return (
    isNamedError(error, 'ViewCommandError') &&
    typeof (error as { issue?: unknown }).issue === 'object'
  );
}
