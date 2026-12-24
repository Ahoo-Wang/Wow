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

import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ViewInstance,
} from '../src/index.js';
import { DataWorkbench } from '../src/ui/index.js';
import { defaultMessages } from '../src/ui/kit/messages.js';
import {
  analysisConfig,
  ordersDefinition,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(cleanup);

describe('AnalysisParts view-scoped UI state (#9952)', () => {
  it('resets visualization panel and follow-up pick when switching views', async () => {
    const user = userEvent.setup();
    const first: ViewInstance = {
      id: 'orders-1',
      definitionId: 'orders',
      title: 'By warehouse',
      scope: 'personal',
      revision: '1',
      config: analysisConfig(),
    };
    const second: ViewInstance = {
      ...first,
      id: 'orders-2',
      title: 'By warehouse 2',
    };
    const source = testSource({
      aggregate: vi.fn(() =>
        Promise.resolve({ rows: [{ warehouse: 'CN', orders: 10 }] }),
      ),
    });
    const engine = new ViewEngine({
      resources: resourcesOf([ordersDefinition()], () => source),
      store: new MemoryViewStore({ instances: [first, second] }),
    });
    const { rerender } = render(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-1"
      />,
    );
    await waitFor(() => expect(screen.getByRole('table')).toBeTruthy());

    await user.click(
      screen.getByRole('button', {
        name: defaultMessages['label.analysis.visualize'],
      }),
    );
    expect(document.querySelector('[data-slot="chart-picker"]')).not.toBeNull();

    const row = document.querySelector<HTMLElement>('tr[data-pickable]')!;
    fireEvent.click(row);
    await waitFor(() => expect(screen.getByRole('menu')).toBeTruthy());

    rerender(
      <DataWorkbench
        engine={engine}
        definitionId="orders"
        instanceId="orders-2"
      />,
    );
    await waitFor(() =>
      expect(document.querySelector('[data-slot="chart-picker"]')).toBeNull(),
    );
    expect(screen.queryByRole('menu')).toBeNull();
    engine.dispose();
  });
});
