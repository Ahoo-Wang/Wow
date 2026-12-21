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

/**
 * The wait plans of `Wow-Wait` and the scopes of `Wow-Scope`, as the headers
 * spell them.
 */

import { describe, expect, it } from 'vitest';
import {
  formatHop,
  formatScope,
  formatWaitPlan,
  formatWaitTimeout,
  Hop,
  parseHop,
  parseWaitPlan,
  QUERYABLE_SUBSCRIPTION,
  WaitPlan,
} from '../src/index.js';

describe('wait plans', () => {
  it('spells every hop as Wow-Wait reads it, and reads it back', () => {
    const plan = WaitPlan.of(
      Hop.accepted(),
      Hop.committed(),
      Hop.snapshot(),
      Hop.handled('BasketCheckoutSaga.onBasketCheckedOut', 'eshop-basket'),
      Hop.committed('eshop-ordering'),
      Hop.snapshot('eshop-ordering'),
      Hop.handled('OrderProcessSaga.onOrderSubmitted'),
      Hop.accepted('eshop-inventory'),
    );
    const spelled =
      'accepted > committed > snapshot > handled(eshop-basket/BasketCheckoutSaga.onBasketCheckedOut) > committed(eshop-ordering) > snapshot(eshop-ordering) > handled(OrderProcessSaga.onOrderSubmitted) > accepted(eshop-inventory)';
    expect(formatWaitPlan(plan)).toBe(spelled);
    expect(parseWaitPlan(spelled).hops).toEqual(plan.hops);
    expect(
      parseWaitPlan(
        ' committed(ctx) >handled( wow.snapshot ) > handled(snapshot)',
      ).hops,
    ).toEqual([Hop.committed('ctx'), Hop.snapshot(), Hop.handled('snapshot')]);
  });

  it('spells the queryable hop, the store the snapshot queries read, as Wow-Wait reads it', () => {
    expect(formatHop(Hop.queryable())).toBe('queryable');
    expect(formatHop(Hop.queryable('eshop-catalog'))).toBe(
      'queryable(eshop-catalog)',
    );
    expect(
      parseWaitPlan(
        'committed > queryable(eshop-catalog) > handled(wow.queryable)',
      ).hops,
    ).toEqual([
      Hop.committed(),
      Hop.queryable('eshop-catalog'),
      Hop.queryable(),
    ]);
    expect(Hop.queryable().subscription).toBe(QUERYABLE_SUBSCRIPTION);
  });

  it('holds Kotlin WaitPlan constants, a default timeout of 10 seconds, and within', () => {
    expect(WaitPlan.DEFAULT_TIMEOUT).toBe(10_000);
    expect(WaitPlan.DEFAULT).toMatchObject({
      hops: [Hop.snapshot()],
      timeout: 10_000,
      isDefault: true,
    });
    expect(WaitPlan.SNAPSHOT.isDefault).toBe(false);
    expect(formatWaitPlan(WaitPlan.COMMITTED)).toBe('committed');
    expect(formatWaitPlan(WaitPlan.ACCEPTED)).toBe('accepted');
    const within = WaitPlan.COMMITTED.within(3000);
    expect(within.timeout).toBe(3000);
    expect(WaitPlan.COMMITTED.timeout).toBe(10_000);
    expect(WaitPlan.DEFAULT.within(1000).isDefault).toBe(true);
    expect(Object.isFrozen(within)).toBe(true);
  });

  it('refuses what the header cannot carry', () => {
    expect(() => WaitPlan.of()).toThrow(TypeError);
    expect(() => WaitPlan.COMMITTED.within(0)).toThrow(TypeError);
    expect(() => Hop.committed('a b')).toThrow(TypeError);
    expect(() => Hop.handled('x(y)')).toThrow(TypeError);
    expect(() =>
      formatWaitPlan(WaitPlan.of({ stage: 'handled' } as Hop)),
    ).toThrow(TypeError);
    expect(() =>
      formatWaitPlan(
        WaitPlan.of({ stage: 'committed', subscription: 'x' } as Hop),
      ),
    ).toThrow(TypeError);
    for (const value of [
      'committed(',
      'accepted(a(b))',
      '> committed',
      '',
      'shipped',
      'handled',
      'handled(a/b/c)',
      'committed(a b)',
      'committed)',
    ])
      expect(() => parseWaitPlan(value), value).toThrow(TypeError);
    expect(() => parseHop(' committed')).toThrow(TypeError);
    expect(parseHop('committed (ctx)')).toEqual(Hop.committed('ctx'));
  });

  it('refuses what the service refuses before reading a hop: more than 4,096 characters or 32 hops', () => {
    // WaitHeader.MAX_LENGTH and MAX_HOPS of `wow-api` (#6821).
    expect(() => parseWaitPlan(`committed${' '.repeat(4_100)}`)).toThrow(
      'A wait plan is at most 4096 characters; this one has 4109.',
    );
    const hops = (count: number) =>
      Array.from({ length: count }, () => 'committed').join(' > ');
    expect(parseWaitPlan(hops(32)).hops).toHaveLength(32);
    expect(() => parseWaitPlan(hops(33))).toThrow(
      'A wait plan has at most 32 hops; this one has 33.',
    );
  });

  it('reads a hop left open with white space in time linear in its length, as the service does', () => {
    // A pattern whose quantifiers share the white space of a hop left open
    // backtracks over it (#6815); the hop is read in one pass instead.
    const open = `accepted(${' '.repeat(2_000)}x`;
    const started = performance.now();
    expect(() => parseHop(open)).toThrow(TypeError);
    expect(() => parseHop(`accepted${' '.repeat(2_000)}(x`)).toThrow(TypeError);
    // The service's own test gives the same read a 1 s budget.
    expect(performance.now() - started).toBeLessThan(1_000);
  });

  it('spells timeouts in seconds when whole, else milliseconds, and falls back to ISO-8601 past nine digits (#9230)', () => {
    expect(formatWaitTimeout(1)).toBe('1ms');
    expect(formatWaitTimeout(10_000)).toBe('10s');
    expect(formatWaitTimeout(1500)).toBe('1500ms');
    // Boundary of the host's 9-digit short timeout grammar (`^(\d{1,9})(ms|s|m)$`).
    expect(formatWaitTimeout(999_999_999)).toBe('999999999ms');
    expect(formatWaitTimeout(1_000_000_000)).toBe('1000000s');
    expect(formatWaitTimeout(999_999_999_000)).toBe('999999999s');
    // Past nine digits: ISO-8601 duration accepted by `WaitHeader.parseTimeout`.
    expect(formatWaitTimeout(1_000_000_001)).toBe('PT1000000.001S');
    expect(formatWaitTimeout(1_000_000_010)).toBe('PT1000000.01S');
    expect(formatWaitTimeout(1_000_000_500)).toBe('PT1000000.5S');
    expect(formatWaitTimeout(2_592_000_500)).toBe('PT2592000.5S');
    expect(formatWaitTimeout(1_000_000_000_000)).toBe('PT1000000000S');
    expect(formatWaitTimeout(Number.MAX_SAFE_INTEGER)).toBe(
      'PT9007199254740.991S',
    );
    expect(
      formatWaitTimeout(
        WaitPlan.of(Hop.committed()).within(1_000_000_500).timeout,
      ),
    ).toBe('PT1000000.5S');
    for (const invalid of [
      0,
      -1,
      1.5,
      Number.NaN,
      Number.POSITIVE_INFINITY,
      Number.MAX_SAFE_INTEGER + 1,
      1e21,
    ]) {
      expect(() => formatWaitTimeout(invalid), String(invalid)).toThrow(
        TypeError,
      );
    }
  });

  it('rejects hand-built hops whose context or subscription injects wait delimiters (#9897)', () => {
    expect(() =>
      formatHop({ stage: 'committed', context: 'a) > handled(x' }),
    ).toThrow(TypeError);
    expect(() =>
      formatHop({
        stage: 'handled',
        context: 'shop',
        subscription: 'Saga.on) > committed',
      }),
    ).toThrow(TypeError);
    expect(() => formatHop({ stage: 'committed', context: '' })).toThrow(
      TypeError,
    );
  });
});

describe('scopes and segments', () => {
  it('spells Wow-Scope as an RFC 8941 dictionary', () => {
    expect(
      formatScope({ tenantId: 't1', ownerId: 'u"1', spaceId: 's\\1' }),
    ).toBe('tenant="t1", owner="u\\"1", space="s\\\\1"');
    expect(() => formatScope({})).toThrow(TypeError);
  });

  it('spells every tenant as the bare token *, which no other spelling means', () => {
    expect(formatScope({ tenantId: '*' })).toBe('tenant=*');
    expect(formatScope({ tenantId: '*', ownerId: null, spaceId: null })).toBe(
      'tenant=*, owner=?0, space=?0',
    );
    expect(formatScope({ tenantId: '*t1' })).toBe('tenant="*t1"');
  });

  it('spells a member of none as ?0, and leaves out a member left out (#7498)', () => {
    expect(formatScope({ tenantId: 't1' })).toBe('tenant="t1"');
    expect(formatScope({ tenantId: 't1', ownerId: null, spaceId: null })).toBe(
      'tenant="t1", owner=?0, space=?0',
    );
    expect(formatScope({ ownerId: null, spaceId: 's1' })).toBe(
      'owner=?0, space="s1"',
    );
    expect(formatScope({ spaceId: null })).toBe('space=?0');
  });

  it('spells an id a string cannot hold as a Display String (#7700)', () => {
    expect(formatScope({ ownerId: '张三' })).toBe(
      'owner=%"%e5%bc%a0%e4%b8%89"',
    );
    // A quote and a percent sign are escaped, a backslash is itself.
    expect(formatScope({ tenantId: 'é"%\\ x' })).toBe(
      'tenant=%"%c3%a9%22%25\\ x"',
    );
    // No id holds a control character (#7498 review).
    expect(() => formatScope({ spaceId: 'a\tb' })).toThrow(TypeError);
    expect(() => formatScope({ ownerId: 'a\u0085' })).toThrow(TypeError);
    // Every id a string holds is a string, as before.
    expect(formatScope({ ownerId: 'o"neil x' })).toBe('owner="o\\"neil x"');
    // UTF-16 that no UTF-8 encodes is no id a header can name.
    expect(() => formatScope({ ownerId: 'u\uD800' })).toThrow(TypeError);
  });
});
