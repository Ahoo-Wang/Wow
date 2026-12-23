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

/** What of a call each mode of `wow_query`, and `wow_aggregate`, reads. */

import type { ToolJsonObject } from '../core/contract.js';
import { ownValue } from '../core/ownKeys.js';
import {
  allOf,
  type CallPart,
  holdsNoCondition,
  onlyMembers,
  type ReadMembers,
  unreadRefusal,
} from '../core/unreadArguments.js';
import { WOW_AGGREGATE_PARAMETERS } from './aggregateSchema.js';
import { isPlainObject } from './descriptorValidation.js';
import { toolError } from './serviceRegistry.js';
import type {
  WowModelTarget,
  WowQueryMode,
  WowToolErrorOutput,
} from './types.js';

/** What one mode reads, of the call and of the two objects in it. */
interface ModeReads {
  readonly call: ReadMembers;
  readonly pagination: ReadMembers;
  readonly stateOptions: ReadMembers;
}

const TARGET = allOf('kind', 'context', 'name');
const EVERY_CALL: ReadMembers = {
  ...allOf('target', 'mode'),
  service: value => typeof value === 'string',
};

const isFlag = (value: unknown) => typeof value === 'boolean';

/** What is given and changes nothing in the answer. */
const anyway = () => true;

/** Without pages there is the first one alone, and no total is told. */
const NO_PAGES: ReadMembers = {
  index: value => value === 1,
  totalMode: value => value === 'none',
};

const QUERY: ModeReads = {
  call: {
    ...EVERY_CALL,
    ...allOf('filter', 'sort', 'projection', 'deletion', 'pagination'),
    // An object is judged by its members.
    stateOptions: isPlainObject,
  },
  pagination: { ...NO_PAGES, size: true },
  stateOptions: {},
};

const STATE: ModeReads = {
  call: {
    ...EVERY_CALL,
    stateOptions: true,
    pagination: isPlainObject,
    // The state of a deleted aggregate is read too, and marked as deleted.
    deletion: value => value === 'all',
    filter: holdsNoCondition,
    includeState: anyway,
  },
  // One state is one record, on one page.
  pagination: { ...NO_PAGES, size: anyway, totalMode: anyway },
  stateOptions: {
    ...allOf('version', 'at', 'minVersion'),
    includeState: anyway,
    limit: anyway,
  },
};

const READS: Readonly<Record<WowQueryMode, ModeReads>> = {
  single: {
    ...QUERY,
    pagination: { ...NO_PAGES, size: value => value === 1 },
  },
  list: QUERY,
  events: QUERY,
  // No order or projection changes a count, and its answer says if it is exact.
  count: {
    ...QUERY,
    call: { ...QUERY.call, sort: anyway, projection: anyway },
    pagination: { ...QUERY.pagination, totalMode: anyway },
  },
  paged: { ...QUERY, pagination: allOf('index', 'size', 'totalMode') },
  cursor: {
    ...QUERY,
    pagination: { ...QUERY.pagination, cursor: true },
  },
  own_state: STATE,
  state: { ...STATE, call: { ...STATE.call, aggregateId: true } },
  trace: {
    call: { ...STATE.call, aggregateId: true, includeState: isFlag },
    pagination: NO_PAGES,
    stateOptions: allOf('fromVersion', 'toVersion', 'limit', 'includeState'),
  },
};

const A_STATE = 'use mode "state"';
const A_TRACE = 'use mode "trace"';

/** Rows are filtered, sorted and cut to fields; a state is read by its id. */
const asRecords = (mode: WowQueryMode): string =>
  mode === 'own_state'
    ? 'use mode "single" or "list"'
    : 'use mode "single" or "list", with the id as a filter { "op": "aggregate-id", "value": "<id>" } in place of aggregateId';

const NEXT_COMMITS =
  'go on with the next of the answer before, as stateOptions.fromVersion';

/** Where a count of rows or of commits is given. */
function sizeOf(mode: WowQueryMode): string {
  if (mode === 'trace') return 'give it as stateOptions.limit';
  return mode === 'state' || mode === 'own_state' || mode === 'single'
    ? 'leave it out, since one record is read'
    : 'give it as pagination.size';
}

/** What to write instead of an argument, by its path, that a mode does not read. */
const INSTEAD: Readonly<
  Record<
    string,
    string | ((mode: WowQueryMode, kind: WowModelTarget['kind']) => string)
  >
> = {
  aggregateId: (mode, kind) =>
    mode === 'own_state'
      ? 'it reads the state of the caller, so use mode "state" for another'
      : kind === 'dataset'
        ? 'filter by a field of the dataset'
        : 'filter by it, { "op": "aggregate-id", "value": "<id>" }',
  includeState: A_TRACE,
  filter: asRecords,
  sort: asRecords,
  projection: asRecords,
  deletion: 'leave it out, since a state says itself whether it is deleted',
  size: sizeOf,
  limit: sizeOf,
  cursor: mode =>
    mode === 'trace' ? NEXT_COMMITS : 'give it as pagination.cursor',
  'pagination.index': mode =>
    mode === 'cursor'
      ? 'go on with the nextCursor of the answer before, as pagination.cursor'
      : 'use mode "paged"',
  'pagination.cursor': mode =>
    mode === 'trace' ? NEXT_COMMITS : 'use mode "cursor"',
  'pagination.totalMode':
    'use mode "paged" for a total beside the rows, or "count"',
  'pagination.size': mode =>
    mode === 'trace' ? 'give it as stateOptions.limit' : 'use mode "list"',
  'stateOptions.version': mode =>
    mode === 'trace'
      ? `give it as fromVersion and toVersion, or ${A_STATE}`
      : A_STATE,
  'stateOptions.at': A_STATE,
  'stateOptions.minVersion': A_STATE,
  'stateOptions.fromVersion': A_TRACE,
  'stateOptions.toVersion': mode =>
    mode === 'state' || mode === 'own_state'
      ? 'give it as version for the state at that version, or use mode "trace"'
      : A_TRACE,
  'stateOptions.limit': A_TRACE,
  'stateOptions.includeState': A_TRACE,
};

function refusal(
  message: string | undefined,
  reads: string,
): WowToolErrorOutput | undefined {
  return message === undefined
    ? undefined
    : toolError('invalid_arguments', message, { hints: [reads] });
}

function targetPart({ target }: ToolJsonObject): CallPart {
  return {
    name: 'target',
    given: target,
    reads: onlyMembers(TARGET),
    instead: member =>
      member === 'service'
        ? 'give it as the "service" of the call itself'
        : undefined,
  };
}

const namesOf = (reads: ReadMembers): string =>
  Object.keys(reads)
    .filter(name => reads[name] === true)
    .join(', ');

/** Why a `wow_query` gives what its mode does not read, or `undefined`. */
export function unreadQueryArguments(
  args: ToolJsonObject,
  mode: WowQueryMode,
  kind: WowModelTarget['kind'],
): WowToolErrorOutput | undefined {
  const { call, pagination, stateOptions } = READS[mode];
  const insteadIn = (part: string) => (member: string) => {
    const path = `${part}${member}`;
    if (kind === 'dataset' && /^(stateOptions|includeState)/.test(path))
      return 'leave it out, since a dataset has no states';
    const said = ownValue(INSTEAD, path);
    return typeof said === 'function' ? said(mode, kind) : said;
  };
  // A record of a snapshot holds its state.
  const holdsState = kind === 'snapshot' && mode !== 'events';
  return refusal(
    unreadRefusal(`wow_query(mode: "${mode}")`, [
      {
        name: '',
        given: args,
        reads: onlyMembers(
          holdsState ? { includeState: anyway, ...call } : call,
        ),
        instead: insteadIn(''),
      },
      targetPart(args),
      {
        name: 'pagination',
        given: args.pagination,
        reads: onlyMembers(pagination),
        instead: insteadIn('pagination.'),
      },
      {
        name: 'stateOptions',
        given: args.stateOptions,
        reads: onlyMembers(
          holdsState ? { includeState: anyway, ...stateOptions } : stateOptions,
        ),
        instead: insteadIn('stateOptions.'),
      },
    ]),
    `It reads service, ${namesOf(call)}; of pagination: ${namesOf(pagination) || 'none'}; of stateOptions: ${namesOf(stateOptions) || 'none'}.`,
  );
}

const AGGREGATE = allOf(
  ...Object.keys(WOW_AGGREGATE_PARAMETERS.properties ?? {}),
);

/** Why a `wow_aggregate` gives an argument that it has not, or `undefined`. */
export function unreadAggregateArguments(
  args: ToolJsonObject,
): WowToolErrorOutput | undefined {
  return refusal(
    unreadRefusal('wow_aggregate', [
      { name: '', given: args, reads: onlyMembers(AGGREGATE) },
      targetPart(args),
    ]),
    `It reads ${namesOf(AGGREGATE)}.`,
  );
}
