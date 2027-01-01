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

import { QueryErrorCodes } from '@ahoo-wang/wow-client/dsl';
import { dequal } from 'dequal';
import type {
  DataViewConfig,
  Issue,
  RecordData,
  RecordKey,
  RecordPageTarget,
  RecordViewConfig,
} from '../model/index.js';
import { issue } from '../filter/index.js';
import { pageAfterShrink, restyleRecord } from '../record/index.js';
import { executeSummaries, firstPageOf } from './execute.js';
import { carryPageAskedAt } from './pageAskedAt.js';
import {
  ExportCancelledError,
  fetchExportRows,
  isExportCancelledError,
  wantExportLabels,
  type ExportRowsOptions,
  type ExportedRows,
} from './exportRows.js';
import { fetchRecord } from './fetchRecord.js';
import { carryPageFreshness } from './freshness.js';
import { carryKanbanAskedAt, executeLanePage } from './kanban.js';
import { fieldHolders, idsOf } from './labelIds.js';
import { waitedBy } from './lifetime.js';
import { failureReporter, isCalledOff, viewPlace } from './failure/failures.js';
import { restyledOnly } from './restyle.js';
import { withScopeFilter } from './scope.js';
import type { SourceFailure } from './failure/sourceReason.js';
import type { ProjectedView, SourceOptions } from './source.js';
import { DataViewRuntime } from './viewRuntime.js';
import { ViewCommandError } from './write.js';
import type {
  RecordViewRuntime,
  ViewRuntime,
  ViewRuntimeOptions,
  ViewRuntimeState,
} from './viewRuntimeTypes.js';

/**
 * The runtime of a Record view: the shared data view, plus what only rows
 * have — the page a query asks for, the rows picked, every row for an
 * export, one record read whole.
 *
 * Each is here and nowhere else, so an Analysis runtime carries no page it
 * never turns and no `exportRows` it can only refuse.
 */
export class RecordDataViewRuntime
  extends DataViewRuntime<RecordViewConfig>
  implements RecordViewRuntime
{
  /** The page the next query asks for. */
  private target: RecordPageTarget | undefined;
  /**
   * The page asked for is another than the one on screen: set by `page`,
   * cleared when an answer lands or the question starts over.
   */
  private turning = false;
  /**
   * Whether the page on screen is one a refused cursor already sent back
   * to the start; cleared when a page lands, so the fall-back is once per
   * refusal and never a loop.
   */
  private restarted = false;
  /**
   * Tells the host of an export whose rows could not be fetched, saying
   * which view as it is at the moment of the failure.
   */
  private readonly exportFailed = failureReporter(
    this.environment,
    'export',
    () => viewPlace(this),
  );

  /** Aborts as the view closes; see `ended`. */
  private readonly disposing = new AbortController();

  /**
   * `caller` answers the span of whoever is asking now (`Lifetime`); left
   * out, what the view reads is called off by its own closing alone.
   */
  constructor(
    options: ViewRuntimeOptions<RecordViewConfig>,
    private readonly caller?: () => AbortSignal,
  ) {
    super(options);
    this.target = firstPageOf(options.definition);
  }

  /**
   * Whether the rows on screen are another page than the one being read.
   * A surface keeps them and fades them until it lands, as it does the
   * rows of an older question (`useStale`): they are not the answer to
   * what was asked. A refresh is not this; it reads the page on screen
   * again. Nor is a kanban lane's next page, which is put after its cards.
   */
  get turningPage(): boolean {
    return this.turning && this.state.query.status === 'loading';
  }

  page(target: RecordPageTarget): void {
    // A kanban's lanes page on their own (`loadLane`), so turning a whole-view
    // page number or cursor would only throw away loaded cards and selection (#10505).
    if (
      this.disposed ||
      !this.appliedAdmitted ||
      this.state.applied.layout === 'kanban'
    )
      return;
    this.target = target;
    this.turning = true;
    this.store.setState({ selection: [] });
    this.execute();
  }

  /**
   * One kanban lane's next page put after the cards it has (D83), quietly:
   * the board stays drawn and nothing says 「正在查询」 while it is out.
   * Only over a kanban result that landed on what is applied; anything else
   * — a query out, a failure, a lane with nothing more — leaves it be.
   */
  loadLane(laneId: string): void {
    if (this.disposed || !this.appliedAdmitted) return;
    const result = this.state.result;
    const { query, applied } = this.state;
    if (!result || query.status !== 'success' || result.own !== applied) return;
    const data = result.data;
    if (data.kind !== 'record') return;
    const lane = data.view.lanes?.find(found => found.id === laneId);
    if (!lane?.next) return;
    this.execute({
      quiet: true,
      fetch: (config, controller) =>
        executeLanePage(
          this.context,
          config,
          data.view,
          laneId,
          data.issues,
          controller,
        ),
    });
  }

  select(keys: RecordKey[]): void {
    if (this.disposed) return;
    const available = this.resultKeys();
    const selection = available
      ? keys.filter(key => available.has(key))
      : [...keys];
    this.store.setState({ selection });
  }

  /**
   * The applied config's rows, all of them, for an export.
   *
   * It reads `applied` merged with the scope — the very config the result on
   * screen came from — and goes straight to the source: the request runner is
   * the view's own lane and an export must neither queue behind the view nor
   * push it aside.
   */
  exportRows(options: ExportRowsOptions = {}): Promise<ExportedRows> {
    if (this.disposed)
      return Promise.reject(new Error(`View ${this.id} is closed`));
    const held = this.hold.issue;
    if (held) return Promise.reject(new ViewCommandError(held));
    const refused = this.appliedRefusal();
    if (refused) return Promise.reject(new ViewCommandError(refused));
    const config = withScopeFilter(this.state.applied, this.scopeFilter);
    // Called off by whoever asked for the file, by the view closing or by the
    // caller changing: rows read for one caller are no file of the next. The
    // last two end the wait at once, whatever the source does with a signal.
    const ended = this.ended();
    const signal = options.signal
      ? AbortSignal.any([options.signal, ended])
      : ended;
    const reading = fetchExportRows(this.context, config, {
      ...options,
      signal,
    });
    return waitedBy(reading, ended)
      .then(async exported => {
        await wantExportLabels(
          this.labels,
          this.context,
          config,
          exported.rows,
          signal,
        );
        if (ended.aborted) throw new ExportCancelledError();
        return exported;
      })
      .catch((error: unknown) => {
        // A cancel is the user's answer, not a failure: every read the
        // export makes says one as `ExportCancelledError`, and so is the wait
        // for them left.
        if (isExportCancelledError(error)) throw error;
        if (ended.aborted) throw new ExportCancelledError();
        this.exportFailed('fetch', error);
        throw error;
      });
  }

  fetchRecord(
    key: RecordKey,
    options: SourceOptions = {},
  ): Promise<RecordData | null> {
    const { signal } = options;
    if (this.disposed)
      return Promise.reject(new Error(`View ${this.id} is closed`));
    const held = this.hold.issue;
    if (held) return Promise.reject(new ViewCommandError(held));
    const refused = this.appliedRefusal();
    if (refused) return Promise.reject(new ViewCommandError(refused));
    // The view closing or the caller changing calls the source off, as the
    // reader's own signal does, and ends the wait whatever the source does.
    const ended = this.ended();
    const reading = fetchRecord(
      this.context,
      this.state.applied,
      this.scopeFilter,
      key,
      signal ? AbortSignal.any([signal, ended]) : ended,
    );
    return waitedBy(reading, ended).then(
      ({ record, freshness }) => {
        ended.throwIfAborted();
        if (!signal?.aborted) options.onFreshness?.(freshness);
        if (record) this.askRecordLabels(record, signal);
        return record;
      },
      (error: unknown) => {
        ended.throwIfAborted();
        if (!isCalledOff(error, signal))
          void this.context.queryFailed('record', error);
        throw error;
      },
    );
  }

  override dispose(): void {
    super.dispose();
    this.disposing.abort(
      new DOMException('The view was closed.', 'AbortError'),
    );
  }

  /**
   * Aborts once nobody is there for what is read beside the view (an export,
   * a record's detail): the view closed, or the caller it was read for
   * changed. Taken as the read starts, so one asked for later stands under
   * the caller of its own moment.
   */
  private ended(): AbortSignal {
    const closed = this.disposing.signal;
    return this.caller ? AbortSignal.any([closed, this.caller()]) : closed;
  }

  /**
   * Asks the names of the ids a record read whole holds: every
   * reference field of the definition, since a detail shows them all. The
   * record shows at once with its ids; the read's signal calls them off.
   */
  private askRecordLabels(record: RecordData, signal?: AbortSignal): void {
    const holders = fieldHolders(this.context.definition);
    for (const [remote, ids] of idsOf([record], holders))
      this.labels.want(remote, ids, { signal }).catch(() => undefined);
  }

  /**
   * A draft that changes only how the rows on screen are drawn keeps them:
   * the page, its selection and the reader's place stay, and only the
   * columns are projected again (`restyleRecord`). One whose summaries
   * changed too asks the source for the summary row alone, quietly: the
   * query stays `success` and the rows stay drawn while it is out. Either
   * way the page is not fetched, and nothing says 「正在查询」 or draws the
   * table as waiting over rows that stay.
   *
   * Only over a result that landed and is current: while a query is out (a
   * quiet one included), or after one failed, the rows on screen are not the answer to the config
   * that ran, and the whole query runs as before. And only for a draft that
   * differs from what ran: an apply that changes nothing — Apply with
   * nothing pending, Enter in the search box, a host's `apply()` — is a
   * request to ask again, and runs whole from the first page.
   */
  protected override restyle(draft: RecordViewConfig): (() => void) | null {
    const result = this.state.result;
    // Settled, and on what is applied: a quiet request (the summary row)
    // leaves the status `success` while `applied` is ahead of the rows.
    const { query, applied } = this.state;
    if (!result || query.status !== 'success' || result.own !== applied)
      return null;
    const data = result.data;
    if (data.kind !== 'record' || dequal(result.own, draft)) return null;
    const change = restyledOnly(this.context.definition, result.own, draft);
    if (change === null) return null;
    const view = carryPageFreshness(
      data.view,
      carryPageAskedAt(
        data.view,
        carryKanbanAskedAt(
          data.view,
          restyleRecord(this.context.definition, draft, data.view),
        ),
      ),
    );
    if (change === 'summaries')
      return () =>
        this.execute({
          quiet: true,
          fetch: (config, controller) =>
            executeSummaries(this.context, config, view, controller),
        });
    const config = withScopeFilter(draft, this.scopeFilter);
    return () =>
      this.store.setState({
        result: { ...result, config, own: draft, data: { ...data, view } },
      });
  }

  /**
   * A lane page asked before a redraw (`restyle`: a column's width, say)
   * lands on the redrawn result: its rows are projected the way the board
   * now draws them, and the result answers what is applied, so the next
   * redraw and the next lane are not refused as stale (#6909). A real change
   * of the question asks again, which supersedes the lane page.
   */
  protected override landOn(landed: {
    config: RecordViewConfig;
    own: RecordViewConfig;
    data: ProjectedView;
  }): { config: RecordViewConfig; own: RecordViewConfig; data: ProjectedView } {
    const result = this.state.result;
    const { applied } = this.state;
    const { own, data } = landed;
    if (own === applied || !result || result.own !== applied) return landed;
    if (data.kind !== 'record') return landed;
    const { definition } = this.context;
    if (restyledOnly(definition, own, applied) !== 'drawn') return landed;
    return {
      config: result.config,
      own: applied,
      data: {
        ...data,
        view: carryPageFreshness(
          data.view,
          carryPageAskedAt(
            data.view,
            carryKanbanAskedAt(
              data.view,
              restyleRecord(definition, applied, data.view),
            ),
          ),
        ),
      },
    };
  }

  /** First admission error when `applied` was not admitted; `null` when admitted. */
  private appliedRefusal(): Issue | null {
    if (this.appliedAdmitted) return null;
    return (
      this.admit(this.state.applied).find(
        found => found.severity === 'error',
      ) ??
      issue('view.definition.invalid', [], { id: this.context.definition.id })
    );
  }

  /** A new question starts on the first page, with nothing picked. */
  protected override startOver(): Partial<ViewRuntimeState<RecordViewConfig>> {
    this.target = firstPageOf(this.context.definition);
    this.turning = false;
    return { selection: [] };
  }

  protected override pageNow(): RecordPageTarget | undefined {
    return this.target;
  }

  /**
   * A cursor the source no longer reads — a token from before the service
   * changed how it writes one (#3502), or one a replica does not know —
   * sends the view back to the first page once, rather than showing a
   * failure the reader can do nothing about but start over by hand.
   */
  protected override recovers(failure: SourceFailure): boolean {
    const target = this.target;
    if (this.restarted || !target || !('cursor' in target)) return false;
    if (target.cursor === null || !isInvalidCursor(failure)) return false;
    this.restarted = true;
    this.target = firstPageOf(this.context.definition);
    return true;
  }

  /**
   * A page the result shrank out from under asks for the last page there is
   * rather than landing empty with rows before it. Whatever the run, the
   * selection keeps only the rows the result holds: a page turn or a new
   * question cleared it when it went out, but a row picked on the rows still
   * drawn while it was on its way, or before a refresh fell back to the
   * first page, is not on the page that lands (#6908).
   */
  protected override settle(
    data: ProjectedView,
  ): Partial<ViewRuntimeState<RecordViewConfig>> | null {
    this.restarted = false;
    const back = this.shrunkTo(data);
    // Asking again for the last page there is still turns the page.
    if (back === null) this.turning = false;
    if (back !== null) {
      this.target = { index: back };
      return null;
    }
    const selection = this.retainSelection(data);
    return selection === this.state.selection ? {} : { selection };
  }

  /**
   * Picked rows are rows someone is about to act on, and a refresh can move
   * them to another page or out of the result: the clock waits.
   */
  protected override holds(): boolean {
    return this.state.selection.length > 0;
  }

  private shrunkTo(data: ProjectedView): number | null {
    const target = this.target;
    if (data.kind !== 'record' || !target || !('index' in target)) return null;
    return pageAfterShrink(
      data.view.paging,
      target.index,
      data.view.rows.length,
    );
  }

  private retainSelection(data: ProjectedView): RecordKey[] {
    if (this.state.selection.length === 0 || data.kind !== 'record')
      return this.state.selection;
    const keys = new Set(data.view.rows.map(row => row.key));
    const retained = this.state.selection.filter(key => keys.has(key));
    return retained.length === this.state.selection.length
      ? this.state.selection
      : retained;
  }

  private resultKeys(): Set<RecordKey> | null {
    const data = this.state.result?.data;
    if (!data || data.kind !== 'record') return null;
    return new Set(data.view.rows.map(row => row.key));
  }
}

/** A Wow service's answer to a cursor it cannot read (`INVALID_CURSOR`). */
function isInvalidCursor(failure: SourceFailure): boolean {
  return failure.violation?.code === QueryErrorCodes.INVALID_CURSOR;
}

/**
 * The runtime a data view of this config's kind runs on, its reads beside the
 * view under `caller` (`RecordDataViewRuntime`).
 */
export function dataViewRuntime(
  options: ViewRuntimeOptions<DataViewConfig>,
  caller?: () => AbortSignal,
): DataViewRuntime {
  return options.config.kind === 'record'
    ? new RecordDataViewRuntime(
        options as ViewRuntimeOptions<RecordViewConfig>,
        caller,
      )
    : new DataViewRuntime(options);
}

/**
 * Whether a data view's runtime is a Record view's, with its rows' commands:
 * a dashboard panel's runtime (`DashboardPanelState.runtime`) is either kind.
 * @experimental
 */
export function isRecordRuntime(
  runtime: ViewRuntime | null | undefined,
): runtime is RecordViewRuntime {
  return runtime?.kind === 'record';
}
