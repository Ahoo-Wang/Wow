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
 * The view store service's checks `MemoryViewStore` answers as the service
 * does (#7067): those the port's conformance suite leaves to the service's
 * own limits, each as an `INVALID` refusal in the service's words
 * (`ViewConfigs`, `ViewPreferences.problemOf` of `platform/view-store`).
 */

import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  type ViewConfig,
  type ViewInstance,
  type ViewPreferences,
} from '../src/index.js';
import {
  holdsControlCharacter,
  isKotlinBlank,
} from '../src/store/memoryViewRules.js';
import { dashboardConfig, recordConfig } from './fixtures.js';

const LONG_ID = 'x'.repeat(257);
let requests = 0;
const write = () => ({ requestId: `rule-${(requests += 1)}` });

/** What `pending` rejected with, as `code: message`; `resolved` when it did not. */
async function refusalOf(pending: Promise<unknown>): Promise<string> {
  return pending.then(
    () => 'resolved',
    (error: { code?: string; message?: string }) =>
      `${error.code}: ${error.message}`,
  );
}

function create(
  store: MemoryViewStore,
  definitionId: string,
  config: ViewConfig,
) {
  return store.create(
    { definitionId, title: 'A view', scope: 'personal', config },
    write(),
  );
}

describe("MemoryViewStore answers the view store service's checks", () => {
  it('refuses a definition id blank in Kotlin or longer than the service indexes', async () => {
    const store = new MemoryViewStore();
    expect(await refusalOf(create(store, '\u001F', recordConfig()))).toBe(
      "INVALID: A view's definitionId must not be blank.",
    );
    expect(await refusalOf(create(store, '\uFEFF', recordConfig()))).toBe(
      'resolved',
    );
    expect(await refusalOf(create(store, LONG_ID, recordConfig()))).toBe(
      "INVALID: A view's definitionId is longer than 256 characters.",
    );
    expect(
      await refusalOf(create(store, 'x'.repeat(256), recordConfig())),
    ).toBe('resolved');
  });

  it('refuses the panels the service cannot index, on a create and a save', async () => {
    const store = new MemoryViewStore();
    const board = (panels: unknown) =>
      dashboardConfig({ panels: panels as never });
    const cases: [unknown, string][] = [
      ['x', "A view's config panels must be an array."],
      [
        Array.from({ length: 1001 }, () => ({})),
        "A view's config holds 1001 panels; the limit is 1000.",
      ],
      [[1], "Each of a view's config panels must be an object."],
      [[[]], "Each of a view's config panels must be an object."],
      [
        [{ instanceId: 5 }],
        "A panel's instanceId must be a string of at most 256 characters.",
      ],
      [
        [{ opens: LONG_ID }],
        "A panel's opens must be a string of at most 256 characters.",
      ],
      [[{ click: 'x' }], "A panel's click must be an object."],
      [
        [{ click: { instanceId: LONG_ID } }],
        "A panel's click.instanceId must be a string of at most 256 characters.",
      ],
    ];
    for (const [panels, message] of cases)
      expect(await refusalOf(create(store, 'boards', board(panels)))).toBe(
        `INVALID: ${message}`,
      );
    // What it indexes: absent members, null ones, and references it can hold.
    for (const panels of [
      null,
      [],
      [{ instanceId: null, click: null }],
      [{ instanceId: 'a', opens: 'b', click: { instanceId: 'c' } }],
      [{ click: {} }],
    ])
      expect(
        await refusalOf(create(store, 'boards', board(panels))),
        JSON.stringify(panels),
      ).toBe('resolved');
    const made = await create(store, 'boards', board([]));
    expect(
      await refusalOf(store.save(made.id, board([1]), made.revision, write())),
    ).toBe("INVALID: Each of a view's config panels must be an object.");
    expect(
      await refusalOf(
        store.save(
          made.id,
          { kind: 'chart' } as unknown as ViewConfig,
          made.revision,
          write(),
        ),
      ),
    ).toBe(
      "INVALID: A view's config kind must be one of [record, analysis, dashboard].",
    );
  });

  it('refuses preferences of a blank definition, or outside the service bounds', async () => {
    const store = new MemoryViewStore();
    const preferences = (
      overrides: Partial<ViewPreferences> = {},
    ): ViewPreferences => ({
      order: [],
      defaultInstanceId: null,
      revision: '0',
      ...overrides,
    });
    const maxId = 'x'.repeat(256);
    const tooManyOrder = Array.from({ length: 6001 }, (_, i) => `v-${i}`);
    const maxOrder = Array.from({ length: 5999 }, (_, i) => `v-${i}`).concat(
      maxId,
    );
    const tooManyTabs = Object.fromEntries(
      Array.from({ length: 6001 }, (_, i) => [`b-${i}`, 't-1']),
    );
    const oversizedOrder = Array.from(
      { length: 1200 },
      (_, i) => `v-${i}-${'x'.repeat(220)}`,
    );

    expect(
      await refusalOf(store.setPreferences(' ', preferences(), write())),
    ).toBe("INVALID: The preferences' definitionId must not be blank.");
    expect(
      await refusalOf(store.setPreferences('\u001F', preferences(), write())),
    ).toBe("INVALID: The preferences' definitionId must not be blank.");
    expect(
      await refusalOf(store.setPreferences('a\u0001b', preferences(), write())),
    ).toBe(
      "INVALID: The preferences' definitionId holds a control character (\\u0000 to \\u001f, \\u007f to \\u009f): the view store derives the id it is kept under from it, joined to the other parts by \\u0000.",
    );
    expect(
      await refusalOf(
        store.setPreferences('\u0001'.repeat(300), preferences(), write()),
      ),
    ).toBe(
      "INVALID: The preferences' definitionId holds a control character (\\u0000 to \\u001f, \\u007f to \\u009f): the view store derives the id it is kept under from it, joined to the other parts by \\u0000.",
    );
    expect(
      await refusalOf(store.setPreferences(LONG_ID, preferences(), write())),
    ).toBe(
      "INVALID: The preferences' definitionId holds an id longer than 256 characters.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: tooManyOrder }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' order holds 6001 entries; the limit is 6000.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: ['a', ' '] }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' order must not hold a blank id.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: ['\u001F'] }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' order must not hold a blank id.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: ['a', 'b', 'a'] }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' order must not hold duplicate ids.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: ['a', LONG_ID] }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' order holds an id longer than 256 characters.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ defaultInstanceId: ' ' }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' defaultInstanceId must not be blank.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ defaultInstanceId: LONG_ID }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' defaultInstanceId holds an id longer than 256 characters.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ lastTabs: tooManyTabs }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' lastTabs holds 6001 entries; the limit is 6000.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ lastTabs: { ' ': 't-1' } }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' lastTabs must not hold a blank key.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ lastTabs: { [LONG_ID]: 't-1' } }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' lastTabs holds a key longer than 256 characters.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ lastTabs: { 'b-1': ' ' } }),
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' lastTabs must not hold a blank value.");
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ lastTabs: { 'b-1': LONG_ID } }),
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' lastTabs holds a value longer than 256 characters.",
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({ order: oversizedOrder }),
          write(),
        ),
      ),
    ).toMatch(
      /^INVALID: The preferences are \d+ bytes; the limit is 245760\.$/,
    );
    expect(
      await refusalOf(
        store.setPreferences(
          'orders',
          preferences({
            order: maxOrder,
            defaultInstanceId: '\uFEFF',
            lastTabs: { [maxId]: maxId },
          }),
          write(),
        ),
      ),
    ).toBe('resolved');
  });

  it("takes for blank what Kotlin's String.isBlank does, no more and no less", () => {
    // Every UTF-16 unit `Character.isWhitespace(c) || Character.isSpaceChar(c)`
    // answers, which Kotlin's `Char.isWhitespace` is, as JDK 21 lists them.
    const blank = [
      ...[0x0009, 0x000a, 0x000b, 0x000c, 0x000d, 0x001c, 0x001d, 0x001e],
      ...[0x001f, 0x0020, 0x00a0, 0x1680, 0x2000, 0x2001, 0x2002, 0x2003],
      ...[0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200a, 0x2028],
      ...[0x2029, 0x202f, 0x205f, 0x3000],
    ];
    const taken = Array.from({ length: 0x10000 }, (_, code) => code).filter(
      code => isKotlinBlank(String.fromCharCode(code)),
    );
    expect(taken).toEqual(blank);
    expect(isKotlinBlank('')).toBe(true);
    expect(isKotlinBlank(' \u00a0\u001f')).toBe(true);
    expect(isKotlinBlank(' v ')).toBe(false);
  });

  it("takes for control characters what Java's Character.isISOControl does, no more and no less", () => {
    const controls = [
      ...Array.from({ length: 0x20 }, (_, code) => code),
      ...Array.from({ length: 0x21 }, (_, i) => 0x7f + i),
    ];
    const taken = Array.from({ length: 0x10000 }, (_, code) => code).filter(
      code => holdsControlCharacter(String.fromCharCode(code)),
    );
    expect(taken).toEqual(controls);
    expect(holdsControlCharacter('orders')).toBe(false);
    expect(holdsControlCharacter('a\u0001b')).toBe(true);
    expect(holdsControlCharacter('a\u007fb')).toBe(true);
    expect(holdsControlCharacter('a\u0085b')).toBe(true);
    expect(holdsControlCharacter('a\u009fb')).toBe(true);
  });

  it('normalizes empty lastTabs to undefined on write and read, and lets legacy invalid fields survive unrelated updates', async () => {
    const store = new MemoryViewStore({
      preferences: {
        legacy: {
          order: ['a', 'a', ' '],
          defaultInstanceId: ' ',
          lastTabs: { ' ': 't1' },
          revision: '1',
        },
      },
    });
    const createdEmpty = await store.setPreferences(
      'fresh',
      { order: [], defaultInstanceId: null, lastTabs: {}, revision: '0' },
      write(),
    );
    expect(createdEmpty.lastTabs).toBeUndefined();
    expect(await store.getPreferences('fresh')).toEqual(createdEmpty);

    const toggled = await store.setPreferences(
      'legacy',
      {
        order: ['a', 'a', ' '],
        defaultInstanceId: ' ',
        autoRun: false,
        lastTabs: { ' ': 't1' },
        revision: '1',
      },
      write(),
    );
    expect(toggled.autoRun).toBe(false);
    expect(
      await refusalOf(
        store.setPreferences(
          'legacy',
          { ...toggled, order: ['b', 'b'] },
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' order must not hold duplicate ids.");

    // Shrinking lastTabs to a pure subset of stored entries must not re-fail legacy entries.
    const legacyTabsStore = new MemoryViewStore({
      preferences: {
        overview: {
          order: ['live'],
          defaultInstanceId: null,
          lastTabs: { live: LONG_ID, dead: 't1' },
          revision: '1',
        },
      },
    });
    const pruned = await legacyTabsStore.setPreferences(
      'overview',
      {
        order: ['live'],
        defaultInstanceId: 'live',
        autoRun: false,
        lastTabs: { live: LONG_ID },
        revision: '1',
      },
      write(),
    );
    expect(pruned.lastTabs).toEqual({ live: LONG_ID });
    expect(
      await refusalOf(
        legacyTabsStore.setPreferences(
          'overview',
          { ...pruned, lastTabs: { live: LONG_ID, other: LONG_ID } },
          write(),
        ),
      ),
    ).toBe(
      "INVALID: The preferences' lastTabs holds a value longer than 256 characters.",
    );

    // A stored null in order or lastTabs is refused even when sent back unchanged,
    // while dropping the null lastTabs entry succeeds as the way out.
    const nullTabsStore = new MemoryViewStore({
      preferences: {
        tabs: {
          order: ['a'],
          defaultInstanceId: null,
          lastTabs: { a: 't', b: null as unknown as string },
          revision: '1',
        },
        ordered: {
          order: ['a', null as unknown as string],
          defaultInstanceId: null,
          revision: '1',
        },
      },
    });
    expect(
      await refusalOf(
        nullTabsStore.setPreferences(
          'tabs',
          {
            order: ['a'],
            defaultInstanceId: null,
            autoRun: false,
            lastTabs: { a: 't', b: null as unknown as string },
            revision: '1',
          },
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' lastTabs must not hold a blank value.");
    const cleaned = await nullTabsStore.setPreferences(
      'tabs',
      {
        order: ['a'],
        defaultInstanceId: null,
        autoRun: false,
        lastTabs: { a: 't' },
        revision: '1',
      },
      write(),
    );
    expect(cleaned.lastTabs).toEqual({ a: 't' });
    expect(
      await refusalOf(
        nullTabsStore.setPreferences(
          'ordered',
          {
            order: ['a', null as unknown as string],
            defaultInstanceId: null,
            autoRun: false,
            revision: '1',
          },
          write(),
        ),
      ),
    ).toBe("INVALID: The preferences' order must not hold a blank id.");
  });

  it('spends a revision on preferences only when something set changes', async () => {
    const store = new MemoryViewStore();
    let held = await store.setPreferences(
      'orders',
      {
        order: ['a'],
        defaultInstanceId: null,
        autoRun: true,
        lastTabs: { board: 'one' },
        revision: '0',
      },
      write(),
    );
    const changes: [string, Partial<ViewPreferences>, boolean][] = [
      ['the same', {}, false],
      ['the same tabs, another object', { lastTabs: { board: 'one' } }, false],
      ['another tab', { lastTabs: { board: 'two' } }, true],
      ['one more tab', { lastTabs: { board: 'two', other: 'x' } }, true],
      ['no tabs', { lastTabs: undefined }, true],
      ['empty tabs when none stored', { lastTabs: {} }, false],
      ['tabs again', { lastTabs: { board: 'two' } }, true],
      ['empty tabs clearing stored tabs', { lastTabs: {} }, true],
      ['undefined tabs after empty tabs', { lastTabs: undefined }, false],
      ['auto-run off', { autoRun: false }, true],
      ['another order', { order: ['b'] }, true],
      ['a longer order', { order: ['b', 'c'] }, true],
      ['a default', { defaultInstanceId: 'b' }, true],
    ];
    for (const [what, change, spends] of changes) {
      const next = await store.setPreferences(
        'orders',
        { ...held, ...change },
        write(),
      );
      expect(next.revision !== held.revision, what).toBe(spends);
      held = next;
    }
  });

  it('refuses a list cursor of an audience it does not have', async () => {
    const store = new MemoryViewStore();
    for (const cursor of ['3:1', '0:0', '1:', 'x'])
      expect(await refusalOf(store.list('orders', { cursor })), cursor).toMatch(
        /^INVALID: Not a list cursor of this store/,
      );
    await expect(store.list('orders', { cursor: null })).resolves.toEqual({
      items: [],
      nextCursor: null,
    });
  });

  // QueriedBoardReferences (D486 ④): a claim is checked against the shared
  // boards and the stored system ones, which every reader sees. A configured
  // system board is the deployment's, which the service never reads, and no
  // board holds itself.
  it('keeps a view shared for a stored system board that shows it, not for a configured one or for itself', async () => {
    const showing = (instanceId: string): ViewConfig =>
      dashboardConfig({
        panels: [
          {
            id: 'p1',
            kind: 'view',
            title: 'Shown',
            instanceId,
            layout: { x: 0, y: 0, w: 12, h: 6 },
            bindings: [],
          },
        ],
      });
    const shown: ViewInstance = {
      id: 'shown',
      definitionId: 'orders',
      title: 'Shown',
      scope: 'shared',
      revision: '1',
      config: recordConfig(),
    };
    const configured: ViewInstance = {
      id: 'configured-board',
      definitionId: 'overview',
      title: 'Configured board',
      scope: 'system',
      revision: '1',
      config: showing('shown'),
    };
    const itself: ViewInstance = {
      ...configured,
      id: 'itself',
      title: 'Itself',
      scope: 'shared',
      config: showing('itself'),
    };

    const store = new MemoryViewStore({
      instances: [shown, configured, itself],
    });
    expect(
      (await store.changeAudience('shown', 'personal', '1', write())).scope,
    ).toBe('personal');
    expect(
      (await store.changeAudience('itself', 'personal', '1', write())).scope,
    ).toBe('personal');

    const stored = new MemoryViewStore({
      instances: [
        shown,
        { ...configured, title: 'Stored board', stored: true },
      ],
    });
    await expect(
      stored.changeAudience('shown', 'personal', '1', write()),
    ).rejects.toMatchObject({ code: 'INVALID', boards: ['Stored board'] });
  });

  it('says an aborted call as WowViewStore says a request that reached nothing, whatever the reason the signal carries', async () => {
    const store = new MemoryViewStore();
    const said = (reason: unknown) =>
      refusalOf(store.get('any', { signal: AbortSignal.abort(reason) }));
    expect(await said(new DOMException('Left', 'AbortError'))).toBe(
      'UNAVAILABLE: The view store could not be reached: AbortError: Left',
    );
    expect(await said({ message: 'Left' })).toBe(
      'UNAVAILABLE: The view store could not be reached: Left',
    );
    expect(await said('Left')).toBe(
      'UNAVAILABLE: The view store could not be reached: Left',
    );
  });

  it('refuses invalid seeded configs and guards untrusted snapshot rows on read (#8072)', async () => {
    const seeded = (id: string, config: unknown): ViewInstance => ({
      id,
      definitionId: 'orders',
      title: 'Bad',
      scope: 'personal',
      revision: '1',
      config: config as ViewConfig,
    });
    for (const bad of [null, undefined, 'record', [], {}, { kind: 'chart' }]) {
      expect(
        () => new MemoryViewStore({ instances: [seeded('bad-seed', bad)] }),
        JSON.stringify(bad),
      ).toThrow(RangeError);
    }

    const empty = new MemoryViewStore();
    expect(
      await refusalOf(create(empty, 'orders', null as unknown as ViewConfig)),
    ).toBe(
      "INVALID: A view's config kind must be one of [record, analysis, dashboard].",
    );

    const shown: ViewInstance = {
      id: 'shown',
      definitionId: 'orders',
      title: 'Shown',
      scope: 'shared',
      revision: '1',
      config: recordConfig(),
    };
    const corrupt: ViewInstance = {
      id: 'corrupt',
      definitionId: 'orders',
      title: 'Corrupt',
      scope: 'shared',
      revision: '1',
      config: null as unknown as ViewConfig,
    };
    let held = { instances: [shown, corrupt], preferences: {} };
    const fromSnapshot = new MemoryViewStore({
      snapshot: {
        load: () => held,
        save: next => {
          held = next;
        },
      },
    });
    const page = await fromSnapshot.list('orders');
    expect(page.items.map(item => item.id)).toEqual(['shown', 'corrupt']);
    expect(page.items[1]?.kind).toBeUndefined();
    expect(
      (await fromSnapshot.changeAudience('shown', 'personal', '1', write()))
        .scope,
    ).toBe('personal');
  });
});
