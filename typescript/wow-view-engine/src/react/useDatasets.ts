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
import type { Issue } from '../model/index.js';
import type {
  DatasetDuplicate,
  DatasetMissing,
  DatasetResource,
  DatasetResources,
} from '../runtime/datasetResources.js';
import { sourceIssue } from '../runtime/failure/issues.js';
import type { QueryStatus } from '../runtime/index.js';

/** The datasets a `DatasetResources` serves, as `useDatasets` reads them. */
export interface DatasetsState {
  /**
   * The datasets served, in the directories' order, as read last under the
   * `key` in force; none until that key's first read lands.
   */
  datasets: readonly DatasetResource[];
  /** The datasets the last read left out because an earlier catalog serves their id. */
  duplicates: readonly DatasetDuplicate[];
  /**
   * The upstreams the last read's listings miss (`DatasetRefresh.missing`):
   * datasets of theirs may exist, so a screen says so beside `datasets`.
   */
  missing: readonly DatasetMissing[];
  /**
   * `idle` while paused before any read, `loading` while a read is under
   * way — the first, one `key` or `refresh` asked for, or the one a cleared
   * `paused` starts — then how the last one ended.
   */
  status: QueryStatus;
  /**
   * Why the last read failed (`dataset.read.failed`: no catalog could be
   * listed, in its own words); what was read before under the same key stays.
   */
  error: Issue | null;
  /** Reads the directories again. */
  refresh(): void;
}

/** When `useDatasets` reads the directories. */
export interface UseDatasetsOptions {
  /**
   * What the datasets served depend on, such as the caller in force, since
   * another caller sees other datasets: a change of it reads them again,
   * and what another key read is shown no longer.
   * Left out, they are read once, as the hook mounts.
   */
  key?: string;
  /**
   * Reads nothing while set — no caller yet, say — and keeps what was read
   * last under the same `key`; clearing it reads at once.
   */
  paused?: boolean;
}

/** A read of the directories that landed, and the key it was read under. */
interface DatasetsRead {
  key: string | null;
  for: string | null;
  datasets: readonly DatasetResource[];
  duplicates: readonly DatasetDuplicate[];
  missing: readonly DatasetMissing[];
  error: Issue | null;
}

const UNREAD: DatasetsRead = {
  key: null,
  for: null,
  datasets: [],
  duplicates: [],
  missing: [],
  error: null,
};

/**
 * Keeps a host in step with the datasets `resources` serves: it reads
 * them when it mounts, whenever `reading.key` changes and on `refresh`,
 * and not at all while `reading.paused` is set. A read that lands after
 * another was asked for is dropped.
 */
export function useDatasets(
  resources: Pick<DatasetResources, 'refresh'>,
  { key = '', paused = false }: UseDatasetsOptions = {},
): DatasetsState {
  const [round, setRound] = useState(0);
  // Each time `paused` clears, the read it starts is a new one, though the
  // key may be the one read before the pause: counted, so its answer is
  // told from the old one and the read shows as under way.
  const [resumed, setResumed] = useState({ paused, count: 0 });
  if (resumed.paused !== paused)
    setResumed({ paused, count: resumed.count + (paused ? 0 : 1) });
  const asked = paused ? null : `${key}#${round}#${resumed.count}`;
  const [landed, setLanded] = useState<DatasetsRead>(UNREAD);
  // What another key read is another caller's: shown under this one neither
  // while its own read is under way, nor when it fails, nor while paused.
  const read = landed.key === key ? landed : UNREAD;
  useEffect(() => {
    if (asked === null) return;
    let live = true;
    const reading = new AbortController();
    resources.refresh({ signal: reading.signal }).then(
      ({ datasets, duplicates, missing }) => {
        if (live)
          setLanded({
            key,
            for: asked,
            datasets,
            duplicates,
            missing,
            error: null,
          });
      },
      async (caught: unknown) => {
        const error = await sourceIssue(caught, 'dataset.read.failed');
        if (live)
          setLanded(current => ({
            ...(current.key === key ? current : UNREAD),
            key,
            for: asked,
            error,
          }));
      },
    );
    return () => {
      live = false;
      reading.abort();
    };
  }, [resources, key, asked]);
  const refresh = useCallback(() => setRound(value => value + 1), []);
  return useMemo(
    () => ({
      datasets: read.datasets,
      duplicates: read.duplicates,
      missing: read.missing,
      status: datasetsStatus(asked, read),
      error: read.error,
      refresh,
    }),
    [read, asked, refresh],
  );
}

/** Where the reads stand: asked and not answered, answered, or never asked. */
function datasetsStatus(
  asked: string | null,
  read: { for: string | null; error: Issue | null },
): QueryStatus {
  if (asked !== null && read.for !== asked) return 'loading';
  if (read.for === null) return 'idle';
  return read.error ? 'error' : 'success';
}
