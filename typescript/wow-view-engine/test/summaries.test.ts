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

import { describe, expect, it } from 'vitest';
import { toSummary, type ViewInstanceSummary } from '../src/model/instance.js';
import { SummaryCache } from '../src/runtime/summaries.js';
import { deferred, savedInstance } from './fixtures.js';

/**
 * The cache the engine consults before the store for a command it was given
 * only an id of. Its rules used to be four lines spread over `ViewEngine`;
 * they are one module and this suite now (A8).
 */
/** One listing of `stored`, answered at once. */
function listed(cache: SummaryCache, stored: ViewInstanceSummary[]) {
  return cache.listing('orders', [], () => Promise.resolve({ stored }));
}

describe('SummaryCache', () => {
  it('knows nothing it was never told', () => {
    expect(new SummaryCache().get('missing')).toBeUndefined();
  });

  it('remembers a whole listing at once', async () => {
    const cache = new SummaryCache();
    const one = toSummary(savedInstance({ id: 'one', title: 'One' }));
    const two = toSummary(savedInstance({ id: 'two', title: 'Two' }));

    await listed(cache, [one, two]);

    expect(cache.get('one')).toEqual(one);
    expect(cache.get('two')).toEqual(two);
  });

  /**
   * A write confirms an instance, not a summary, and what the next command
   * needs off it is the revision it must write against. Keeping the one the
   * listing carried would send every save after the first against a revision
   * the store has already moved past.
   */
  it('takes the summary of a confirmed write, revision and all', async () => {
    const cache = new SummaryCache();
    await listed(cache, [
      toSummary(savedInstance({ id: 'one', revision: '1' })),
    ]);

    cache.note(savedInstance({ id: 'one', title: 'Renamed', revision: '2' }));

    expect(cache.get('one')).toMatchObject({ title: 'Renamed', revision: '2' });
  });

  it('forgets a view that was deleted', async () => {
    const cache = new SummaryCache();
    await listed(cache, [toSummary(savedInstance({ id: 'one' }))]);

    cache.drop('one');

    expect(cache.get('one')).toBeUndefined();
  });

  it('is unmoved by a delete of something it never held', async () => {
    const cache = new SummaryCache();
    const kept = toSummary(savedInstance({ id: 'one' }));
    await listed(cache, [kept]);

    cache.drop('another');

    expect(cache.get('one')).toEqual(kept);
  });

  /**
   * #5545: a listing that was out while this engine confirmed a write, or a
   * delete, does not put back what it said before them: the view is listed
   * and kept as it is known now, or not at all once deleted.
   */
  describe('a listing that was out while a write landed', () => {
    it('keeps the summary a write confirmed, and lists it so', async () => {
      const cache = new SummaryCache();
      const answer = deferred<{ stored: ViewInstanceSummary[] }>();
      const listing = cache.listing('orders', [], () => answer.promise);
      cache.note(savedInstance({ id: 'one', title: 'One', revision: '2' }));
      answer.resolve({
        stored: [
          toSummary(savedInstance({ id: 'one', title: 'Mine', revision: '1' })),
          toSummary(savedInstance({ id: 'two', revision: '1' })),
        ],
      });

      const { items } = await listing;

      expect(items.map(item => [item.id, item.revision])).toEqual([
        ['one', '2'],
        ['two', '1'],
      ]);
      expect(cache.get('one')).toMatchObject({ title: 'One', revision: '2' });
    });

    it('leaves out a view deleted while it was out', async () => {
      const cache = new SummaryCache();
      const answer = deferred<{ stored: ViewInstanceSummary[] }>();
      const listing = cache.listing('orders', [], () => answer.promise);
      cache.drop('one');
      answer.resolve({ stored: [toSummary(savedInstance({ id: 'one' }))] });

      expect((await listing).items).toEqual([]);
      expect(cache.get('one')).toBeUndefined();
    });

    it('lets a listing issued later, landing first, stand over an earlier one', async () => {
      const cache = new SummaryCache();
      const earlier = deferred<{ stored: ViewInstanceSummary[] }>();
      const later = deferred<{ stored: ViewInstanceSummary[] }>();
      const first = cache.listing('orders', [], () => earlier.promise);
      const second = cache.listing('orders', [], () => later.promise);
      later.resolve({
        stored: [toSummary(savedInstance({ id: 'one', revision: '3' }))],
      });
      await second;
      earlier.resolve({
        stored: [toSummary(savedInstance({ id: 'one', revision: '2' }))],
      });

      expect((await first).items[0]?.revision).toBe('3');
      expect(cache.get('one')?.revision).toBe('3');
    });

    it('keeps the store’s failure beside what it lists', async () => {
      const cache = new SummaryCache();
      const failed = { code: 'view.list.failed' };
      expect(
        await cache.listing('orders', [], () =>
          Promise.resolve({ stored: [], failed }),
        ),
      ).toEqual({ items: [], failed });
    });
  });

  /**
   * RT-03: a retry answers what its first attempt left, which may be older
   * than what was read since. Revisions are opaque, so which is newer cannot
   * be told: neither is written against, and the next command asks the store.
   */
  describe('a write that lands on a view read since', () => {
    const at = (revision: string) => savedInstance({ id: 'one', revision });
    const cached = async (revision: string) => {
      const cache = new SummaryCache();
      await listed(cache, [toSummary(at(revision))]);
      return cache;
    };

    it.each([
      ['the revision it was written from', '1'],
      ['the revision it landed as', '2'],
    ])('is remembered over %s', async (_, held) => {
      const cache = await cached(held);
      cache.note(at('2'), '1');
      expect(cache.get('one')?.revision).toBe('2');
    });

    it('is remembered where nothing was known of the view', () => {
      const cache = new SummaryCache();
      cache.note(at('2'), '1');
      expect(cache.get('one')?.revision).toBe('2');
    });

    it('leaves nothing to write against where the view had moved on', async () => {
      const cache = await cached('9');
      cache.note(at('2'), '1');
      expect(cache.get('one')).toBeUndefined();
      // Not known is not gone: its place in the preferences is kept.
      expect(cache.gone('orders')).toBeUndefined();
    });

    it('still lists the view, as a listing out meanwhile read it, and remembers none of it', async () => {
      const cache = await cached('9');
      const page = deferred<{ stored: ViewInstanceSummary[] }>();
      const listing = cache.listing('orders', [], () => page.promise);
      cache.note(at('2'), '1');
      const read = toSummary(at('9'));
      page.resolve({ stored: [read] });

      expect((await listing).items).toEqual([read]);
      expect(cache.get('one')).toBeUndefined();
    });

    it('is not remembered where a create is answered after it moved on', async () => {
      const cache = await cached('2');
      cache.note(at('1'), null);
      expect(cache.get('one')).toBeUndefined();
      for (const held of [new SummaryCache(), await cached('1')]) {
        held.note(at('1'), null);
        expect(held.get('one')?.revision).toBe('1');
      }
    });

    it('takes what a conflict told late over what it was written from alone', async () => {
      const known = await cached('1');
      known.note(at('2'), '1', true);
      expect(known.get('one')?.revision).toBe('2');

      const cache = await cached('3');
      cache.note(at('2'), '1', true);
      expect(cache.get('one')).toBeUndefined();
      // Nor by a second one settled after it: nobody can say yet.
      cache.note(at('2'), '1', true);
      expect(cache.get('one')).toBeUndefined();
    });

    it('is known again by the next listing', async () => {
      const cache = await cached('9');
      cache.note(at('2'), '1');
      await listed(cache, [toSummary(at('9'))]);
      expect(cache.get('one')?.revision).toBe('9');
    });

    it.each([
      ['deleted', (cache: SummaryCache) => cache.drop('one', 'orders'), 0],
      ['written again', (cache: SummaryCache) => cache.note(at('3'), '9'), 1],
    ])(
      'is no longer in doubt once %s, for a listing out before either',
      async (_, settle, count) => {
        const cache = await cached('9');
        const page = deferred<{ stored: ViewInstanceSummary[] }>();
        const listing = cache.listing('orders', [], () => page.promise);
        cache.note(at('2'), '1');
        settle(cache);
        page.resolve({ stored: [toSummary(at('9'))] });

        const { items } = await listing;
        expect(items).toHaveLength(count);
        expect(items.map(item => item.revision)).toEqual(
          count === 0 ? [] : ['3'],
        );
      },
    );
  });

  it('tells a revision not known now from a view never met', async () => {
    const at = (revision: string) => savedInstance({ id: 'one', revision });
    const cache = new SummaryCache();
    expect(cache.knownRevision('one')).toBeUndefined();
    await listed(cache, [toSummary(at('3'))]);
    expect(cache.knownRevision('one')).toBe('3');
    // Left open by a write that landed on a view read since.
    cache.note(at('2'), '1');
    expect(cache.knownRevision('one')).toBeNull();
    cache.note(at('4'), '3');
    expect(cache.knownRevision('one')).toBe('4');
    cache.drop('one', 'orders');
    expect(cache.knownRevision('one')).toBeNull();
    expect(cache.knownRevision('two')).toBeUndefined();
    cache.forget();
    expect(cache.knownRevision('one')).toBeUndefined();
  });

  /** What a preferences write may leave out: only a view deleted through this engine. */
  describe('the views it knows are gone', () => {
    const one = toSummary(savedInstance({ id: 'one' }));

    it('never marks views gone from list absence alone', async () => {
      const cache = new SummaryCache();
      await listed(cache, [one]);
      expect(cache.gone('orders')).toBeUndefined();
      await listed(cache, []);
      expect(cache.gone('orders')).toBeUndefined();
    });

    it('records a view deleted through drop and ignores system: ids', () => {
      const cache = new SummaryCache();
      cache.drop('one', 'orders');
      cache.drop('system:orders:all', 'orders');
      expect(cache.gone('orders')).toEqual(new Set(['one']));
      expect(cache.gone('customers')).toBeUndefined();
    });

    it('no longer includes a view met again via noteSeen, note, or listing, and clears on forget', async () => {
      const cache = new SummaryCache();
      for (const meet of [
        () => cache.noteSeen('orders', 'one'),
        () => cache.note(savedInstance({ id: 'one' })),
        () => listed(cache, [one]),
      ]) {
        cache.drop('one', 'orders');
        expect(cache.gone('orders')).toEqual(new Set(['one']));
        await meet();
        expect(cache.gone('orders')).toBeUndefined();
      }
      cache.drop('one', 'orders');
      cache.forget();
      expect(cache.gone('orders')).toBeUndefined();
    });
  });
});
