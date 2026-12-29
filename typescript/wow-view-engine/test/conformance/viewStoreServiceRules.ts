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
 * The view store service's rules the port's stores answer alike: what the
 * Wow view store service (`platform/view-store`) refuses or records nothing
 * for, which `MemoryViewStore` answers as it does, so a test on the memory
 * sees what production gives (#7067, D482 ⑧), a call whose signal is
 * aborted, which reaches nothing, the page bound of a list
 * across the system views (#7041), and a revision no store issued, which
 * `WowViewStore` refuses unsent (#7301). Run beside the port's suite
 * (`viewStoreConformance.ts`) by every subject that stands for the service:
 * `MemoryViewStore` here, **WowViewStore** on the store's fake service and
 * on the real one (`typescript/integration-test`).
 */

import { describe, expect, it } from 'vitest';
import type {
  ViewConfig,
  ViewInstance,
  ViewScope,
} from '../../src/model/index.js';
import {
  ALICE,
  everyView,
  freshDefinition,
  ids,
  recordConfig,
  refusal,
  type ViewStoreConformance,
  write,
} from './viewStoreConformance.js';

/**
 * Revisions no store issues: not a count (`'0'`, `'1'`, …), a leading zero
 * included, which a store that reads the version as a number would take
 * for another revision's.
 */
const UNISSUED = ['not-a-revision', '01', '1.0', '+1', '-1', ''];

/**
 * An order whose preferences, nothing else set, are `bytes` of JSON as the
 * service measures them (`ViewPreferences.sizeProblem`): 1010 ids of about
 * 240 characters, and one whose characters are three bytes each.
 */
function orderMeasuring(definitionId: string, bytes: number): string[] {
  const jsonBytes = (value: unknown) =>
    new TextEncoder().encode(JSON.stringify(value)).length;
  const bare = jsonBytes({
    definitionId,
    order: ['订单'],
    defaultInstanceId: null,
    autoRun: null,
    lastTabs: null,
  });
  const count = 1010;
  // Each id brings its two quotes and a comma.
  const left = bytes - bare - count * 3;
  return [
    '订单',
    ...Array.from({ length: count }, (_, i) =>
      `v-${i}-`.padEnd(
        Math.floor(left / count) + (i < left % count ? 1 : 0),
        'x',
      ),
    ),
  ];
}

/** Registers the service's rules for one subject, in one `describe`. */
export function describeViewStoreServiceRules(
  subject: ViewStoreConformance,
): void {
  const { capabilities } = subject;
  const own: ViewScope = capabilities.personalViews ? 'personal' : 'shared';

  async function setup() {
    const open = await subject.connect();
    const definitionId = freshDefinition();
    const alice = open(ALICE);
    const create = (title: string, scope: ViewScope = own) =>
      alice.create(
        { definitionId, title, scope, config: recordConfig() },
        write(),
      );
    return { alice, definitionId, create };
  }

  describe(`ViewStore conformance, the view store service's rules: ${subject.name}`, () => {
    it('answers a rename to the title the view has with the view as it is, its revision unmoved', async () => {
      // View.onRename records nothing for the title the view has.
      const { alice, create } = await setup();
      const made = await create('Closed orders');
      const renamed = await alice.rename(
        made.id,
        ' Closed orders ',
        made.revision,
        write(),
      );
      expect(renamed.revision).toBe(made.revision);
      // A writer holding the revision read before still writes.
      const saved = await alice.save(
        made.id,
        recordConfig(50),
        made.revision,
        write(),
      );
      expect(saved.revision).not.toBe(made.revision);
    });

    it('answers preferences set to what is stored with them as they are, their revision unmoved', async () => {
      // ViewPreferences.onSet records nothing for what is stored, treating
      // omitted and empty lastTabs as equivalent.
      const { alice, definitionId, create } = await setup();
      const made = await create('Mine');
      const first = await alice.setPreferences(
        definitionId,
        { order: [made.id], defaultInstanceId: null, revision: '0' },
        write(),
      );
      const again = await alice.setPreferences(
        definitionId,
        { ...first },
        write(),
      );
      expect(again.revision).toBe(first.revision);
      const emptyTabs = await alice.setPreferences(
        definitionId,
        { ...first, lastTabs: {} },
        write(),
      );
      expect(emptyTabs.revision).toBe(first.revision);
      expect(emptyTabs.lastTabs).toBeUndefined();
      const withTab = await alice.setPreferences(
        definitionId,
        { ...first, lastTabs: { [made.id]: 'tab-1', b: 'tab-2' } },
        write(),
      );
      expect(withTab.revision).not.toBe(first.revision);
      const reorderedKeys = await alice.setPreferences(
        definitionId,
        { ...withTab, lastTabs: { b: 'tab-2', [made.id]: 'tab-1' } },
        write(),
      );
      expect(reorderedKeys.revision).toBe(withTab.revision);
      const clearedWithEmpty = await alice.setPreferences(
        definitionId,
        { ...withTab, lastTabs: {} },
        write(),
      );
      expect(clearedWithEmpty.revision).not.toBe(withTab.revision);
      expect(clearedWithEmpty.lastTabs).toBeUndefined();
      expect(await alice.getPreferences(definitionId)).toEqual(
        clearedWithEmpty,
      );
      const clearedWithNone = await alice.setPreferences(
        definitionId,
        {
          order: clearedWithEmpty.order,
          defaultInstanceId: clearedWithEmpty.defaultInstanceId,
          revision: clearedWithEmpty.revision,
        },
        write(),
      );
      expect(clearedWithNone.revision).toBe(clearedWithEmpty.revision);
      const changed = await alice.setPreferences(
        definitionId,
        { ...clearedWithNone, defaultInstanceId: made.id },
        write(),
      );
      expect(changed.revision).not.toBe(clearedWithNone.revision);
    });

    it('refuses preferences outside the service bounds as INVALID', async () => {
      const { alice, definitionId } = await setup();
      const long = 'x'.repeat(257);
      const tooManyOrder = Array.from({ length: 6001 }, (_, i) => `v-${i}`);
      const tooManyTabs = Object.fromEntries(
        Array.from({ length: 6001 }, (_, i) => [`b-${i}`, 't-1']),
      );
      const oversizedOrder = Array.from(
        { length: 1200 },
        (_, i) => `v-${i}-${'x'.repeat(220)}`,
      );
      for (const bad of [
        { order: tooManyOrder, defaultInstanceId: null, revision: '0' },
        { order: ['a', ' '], defaultInstanceId: null, revision: '0' },
        { order: ['\u001F'], defaultInstanceId: null, revision: '0' },
        { order: ['\u00A0'], defaultInstanceId: null, revision: '0' },
        { order: ['a', 'a'], defaultInstanceId: null, revision: '0' },
        { order: [long], defaultInstanceId: null, revision: '0' },
        { order: oversizedOrder, defaultInstanceId: null, revision: '0' },
        { order: [], defaultInstanceId: ' ', revision: '0' },
        { order: [], defaultInstanceId: long, revision: '0' },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: tooManyTabs,
          revision: '0',
        },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: { ' ': 't-1' },
          revision: '0',
        },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: { [long]: 't-1' },
          revision: '0',
        },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'b-1': ' ' },
          revision: '0',
        },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'b-1': long },
          revision: '0',
        },
        {
          order: ['a', null as unknown as string],
          defaultInstanceId: null,
          revision: '0',
        },
        {
          order: [],
          defaultInstanceId: null,
          lastTabs: { 'b-1': null as unknown as string },
          revision: '0',
        },
      ]) {
        await refusal(
          alice.setPreferences(definitionId, bad, write()),
          'INVALID',
        );
      }
      for (const control of [
        '\u0000',
        '\u0001',
        '\u007f',
        '\u0085',
        '\u009f',
      ]) {
        await refusal(
          alice.setPreferences(
            `${definitionId}${control}`,
            { order: [], defaultInstanceId: null, revision: '0' },
            write(),
          ),
          'INVALID',
        );
      }
      expect(await alice.getPreferences(definitionId)).toMatchObject({
        order: [],
        defaultInstanceId: null,
        revision: '0',
      });
      // Control characters are refused only on a preferences' definitionId, not on order ids or a view's definitionId.
      const withTabs = await alice.setPreferences(
        definitionId,
        {
          order: ['\uFEFF', 'a\u0001b'],
          defaultInstanceId: null,
          lastTabs: { 'b-1': 't-1' },
          revision: '0',
        },
        write(),
      );
      expect(withTabs.order).toEqual(['\uFEFF', 'a\u0001b']);
      // Adding an absent key with a null value on an update must be refused, leaving stored preferences unchanged.
      await refusal(
        alice.setPreferences(
          definitionId,
          {
            ...withTabs,
            lastTabs: {
              'b-1': 't-1',
              ' ': null as unknown as string,
              [long]: null as unknown as string,
            },
          },
          write(),
        ),
        'INVALID',
      );
      expect(await alice.getPreferences(definitionId)).toEqual(withTabs);
      const controlView = await alice.create(
        {
          definitionId: `${definitionId}\u0001`,
          title: 'Control definition',
          scope: own,
          config: recordConfig(),
        },
        write(),
      );
      expect(controlView.definitionId).toBe(`${definitionId}\u0001`);
    });

    it('holds preferences to the byte of their JSON, and only to what a write changes', async () => {
      const { alice, definitionId } = await setup();
      const limit = 240 * 1024;
      await refusal(
        alice.setPreferences(
          definitionId,
          {
            order: orderMeasuring(definitionId, limit + 1),
            defaultInstanceId: null,
            revision: '0',
          },
          write(),
        ),
        'INVALID',
      );
      const full = await alice.setPreferences(
        definitionId,
        {
          order: orderMeasuring(definitionId, limit),
          defaultInstanceId: null,
          revision: '0',
        },
        write(),
      );
      // The order is as stored, so another member may still take it over.
      const chosen = await alice.setPreferences(
        definitionId,
        { ...full, defaultInstanceId: '订单' },
        write(),
      );
      expect(chosen.defaultInstanceId).toBe('订单');
      // A stale revision is told before what is wrong with the body.
      await refusal(
        alice.setPreferences(definitionId, { ...full, order: [' '] }, write()),
        'CONFLICT',
      );
    });

    it('refuses a config whose kind is no view kind, and a blank definition id, as INVALID', async () => {
      // ViewConfigs.problemOf and definitionProblem.
      const { alice, definitionId } = await setup();
      const chart = {
        ...recordConfig(),
        kind: 'chart',
      } as unknown as ViewConfig;
      await refusal(
        alice.create(
          { definitionId, title: 'Chart', scope: own, config: chart },
          write(),
        ),
        'INVALID',
      );
      await refusal(
        alice.create(
          {
            definitionId: '  ',
            title: 'Nowhere',
            scope: own,
            config: recordConfig(),
          },
          write(),
        ),
        'INVALID',
      );
      await refusal(
        alice.create(
          {
            definitionId: '\u001F',
            title: 'Control blank',
            scope: own,
            config: recordConfig(),
          },
          write(),
        ),
        'INVALID',
      );
      const bomView = await alice.create(
        {
          definitionId: '\uFEFF',
          title: 'BOM definition',
          scope: own,
          config: recordConfig(),
        },
        write(),
      );
      expect(bomView.definitionId).toBe('\uFEFF');
    });

    it('refuses a list cursor it did not issue as INVALID', async () => {
      const { alice, definitionId } = await setup();
      await refusal(
        alice.list(definitionId, { cursor: 'not-a-cursor' }),
        'INVALID',
      );
    });

    it('refuses a call whose signal is aborted as UNAVAILABLE, and writes nothing', async () => {
      // WowViewStore hands the signal to fetch: such a call never reaches
      // the service, and a request that reached nothing is UNAVAILABLE.
      const { alice, definitionId, create } = await setup();
      const made = await create('Kept');
      const renaming = write();
      const renamed = await alice.rename(
        made.id,
        'Kept again',
        made.revision,
        renaming,
      );
      const preferences = await alice.setPreferences(
        definitionId,
        { order: [made.id], defaultInstanceId: null, revision: '0' },
        write(),
      );
      const signal = AbortSignal.abort(new Error('The host left the page'));
      const aborted = { ...write(), signal };
      const calls: [string, () => Promise<unknown>][] = [
        ['get', () => alice.get(made.id, { signal })],
        ['list', () => alice.list(definitionId, { signal })],
        [
          'getPreferences',
          () => alice.getPreferences(definitionId, { signal }),
        ],
        [
          'create',
          () =>
            alice.create(
              {
                definitionId,
                title: 'Never',
                scope: own,
                config: recordConfig(),
              },
              aborted,
            ),
        ],
        [
          'save',
          () =>
            alice.save(made.id, recordConfig(50), renamed.revision, aborted),
        ],
        [
          'rename',
          () => alice.rename(made.id, 'Gone', renamed.revision, aborted),
        ],
        // A replay of a write that landed is sent again: it is no answer
        // the store may give without asking the service.
        [
          'rename replayed',
          () =>
            alice.rename(made.id, 'Kept again', made.revision, {
              ...renaming,
              signal,
            }),
        ],
        ['delete', () => alice.delete(made.id, renamed.revision, aborted)],
        [
          'setPreferences',
          () =>
            alice.setPreferences(
              definitionId,
              { ...preferences, defaultInstanceId: made.id },
              aborted,
            ),
        ],
      ];
      if (capabilities.changeAudience && alice.changeAudience) {
        const changeAudience = alice.changeAudience.bind(alice);
        const other = own === 'personal' ? 'shared' : 'personal';
        calls.push([
          'changeAudience',
          () => changeAudience(made.id, other, renamed.revision, aborted),
        ]);
      }
      // The port promises the code. What `cause` holds is what the request
      // threw, which WowViewStore's clients do not all throw alike (the
      // preferences' snapshot query wraps the reason in fetcher's
      // ExchangeError), so no cause is asserted.
      for (const [, call] of calls) await refusal(call(), 'UNAVAILABLE');
      const read = await alice.get(made.id);
      expect([read.title, read.revision, read.scope]).toEqual([
        'Kept again',
        renamed.revision,
        own,
      ]);
      expect(
        (await everyView(alice, definitionId)).map(view => view.id),
      ).toEqual([made.id]);
      expect(await alice.getPreferences(definitionId)).toEqual(preferences);
    });

    it('reads a list cursor before the signal: one it did not issue is INVALID, aborted or not', async () => {
      // WowViewStore reads its cursor before it sends anything.
      const { alice, definitionId } = await setup();
      await refusal(
        alice.list(definitionId, {
          cursor: 'not-a-cursor',
          signal: AbortSignal.abort(),
        }),
        'INVALID',
      );
    });

    it('answers an id the service never issues as NOT_FOUND, before it reads the signal', async () => {
      // WowViewStore refuses a reserved or blank id before it sends anything:
      // the service issues neither.
      const { alice, definitionId } = await setup();
      const signal = AbortSignal.abort();
      for (const id of [`system:${definitionId}:declared`, '', '.', '..']) {
        await refusal(alice.get(id), 'NOT_FOUND');
        await refusal(alice.get(id, { signal }), 'NOT_FOUND');
        await refusal(
          alice.rename(id, 'Gone', '1', { ...write(), signal }),
          'NOT_FOUND',
        );
        await refusal(
          alice.delete(id, '1', { ...write(), signal }),
          'NOT_FOUND',
        );
      }
    });

    it.skipIf(
      capabilities.pageSize === undefined || !capabilities.storedSystemViews,
    )('bounds every page by its size, the system views too', async () => {
      const size = capabilities.pageSize!;
      const { alice, definitionId, create } = await setup();
      const made: ViewInstance[] = [];
      // More system views than one page holds, then one of the caller's own.
      for (let at = 0; at <= size; at += 1)
        made.push(await create(`System ${at}`, 'system'));
      made.push(await create('Mine'));

      const first = await alice.list(definitionId);
      expect(first.items.length).toBeLessThanOrEqual(size);
      expect(first.nextCursor).not.toBeNull();
      const listed = ids(await everyView(alice, definitionId)).filter(id =>
        made.some(view => view.id === id),
      );
      expect(listed).toEqual(made.map(view => view.id));
    });

    it('refuses a write at a revision no store issues as INVALID, after NOT_FOUND, and leaves the view as it is', async () => {
      // A personal or shared view's revision is a count, as WowViewStore's is
      // the aggregate's version (D486 ④): any other string is malformed, not
      // stale, and carries no view to merge with (#7301).
      const { alice, create } = await setup();
      const views = [await create('Mine'), await create('Ours', 'shared')];
      for (const made of views)
        for (const revision of UNISSUED) {
          for (const unissued of [
            () => alice.save(made.id, recordConfig(50), revision, write()),
            () => alice.rename(made.id, 'Other', revision, write()),
            () => alice.delete(made.id, revision, write()),
          ]) {
            const failure = await refusal(unissued(), 'INVALID');
            expect(failure.instance, revision).toBeUndefined();
          }
          await refusal(
            alice.rename(`${made.id}-gone`, 'Other', revision, write()),
            'NOT_FOUND',
          );
        }
      for (const made of views) expect(await alice.get(made.id)).toEqual(made);
    });

    it('refuses preferences at a revision no store issues as INVALID, and keeps the ones stored', async () => {
      const { alice, definitionId } = await setup();
      const stored = await alice.setPreferences(
        definitionId,
        { order: ['a'], defaultInstanceId: null, revision: '0' },
        write(),
      );
      for (const revision of UNISSUED) {
        const failure = await refusal(
          alice.setPreferences(
            definitionId,
            { ...stored, order: ['b'], revision },
            write(),
          ),
          'INVALID',
        );
        expect(failure.preferences, revision).toBeUndefined();
      }
      expect(await alice.getPreferences(definitionId)).toEqual(stored);
    });

    it.skipIf(!capabilities.storedSystemViews)(
      "refuses a stored system view's write at another revision as CONFLICT, whatever the string",
      async () => {
        // Its revision is opaque, as the service's hash of its content is.
        const { alice, create } = await setup();
        const made = await create('Platform', 'system');
        for (const revision of ['not-a-revision', '01']) {
          const failure = await refusal(
            alice.rename(made.id, 'Other', revision, write()),
            'CONFLICT',
          );
          expect(failure.instance?.id).toBe(made.id);
        }
        expect(await alice.get(made.id)).toEqual(made);
      },
    );
  });
}
