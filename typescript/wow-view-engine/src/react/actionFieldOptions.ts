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
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  useSyncExternalStore,
} from 'react';
import type { FieldOption, RecordKey } from '../model/index.js';
import type { RecordRow } from '../record/index.js';
import type {
  ActionInput,
  ActionPlace,
  RecordAction,
} from '../runtime/actions.js';
import type { ActionFailureContext } from './actionRunner.js';
import {
  isActionInputError,
  isActionRefusedError,
} from '../runtime/actionErrors.js';
import { listenerSet } from '../runtime/listeners.js';
import {
  problemReason,
  problemReasonSync,
} from '../runtime/failure/sourceReason.js';

/**
 * Resolution state of an action form field whose options come from
 * `ActionFormField.optionsFor`.
 *
 * On failure (`status: 'error'`), `reason` carries an explicit user-facing
 * message from a host-written `ActionInputError` or structured RFC 9457
 * service problem; arbitrary JS or network errors leave `reason` as `null` so
 * the dialog displays its localized fallback (`label.action.options.failed`).
 * @experimental
 */
export type PendingFieldOptions =
  | { readonly status: 'loading' }
  | { readonly status: 'ready'; readonly options: readonly FieldOption[] }
  | { readonly status: 'fallback' }
  | { readonly status: 'error'; readonly reason: string | null };

interface DynamicOpening {
  action: RecordAction;
  place: ActionPlace;
  keys: readonly RecordKey[];
  input: ActionInput;
}

interface OptionsSnapshot {
  key: string | null;
  fields: Readonly<Record<string, PendingFieldOptions>>;
}

function createOptionsStore() {
  let current: OptionsSnapshot = { key: null, fields: {} };
  const listeners = listenerSet();
  return {
    get: (): OptionsSnapshot => current,
    update(updater: (prev: OptionsSnapshot) => OptionsSnapshot): void {
      current = updater(current);
      listeners.emit();
    },
    subscribe: listeners.subscribe,
  };
}

function isPromiseLike<T>(value: unknown): value is PromiseLike<T> {
  return (
    (typeof value === 'object' || typeof value === 'function') &&
    value !== null &&
    typeof (value as { then?: unknown }).then === 'function'
  );
}

function isAbortError(error: unknown): boolean {
  return (
    typeof error === 'object' &&
    error !== null &&
    (error as { name?: unknown }).name === 'AbortError'
  );
}

/**
 * Returns an explicitly user-facing error reason for a synchronous `optionsFor`
 * throw: host-written `ActionInputError` / `ActionRefusedError` or a structured
 * service `.problem` object. Arbitrary JS/network errors (`TypeError`, raw
 * `Error`, thrown strings) return `null` so the dialog shows its localized
 * fallback (`label.action.options.failed`) instead of leaking raw messages
 * (#9930).
 */
function safeSyncErrorReason(error: unknown): string | null {
  if (isActionInputError(error) || isActionRefusedError(error)) {
    const trimmed = error.reason.trim();
    return trimmed !== '' ? trimmed : null;
  }
  return problemReasonSync(error);
}

/**
 * Returns an explicitly user-facing error reason for an asynchronous
 * `optionsFor` rejection: host-written `ActionInputError` / `ActionRefusedError`
 * or a structured service problem from `.problem` / `.exchange`. Arbitrary JS
 * or network errors (`Failed to fetch`, `Cannot read properties of undefined`,
 * etc.) return `null` so the UI never leaks raw `error.message` (#9930).
 */
async function safeAsyncErrorReason(error: unknown): Promise<string | null> {
  const direct = safeSyncErrorReason(error);
  if (direct !== null) return direct;
  return problemReason(error);
}

function dynamicFieldsOf(action: RecordAction | undefined): string[] {
  if (!action?.form) return [];
  return Object.entries(action.form)
    .filter(([, field]) => field.optionsFor !== undefined)
    .map(([name]) => name);
}

/**
 * Resolves `ActionFormField.optionsFor` (synchronously or asynchronously) for
 * the pending action dialog's target rows.
 *
 * - Runs once per dialog opening (`action.id` + `place` + `keys`) and per
 *   explicit field retry — never on unrelated keystrokes inside the form.
 * - Aborts in-flight resolvers when the dialog closes, the target rows change
 *   (e.g. `onlyAble`), or the reader retries.
 * - Writes results into a small external store read via `useSyncExternalStore`
 *   (the same pattern `handOver.ts` uses) so synchronous resolvers settle
 *   without triggering cascading effect setState warnings.
 * - Notifies `onResolved` so stale selected values not present in the newly
 *   resolved option list are cleared.
 */
export function useActionFieldOptions(
  opening: DynamicOpening | null,
  rows: readonly RecordRow[],
  now: Date,
  onResolved: (name: string, options: readonly FieldOption[]) => void,
  onError?: (error: unknown, context: ActionFailureContext) => void,
): {
  fieldOptions: Readonly<Record<string, PendingFieldOptions>> | undefined;
  retryOptions: (name: string) => void;
} {
  const dynamicNames = useMemo(
    () => dynamicFieldsOf(opening?.action),
    [opening?.action],
  );
  const hasDynamic = opening !== null && dynamicNames.length > 0;
  const openingKey = hasDynamic
    ? `${opening.action.id}\u0000${opening.place}\u0000${opening.keys.join('\u0000')}`
    : null;

  const [store] = useState(createOptionsStore);
  const snapshot = useSyncExternalStore(store.subscribe, store.get, store.get);

  const [retries, setRetries] = useState<{
    key: string | null;
    counts: Record<string, number>;
  }>({ key: null, counts: {} });

  // Track latest snapshot values needed when a resolver runs, without causing
  // keystrokes in form inputs to re-trigger async resolvers.
  const latest = useRef({ opening, rows, now, onResolved, onError });
  useEffect(() => {
    latest.current = { opening, rows, now, onResolved, onError };
  });

  // Active controllers per field for the current opening, plus the last retry
  // nonce executed for each field so retrying one field does not reset others.
  const activeControllers = useRef(new Map<string, AbortController>());
  const executed = useRef<{
    key: string | null;
    counts: Record<string, number>;
  }>({ key: null, counts: {} });

  const retryKey =
    openingKey === null
      ? ''
      : dynamicNames
          .map(
            name =>
              `${name}:${retries.key === openingKey ? (retries.counts[name] ?? 0) : 0}`,
          )
          .join(',');

  useEffect(() => {
    if (openingKey === null) {
      for (const controller of activeControllers.current.values())
        controller.abort();
      activeControllers.current.clear();
      executed.current = { key: null, counts: {} };
      return;
    }

    const { opening: current, rows: targetRows, now: askedAt } = latest.current;
    if (!current?.action.form) return;

    const isNewOpening = executed.current.key !== openingKey;
    if (isNewOpening) {
      for (const controller of activeControllers.current.values())
        controller.abort();
      activeControllers.current.clear();
      executed.current = { key: openingKey, counts: {} };
    }

    const immediate: Record<string, PendingFieldOptions> = {};
    const resolvedLists: [string, readonly FieldOption[]][] = [];

    for (const [name, field] of Object.entries(current.action.form)) {
      const resolver = field.optionsFor;
      if (!resolver) continue;
      const wantedCount =
        retries.key === openingKey ? (retries.counts[name] ?? 0) : 0;
      if (!isNewOpening && executed.current.counts[name] === wantedCount)
        continue;

      executed.current.counts[name] = wantedCount;
      activeControllers.current.get(name)?.abort();
      const controller = new AbortController();
      activeControllers.current.set(name, controller);

      const finish = (entry: PendingFieldOptions) => {
        if (controller.signal.aborted) return;
        store.update(prev => ({
          key: openingKey,
          fields: {
            ...(prev.key === openingKey ? prev.fields : {}),
            [name]: entry,
          },
        }));
      };

      const report = (error: unknown) => {
        if (
          controller.signal.aborted ||
          isAbortError(error) ||
          isActionInputError(error) ||
          isActionRefusedError(error)
        )
          return;
        try {
          latest.current.onError?.(error, {
            key: current.keys[0] ?? '',
            operation: `${current.action.id}.optionsFor.${name}`,
          });
        } catch {
          // A failing host error reporter must not break the dialog.
        }
      };

      try {
        const result = resolver(targetRows, {
          now: askedAt,
          input: current.input,
          signal: controller.signal,
        });
        if (isPromiseLike(result)) {
          immediate[name] = { status: 'loading' };
          const onFailure = (error: unknown) => {
            if (controller.signal.aborted) return;
            report(error);
            void safeAsyncErrorReason(error).then(reason => {
              if (controller.signal.aborted) return;
              finish({
                status: 'error',
                reason,
              });
            });
          };
          void Promise.resolve(result).then(options => {
            if (controller.signal.aborted) return;
            if (options === undefined) {
              finish({ status: 'fallback' });
              return;
            }
            let list: FieldOption[];
            try {
              list = [...options];
            } catch (error: unknown) {
              onFailure(error);
              return;
            }
            latest.current.onResolved(name, list);
            finish({ status: 'ready', options: list });
          }, onFailure);
        } else if (result === undefined) {
          immediate[name] = { status: 'fallback' };
        } else {
          const list = [...result];
          immediate[name] = { status: 'ready', options: list };
          resolvedLists.push([name, list]);
        }
      } catch (error: unknown) {
        report(error);
        immediate[name] = {
          status: 'error',
          reason: safeSyncErrorReason(error),
        };
      }
    }

    if (Object.keys(immediate).length > 0) {
      store.update(prev => ({
        key: openingKey,
        fields: {
          ...(prev.key === openingKey ? prev.fields : {}),
          ...immediate,
        },
      }));
    }
    for (const [name, list] of resolvedLists)
      latest.current.onResolved(name, list);
  }, [openingKey, retryKey, retries, store]);

  // Abort everything on unmount or keep-alive hide, and forget what ran so
  // re-showing runs the resolvers again.
  useEffect(
    () => () => {
      for (const controller of activeControllers.current.values())
        controller.abort();
      activeControllers.current.clear();
      executed.current = { key: null, counts: {} };
    },
    [],
  );

  const retryOptions = useCallback(
    (name: string) => {
      if (openingKey === null) return;
      setRetries(prev => {
        const base = prev.key === openingKey ? prev.counts : {};
        return {
          key: openingKey,
          counts: { ...base, [name]: (base[name] ?? 0) + 1 },
        };
      });
    },
    [openingKey],
  );

  const fieldOptions = useMemo<
    Readonly<Record<string, PendingFieldOptions>> | undefined
  >(() => {
    if (!hasDynamic || openingKey === null) return undefined;
    const out: Record<string, PendingFieldOptions> = {};
    const settled = snapshot.key === openingKey ? snapshot.fields : {};
    for (const name of dynamicNames)
      out[name] = settled[name] ?? { status: 'loading' };
    return out;
  }, [hasDynamic, openingKey, dynamicNames, snapshot]);

  return { fieldOptions, retryOptions };
}
