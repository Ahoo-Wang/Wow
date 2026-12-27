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
 * A listed view's title is said to the assistant as the user wrote it
 * unless one of the view's conditions holds a value on a field the assistant
 * may not read, whatever the title says of it; then, and wherever the list
 * carries no config to judge it by, the definition's title is said instead.
 */

import { describe, expect, it, vi } from 'vitest';
import { text } from '@ahoo-wang/wow-view-engine';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { toolCtx } from './withheldFixture.js';
import {
  safeListedTitle,
  switchedTitle,
} from '../../src/view/withheldTitles.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';
import {
  engineOf,
  is,
  orders,
  PHONE,
  toolsOver,
} from './withheldOrdersFixture.js';

const pii = { level: 'pii', comparable: true } as const;
const withheld = () => orders({ sensitivity: pii });
const onPhone = recordConfig({ filter: is('contact', PHONE) });

describe('a listed view’s title', () => {
  it.each([`Orders · ${PHONE}`, 'Team view'])(
    'is the definition’s where the view holds a withheld value: %s',
    title => {
      expect(safeListedTitle(title, onPhone, withheld(), 'Orders')).toBe(
        'Orders',
      );
    },
  );

  it('is the user’s where the view holds none', () => {
    const onWarehouse = recordConfig({ filter: is('warehouse', 'CN') });
    expect(
      safeListedTitle('Team view', onWarehouse, withheld(), 'Orders'),
    ).toBe('Team view');
  });

  it('is the definition’s where the list carries no config to judge by', () => {
    expect(safeListedTitle('Team view', undefined, withheld(), 'Orders')).toBe(
      'Orders',
    );
  });

  it('is the user’s on a definition that withholds nothing', () => {
    expect(
      safeListedTitle(
        `Orders · ${PHONE}`,
        undefined,
        ordersDefinition(),
        'Orders',
      ),
    ).toBe(`Orders · ${PHONE}`);
  });

  it('is not said by the views a tool inspects', async () => {
    const engine = engineOf(withheld());
    const base = engine.create('orders', {
      title: 'Draft',
      audience: 'personal',
      config: onPhone,
    });
    const saved = await engine.saveAs(base, {
      title: `Orders · ${PHONE}`,
      scope: 'shared',
    });
    const { items } = await engine.list('orders');
    expect(items.find(item => item.id === saved.id)?.config).toBeDefined();
    const call = toolsOver(engine, base, { listViews: () => items });
    const inspected = await call('view_inspect', { include: ['views'] });
    expect(JSON.stringify(inspected)).toContain(saved.id);
    expect(JSON.stringify(inspected)).not.toContain(PHONE);
  });

  it('is not said by a confirmation that names the view, nor by the copy it offers', async () => {
    const engine = engineOf(withheld());
    const base = engine.create('orders', {
      title: 'Draft',
      audience: 'personal',
      config: onPhone,
    });
    const saved = await engine.saveAs(base, {
      title: `Orders · ${PHONE}`,
      scope: 'shared',
    });
    const { resolveManageEffect } =
      await import('../../src/view/manageViewConfirm.js');
    const entry = {
      targetId: 'it',
      binding: { kind: 'record', engine, runtime: base },
    } as never;
    const { signal } = new AbortController();
    for (const action of ['delete', 'duplicate', 'set_default'])
      expect(
        JSON.stringify(
          await resolveManageEffect(
            engine,
            entry,
            { action, instanceId: saved.id },
            signal,
            {},
          ),
        ),
      ).not.toContain(PHONE);
    // A view that holds no withheld value is named as the user wrote it.
    const open = engine.create('orders', {
      title: 'Draft',
      audience: 'personal',
      config: recordConfig({}),
    });
    const plain = await engine.saveAs(open, { title: 'Team', scope: 'shared' });
    expect(
      JSON.stringify(
        await resolveManageEffect(
          engine,
          entry,
          { action: 'delete', instanceId: plain.id },
          signal,
          {},
        ),
      ),
    ).toContain('Team');
  });

  it('is judged when a tool switches to the view', () => {
    const definition = withheld();
    const binding = (config?: typeof onPhone) => ({
      listViews: () => [{ id: 'v1', ...(config ? { config } : {}) }],
      runtime: { definition },
    });
    expect(switchedTitle(`Orders · ${PHONE}`, 'v1', binding(onPhone))).toBe(
      definition.title,
    );
    expect(switchedTitle('Team', 'v1', binding(onPhone))).toBe(
      definition.title,
    );
    expect(switchedTitle('Team', 'v1', binding(recordConfig({})))).toBe('Team');
    expect(switchedTitle('Team', 'v1', binding())).toBe(definition.title);
  });

  it('is not said by the views or the declared views the catalog lists', async () => {
    const definition = orders(
      { sensitivity: pii },
      {
        views: [
          { id: 'vip', title: `VIP ${PHONE}`, config: onPhone },
          { id: 'team', title: 'Team', config: recordConfig({}) },
        ],
      },
    );
    const engine = engineOf(definition);
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const catalog = createViewEngineTools({
      registry,
      profile: 'readonly',
    }).find(tool => tool.name === 'catalog_discover')!;
    const call = async (args: ToolJsonObject) =>
      JSON.stringify(await catalog.execute(args, toolCtx()));
    const views = await call({
      action: 'list',
      scope: 'views',
      definitionId: 'orders',
    });
    expect(views).not.toContain(PHONE);
    expect(views).toContain('Team');
    // A keyword is matched against the title the assistant may read.
    expect(
      await call({
        action: 'list',
        scope: 'views',
        definitionId: 'orders',
        keyword: PHONE,
      }),
    ).not.toContain('system:orders:vip');
    const schema = await call({
      action: 'view_schema',
      definitionId: 'orders',
    });
    expect(schema).not.toContain(PHONE);
    expect(schema).toContain('Team');
  });

  it('keeps a declared view’s title as written in the copy it offers', async () => {
    const definition = orders(
      { sensitivity: pii },
      {
        views: [
          { id: 'vip', title: text('orders.vip'), config: recordConfig({}) },
        ],
      },
    );
    const engine = engineOf(definition);
    const base = await engine.open('system:orders:vip');
    const { resolveManageEffect } =
      await import('../../src/view/manageViewConfirm.js');
    const entry = {
      targetId: 'it',
      binding: { kind: 'record', engine, runtime: base },
    } as never;
    const listed = await engine.instance('system:orders:vip');
    const effect = (await resolveManageEffect(
      engine,
      entry,
      { action: 'duplicate', instanceId: 'system:orders:vip' },
      new AbortController().signal,
      {},
    )) as { effect?: { newTitle?: string } };
    expect(effect.effect?.newTitle).toBe(`${listed.title} (Copy)`);
  });

  it('passes a title that is no text on unjudged, and judges a view it cannot read as withheld', async () => {
    const definition = withheld();
    const odd = { key: 'x' } as unknown as string;
    expect(
      switchedTitle(odd, 'v1', {
        listViews: () => [{ id: 'v1', config: onPhone }],
        runtime: { definition },
      }),
    ).toBe(odd);
    const engine = engineOf(definition);
    const base = engine.create('orders', {
      title: 'Draft',
      audience: 'personal',
      config: onPhone,
    });
    const saved = await engine.saveAs(base, { title: 'Team', scope: 'shared' });
    vi.spyOn(engine.store, 'get').mockRejectedValue(new Error('down'));
    const { resolveManageEffect } =
      await import('../../src/view/manageViewConfirm.js');
    const answer = JSON.stringify(
      await resolveManageEffect(
        engine,
        {
          targetId: 'it',
          binding: { kind: 'record', engine, runtime: base },
        } as never,
        { action: 'delete', instanceId: saved.id },
        new AbortController().signal,
        {},
      ),
    );
    expect(answer).not.toContain('Team');
  });

  it('withholds saved and listed titles structurally for any withheld condition regardless of CJK, case, wording, or cleared live filter', async () => {
    const def = withheld();
    // CJK adjacent text, case mismatch, and paraphrased wording on a config holding a withheld condition.
    expect(safeListedTitle(`客户${PHONE}订单`, onPhone, def, 'Orders')).toBe(
      'Orders',
    );
    expect(
      safeListedTitle(
        'Orders for ALICE@EXAMPLE.COM',
        recordConfig({ filter: is('contact', 'alice@example.com') }),
        def,
        'Orders',
      ),
    ).toBe('Orders');
    expect(safeListedTitle('VIP Callback', onPhone, def, 'Orders')).toBe(
      'Orders',
    );
    // A config without any withheld condition keeps its user-written title.
    expect(safeListedTitle('Team view', recordConfig({}), def, 'Orders')).toBe(
      'Team view',
    );

    // A saved view whose live filter was cleared still withholds its saved title because saved.config holds a withheld condition.
    const engine = engineOf(def);
    const runtime = engine.create('orders', {
      title: '客户VIP专线',
      audience: 'personal',
      config: onPhone,
    });
    await engine.save(runtime);
    const call = toolsOver(engine, runtime);
    await call('view_query', { clearFilter: true });
    const inspected = await call('view_inspect');
    expect((inspected.target as ToolJsonObject).title).toBe('Orders');
  });
});
