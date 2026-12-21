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

import type { ToolJsonObject } from '../core/contract.js';
import type { DataViewConfig } from '@ahoo-wang/wow-view-engine';
import type { ViewRuntime, ViewRuntimeState } from '@ahoo-wang/wow-view-engine';
import type {
  SurfaceKind,
  SurfaceRegistrationEntry,
  ViewToolRegistry,
} from './types.js';
import { toolError } from './text.js';
import { safeViewTitle } from './withheldTitles.js';

/** Options controlling {@link waitForRuntimeQuery}. */
export interface WaitForQueryOptions {
  readonly signal: AbortSignal;
  /** True for quiet requests (`loadLane`, summary-only) where status stays `'success'`. */
  readonly quiet?: boolean;
  /** Maximum time in ms to wait before returning the latest snapshot. */
  readonly timeoutMs?: number;
}

/** Outcome returned by {@link waitForRuntimeQueryOutcome}. */
export interface WaitForQueryOutcome<
  C extends DataViewConfig = DataViewConfig,
> {
  readonly state: ViewRuntimeState<C>;
  readonly status: 'settled' | 'aborted' | 'timed_out';
}

/**
 * Triggers a synchronous `void` runtime method (`apply`, `page`, `refresh`, or
 * `loadLane`) and waits via `runtime.subscribe` until the resulting query
 * settles, times out, or `signal` aborts, distinguishing each exit reason.
 */
export function waitForRuntimeQueryOutcome<
  C extends DataViewConfig = DataViewConfig,
>(
  runtime: Pick<ViewRuntime<C>, 'getSnapshot' | 'subscribe'>,
  trigger: () => void,
  options: WaitForQueryOptions,
): Promise<WaitForQueryOutcome<C>> {
  const { signal, quiet = false, timeoutMs = 15_000 } = options;
  const before = runtime.getSnapshot();
  const prevRequestId = before.query.requestId;
  const prevResult = before.result;

  if (signal.aborted) {
    return Promise.resolve({ state: before, status: 'aborted' });
  }

  return new Promise<WaitForQueryOutcome<C>>(resolve => {
    let settled = false;
    let sawLoading = false;
    let unsubscribe = () => {};
    let timer: ReturnType<typeof setTimeout> | null = null;

    const finish = (
      state: ViewRuntimeState<C>,
      status: WaitForQueryOutcome<C>['status'],
    ) => {
      if (settled) return;
      settled = true;
      unsubscribe();
      signal.removeEventListener('abort', onAbort);
      if (timer !== null) clearTimeout(timer);
      resolve({ state, status });
    };

    const onAbort = () => finish(runtime.getSnapshot(), 'aborted');

    const check = () => {
      const snap = runtime.getSnapshot();
      const status = snap.query.status;
      if (status === 'loading') sawLoading = true;
      if (quiet) {
        if (
          (status === 'error' &&
            (sawLoading || snap.query.requestId !== prevRequestId)) ||
          snap.result !== prevResult
        ) {
          finish(snap, 'settled');
        }
        return;
      }
      if (
        status === 'error' &&
        (sawLoading || snap.query.requestId !== prevRequestId)
      ) {
        finish(snap, 'settled');
        return;
      }
      if (
        status === 'success' &&
        (sawLoading ||
          snap.query.requestId !== prevRequestId ||
          snap.result !== prevResult)
      ) {
        finish(snap, 'settled');
      }
    };

    signal.addEventListener('abort', onAbort, { once: true });
    unsubscribe = runtime.subscribe(check);
    timer = setTimeout(
      () => finish(runtime.getSnapshot(), 'timed_out'),
      timeoutMs,
    );

    trigger();

    // If the trigger was a synchronous no-op (e.g. disposed, invalid draft, or
    // lane has no more pages), check on a microtask so we do not hang.
    const immediatelyAfter = runtime.getSnapshot();
    if (immediatelyAfter.query.status === 'loading') {
      sawLoading = true;
    } else if (
      immediatelyAfter !== before &&
      ((!quiet && immediatelyAfter.query.requestId !== prevRequestId) ||
        immediatelyAfter.result !== prevResult ||
        (immediatelyAfter.query.status === 'error' &&
          (sawLoading || immediatelyAfter.query.requestId !== prevRequestId)))
    ) {
      finish(immediatelyAfter, 'settled');
    } else if (!quiet) {
      // No query started (e.g. admission error or presentation-only change).
      queueMicrotask(() => {
        const snap = runtime.getSnapshot();
        if (
          !settled &&
          !sawLoading &&
          snap.query.status !== 'loading' &&
          snap.query.requestId === prevRequestId
        ) {
          finish(snap, 'settled');
        }
      });
    } else if (quiet) {
      queueMicrotask(() => {
        const snap = runtime.getSnapshot();
        if (
          !settled &&
          snap.query.requestId === prevRequestId &&
          snap.result === prevResult
        ) {
          finish(snap, 'settled');
        }
      });
    }
  });
}

/**
 * Triggers a synchronous `void` runtime method (`apply`, `page`, `refresh`, or
 * `loadLane`) and waits via `runtime.subscribe` until the resulting query
 * settles or `signal` aborts.
 */
export function waitForRuntimeQuery<C extends DataViewConfig = DataViewConfig>(
  runtime: Pick<ViewRuntime<C>, 'getSnapshot' | 'subscribe'>,
  trigger: () => void,
  options: WaitForQueryOptions,
): Promise<ViewRuntimeState<C>> {
  if (options.signal.aborted) {
    return Promise.resolve(runtime.getSnapshot());
  }
  return waitForRuntimeQueryOutcome(runtime, trigger, options).then(
    outcome => outcome.state,
  );
}

/** Converts an aborted or timed-out query wait into a structured tool error. */
export function waitFailureError(
  outcome: Pick<WaitForQueryOutcome, 'status'>,
  action: string,
): ToolJsonObject | null {
  if (outcome.status === 'aborted') {
    return toolError('aborted', `${action} was aborted before settling.`, {
      hint: 'The operation was cancelled; retry when ready.',
    });
  }
  if (outcome.status === 'timed_out') {
    return toolError('timeout', `${action} timed out before settling.`, {
      hint: 'The query did not settle in time; inspect the view or simplify filters before retrying.',
    });
  }
  return null;
}

function describeSurfaceTarget(item: SurfaceRegistrationEntry) {
  const title =
    item.binding.title ??
    (item.binding.runtime.getSnapshot().saved === null
      ? item.binding.runtime.definition.title
      : item.binding.kind === 'dashboard'
        ? item.binding.runtime.getSnapshot().title
        : safeViewTitle(item.binding.runtime, item.binding.engine));
  return {
    targetId: item.targetId,
    kind: item.binding.kind,
    title,
    definitionId: item.binding.runtime.definition.id,
    surfaceRole: item.binding.surfaceRole,
  };
}

/** Resolves a registered surface or returns a structured self-correcting error payload. */
export function resolveSurfaceOrError(
  registry: ViewToolRegistry,
  targetId: string | undefined,
  expectedKinds?: readonly SurfaceKind[],
):
  | { readonly ok: true; readonly entry: SurfaceRegistrationEntry }
  | { readonly ok: false; readonly error: ToolJsonObject } {
  const result = registry.resolveSurface(targetId, expectedKinds);
  if (result.status === 'ok') return { ok: true, entry: result.entry };
  if (result.status === 'empty') {
    return {
      ok: false,
      error: toolError(
        'not_found',
        'No active view surface is currently registered.',
        {
          hint: 'Mount/navigate to a view page first, or use catalog_discover / view_explore(action: "open_ad_hoc", adHoc: { kind, config, showInWorkbench: false }) to work headlessly.',
        },
      ),
    };
  }
  if (result.status === 'not_found') {
    const ids = result.available.map(item => item.targetId);
    return {
      ok: false,
      error: toolError(
        'not_found',
        `View surface "${result.requestedId}" was not found.`,
        {
          availableTargetIds: ids,
          available: result.available.map(describeSurfaceTarget),
          hint:
            ids.length > 0
              ? `Omit targetId to inspect the currently active surface, or choose one of availableTargetIds (${ids.slice(0, 10).join(', ')}).`
              : 'No view surfaces are currently registered; call catalog_discover or view_explore(action: "open_ad_hoc") instead.',
        },
      ),
    };
  }
  if (result.status === 'kind_mismatch') {
    const expected = result.expectedKinds.join(' or ');
    return {
      ok: false,
      error: toolError(
        'kind_mismatch',
        `Surface "${result.entry.targetId}" has kind "${result.actualKind}", expected ${expected}.`,
        {
          targetId: result.entry.targetId,
          actualKind: result.actualKind,
          expectedKinds: result.expectedKinds,
          hint:
            result.actualKind === 'dashboard'
              ? `Target a ${expected} surface via targetId, or use dashboard_control / view_inspect(panelId) for dashboard surfaces.`
              : `Pass targetId of a ${expected} surface (call view_inspect to list active targets) or switch to a tool supporting "${result.actualKind}" surfaces.`,
        },
      ),
    };
  }
  const candidateIds = result.candidates.map(item => item.targetId);
  return {
    ok: false,
    error: toolError(
      'ambiguous',
      'Multiple view surfaces share top priority without explicit focus; specify targetId.',
      {
        availableTargetIds: candidateIds,
        candidates: result.candidates.map(describeSurfaceTarget),
        hint: `Specify targetId explicitly using one of availableTargetIds: ${candidateIds.slice(0, 10).join(', ')}.`,
      },
    ),
  };
}
