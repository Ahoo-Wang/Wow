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

import type { RequestOptions, Snapshot } from "@ahoo-wang/wow-client";
import {
  filter,
  type CursorPage,
  type CursorQuery,
  type FieldSort,
} from "@ahoo-wang/wow-client/dsl";
import { readPages, type PagesRead } from "./readPages";

/**
 * The pages a whole list is read in at most: past them, the list is cut.
 * The service sizes each page (100 rows unless it configures another).
 */
export const READS_PER_LIST = 20;

/** The ids one query by ids names at most: well under the service's list and filter bounds (1000 each). */
export const IDS_PER_READ = 200;

/** A snapshot query that pages through its records. */
export interface SnapshotCursor<S, FIELDS extends string> {
  cursor(
    query: CursorQuery<FIELDS>,
    options?: RequestOptions,
  ): Promise<CursorPage<Snapshot<S>>>;
}

/**
 * Every record a snapshot query matches, in `sort`, page by page through
 * the service's cursor: the service orders the records, appends a unique
 * field to the sort, and starts each page where the one before ended. At
 * most {@link READS_PER_LIST} pages: a list longer than that is `cut`, its
 * rows the first in `sort`.
 *
 * A record whose sorted field changes while the list is read can move
 * across a page: one moved past the page it was read in comes again, and is
 * kept once, where it was first read; one moved before the page being read
 * is not read this time. The page's next read shows it.
 */
export function readWholeList<S, FIELDS extends string>(
  records: SnapshotCursor<S, FIELDS>,
  sort: FieldSort<FIELDS>[],
  signal: AbortSignal,
): Promise<PagesRead<Snapshot<S>>> {
  const read = readPages<Snapshot<S>, string>(
    async (cursor, signal) => {
      const page = await records.cursor(
        { filter: filter.matchAll(), sort, ...(cursor === undefined ? {} : { cursor }) },
        { signal },
      );
      return { rows: page.list, next: page.nextCursor ?? undefined };
    },
    READS_PER_LIST,
    signal,
  );
  return read.then(({ rows, cut }) => {
    const seen = new Set<string>();
    return {
      rows: rows.filter((row) => !seen.has(row.aggregateId) && Boolean(seen.add(row.aggregateId))),
      cut,
    };
  });
}
