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
import type { FilterTree, Issue, ReadFreshness } from '../model/index.js';
import type {
  AnyViewRuntime,
  OpenOptions,
  QueryStatus,
  ViewEngine,
} from '../runtime/index.js';
import { toIssue } from '../runtime/failure/issues.js';

const NO_OP = () => {};

/**
 * What a dashboard opens with, as a host's address has it: the tab on screen
 * and what the filters hold (F), and what an embedding page holds of
 * them (`held`). Read as the view opens.
 * @experimental
 */
export type DashboardOpening = Pick<OpenOptions, 'tab' | 'filters' | 'held'>;

/**
 * How `useOpenView` opens: what narrows the view, and what it opens on.
 * @experimental
 */
export interface OpenViewOptions {
  /**
   * A condition in force from the opening query (`OpenOptions.scopeFilter`),
   * read as the view opens and followed after it.
   */
  scopeFilter?: FilterTree | null;
  /**
   * What the view opens with besides (`OpenOptions`), asked of the caller
   * as each view opens.
   */
  opening?: (
    instanceId: string,
  ) => Omit<OpenOptions, 'scopeFilter'> | undefined;
}

/** @experimental */
export interface OpenViewState {
  runtime: AnyViewRuntime | null;
  /**
   * `idle` while no id is asked for, `loading` until the open answers,
   * then `success` with the runtime or `error` with why it failed.
   */
  status: QueryStatus;
  error: Issue | null;
  /**
   * What the view refused of the `scopeFilter` asked for, on the first open
   * as after it. A host that narrows to a field the definition does not admit
   * asks nothing on an open — or keeps the scope it had later — so the refusal
   * has to reach the screen rather than be dropped here.
   */
  scopeFilterIssues: Issue[];
  /**
   * Freshness reported by the view store when opening this view (`current`,
   * `rebuilding`, `behind`, or `unknown`). Absent when not reported or while
   * no view is open.
   */
  freshness?: ReadFreshness;
  /**
   * Opens the same id again: the way back from a failure that may pass — the
   * store unreachable, or answering with an error of its own
   * (`retryableOpen`). Loading again until the new answer lands.
   */
  retry(): void;
}

/**
 * Whether a failure to open may go away by itself, so trying again is worth
 * offering: the store could not be reached or could not answer
 * (`view.open.failed.unavailable`, `….server`), what failed said nothing the
 * engine knows (`view.open.failed`), or the view's definition is not registered
 * now (`view.definition.not-found`), as a dataset's is not while its service
 * gives no listing. A view that is gone, refused or of another kind answers the
 * same the next time.
 */
export function retryableOpen(issue: Issue | null): boolean {
  if (!issue) return false;
  return (
    issue.code === 'view.open.failed' ||
    issue.code === 'view.open.failed.unavailable' ||
    issue.code === 'view.open.failed.unavailable.server' ||
    issue.code === 'runtime.dataset.unavailable' ||
    issue.code === 'view.definition.unlisted' ||
    issue.code === 'view.definition.not-found'
  );
}

/**
 * What the last completed open produced, and which request it answered.
 * Loading is not in here: it is derived from whether this answer belongs to
 * the request on hand.
 */
interface OpenedView {
  engine: ViewEngine | null;
  instanceId: string | null;
  runtime: AnyViewRuntime | null;
  error: Issue | null;
  /** Store freshness reported when opening this view. */
  freshness?: ReadFreshness;
  /** The opening it answered (`Reopen.attempt`). */
  attempt: number;
}

const NOT_OPENED: OpenedView = {
  engine: null,
  instanceId: null,
  runtime: null,
  error: null,
  attempt: 0,
};

/**
 * Stable identity for "nothing was refused": what a view nobody has opened
 * yet has refused, and what keeps the memo below still.
 */
const NO_ISSUES: Issue[] = [];

/**
 * How many times the id was opened again — a disposal forced it, or the
 * caller asked (`retry`) — and the last runtime a disposal did it for.
 */
interface Reopen {
  after: AnyViewRuntime | null;
  attempt: number;
}

const NO_REOPEN: Reopen = { after: null, attempt: 0 };

/**
 * Opens an instance and owns the runtime it produced: changing the id or
 * unmounting disposes the previous one, and a response that arrives after that
 * is dropped rather than applied to a view nobody is looking at.
 *
 * A runtime disposed under it — the engine lets one go when its instance is
 * deleted — is not handed out either. The id is opened again, and the caller
 * gets a live runtime for what is still there, or the not-found the engine
 * answers with, in place of a dead runtime that ignores every command.
 *
 * Loading is derived rather than stored. As long as the answer on hand belongs
 * to a different request, this one is still in flight, so the effect sets
 * state only when a response arrives.
 *
 * A `scopeFilter` is in force from the opening query: the engine admits it
 * with the config, so a host that scopes a view never lets an unscoped query
 * leave. It is read when the view opens and then followed, so a caller may
 * pass a fresh object every render without reopening anything. One the
 * definition refuses is not in force, and `scopeFilterIssues` says which
 * condition did not take (D17-5): refused as the view opens, the view asks
 * nothing until it is given one it can take; later, the one before it stays.
 *
 * `opening` says which tab a dashboard opens on and what its filters hold
 * (`OpenOptions.tab`, `OpenOptions.filters`), and which definition the
 * caller draws (`OpenOptions.definitionId`), asked of the caller as each
 * view opens — only then does it mean anything.
 * @experimental
 */
export function useOpenView(
  engine: ViewEngine,
  instanceId: string | null,
  { scopeFilter = null, opening }: OpenViewOptions = {},
): OpenViewState {
  const [opened, setOpened] = useState<OpenedView>(NOT_OPENED);
  // Advanced once per runtime disposed under the hook, so the opening effect
  // runs again for an id that did not change. The dead runtime is remembered
  // so the same one advances it only once.
  const [reopen, setReopen] = useState<Reopen>(NO_REOPEN);
  // Read at open time, so a new object identity does not reopen the view.
  // Kept fresh by the effect below rather than during render, and declared
  // before the opening effect so a reopen sees the current condition.
  const latestScope = useRef(scopeFilter);
  useEffect(() => {
    latestScope.current = scopeFilter;
  }, [scopeFilter]);
  const latestOpening = useRef(opening);
  useEffect(() => {
    latestOpening.current = opening;
  }, [opening]);

  useEffect(() => {
    // Only `null` means "nothing to open". Any string, empty included, is an
    // id the engine answers for, with a not-found the caller can show.
    if (instanceId === null) return;

    let runtime: AnyViewRuntime | null = null;
    let cancelled = false;
    const opening = new AbortController();

    const opensOn = latestOpening.current?.(instanceId);
    const signal = opensOn?.signal
      ? AbortSignal.any([opening.signal, opensOn.signal])
      : opening.signal;
    let reportedFreshness: ReadFreshness | undefined;
    void engine
      .open(instanceId, {
        ...opensOn,
        scopeFilter: latestScope.current,
        signal,
        onFreshness: reported => {
          reportedFreshness = reported;
          if (!cancelled) opensOn?.onFreshness?.(reported);
        },
      })
      .then(
        result => {
          if (cancelled) {
            engine.close(result);
            return;
          }
          runtime = result;
          setOpened({
            engine,
            instanceId,
            runtime: result,
            error: null,
            ...(reportedFreshness === undefined
              ? {}
              : { freshness: reportedFreshness }),
            attempt: reopen.attempt,
          });
        },
        (error: unknown) => {
          if (cancelled) return;
          setOpened({
            engine,
            instanceId,
            runtime: null,
            error: toIssue(error, 'view.open.failed'),
            attempt: reopen.attempt,
          });
        },
      );

    return () => {
      cancelled = true;
      opening.abort();
      if (runtime) engine.close(runtime);
    };
  }, [engine, instanceId, reopen.attempt]);

  // Later changes are injected; `setScopeFilter` ignores an identical tree,
  // so this is quiet until the host actually narrows or widens the view.
  const runtime = opened.instanceId === instanceId ? opened.runtime : null;
  useEffect(() => {
    runtime?.setScopeFilter(scopeFilter);
  }, [runtime, scopeFilter]);
  // What the view refused of it. A refusal is the runtime's own state — it
  // keeps the scope that *is* in force running and notifies — so it is read
  // from there rather than caught from the injection above: a scope refused
  // as the view opened went in at construction, where no caller was holding
  // a return value to look at.
  //
  // The server reads the same getter (React requires one there): a view
  // opens in an effect, which no server runs, so `runtime` is null on the
  // server and on the first client frame alike, and both answer `NO_ISSUES`
  // — the markup hydrates as it was sent.
  const refusedScopeFilter = useCallback(
    () => runtime?.refusedScopeFilter ?? NO_ISSUES,
    [runtime],
  );
  const scopeFilterIssues = useSyncExternalStore(
    useCallback(
      (listener: () => void) => runtime?.subscribe(listener) ?? NO_OP,
      [runtime],
    ),
    refusedScopeFilter,
    refusedScopeFilter,
  );

  // A runtime is disposed without a notification — `dispose` drops its
  // listeners — so the subscription alone would never fire. The snapshot is
  // read on every render as well, which is where the disposal is seen.
  // The server reads the same getter, for the reason above: no runtime there
  // or on the first client frame, so nothing is disposed on either side.
  const isDisposed = useCallback(() => runtime?.disposed === true, [runtime]);
  const disposed = useSyncExternalStore(
    useCallback(
      (listener: () => void) => runtime?.subscribe(listener) ?? NO_OP,
      [runtime],
    ),
    isDisposed,
    isDisposed,
  );
  // Adjusted during render, as state derived from a value that changed: React
  // re-renders at once with the new attempt and the effect above reopens.
  if (disposed && runtime !== null && reopen.after !== runtime)
    setReopen({ after: runtime, attempt: reopen.attempt + 1 });

  const retry = useCallback(
    () => setReopen(current => ({ ...current, attempt: current.attempt + 1 })),
    [],
  );

  const answered =
    opened.instanceId === instanceId &&
    opened.attempt === reopen.attempt &&
    (opened.engine === engine || instanceId === null) &&
    !disposed;

  return useMemo(
    () =>
      answered
        ? {
            runtime: opened.runtime,
            status: answeredStatus(instanceId, opened.error),
            error: opened.error,
            scopeFilterIssues,
            ...(opened.freshness === undefined
              ? {}
              : { freshness: opened.freshness }),
            retry,
          }
        : {
            runtime: null,
            status: instanceId === null ? 'idle' : 'loading',
            error: null,
            scopeFilterIssues: NO_ISSUES,
            retry,
          },
    [
      answered,
      opened.runtime,
      opened.error,
      opened.freshness,
      instanceId,
      scopeFilterIssues,
      retry,
    ],
  );
}

/** What an answered open stands at: nothing asked, failed, or open. */
function answeredStatus(
  instanceId: string | null,
  error: Issue | null,
): QueryStatus {
  if (instanceId === null) return 'idle';
  return error ? 'error' : 'success';
}
