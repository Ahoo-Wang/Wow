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

import type { QueryModelClient } from '@ahoo-wang/wow-client';
import { cursorQuery, type FieldSort, filter as filterBuilders, type FilterExpression, listQuery, pagedQuery, type QueryModelDescriptor, singleQuery, type TotalMode } from '@ahoo-wang/wow-client/dsl';
import { toToolJsonValue, truncateListToBudget } from '../core/budget.js';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { buildQueryWarnings, containsRedactedMarker } from './errorHints.js';
import { clampSize, VALID_TOTAL_MODES } from './querySchema.js';
import { fitSinglePayload } from './queryStateModes.js';
import { REDACTED_VALUE, redactToolValue } from './redact.js';
import { type ListedModel, toolError, withUncheckedWarning } from './serviceRegistry.js';
import type { WowModelTarget, WowQueryMode } from './types.js';

/** Executes descriptor-backed collection/count/single query modes. */
export async function executeModelQueryMode(params: {
  readonly queryMode: WowQueryMode;
  readonly client: QueryModelClient<Record<string, unknown>>;
  readonly serviceName: string;
  readonly target: WowModelTarget;
  readonly effectiveKind: 'snapshot' | 'events' | 'dataset';
  readonly model: ListedModel;
  readonly descriptor: QueryModelDescriptor;
  readonly effectiveFilter: FilterExpression | undefined;
  readonly sort: readonly FieldSort[] | undefined;
  readonly projection:
    | {
        readonly include?: readonly string[];
        readonly exclude?: readonly string[];
      }
    | undefined;
  readonly paginationRaw: ToolJsonObject | undefined;
  readonly confidential: ReadonlySet<string>;
  readonly defaultSize: number;
  readonly maxSize: number;
  readonly maxBytes: number;
  readonly signal: AbortSignal;
}): Promise<ToolJsonValue> {
  const {
    queryMode,
    client,
    serviceName,
    target,
    effectiveKind,
    model,
    descriptor,
    effectiveFilter,
    sort,
    projection,
    paginationRaw,
    confidential,
    defaultSize,
    maxSize,
    maxBytes,
    signal,
  } = params;
  const ctx = { signal };
  const requestOptions = { signal };
  const sortParsed = { sort };
  const projParsed = { projection };

        if (queryMode === 'count') {
          const countRes = await client.count(
            {
              filter: effectiveFilter ?? filterBuilders.matchAll(),
              ...(typeof paginationRaw?.size === 'number' &&
              Number.isFinite(paginationRaw.size)
                ? { limit: Math.max(1, Math.trunc(paginationRaw.size)) }
                : {}),
            },
            requestOptions,
          );
          return withUncheckedWarning(
            {
              ok: true,
              service: serviceName,
              target,
              mode: queryMode,
              data: toToolJsonValue(countRes),
              outputTruncated: false,
            },
            model,
          );
        }

        if (queryMode === 'single') {
          const record = await client.single(
            singleQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
            }),
            requestOptions,
          );
          const redacted =
            record === undefined
              ? null
              : redactToolValue(toToolJsonValue(record), confidential);
          return withUncheckedWarning(
            fitSinglePayload(
              { service: serviceName, target, mode: queryMode },
              redacted,
              maxBytes,
              containsRedactedMarker(redacted, REDACTED_VALUE),
            ),
            model,
          );
        }

        if (queryMode === 'paged') {
          if (
            descriptor.record.paging.length > 0 &&
            !descriptor.record.paging.includes('paged')
          ) {
            return toToolJsonValue(
              toolError(
                'unsupported',
                `Model "${target.context}.${target.name}" does not support paged queries. Supported paging modes: ${descriptor.record.paging.join(', ')}.`,
                {
                  hints: [
                    `Switch mode to one of: ${descriptor.record.paging.join(', ')} (or use mode: "list" / "single" / "count").`,
                  ],
                },
              ),
            );
          }
          const size = clampSize(
            paginationRaw?.size,
            defaultSize,
            maxSize,
            descriptor.limits.maxPageSize,
          );
          const index =
            typeof paginationRaw?.index === 'number' &&
            Number.isFinite(paginationRaw.index)
              ? Math.max(1, Math.trunc(paginationRaw.index))
              : 1;
          const total =
            typeof paginationRaw?.totalMode === 'string' &&
            VALID_TOTAL_MODES.has(paginationRaw.totalMode)
              ? (paginationRaw.totalMode as TotalMode)
              : undefined;
          const page = await client.paged(
            pagedQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
              pagination: { index, size },
              total,
            }),
            requestOptions,
          );
          const rows = page.list.map(row =>
            redactToolValue(toToolJsonValue(row), confidential),
          );
          const { payload } = truncateListToBudget(
            rows,
            (sliced, outputTruncated) => {
              const warnings = buildQueryWarnings({
                outputTruncated,
                exact: page.exact,
                redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
              });
              return {
                ok: true,
                service: serviceName,
                target,
                mode: queryMode,
                data: {
                  index,
                  size,
                  total: page.total,
                  exact: page.exact,
                  returnedCount: sliced.length,
                  list: sliced,
                },
                ...(warnings.length > 0 ? { warnings } : {}),
                outputTruncated,
              };
            },
            maxBytes,
          );
          return withUncheckedWarning(payload, model);
        }

        if (queryMode === 'cursor') {
          if (
            descriptor.record.paging.length > 0 &&
            !descriptor.record.paging.includes('cursor')
          ) {
            return toToolJsonValue(
              toolError(
                'unsupported',
                `Model "${target.context}.${target.name}" does not support cursor queries. Supported paging modes: ${descriptor.record.paging.join(', ')}.`,
                {
                  hints: [
                    `Switch mode to one of: ${descriptor.record.paging.join(', ')} (or use mode: "list" / "single" / "count").`,
                  ],
                },
              ),
            );
          }
          const size = clampSize(
            paginationRaw?.size,
            defaultSize,
            maxSize,
            descriptor.limits.maxPageSize,
          );
          const cursor =
            typeof paginationRaw?.cursor === 'string'
              ? paginationRaw.cursor
              : undefined;
          const page = await client.cursor(
            cursorQuery({
              filter: effectiveFilter,
              sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
              projection: projParsed.projection,
              size,
              cursor,
            }),
            requestOptions,
          );
          const rows = page.list.map(row =>
            redactToolValue(toToolJsonValue(row), confidential),
          );
          const { payload } = truncateListToBudget(
            rows,
            (sliced, outputTruncated) => {
              const warnings = buildQueryWarnings({
                outputTruncated,
                redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
              });
              return {
                ok: true,
                service: serviceName,
                target,
                mode: queryMode,
                data: {
                  size,
                  nextCursor: page.nextCursor,
                  returnedCount: sliced.length,
                  list: sliced,
                },
                ...(warnings.length > 0 ? { warnings } : {}),
                outputTruncated,
              };
            },
            maxBytes,
          );
          return withUncheckedWarning(payload, model);
        }

        // mode === 'list' or mode === 'events'
        const limit = clampSize(
          paginationRaw?.size,
          defaultSize,
          maxSize,
          descriptor.limits.maxListSize,
        );
        const listRes = await client.list(
          listQuery({
            filter: effectiveFilter,
            sort: sortParsed.sort ? [...sortParsed.sort] : undefined,
            projection: projParsed.projection,
            limit,
          }),
          requestOptions,
        );
        const rows = listRes.list.map(row =>
          redactToolValue(toToolJsonValue(row), confidential),
        );
        const { payload } = truncateListToBudget(
          rows,
          (sliced, outputTruncated) => {
            const warnings = buildQueryWarnings({
              outputTruncated,
              limited: listRes.limited,
              limit,
              redacted: containsRedactedMarker(sliced, REDACTED_VALUE),
            });
            return {
              ok: true,
              service: serviceName,
              target: { ...target, kind: effectiveKind },
              mode: queryMode,
              data: {
                limit,
                limited: listRes.limited,
                returnedCount: sliced.length,
                list: sliced,
              },
              ...(warnings.length > 0 ? { warnings } : {}),
              outputTruncated,
            };
          },
          maxBytes,
        );
        return withUncheckedWarning(payload, model);
}
