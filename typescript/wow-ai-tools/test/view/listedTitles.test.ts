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
 * unless it repeats a value one of the view's conditions holds on a field
 * the assistant may not read; then, and wherever the list carries no
 * config to judge it by, the definition's title is said instead.
 */

import { describe, expect, it } from 'vitest';
import { safeListedTitle } from '../../src/view/withheldTitles.js';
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
  it('is the definition’s where it repeats a held value', () => {
    expect(
      safeListedTitle(`Orders · ${PHONE}`, onPhone, withheld(), 'Orders'),
    ).toBe('Orders');
  });

  it('is the user’s where it repeats none', () => {
    expect(safeListedTitle('Team view', onPhone, withheld(), 'Orders')).toBe(
      'Team view',
    );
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
          ),
        ),
      ).not.toContain(PHONE);
    // A view whose title repeats nothing is named as the user wrote it.
    const plain = await engine.saveAs(base, { title: 'Team', scope: 'shared' });
    expect(
      JSON.stringify(
        await resolveManageEffect(
          engine,
          entry,
          { action: 'delete', instanceId: plain.id },
          signal,
        ),
      ),
    ).toContain('Team');
  });
});
