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

import { filter } from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it, vi } from 'vitest';
import { scopedSource, snapshotSource, type ViewSource } from '../src/index.js';
import { recordSource, type RecordSource } from '../src/runtime/source.js';

// A source that wraps another answers every optional member of the port as
// its base does, and leaves out what its base leaves out (#9118).

/** The optional members of a port, read off its type. */
type OptionalKeys<T> = {
  [K in keyof T]-?: object extends Pick<T, K> ? K : never;
}[keyof T];

/**
 * Every optional member of `ViewSource` and `RecordSource`. A member added
 * to either port and missing here fails the type check of this file
 * (`test:type`), and once listed, every wrapper below that does not forward
 * it fails its row.
 */
const OPTIONAL = ['describe', 'readsNumberExactly'] as const;
type Listed = (typeof OPTIONAL)[number];
type Unlisted = Exclude<
  OptionalKeys<ViewSource> | OptionalKeys<RecordSource>,
  Listed
>;
const everyOptionalMemberListed: [Unlisted] extends [never] ? true : false =
  true;

/** What each optional member is asked with, and what the base answers. */
const ASKED: { [K in Listed]: { args: unknown[]; answer: unknown } } = {
  describe: {
    args: ['v1', { signal: new AbortController().signal }],
    answer: Promise.resolve({ notModified: true, version: 'v1' }),
  },
  readsNumberExactly: { args: ['state.id'], answer: true },
};

function base(withOptional: boolean): ViewSource {
  const source: Record<string, unknown> = {
    paged: vi.fn(async () => ({ total: 0, exact: true, list: [] })),
    cursor: vi.fn(async () => ({ list: [], nextCursor: null })),
    aggregate: vi.fn(async () => ({ rows: [] })),
  };
  if (withOptional)
    for (const key of OPTIONAL)
      source[key] = vi.fn(function (this: unknown) {
        // Bound to its base: a client's member reads its own fields.
        expect(this).toBe(source);
        return ASKED[key].answer;
      });
  return source as unknown as ViewSource;
}

const WRAPPERS: [string, (source: ViewSource) => ViewSource | RecordSource][] =
  [
    ['scopedSource', source => scopedSource(source, filter.matchAll())],
    [
      'scopedSource, scope per call',
      source => scopedSource(source, () => undefined),
    ],
    ['snapshotSource', source => snapshotSource(source)],
    [
      'snapshotSource, full records and a normalizer',
      source =>
        snapshotSource(source, {
          fullRecords: true,
          normalizeRecord: record => record,
        }),
    ],
    ['recordSource', recordSource],
  ];

describe('a source that wraps another', () => {
  it('lists every optional member of the port', () => {
    expect(everyOptionalMemberListed).toBe(true);
  });

  describe.each(WRAPPERS)('%s', (_, wrap) => {
    it.each(OPTIONAL)('answers %s as its base does', key => {
      const source = base(true);
      const wrapped = wrap(source) as unknown as Record<
        string,
        (...args: unknown[]) => unknown
      >;
      const { args, answer } = ASKED[key];
      expect(wrapped[key]).toBeTypeOf('function');
      expect(wrapped[key]!(...args)).toBe(answer);
      expect(source[key]).toHaveBeenCalledWith(...args);
    });

    it.each(OPTIONAL)('leaves %s out where its base has none', key => {
      expect(wrap(base(false))).not.toHaveProperty(key);
    });
  });

  it.each(WRAPPERS)(
    '%s reads exactly what its base reads exactly, and nothing else',
    (_, wrap) => {
      const exact = new Set(['state.id']);
      const source = {
        ...base(false),
        readsNumberExactly: (path: string) => exact.has(path),
      };
      const wrapped = wrap(source);
      expect(wrapped.readsNumberExactly?.('state.id')).toBe(true);
      expect(wrapped.readsNumberExactly?.('state.amount')).toBe(false);
    },
  );
});
