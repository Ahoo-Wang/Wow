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

/** What of a call `view_query` reads: with a preset, on a record view and on an analysis. */

import { CHART_FAMILY } from '@ahoo-wang/wow-view-engine/spi';
import type { ToolJsonObject } from '../core/contract.js';
import { hasOwnKey, ownValue } from '../core/ownKeys.js';
import {
  allOf,
  type CallPart,
  holdsNoCondition,
  onlyMembers,
  type ReadMembers,
  type ReadsMember,
  unreadRefusal,
} from '../core/unreadArguments.js';
import { stableFingerprint } from '../core/snapshots.js';
import { FILTER_NAMES, filterPartsIn } from './misplacedFilter.js';
import { isRecordObject, toolError } from './text.js';
import type { AnalysisSurfaceBinding, RecordSurfaceBinding } from './types.js';
import { withheldOrUnnamed } from './withheldConditions.js';
import { withHeldParts } from './withheldToken.js';

type Is = (value: unknown) => boolean;

const isText: Is = value => typeof value === 'string';
const isNumber: Is = value => typeof value === 'number';
const isTrue: Is = value => value === true;
const isList: Is = Array.isArray;
/** A member that describes the view, and asks nothing of it. */
const describes: Is = () => true;

/** What both kinds of view read of the call itself. */
const EITHER: ReadMembers = {
  targetId: isText,
  reset: isTrue,
  refresh: isTrue,
  removeUnavailable: isTrue,
  clearFilter: isTrue,
  filter: true,
  sort: isList,
};
const ON_RECORD: ReadMembers = {
  ...EITHER,
  search: isText,
  record: isRecordObject,
};
const ON_ANALYSIS: ReadMembers = { ...EITHER, analysis: isRecordObject };

const RECORD: ReadMembers = {
  page: isRecordObject,
  layout: isText,
  columns: isRecordObject,
  summaries: isList,
  kanban: isRecordObject,
  selection: isRecordObject,
  detail: isRecordObject,
};

const COLUMNS: ReadMembers = {
  show: isList,
  hide: isList,
  order: isList,
  pin: isList,
  unpin: isList,
};

const ANALYSIS: ReadMembers = {
  elements: isList,
  groups: isList,
  metrics: isList,
  having: true,
  top: isRecordObject,
  limit: isNumber,
  totals: value => typeof value === 'boolean',
  layout: value => value === 'table' || value === 'chart',
  chart: isRecordObject,
};

/** What `view_inspect` says about the view beside its configuration. */
const DESCRIBED: ReadMembers = {
  filterMode: describes,
  appliedFilterSummary: describes,
  lockedScopeFilterSummary: describes,
  hasUnappliedDraft: describes,
  issues: describes,
  unavailableCount: describes,
};

const VIEW_FILTER = `give the view's filter as the "filter" of the call itself`;

/** What to write instead of a member that is not read, by its name. */
const INSTEAD: Readonly<Record<string, string>> = {
  ...Object.fromEntries(FILTER_NAMES.map(name => [name, VIEW_FILTER])),
  search:
    'only a record view has a search; filter by a condition with the operator "search" or "contains"',
  record:
    'the open view is an analysis; open a record view first, by presetId or view_explore(action: "open_ad_hoc")',
  analysis:
    'the open view is a record view; open an analysis first, by presetId or view_explore(action: "open_ad_hoc")',
  totalsEnabled: 'give it as totals',
  lane: 'give it as laneField',
  presetId: 'give the id of the view as text',
  keys: 'mode "clear" takes every row out; use "remove" for these alone',
};

/** The chart families of a configuration: `view_query` takes one as options. */
const FAMILIES: ReadonlySet<string> = new Set(Object.values(CHART_FAMILY));

/** What to write instead of `member` of the part `name`. */
function insteadOf(
  name: string,
  member: string,
  reads: ReadMembers,
): string | undefined {
  if (name === 'analysis.chart' && FAMILIES.has(member))
    return 'give its members as the options of analysis.chart';
  const ofCall = name.startsWith('record') ? ON_RECORD : ON_ANALYSIS;
  if (hasOwnKey(reads, member)) return 'its value is none that is taken there';
  return name !== '' && hasOwnKey(ofCall, member)
    ? `give it as the "${member}" of the call itself`
    : ownValue(INSTEAD, member);
}

/**
 * Reads `reads`, and passes over what asks nothing: a filter without a
 * condition, and what the view already holds with the same value, as a
 * configuration sent back whole does.
 */
function readsOf(reads: ReadMembers, held: object = {}): ReadsMember {
  const isRead = onlyMembers(reads);
  return (member, value) => {
    if (isRead(member, value)) return true;
    if (FILTER_NAMES.includes(member)) return holdsNoCondition(value);
    return (
      // The same call may give the sort another value beside this one.
      member !== 'sort' &&
      hasOwnKey(held, member) &&
      stableFingerprint((held as Record<string, unknown>)[member]) ===
        stableFingerprint(value)
    );
  };
}

function part(
  name: string,
  given: unknown,
  reads: ReadMembers,
  held?: object,
): CallPart {
  return {
    name,
    given,
    reads: readsOf(reads, held),
    instead: member => insteadOf(name, member, reads),
  };
}

/** Whether the call applies pending draft edits before paging. */
function willApplyRecordDraft(args: ToolJsonObject): boolean {
  if (
    args.removeUnavailable === true ||
    args.clearFilter === true ||
    isRecordObject(args.filter) ||
    args.search !== undefined ||
    Array.isArray(args.sort)
  ) {
    return true;
  }
  const record = isRecordObject(args.record) ? args.record : undefined;
  if (!record) return false;
  return (
    isRecordObject(record.columns) ||
    Array.isArray(record.summaries) ||
    (isRecordObject(record.kanban) &&
      typeof record.kanban.laneField === 'string') ||
    (isRecordObject(record.page) &&
      (typeof record.page.size === 'number' ||
        typeof record.page.pageSize === 'number'))
  );
}

/** Whether the call leaves the view a kanban, which has no pages. */
function isKanban(
  { runtime }: RecordSurfaceBinding,
  args: ToolJsonObject,
): boolean {
  const record = isRecordObject(args.record) ? args.record : undefined;
  if (record && typeof record.layout === 'string') {
    return record.layout === 'kanban';
  }
  const snap = runtime.getSnapshot();
  if (args.reset === true) {
    const afterReset =
      snap.saved?.config.kind === 'record'
        ? snap.saved.config.layout
        : snap.applied.layout;
    return afterReset === 'kanban';
  }
  return (
    (willApplyRecordDraft(args) ? snap.draft.layout : snap.applied.layout) ===
    'kanban'
  );
}

const pagesByCursor = ({ runtime }: RecordSurfaceBinding): boolean =>
  runtime.definition.record?.paging === 'cursor';

/**
 * The size of a page, and its place in the way the view pages: by index or by
 * cursor. A kanban shows the first cards of each lane, whichever page is asked.
 */
function pagePart(
  binding: RecordSurfaceBinding,
  args: ToolJsonObject,
  record: Readonly<Record<string, unknown>>,
): CallPart {
  const isFirst: Is = value => value === 1;
  return part('record.page', record.page, {
    size: isNumber,
    pageSize: isNumber,
    ...(isKanban(binding, args)
      ? { index: isFirst, page: isFirst }
      : pagesByCursor(binding)
        ? { cursor: isText }
        : { index: isNumber, page: isNumber }),
  });
}

const KANBAN_NO_PAGES =
  'a kanban has no pages, so load more cards of one lane by record.kanban.loadMoreLaneId';

/** Refusal when `record.page` asks for a page beyond the first on a kanban. */
export function kanbanPageRefusal(args: ToolJsonObject): ToolJsonObject {
  const preMutated =
    args.reset === true ||
    args.removeUnavailable === true ||
    args.refresh === true;
  return toolError(
    'invalid_arguments',
    `record.page cannot page a kanban view; ${KANBAN_NO_PAGES}.${preMutated ? '' : ' Nothing was changed.'}`,
    {
      hint: 'Use record.kanban.loadMoreLaneId to load more cards of one lane, or switch record.layout to "table" or "card".',
    },
  );
}

/** Where a page belongs in this view, whatever part of the call gives it. */
function pageWords(
  binding: RecordSurfaceBinding | AnalysisSurfaceBinding,
  args: ToolJsonObject,
): Readonly<Record<string, string>> {
  const isRecord = binding.kind === 'record';
  const place = !isRecord
    ? 'an analysis has no pages, and analysis.limit bounds its groups'
    : isKanban(binding, args)
      ? KANBAN_NO_PAGES
      : pagesByCursor(binding)
        ? 'this view pages by cursor, so give record.page as { cursor, size }, the cursor being the nextCursor that view_inspect tells, or leave it out for the first page'
        : 'this view pages by index, so give record.page as { index, size }';
  const size = isRecord ? 'give it as the size of record.page' : place;
  return {
    index: place,
    page: place,
    cursor: place,
    paging: place,
    size,
    pageSize: size,
  };
}

function entriesIn(
  name: string,
  given: unknown,
  reads: ReadMembers,
): CallPart[] {
  return (Array.isArray(given) ? given : []).map((entry: unknown, at) =>
    part(`${name}[${at}]`, entry, reads),
  );
}

function recordParts(
  binding: RecordSurfaceBinding,
  args: ToolJsonObject,
): CallPart[] {
  const given = args.record;
  if (!isRecordObject(given)) return [];
  const { columns, summaries, kanban, selection, detail } = given;
  const { draft } = binding.runtime.getSnapshot();
  const clears = isRecordObject(selection) && selection.mode === 'clear';
  return [
    part('record', given, { ...RECORD, ...DESCRIBED }, draft),
    pagePart(binding, args, given),
    part('record.columns', columns, COLUMNS),
    ...entriesIn('record.summaries', summaries, allOf('field', 'function')),
    part(
      'record.kanban',
      kanban,
      { laneField: isText, loadMoreLaneId: isText, lanes: describes },
      draft.kanban,
    ),
    part(
      'record.selection',
      selection,
      clears ? allOf('mode') : { mode: true, keys: isList },
    ),
    part('record.detail', detail, allOf('action', 'rowKey')),
  ];
}

function analysisParts(
  binding: AnalysisSurfaceBinding,
  given: unknown,
): CallPart[] {
  if (!isRecordObject(given)) return [];
  const { runtime } = binding;
  const { draft } = runtime.getSnapshot();
  // With its withheld conditions put back, a filter the view shows is told
  // from a new one.
  const { elements, groups, metrics } = withHeldParts(
    given,
    draft,
    withheldOrUnnamed(runtime.definition),
  );
  const analysis = part(
    'analysis',
    given,
    { ...ANALYSIS, ...DESCRIBED },
    draft,
  );
  return [
    {
      ...analysis,
      // As `view_inspect` names the totals: `false` turns them off, too.
      reads: (member, value) =>
        member === 'totalsEnabled'
          ? value === (draft.table?.totals === true)
          : analysis.reads(member, value),
    },
    part(
      'analysis.top',
      given.top,
      allOf('within', 'metric', 'count', 'direction'),
    ),
    part(
      'analysis.chart',
      given.chart,
      { type: isText, options: isRecordObject },
      draft.chart,
    ),
    ...filterPartsIn(
      {
        name: 'analysis',
        given: { elements, groups, metrics },
        held: draft.metrics,
      },
      VIEW_FILTER,
    ),
  ];
}

/** Why a call to `view_query` gives what is not read of it, or `undefined`. */
export function unreadViewArguments(
  binding: RecordSurfaceBinding | AnalysisSurfaceBinding,
  args: ToolJsonObject,
): ToolJsonObject | undefined {
  const { presetId } = args;
  let parts: readonly CallPart[];
  if (typeof presetId === 'string') {
    // Another view is opened as it is saved, with a query of its own.
    const isOpen = binding.runtime.getSnapshot().saved?.id === presetId;
    const read = {
      ...allOf('targetId', 'presetId'),
      ...(isOpen ? {} : { reset: isTrue, refresh: isTrue }),
    };
    parts = [
      {
        name: '',
        given: args,
        reads: readsOf(read),
        instead: () =>
          'with presetId a call opens that view and does nothing else, so give the rest in a second call without it',
      },
    ];
  } else {
    const isRecord = binding.kind === 'record';
    parts = [
      part('', args, isRecord ? ON_RECORD : ON_ANALYSIS),
      ...entriesIn('sort', args.sort, allOf('field', 'alias', 'direction')),
      ...(isRecord
        ? recordParts(binding, args)
        : analysisParts(binding, args.analysis)),
    ].map(each => ({
      ...each,
      instead: member =>
        ownValue(pageWords(binding, args), member) ?? each.instead?.(member),
    }));
  }
  const refused = unreadRefusal('view_query', parts);
  return refused === undefined
    ? undefined
    : toolError('invalid_arguments', refused);
}
