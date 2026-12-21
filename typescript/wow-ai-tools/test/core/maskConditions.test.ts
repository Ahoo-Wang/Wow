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

/** The one walk that masks the operands of conditions on withheld fields. */

import { describe, expect, it } from 'vitest';
import { maskConditions } from '../../src/core/maskConditions.js';

const secret = (path: string) => path === 'secret';

describe('maskConditions', () => {
  it('reads the fields an arithmetic expression names through its operands', () => {
    expect(
      maskConditions(
        {
          op: 'expression',
          expression: {
            type: 'binary',
            operands: [
              { type: 'field', field: 'plain' },
              { type: 'field', field: 'secret' },
            ],
          },
          comparison: 'gt',
          value: 12,
        },
        secret,
      ),
    ).toMatchObject({ withheld: true });
  });

  it('reads a predicate of an element inside another element by the full path', () => {
    const seen: string[] = [];
    maskConditions(
      {
        op: 'element-match',
        field: 'orders',
        predicate: {
          op: 'element-match',
          field: 'lines',
          predicate: { op: 'search', query: 'mug', fields: [] },
        },
      },
      path => {
        seen.push(path);
        return false;
      },
    );
    expect(seen).toContain('orders.lines');
  });

  it('masks a search inside an element that names no field', () => {
    const said = maskConditions(
      {
        op: 'element-match',
        field: 'lines',
        predicate: { op: 'search', query: 'mug', fields: [] },
      },
      () => false,
      { searchFields: ['plain'] },
    );
    expect(JSON.stringify(said)).not.toContain('mug');
  });

  it('masks a search that names no field where the search fields are not known', () => {
    expect(maskConditions({ op: 'search', query: 'mug' }, () => false)).toEqual(
      { op: 'search', withheld: true },
    );
  });

  it('keeps JSON values, and gives what JSON has none for as null', () => {
    expect(
      maskConditions(
        { a: 1, b: Number.NaN, c: undefined, d: 10n, e: true, f: 'x' },
        () => false,
      ),
    ).toEqual({ a: 1, b: null, d: null, e: true, f: 'x' });
  });
});
