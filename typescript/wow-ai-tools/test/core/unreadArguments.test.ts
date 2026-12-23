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
/** What a call gives and its tool does not read is refused by name; the rest says nothing. */

import { describe, expect, it } from 'vitest';
import {
  allOf,
  holdsNoCondition,
  onlyMembers,
  saysNothing,
  unreadRefusal,
} from '../../src/core/unreadArguments.js';

describe('what a value asks', () => {
  it.each([
    [undefined],
    [null],
    [false],
    [''],
    [' '],
    [[]],
    [{}],
    [{ size: null, cursor: '' }],
  ])('%j asks nothing', value => {
    expect(saysNothing(value)).toBe(true);
  });

  it.each([[true], [0], ['a'], [[null]], [{ size: 1 }]])(
    '%j asks something',
    value => {
      expect(saysNothing(value)).toBe(false);
    },
  );
});

describe('a filter without a condition', () => {
  it.each([
    [{}],
    [{ op: 'and', children: [] }],
    [{ logic: 'OR', operands: null }],
    [{ op: 'and', conditions: [] }],
    [{ op: 'match-all' }],
    [{ mode: 'merge', op: 'and', children: [] }],
  ])('%j holds none', filter => {
    expect(holdsNoCondition(filter)).toBe(true);
  });

  it.each([
    [{ op: 'match-none' }],
    [{ mode: 'replace', conditions: [] }],
    [{ op: 'eq', field: 'a', value: 1 }],
    ['status = PAID'],
  ])('%j says something', filter => {
    expect(holdsNoCondition(filter)).toBe(false);
  });
});

describe('the arguments a tool does not read', () => {
  const reads = onlyMembers({
    ...allOf('a', 'toString2'),
    page: value => value === 1,
  });
  const refused = (given: unknown) =>
    unreadRefusal('it', [{ name: '', given, reads }]);

  it('reads its members, and one at the value it answers for anyway', () => {
    expect(refused({ a: 'x', page: 1, b: null })).toBeUndefined();
  });

  it('names every other, a name each object inherits too', () => {
    expect(refused({ page: 2, b: 1, constructor: 1 })).toBe(
      'it does not read "page", "b", "constructor". Passed over, the answer could be to another question, so nothing was done.',
    );
  });

  it('says where a member stands, and the way out once for those that share it', () => {
    expect(
      unreadRefusal('it', [
        { name: '', given: { b: 1 }, reads },
        {
          name: 'in',
          given: { c: 1, d: 1 },
          reads,
          instead: () => 'write a',
        },
        { name: 'none', given: 'text', reads },
      ]),
    ).toBe(
      'it does not read "b"; "c" of in, "d" of in: write a. Passed over, the answer could be to another question, so nothing was done.',
    );
  });
});
