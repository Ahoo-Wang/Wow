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

import { useCallback, useEffect, useMemo, useState } from 'react';
import { DatasetClient, type WowClientOptions } from '@ahoo-wang/wow-client';
import {
  listParam,
  systemInstanceId,
  type AnalysisViewConfig,
  type Issue,
  type RecordViewConfig,
} from '../../model/index.js';
import { issue } from '../../filter/index.js';
import { defineDataset } from '../../runtime/define/defineDataset.js';
import { ViewEngine } from '../../runtime/index.js';
import type { DataViewDefinition } from '../../model/index.js';
import {
  DatasetUnlistedError,
  resolveDatasetEntry,
  type CachedDatasetEntry,
} from '../../runtime/datasetCatalogCache.js';
import {
  isDatasetUnavailableFailure,
  isForbiddenFailure,
  sourceFailure,
} from '../../runtime/failure/sourceReason.js';
import { MemoryViewStore } from '../../store/MemoryViewStore.js';

/**
 * Dataset target accepted by `<QuickAnalysis />` and `<QuickTable />`.
 */
export type QuickDatasetTarget =
  | string
  | Pick<
      CachedDatasetEntry,
      'context' | 'dataset' | 'path' | 'title' | 'version'
    >;

/** State returned by `useQuickDataset`. */
export interface QuickDatasetState {
  readonly status: 'loading' | 'ready' | 'error';
  readonly engine: ViewEngine | null;
  readonly instanceId: string | null;
  readonly error: Issue | null;
  readonly missing: readonly string[];
  readonly retry: () => void;
}

interface QuickDatasetResolved {
  readonly token: {
    readonly fetcher: NonNullable<WowClientOptions['fetcher']>;
    readonly runKey: string;
  } | null;
  readonly engine: ViewEngine | null;
  readonly instanceId: string | null;
  readonly error: Issue | null;
  readonly missing: readonly string[];
}

const INITIAL_RESOLVED: QuickDatasetResolved = {
  token: null,
  engine: null,
  instanceId: null,
  error: null,
  missing: [],
};

/**
 * Self-contained dataset bootstrapper for L1 `<QuickAnalysis />` and
 * `<QuickTable />`: resolves authoritative `entry.path` via the fetcher-scoped
 * directory cache, opens the dataset (`describe` + `withDescriptor`), builds
 * a `defineDataset` definition with deterministic overview/detail system views,
 * and hosts it in an ephemeral `ViewEngine` (zero `ViewStore`, zero `instanceId`).
 */
export function useQuickDataset({
  fetcher,
  dataset,
  basePath,
  kind,
  title,
  config,
}: {
  fetcher: NonNullable<WowClientOptions['fetcher']>;
  dataset: QuickDatasetTarget;
  basePath?: string;
  kind: 'analysis' | 'record';
  title?: string;
  config?: AnalysisViewConfig | RecordViewConfig;
}): QuickDatasetState {
  const [attempt, setAttempt] = useState(0);

  // The load is keyed by what the inputs say, not by their identity: a
  // parent that passes an equal `dataset` or `config` written inline on each
  // render keeps its engine, and the reader's sort, page and open record
  // (#9928). The effect reads the inputs back off these keys, so it runs
  // again exactly when they say something else.
  const datasetKey = typeof dataset === 'string' ? dataset : stable(dataset);
  const configKey = config === undefined ? '' : stable(config);
  const runKey = [
    datasetKey,
    basePath ?? '',
    kind,
    title ?? '',
    configKey,
    attempt,
  ].join('\u0000');

  // One identity object per `(fetcher, runKey)` transition: switching A -> B -> A
  // before B finishes produces a fresh token so A's already-disposed engine is
  // never returned as ready.
  const [runToken, setRunToken] = useState(() => ({ fetcher, runKey }));
  if (runToken.fetcher !== fetcher || runToken.runKey !== runKey) {
    setRunToken({ fetcher, runKey });
  }
  const [resolved, setResolved] =
    useState<QuickDatasetResolved>(INITIAL_RESOLVED);
  const target = useMemo(
    (): QuickDatasetTarget =>
      datasetKey.startsWith('{')
        ? (JSON.parse(datasetKey) as QuickDatasetTarget)
        : datasetKey,
    [datasetKey],
  );
  const shape = useMemo(
    () =>
      configKey === ''
        ? undefined
        : (JSON.parse(configKey) as AnalysisViewConfig | RecordViewConfig),
    [configKey],
  );

  useEffect(() => {
    const dataset = target;
    const config = shape;
    const controller = new AbortController();
    let cancelled = false;
    let createdEngine: ViewEngine | null = null;

    const load = async () => {
      let entryMissing: readonly string[] = [];
      try {
        const entry = await resolveDatasetEntry(fetcher, dataset, {
          ...(basePath === undefined ? {} : { basePath }),
          signal: controller.signal,
          force: attempt > 0,
        });
        if (cancelled) return;
        if (!entry) {
          setResolved({
            token: runToken,
            engine: null,
            instanceId: null,
            error: issue('view.definition.not-found', [], {
              id:
                typeof dataset === 'string'
                  ? dataset
                  : `${dataset.context}.${dataset.dataset}`,
            }),
            missing: [],
          });
          return;
        }
        entryMissing = entry.missing ?? [];

        const client = new DatasetClient({
          fetcher,
          ...(basePath === undefined ? {} : { basePath }),
        });
        const opened = await client.open(entry, { signal: controller.signal });
        if (cancelled) return;

        const id = `${entry.context}.${entry.dataset}`;
        const viewTitle = title ?? entry.title ?? entry.dataset;
        const definition: DataViewDefinition = defineDataset(
          opened.descriptor,
          {
            id,
            source: id,
            title: viewTitle,
          },
        );
        const targetViewId = kind === 'analysis' ? 'overview' : 'detail';
        if (config) {
          const others = (definition.views ?? []).filter(
            view => view.id !== targetViewId,
          );
          definition.views = [
            {
              id: targetViewId,
              title: viewTitle,
              config,
            },
            ...others,
          ];
        }
        const chosen =
          definition.views?.find(view => view.id === targetViewId) ??
          definition.views?.find(view => view.config.kind === kind);
        if (!chosen) {
          setResolved({
            token: runToken,
            engine: null,
            instanceId: null,
            error: issue('runtime.kind.not-declared', [], {
              definition: id,
              kind,
            }),
            missing: entryMissing,
          });
          return;
        }

        const engine = new ViewEngine({
          resources: [{ definition, source: opened.client }],
          store: new MemoryViewStore(),
        });
        createdEngine = engine;
        setResolved({
          token: runToken,
          engine,
          instanceId: systemInstanceId(id, chosen.id),
          error: null,
          missing: entryMissing,
        });
      } catch (error: unknown) {
        if (cancelled || controller.signal.aborted) return;
        const failure = await sourceFailure(error);
        if (cancelled) return;
        setResolved({
          token: runToken,
          engine: null,
          instanceId: null,
          error: quickOpenIssue(error, failure),
          missing: entryMissing,
        });
      }
    };

    void load();

    return () => {
      cancelled = true;
      controller.abort();
      createdEngine?.dispose();
    };
  }, [runToken, fetcher, target, basePath, kind, title, shape, attempt]);

  const retry = useCallback(() => {
    setAttempt(current => current + 1);
  }, []);

  if (resolved.token !== runToken) {
    return {
      status: 'loading',
      engine: null,
      instanceId: null,
      error: null,
      missing: [],
      retry,
    };
  }
  if (resolved.error) {
    return {
      status: 'error',
      engine: null,
      instanceId: null,
      error: resolved.error,
      missing: resolved.missing,
      retry,
    };
  }
  return {
    status: 'ready',
    engine: resolved.engine,
    instanceId: resolved.instanceId,
    error: null,
    missing: resolved.missing,
    retry,
  };
}

/** Maps an open-time failure in a quick embed onto its user-facing issue. */
function quickOpenIssue(
  error: unknown,
  failure: Awaited<ReturnType<typeof sourceFailure>>,
): Issue {
  if (error instanceof DatasetUnlistedError)
    return issue('view.definition.unlisted', [], {
      id: error.dataset,
      services: listParam(error.missing),
    });
  if (isForbiddenFailure(failure))
    return issue('runtime.query.forbidden', [], {
      reason: failure.reason,
      ...(failure.code ? { code: failure.code } : {}),
    });
  if (isDatasetUnavailableFailure(failure))
    return issue('runtime.dataset.unavailable', [], {
      reason: failure.reason,
      ...(failure.code ? { code: failure.code } : {}),
    });
  if (failure.unreachable)
    return issue('view.open.failed.unavailable', [], {
      reason: failure.reason,
    });
  return issue('view.open.failed.unavailable.server', [], {
    reason: failure.reason,
  });
}

/**
 * A JSON value written out with its object keys in order, so two equal
 * values give one key whatever order their members were written in.
 */
function stable(value: unknown): string {
  return JSON.stringify(value, (_key, member: unknown) =>
    member !== null && typeof member === 'object' && !Array.isArray(member)
      ? Object.fromEntries(
          Object.entries(member).sort(([a], [b]) => (a < b ? -1 : 1)),
        )
      : member,
  );
}
