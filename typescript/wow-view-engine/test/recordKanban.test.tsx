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
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  type RecordData,
  type RecordViewConfig,
  type ViewInstance,
} from '../src/index.js';
import type { RecordKanbanController } from '../src/react/index.js';
import { memorySource } from '../src/testing/index.js';
import {
  DataWorkbench,
  EmbeddedView,
  RecordKanban,
  type RecordViewOptions,
} from '../src/ui/index.js';
import {
  RecordPanel,
  RecordPanelPaging,
} from '../src/ui/dashboard/PanelBodies.js';
import { ViewSurface } from '../src/ui/kit/ViewSurface.js';
import type { DataViewDefinition, RecordViewRuntime } from '../src/index.js';
import { resourcesOf } from './fixtures.js';
import {
  DEALS,
  dealsDefinition,
  dealsKanban,
  kanbanConfig,
  manyStagesDefinition,
  manyStagesKanban,
} from './fixtures/kanban.js';
import { recordTableController, settle } from './fixtures/ui.js';
import { addConditions, editorToggle } from './fixtures/workbench.js';
import { AggregationFunction, FilterOperator } from '@ahoo-wang/wow-client/dsl';

afterEach(cleanup);

function open(
  instance: ViewInstance = dealsKanban,
  documents: readonly RecordData[] = DEALS,
  record?: RecordViewOptions,
  definition = dealsDefinition(),
) {
  const store = new MemoryViewStore({ instances: [instance] });
  const engine = new ViewEngine({
    resources: resourcesOf([definition], () => memorySource(documents)),
    store,
  });
  render(
    <DataWorkbench
      engine={engine}
      definitionId="deals"
      instanceId={instance.id}
      {...(record ? { record } : {})}
    />,
  );
  return { store };
}

const lane = (name: RegExp | string) => screen.findByRole('region', { name });

function cardTitles(region: HTMLElement): string[] {
  return within(region)
    .queryAllByText(/^d-\d$/, {
      selector:
        '[data-slot="card-title-text"] *, [data-slot="card-title-text"]',
    })
    .map(node => node.textContent ?? '');
}

describe('RecordKanban in the workbench', () => {
  it('draws one named lane per stage, its count and its cards', async () => {
    open();
    const lead = await lane('Lead, 3 records');
    expect(within(lead).getByText('3')).toBeTruthy();
    expect(cardTitles(lead)).toEqual(['d-1', 'd-2']);
    const won = await lane('Won, 1 records');
    expect(within(won).getByText('Won').closest('[data-tone]')).toHaveProperty(
      'dataset.tone',
      'success',
    );
    // An empty stage is drawn, and says so.
    const lost = await lane('Lost, 0 records');
    expect(within(lost).getByText('No records')).toBeTruthy();
    // Not a stage: what the options do not list, each card it has loaded.
    expect(cardTitles(await lane('Other, 2 shown'))).toEqual(['d-5', 'd-6']);
    // A kanban's lanes page on their own: no pager under them.
    expect(screen.queryByRole('navigation', { name: /pag/i })).toBeNull();
  });

  it('says the one empty result when no lane holds a card', async () => {
    open(dealsKanban, []);
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="empty-title"]'),
      ).not.toBeNull(),
    );
    expect(
      document.querySelector('[data-slot="empty-description"]')?.textContent,
    ).toBe('There are no records yet.');
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
  });

  it('draws no board for a kanban that will not run, and says why above it', async () => {
    open({
      ...dealsKanban,
      config: kanbanConfig({ kanban: { lane: 'amount' } }),
    });
    expect(
      await screen.findByText(/has no options to lay lanes out by/),
    ).toBeTruthy();
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
  });

  it('draws no「其他」lane while every deal has a stage the options list', async () => {
    open(
      dealsKanban,
      DEALS.filter(deal => deal.id !== 'd-5' && deal.id !== 'd-6'),
    );
    await lane('Lead, 3 records');
    expect(screen.queryByRole('region', { name: /^Other/ })).toBeNull();
  });

  it("loads a lane's next cards under the ones it has", async () => {
    open();
    const lead = await lane('Lead, 3 records');
    // Counted, so it says how many are still to come.
    fireEvent.click(
      within(lead).getByRole('button', { name: 'Load more (1 left)' }),
    );
    await waitFor(() =>
      expect(cardTitles(lead)).toEqual(['d-1', 'd-2', 'd-3']),
    );
    expect(
      within(lead).queryByRole('button', { name: /^Load more/ }),
    ).toBeNull();
    // The other lanes never moved.
    expect(cardTitles(await lane('Won, 1 records'))).toEqual(['d-4']);
  });

  it('loads the next cards when a lane is scrolled to its end', async () => {
    open();
    const lead = await lane('Lead, 3 records');
    const port = lead.querySelector<HTMLElement>(
      '[data-slot="kanban-lane-cards"]',
    )!;
    // jsdom lays nothing out: the port says it is scrolled to its foot.
    Object.defineProperties(port, {
      scrollHeight: { configurable: true, value: 400 },
      clientHeight: { configurable: true, value: 300 },
      scrollTop: { configurable: true, value: 80 },
    });
    fireEvent.scroll(port);
    await waitFor(() =>
      expect(cardTitles(lead)).toEqual(['d-1', 'd-2', 'd-3']),
    );
  });

  it('moves a card to the stage its menu picks, through the declared move', async () => {
    const documents = DEALS.map(deal => ({ ...deal }));
    const declared = actions([
      {
        id: 'move',
        label: 'Change stage',
        moves: 'stage',
        form: {
          stage: {
            label: 'Stage',
            options: [
              { value: 'LEAD', label: 'Lead' },
              { value: 'WON', label: 'Won' },
              { value: 'LOST', label: 'Lost' },
            ],
          },
        },
        available: (row, { input }) =>
          input?.stage === row.data.stage ? 'Already there' : true,
        run: async (row, input) => {
          const found = documents.find(deal => deal.id === row.key);
          if (found) found.stage = String(input.stage);
        },
      },
    ]);
    open(dealsKanban, documents, { actions: declared });
    const lead = await lane('Lead, 3 records');
    await userEvent.click(
      within(lead).getByRole('button', { name: 'Actions for d-1' }),
    );
    const menuEl = await screen.findByRole('menu');
    await userEvent.click(
      within(menuEl).getByRole('menuitem', {
        name: 'Lost',
      }),
    );
    expect(cardTitles(await lane('Lost, 1 records'))).toEqual(['d-1']);
    expect(await lane('Lead, 2 records')).toBeTruthy();
  });

  it('folds a lane away from the kanban settings, and asks again', async () => {
    open();
    await lane('Won, 1 records');
    fireEvent.click(screen.getByRole('button', { name: 'Kanban settings' }));
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Won' }));
    await waitFor(() =>
      expect(screen.queryByRole('region', { name: /^Won/ })).toBeNull(),
    );
    expect(await lane('Lead, 3 records')).toBeTruthy();
  });

  it('heads a lane with its summaries, what each is beside its number', async () => {
    open({
      ...dealsKanban,
      config: kanbanConfig({
        pageSize: 2,
        summaries: [{ field: 'amount', function: AggregationFunction.SUM }],
      }),
    });
    const lead = await lane('Lead, 3 records');
    const line = within(lead).getByRole('term').parentElement!;
    expect(within(line).getByRole('term').textContent).toBe('Sum of Amount');
    expect(within(line).getByRole('definition').textContent).toBe('60');
  });

  it('waits in the lanes it will draw, before a first answer', async () => {
    const memory = memorySource(DEALS);
    const engine = new ViewEngine({
      resources: resourcesOf([dealsDefinition()], () => ({
        ...memory,
        cursor: () => new Promise(() => {}),
      })),
      store: new MemoryViewStore({ instances: [dealsKanban] }),
    });
    render(
      <DataWorkbench
        engine={engine}
        definitionId="deals"
        instanceId={dealsKanban.id}
      />,
    );
    const skeleton = await waitFor(() => {
      const found = document.querySelector(
        '[data-slot="record-kanban-skeleton"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    expect(
      [...skeleton.querySelectorAll('[data-slot="kanban-lane-title"]')].map(
        title => title.textContent,
      ),
    ).toEqual(['Lead', 'Won', 'Lost']);
  });

  it('switches a table into the kanban, its lanes written in', async () => {
    open({
      ...dealsKanban,
      config: kanbanConfig({ layout: 'table', kanban: undefined, pageSize: 2 }),
    });
    await screen.findAllByRole('row');
    fireEvent.click(screen.getByRole('button', { name: 'Kanban' }));
    expect(await lane('Lead, 3 records')).toBeTruthy();
  });
});

/**
 * Every match in a lane that is folded away (#10664): the board is empty of
 * the lanes shown, and no sentence about all the records would be true.
 */
describe('an empty kanban with lanes folded away', () => {
  const folded: readonly RecordData[] = [{ id: 'd-1', stage: 'S14' }];
  const filtered: ViewInstance = {
    ...manyStagesKanban,
    config: {
      ...(manyStagesKanban.config as RecordViewConfig),
      filter: {
        op: 'and',
        children: [
          { field: 'id', operator: FilterOperator.IN, value: ['d-1'] },
        ],
      },
    },
  };
  const engineOf = () =>
    new ViewEngine({
      resources: resourcesOf([manyStagesDefinition()], () =>
        memorySource(folded),
      ),
      store: new MemoryViewStore({ instances: [filtered] }),
    });
  const description = () =>
    waitFor(() => {
      const found = document.querySelector('[data-slot="empty-description"]');
      expect(found).not.toBeNull();
      return found!.textContent;
    });
  const title = () =>
    document.querySelector('[data-slot="empty-title"]')?.textContent;
  const announced = () =>
    document.querySelector('[data-slot="record-announcement"]')?.textContent;
  const SAID = 'The lanes shown hold no records.';
  // About all the records, as is the title when it is read out.
  const words = {
    emptyTitle: 'No deals match',
    emptyDescription: 'Nobody is buying.',
  };

  it('says so of the lanes shown in the workbench, and keeps the way out', async () => {
    open(filtered, folded, undefined, manyStagesDefinition());
    expect(await description()).toBe(SAID);
    expect(
      screen.getByRole('button', { name: 'Change the conditions' }),
    ).toBeTruthy();
  });

  it("leaves the host's words out, on the screen and read aloud", async () => {
    open(filtered, folded, words, manyStagesDefinition());
    expect(await description()).toBe(SAID);
    expect(title()).toBe('Nothing to show');
    await waitFor(() => expect(announced()).toBe('Nothing to show'));

    // With no lane folded they stand: every lane was asked.
    cleanup();
    open(dealsKanban, [], words);
    expect(await description()).toBe('Nobody is buying.');
    expect(title()).toBe('No deals match');
    await waitFor(() => expect(announced()).toBe('No deals match'));
  });

  /** A condition edited and not applied, which holds back what comes after. */
  const holdBack = async () => {
    await description();
    fireEvent.click(editorToggle());
    await addConditions(['Amount']);
    fireEvent.change(await screen.findByLabelText('Amount value'), {
      target: { value: '10' },
    });
  };

  // A layout pressed while a condition waits for Apply asks nothing: the
  // answer on screen is still the one before the press.
  it.each<[string, string, () => unknown, string[]]>([
    [
      "keeps the host's words over a table's answer",
      'Kanban',
      () =>
        open(
          {
            ...dealsKanban,
            config: kanbanConfig({ layout: 'table', kanban: undefined }),
          },
          [],
          words,
        ),
      [words.emptyTitle, words.emptyDescription, words.emptyTitle],
    ],
    [
      "leaves them out over a folded kanban's answer",
      'Table',
      () => open(filtered, folded, words, manyStagesDefinition()),
      ['Nothing to show', SAID, 'Nothing to show'],
    ],
    [
      "leaves them out over a folded kanban's answer",
      'Cards',
      () => open(filtered, folded, words, manyStagesDefinition()),
      ['Nothing to show', SAID, 'Nothing to show'],
    ],
  ])('%s, %s pressed and not run', async (_name, press, opened, said) => {
    opened();
    await holdBack();

    const layout = screen.getByRole('button', { name: press });
    fireEvent.click(layout);
    await settle();

    expect(layout.getAttribute('aria-pressed')).toBe('true');
    expect(editorToggle().textContent).toContain('not applied');
    expect([title(), await description(), announced()]).toEqual(said);
  });

  it("keeps the host's words over an answer that folded nothing, another lane field chosen and not run", async () => {
    const base = dealsDefinition();
    const priority: DataViewDefinition['fields'][number] = {
      name: 'priority',
      label: 'Priority',
      kind: 'enum',
      options: [{ value: 'P1', label: 'Urgent' }],
    };
    open(
      dealsKanban,
      [],
      words,
      dealsDefinition({ fields: [...base.fields, priority] }),
    );
    await holdBack();
    await userEvent.click(
      screen.getByRole('button', { name: 'Kanban settings' }),
    );
    await userEvent.click(
      await screen.findByRole('combobox', { name: 'Lanes by' }),
    );
    await userEvent.click(
      await screen.findByRole('option', { name: 'Priority' }),
    );
    await settle();

    expect(editorToggle().textContent).toContain('not applied');
    expect([title(), await description(), announced()]).toEqual([
      words.emptyTitle,
      words.emptyDescription,
      words.emptyTitle,
    ]);
  });

  it('says so in an embedded view', async () => {
    render(<EmbeddedView engine={engineOf()} instanceId={filtered.id} />);
    expect(await description()).toBe(SAID);
  });

  it("says so in a board's record panel", async () => {
    const runtime = (await engineOf().open(filtered.id)) as RecordViewRuntime;
    render(
      <ViewSurface>
        <RecordPanel runtime={runtime} name="Pipeline" />
      </ViewSurface>,
    );
    expect(await description()).toBe(SAID);
    runtime.dispose();
  });
});

describe('the kanban settings', () => {
  it('puts a folded lane back, and lays the lanes out by another field', async () => {
    const definition = dealsDefinition({
      fields: [
        ...dealsDefinition().fields,
        {
          name: 'priority',
          label: 'Priority',
          kind: 'enum',
          options: [
            { value: 'P1', label: 'Urgent' },
            { value: 'P2', label: 'Normal' },
          ],
        },
      ],
    });
    open(dealsKanban, DEALS, undefined, definition);
    await lane('Won, 1 records');
    await userEvent.click(
      screen.getByRole('button', { name: 'Kanban settings' }),
    );
    const won = await screen.findByRole('checkbox', { name: 'Won' });
    await userEvent.click(won);
    await waitFor(() =>
      expect(screen.queryByRole('region', { name: /^Won/ })).toBeNull(),
    );
    await userEvent.click(await screen.findByRole('checkbox', { name: 'Won' }));
    expect(await lane('Won, 1 records')).toBeTruthy();

    await userEvent.click(
      await screen.findByRole('combobox', { name: 'Lanes by' }),
    );
    await userEvent.click(
      await screen.findByRole('option', { name: 'Priority' }),
    );
    // No deal has a priority yet: two empty lanes, every deal in「其他」,
    // two at a time.
    expect(await lane('Urgent, 0 records')).toBeTruthy();
    expect(await lane('Normal, 0 records')).toBeTruthy();
    expect(await lane('Other, 2 shown')).toBeTruthy();
  });
});

describe('a kanban outside the workbench', () => {
  function engineOf() {
    return new ViewEngine({
      resources: resourcesOf([dealsDefinition()], () => memorySource(DEALS)),
      store: new MemoryViewStore({ instances: [dealsKanban] }),
    });
  }

  it('is laid out in lanes in an embedded view, with no pager', async () => {
    render(<EmbeddedView engine={engineOf()} instanceId={dealsKanban.id} />);
    expect(await lane('Lead, 3 records')).toBeTruthy();
    expect(screen.queryByRole('navigation')).toBeNull();
  });

  it("is laid out in lanes in a board's record panel, whose pages it keeps to its lanes", async () => {
    const runtime = (await engineOf().open(
      dealsKanban.id,
    )) as RecordViewRuntime;
    const { container } = render(
      <ViewSurface>
        <RecordPanel runtime={runtime} name="Pipeline" />
        <RecordPanelPaging runtime={runtime} name="Pipeline" />
      </ViewSurface>,
    );
    expect(await lane('Lead, 3 records')).toBeTruthy();
    expect(
      container.querySelector('[data-slot="record-pagination"]'),
    ).toBeNull();
    runtime.dispose();
  });

  it('asks for a condition when the source requires one, and stays blank without filterRequired', () => {
    const emptyKanban: RecordKanbanController = {
      lanes: [],
      folded: false,
      loadingLane: null,
      loadLane: () => {},
      spec: { lane: 'stage' },
      setKanban: () => {},
      laneFields: [],
      laneOptions: [],
      maxLanes: 12,
    };
    const onEmptyAction = vi.fn();
    const { rerender } = render(
      <ViewSurface>
        <RecordKanban
          table={recordTableController({
            rows: [],
            hasResult: false,
            status: 'idle',
            filterRequired: true,
          })}
          kanban={emptyKanban}
          emptyWayOut="add"
          onEmptyAction={onEmptyAction}
        />
      </ViewSurface>,
    );
    expect(screen.getByText('Add a condition first')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Add a condition' }));
    expect(onEmptyAction).toHaveBeenCalledTimes(1);

    rerender(
      <ViewSurface>
        <RecordKanban
          table={recordTableController({
            rows: [],
            hasResult: false,
            status: 'idle',
            filterRequired: false,
          })}
          kanban={emptyKanban}
          emptyWayOut="add"
          onEmptyAction={onEmptyAction}
        />
      </ViewSurface>,
    );
    expect(document.querySelector('[data-slot="record-empty"]')).toBeNull();
    expect(document.querySelector('[data-slot="record-kanban"]')).toBeNull();
  });
});
