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

import type { CursorQuery, PagedQuery } from '@ahoo-wang/wow-client/dsl';
import {
  FIRST_PAGE,
  compileRecord,
  lastPageInWindow,
  pageWindow,
  projectRecord,
} from '../record/index.js';
import { readPath } from '../record/path.js';
import type { FilterCompileContext } from '../filter/index.js';
import {
  DEFAULT_RUNTIME_LIMITS,
  isNamedError,
  type RecordCapability,
  type RecordData,
  type RecordPageTarget,
  type RecordViewConfig,
  type RuntimeLimits,
} from '../model/index.js';
import type { KernelContext } from './execute.js';
import { FreshnessCollector } from './freshness.js';
import { idsOf } from './labelIds.js';
import type { ReferenceLabels } from './referenceLabels.js';
import type { ReadFreshness } from './source.js';

/**
 * How `RecordViewRuntime.exportRows` runs: its signal, its progress callback
 * and its row cap.
 */
export interface ExportRowsOptions {
  /** Stops the run; the promise then rejects with an `ExportCancelledError`. */
  signal?: AbortSignal;
  /**
   * How far it has got: rows in hand, and how many there are in all when the
   * source says. A cursor source never says, which is why the total is
   * optional rather than a number nobody can compute.
   */
  onProgress?(fetched: number, total?: number): void;
  /** The ceiling; `limits.maxExportRows` when left out. */
  max?: number;
}

/**
 * What `RecordViewRuntime.exportRows` answers: the rows read, and the total
 * when the source says it.
 */
export interface ExportedRows {
  rows: RecordData[];
  /** What the source said there are in all, when it says at all. */
  total?: number;
  /**
   * True when the ceiling stopped it while the source still had rows. A
   * source that counts its rows exactly says whether it had: an export that
   * read every one of them is not capped, even when their count is the
   * ceiling. One that does not (a cursor source whose last page is full, a
   * total that is a lower bound) cannot rule out a row past the ceiling
   * without asking for it, and an export it stopped at the ceiling is
   * reported capped.
   */
  capped: boolean;
  /**
   * True when the rows shifted while pages were read — a row appeared on a
   * later page after already being kept, or a later page reported a different
   * exact total than the first page. Absent when no change was observed.
   */
  changed?: boolean;
  /**
   * How fresh the rows are: the worst any page read reported
   * (`SourceOptions.onFreshness`), `unknown` where one reported nothing.
   * Absent when no page was read, as under `max: 0`.
   */
  freshness?: ReadFreshness;
}

/**
 * What a cancelled export rejects with. It is not a failure — nobody has to
 * be told about it — so the caller tells it apart rather than reporting it.
 * @experimental
 */
export class ExportCancelledError extends Error {
  constructor() {
    super('The export was cancelled');
    this.name = 'ExportCancelledError';
  }
}

/**
 * By name, as every guard of the engine's errors (`isViewStoreError`).
 * @experimental
 */
export function isExportCancelledError(
  error: unknown,
): error is ExportCancelledError {
  return isNamedError(error, 'ExportCancelledError');
}

/**
 * How an export pages its source: the size it asks for, and the most rows it
 * may carry away.
 *
 * The ceiling is `limits.maxExportRows`, and below it a paged source's window
 * (`pageWindow`: the runtime's `maxPageWindow`, or the definition's
 * `maxWindow` where it is the smaller): a page past the
 * window is refused outright, so an export that went on asking would fail on
 * the page after the last one it could have, having fetched every row before
 * it. The size shrinks to the window when the window is the smaller, and the
 * ceiling stops at the last whole page inside it — the same count the pager
 * stops at. `ExportDialog` states this ceiling before anything is fetched.
 */
export function exportPlan(
  limits: Pick<RuntimeLimits, 'maxExportRows' | 'maxPageSize'> &
    Partial<Pick<RuntimeLimits, 'maxPageWindow'>>,
  capability?: Partial<Pick<RecordCapability, 'maxWindow' | 'paging'>>,
  asked?: number,
): { size: number; max: number } {
  // The ceiling is the one number that ends the fetch loop, so a host that
  // built its limits by hand and left it out gets the default rather than a
  // `NaN` that compares false against everything and pages a backend forever.
  const wanted = asked ?? limits.maxExportRows;
  const max = Number.isFinite(wanted)
    ? Math.floor(wanted)
    : DEFAULT_RUNTIME_LIMITS.maxExportRows;
  const window = pageWindow(capability, limits);
  const size = Math.max(
    1,
    Math.min(
      Math.floor(limits.maxPageSize) || DEFAULT_RUNTIME_LIMITS.maxPageSize,
      window ?? Infinity,
    ),
  );
  const pages = lastPageInWindow(size, window);
  return { size, max: pages === undefined ? max : Math.min(max, pages * size) };
}

/**
 * Every row the applied conditions match, paged out of the source behind the
 * screen.
 *
 * It is a query of its own and deliberately beside the runtime's: it takes no
 * scheduler slot, never becomes `state.result` and cannot supersede — or be
 * superseded by — what the user is looking at. Export is a read the user asked
 * for *in addition to* the view, and a view that emptied itself because an
 * export was running would be the worse answer.
 *
 * The page size is the runtime's `maxPageSize` rather than the view's, since
 * the page on screen has nothing to do with it: the fewer round trips the
 * better, and that ceiling is exactly what the source was admitted for.
 *
 * `ctx.now` is read once, at the start, so a relative condition means the same
 * thing on the last page as on the first — twenty pages apart, "today" must
 * not roll over into tomorrow halfway through one file.
 */
export async function fetchExportRows(
  context: KernelContext,
  config: RecordViewConfig,
  options: ExportRowsOptions = {},
): Promise<ExportedRows> {
  const { definition, kinds, limits, environment } = context;
  const { size, max } = exportPlan(limits, definition.record, options.max);
  const filterContext: FilterCompileContext = {
    now: environment.now(),
    timeZone: environment.timeZone,
  };
  // The config as it ran, paged the export's way. Everything else — the
  // filter, the sort, the scope already merged into it — is left alone, which
  // is what makes the file the rows the screen was showing.
  const paged: RecordViewConfig = { ...config, pageSize: size };
  const cursored = definition.record?.paging === 'cursor';

  const rowKey = definition.record?.rowKey;
  const seen = new Set<unknown>();
  const rows: RecordData[] = [];
  let read = 0;
  let total: number | undefined;
  /** The first exact total reported by the source, when it counts exactly. */
  let firstCount: number | undefined;
  /** The total, when the source counted it exactly. */
  let counted: number | undefined;
  let changed = false;
  // One file out of many reads: it is as fresh as the worst of them.
  const freshness = new FreshnessCollector();
  /** The result, cut to the ceiling. */
  const done = (capped: boolean): ExportedRows => ({
    rows: rows.length > max ? rows.slice(0, max) : rows,
    ...(total === undefined ? {} : { total }),
    capped: capped || rows.length > max,
    ...(changed ? { changed: true } : {}),
    ...(freshness.merged === null ? {} : { freshness: freshness.merged }),
  });
  let target: RecordPageTarget = cursored
    ? FIRST_PAGE.cursor
    : FIRST_PAGE.paged;

  for (;;) {
    // At the ceiling: count rows read rather than kept so a repeated row inside
    // a full paging window never pushes the next request past `maxWindow`.
    if (read >= max)
      return done(
        counted === undefined || counted > Math.min(rows.length, max),
      );
    stopIfCancelled(options.signal);
    const query = compileRecord(definition, paged, {
      kinds,
      context: filterContext,
      page: target,
    });
    const page = await fetchPage(
      context,
      query,
      target,
      size,
      options.signal,
      freshness,
    );
    stopIfCancelled(options.signal);

    read += page.list.length;
    for (const row of page.list) {
      const key = rowKey === undefined ? undefined : readPath(row, rowKey);
      if (key !== undefined && key !== null) {
        if (seen.has(key)) {
          changed = true;
          continue;
        }
        seen.add(key);
      }
      rows.push(row);
    }
    if (page.total !== undefined) total = page.total;
    if (page.exact === true && page.total !== undefined) {
      if (firstCount === undefined) firstCount = page.total;
      else if (page.total !== firstCount) changed = true;
    }
    counted = page.exact === true ? page.total : undefined;
    options.onProgress?.(Math.min(rows.length, max), total);
    // A page with nothing in it is the end of the result whatever the source
    // said about a next one — and it is what keeps a source that answers
    // every request with an empty page from being asked forever. A page whose
    // rows were all repeats still has `page.list.length > 0` and continues.
    if (page.next === null || page.list.length === 0) return done(false);
    target = page.next;
  }
}

/**
 * Reads the ids the file's reference columns hold as names before it is
 * written, so the file says what the screen says. Each remote's ids
 * are handed to the cache at once, which asks them `referenceBatch` to a
 * request and `referenceConcurrency` requests at a time. A failed read
 * leaves its ids in the file and the export goes on; the export's signal
 * calls it off like any of its reads.
 */
export async function wantExportLabels(
  labels: ReferenceLabels,
  context: Pick<KernelContext, 'definition'>,
  config: RecordViewConfig,
  rows: readonly RecordData[],
  signal?: AbortSignal,
): Promise<void> {
  const empty = { list: [], total: 0, exact: true };
  const { columns } = projectRecord(context.definition, config, empty);
  const holders = columns.map(column => ({
    remote: column.remote,
    path: column.field,
  }));
  try {
    await Promise.all(
      [...idsOf(rows, holders)].map(([remote, ids]) =>
        labels.want(remote, ids, { signal, lane: 'export' }),
      ),
    );
  } catch {
    // `want` rejects only with the caller's abort: the export was cancelled.
    throw new ExportCancelledError();
  }
}

/** One page, and where the next one is — `null` at the end of the result. */
async function fetchPage(
  context: KernelContext,
  query: PagedQuery | CursorQuery,
  target: RecordPageTarget,
  size: number,
  signal: AbortSignal | undefined,
  freshness: FreshnessCollector,
): Promise<{
  list: readonly RecordData[];
  total?: number;
  /** Whether `total` is the count itself, not a lower bound. */
  exact?: boolean;
  next: RecordPageTarget | null;
}> {
  const read = freshness.prepare(signal);
  try {
    if ('cursor' in target) {
      const page = await context.source.cursor(query, read.options);
      read.settle();
      return {
        list: page.list,
        next: page.nextCursor === null ? null : { cursor: page.nextCursor },
      };
    }
    const page = await context.source.paged(query, read.options);
    read.settle();
    // A short page is the last one. A full page may still be the last, and
    // the next request answers that; asking once more is cheaper than the
    // row a wrong guess would drop.
    return {
      list: page.list,
      ...(typeof page.total === 'number'
        ? { total: page.total, exact: page.exact === true }
        : {}),
      next: page.list.length < size ? null : { index: target.index + 1 },
    };
  } catch (error) {
    // A source called off rejects as its client does — `fetch` with the
    // signal's reason — and that is the cancel, said as the export says
    // one (`ExportCancelledError`), whichever error the client threw; a
    // read that failed while the export still wanted it fails (#5502).
    stopIfCancelled(signal);
    throw error;
  }
}

function stopIfCancelled(signal: AbortSignal | undefined): void {
  if (signal?.aborted) throw new ExportCancelledError();
}
