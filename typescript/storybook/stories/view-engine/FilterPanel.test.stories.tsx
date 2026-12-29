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
import { useEffect, useState } from 'react';
import type { StoryObj } from '@storybook/react-vite';
import { expect, userEvent, waitFor, within } from 'storybook/test';
import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FilterTree,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { useFilterEditor } from '@ahoo-wang/wow-view-engine/react';
import {
  FilterPanel,
  ViewSurface,
  formatMessage,
  zhCN,
  type ViewMessages,
} from '@ahoo-wang/wow-view-engine/ui';
import displayMeta, {
  Advanced as DisplayAdvanced,
  Negated as DisplayNegated,
  NumberList as DisplayNumberList,
  Reference as DisplayReference,
  RejectedCondition as DisplayRejectedCondition,
  Simple as DisplaySimple,
  UnknownEditor as DisplayUnknownEditor,
  WithTime as DisplayWithTime,
} from './FilterPanel.stories.js';
import {
  HOST_LANGUAGE,
  ordersDefinition,
  recordConfig,
  storySource,
} from './fixtures.js';
import { colorsSettled, measureTextContrast } from './contrast.js';
import { nextFrame } from './panelEdges.js';
import { SHOWN_THEMES } from './presets.js';
import { amountOf, readColumn, readTotal } from './readTable.js';
import {
  AggregationGroupType,
  ComparisonOperator,
  DateDiffUnit,
  FilterOperator,
  QueryErrorCodes,
} from '@ahoo-wang/wow-client/dsl';

const meta = {
  ...displayMeta,
  title: 'View Engine/组件状态/筛选编辑器/回归',
  tags: ['!dev', '!autodocs', 'test'],
  // Spelled out, not left to the spread: Storybook writes a file's own
  // description into a `parameters` of its meta, which would replace the
  // display meta's — and with it the full-screen host application the
  // workbench is meant to be exercised in.
  parameters: { ...displayMeta.parameters },
};

/**
 * The amount field's declared format, as the bar itself formats it. The
 * field's `numberFormat` names no language, so it takes the surface's —
 * `HOST_LANGUAGE.locale`, which writes 「¥」 where the machine's own language
 * would write `CN¥`. A number in the reader's language is the whole point of
 * a `locale` prop, and this bar used to be the one place it did not reach.
 */
const yuan = (value: number) =>
  new Intl.NumberFormat('zh-CN', {
    style: 'currency',
    currency: 'CNY',
  }).format(value);

/** What the catalogue in force puts between two conditions. */
const JOIN = zhCN['label.filter.join'];
// The date condition's calendar button: named by its field, then the date
// it shows (WCAG 2.5.3), so it is found by the field's part alone.
const DATE_PICKED = new RegExp(
  `^${formatMessage(zhCN, 'label.date.picked', {
    field: formatMessage(zhCN, 'label.filter.value-of', { field: '创建时间' }),
    value: '',
  })}`,
);

export default meta;

type Story = StoryObj<typeof displayMeta>;

/** Pending and at least 100: every pending order, in the order they came. */
export const Simple: Story = {
  ...DisplaySimple,
  play: async ({ canvasElement }) => {
    const table = await within(canvasElement).findByRole('table');
    await waitFor(() =>
      expect(readColumn(table, '订单号')).toEqual([
        'SO-1001',
        'SO-1003',
        'SO-1005',
        'SO-1006',
      ]),
    );
    await expect(amountOf(readTotal(table, '金额'))).toBe(6470);
  },
};

/**
 * The rich tree asks for 华东 and, in its OR group, for 华北 or more than
 * 20,000 at once: no order is both, and the table says so — as the saved
 * view it is, asking what it was saved to ask, so the view is what is
 * empty, and its conditions are not offered up to be cleared.
 */
export const Advanced: Story = {
  ...DisplayAdvanced,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    await expect(
      await canvas.findByText(zhCN['label.record.empty-view']),
    ).toBeVisible();
    await expect(
      canvas.getByRole('button', { name: zhCN['label.record.empty-edit'] }),
    ).toBeVisible();

    // The bar over the result is the one place this tree is read back as
    // sentences, and it is built from the parts each kind hands over. This
    // is the only fixture carrying all three of the shapes that get it
    // wrong: a named period, a nested group, and a predicate.
    const applied = canvas.getByRole('region', {
      name: zhCN['label.applied.title'],
    });
    const badges = [...applied.querySelectorAll('[data-slot="badge"]')].map(
      badge => badge.textContent?.trim(),
    );

    // Every word below is read back out of the catalogue rather than typed
    // in: the badge is the one line that has to change with `messages`, so a
    // hard-coded expectation would only ever prove that nothing changed.
    await expect(badges).toEqual([
      `仓库 ${zhCN['label.relation.is']} 华东`,
      `状态 ${zhCN[`label.operator.${FilterOperator.IN}`]} 待出库${JOIN}已发运`,
      // The field's own `numberFormat`, from the same Intl call the bar
      // makes — which currency symbol ICU picks is not what this is about.
      `金额 ${zhCN[`label.operator.${FilterOperator.BETWEEN}`]} ${yuan(100)} ~ ${yuan(5000)}`,
      // A period, not a range: the operator asks for the window it names.
      formatMessage(zhCN, 'label.filter.during', {
        field: '创建时间',
        period: zhCN['label.relative.preset.thisMonth'],
      }),
      // A group says how its conditions combine before it lists them.
      `${zhCN['label.filter.any-of']} 仓库 ${zhCN['label.relation.is']} 华北` +
        `${JOIN}金额 ${zhCN[`label.operator.${FilterOperator.GT}`]} ${yuan(20000)}`,
      // And a predicate reads its own conditions out once, under the one
      // operator it holds them by.
      `商品行 ${zhCN[`label.operator.${FilterOperator.ELEMENT_MATCH}`]} ` +
        `${zhCN['label.filter.all-of']} SKU ${zhCN['label.relation.is']} A-1` +
        `${JOIN}数量 ${zhCN[`label.operator.${FilterOperator.GT}`]} 2`,
      // Last, the reading nobody wrote: the definition declares the
      // soft-delete dimension and this tree leaves it blank, so the rows
      // are the ones not deleted, and the bar says so (D17-2). The trailing
      // words are the reader's note that this is the default.
      `删除状态 ${zhCN[`label.operator.${FilterOperator.DELETION}`]} ${zhCN['label.deletion.active']} ` +
        zhCN['label.applied.implied'],
    ]);
  },
};

/**
 * D18-7: a negated condition is a `nor` group of one, and simple mode shows
 * it as the pill with its switch pressed and the word in its sentence. The
 * bar says the whole condition under 排除; pressing the switch again and
 * applying is the plain condition, with the rows to match.
 */
export const Negated: Story = {
  ...DisplayNegated,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const table = await canvas.findByRole('table');
    const badges = () =>
      [
        ...canvas
          .getByRole('region', { name: zhCN['label.applied.title'] })
          .querySelectorAll('[data-slot="badge"]'),
      ].map(badge => badge.textContent?.trim());
    const status = `状态 ${zhCN['label.relation.is']} 已取消`;

    // Every order that is not cancelled.
    await waitFor(() =>
      expect(readColumn(table, '订单号')).toEqual([
        'SO-1001',
        'SO-1003',
        'SO-1004',
        'SO-1005',
        'SO-1006',
      ]),
    );
    await expect(badges()[0]).toBe(
      formatMessage(zhCN, 'label.filter.not-of', { condition: status }),
    );

    // The pill: switch pressed, the word in front of the operator.
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const pill = await canvas.findByRole('group', {
      name: formatMessage(zhCN, 'label.filter.condition-of', {
        field: '状态',
      }),
    });
    const negate = within(pill).getByRole('button', {
      name: formatMessage(zhCN, 'label.filter.negate-of', { field: '状态' }),
    });
    await expect(negate).toHaveAttribute('aria-pressed', 'true');
    await expect(
      pill.querySelector('[data-slot="filter-negated"]'),
    ).toHaveTextContent(zhCN['label.filter.negated']);

    // Pressed again, it is the plain condition — and only that row.
    await userEvent.click(negate);
    await waitFor(() =>
      expect(
        within(
          canvas.getByRole('group', {
            name: formatMessage(zhCN, 'label.filter.condition-of', {
              field: '状态',
            }),
          }),
        ).getByRole('button', {
          name: formatMessage(zhCN, 'label.filter.negate-of', {
            field: '状态',
          }),
        }),
      ).toHaveAttribute('aria-pressed', 'false'),
    );
    await userEvent.click(
      canvas.getByRole('button', { name: zhCN['label.filter.apply'] }),
    );
    await waitFor(() =>
      expect(readColumn(canvas.getByRole('table'), '订单号')).toEqual([
        'SO-1002',
      ]),
    );
    await expect(badges()[0]).toBe(status);
  },
};

/**
 * F-04: a reference field's candidates come from the host's source. The saved
 * view carries the chosen customer's name beside its id, so the pill and the
 * bar say it without a lookup; the list is asked only once opened, and
 * again once typing pauses; a pick lands as `{ id, label }` and the rows
 * follow it.
 */
export const Reference: Story = {
  ...DisplayReference,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const body = within(document.body);
    const table = await canvas.findByRole('table');
    const badges = () =>
      [
        ...canvas
          .getByRole('region', { name: zhCN['label.applied.title'] })
          .querySelectorAll('[data-slot="badge"]'),
      ].map(badge => badge.textContent?.trim());

    // The saved condition, said from the label it carries.
    await waitFor(() =>
      expect(readColumn(table, '订单号')).toEqual(['SO-1001', 'SO-1003']),
    );
    await expect(badges()[0]).toBe(
      `客户 ${zhCN['label.relation.is']} 晨光食品`,
    );

    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const pill = await canvas.findByRole('group', {
      name: formatMessage(zhCN, 'label.filter.condition-of', {
        field: '客户',
      }),
    });
    await expect(within(pill).getByText('晨光食品')).toBeVisible();

    // Opening lists the first page; typing narrows it at the source.
    const input = within(pill).getByRole('combobox', {
      name: formatMessage(zhCN, 'label.filter.value-of', { field: '客户' }),
    });
    await userEvent.click(input);
    await body.findByRole('option', { name: '宏远贸易' });
    await expect(
      body.getByRole('button', { name: zhCN['label.filter.more-candidates'] }),
    ).toBeVisible();
    await userEvent.type(input, '物流');
    await waitFor(() =>
      expect(body.queryByRole('option', { name: '宏远贸易' })).toBeNull(),
    );
    await userEvent.click(
      await body.findByRole('option', { name: '蓝海物流' }),
    );

    // Both are chips now; the first is removed by its own button.
    await expect(within(pill).getByText('蓝海物流')).toBeVisible();
    await userEvent.click(
      within(pill).getByRole('button', {
        name: formatMessage(zhCN, 'label.filter.remove-value', {
          value: '晨光食品',
        }),
      }),
    );
    await userEvent.click(
      canvas.getByRole('button', { name: zhCN['label.filter.apply'] }),
    );
    await waitFor(() =>
      expect(readColumn(canvas.getByRole('table'), '订单号')).toEqual([
        'SO-1002',
        'SO-1005',
      ]),
    );
    await expect(badges()[0]).toBe(
      `客户 ${zhCN['label.relation.is']} 蓝海物流`,
    );
  },
};

/**
 * D17-2: a definition that declares the soft-delete dimension shows the
 * records that are not deleted unless a view says otherwise, and the bar
 * says that default without offering to remove it. Choosing «deleted
 * included» is then an ordinary condition — added through the picker,
 * answered in the pill, applied, and removable from the bar.
 */
export const DeletionReading: Story = {
  ...DisplaySimple,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const body = within(document.body);
    await canvas.findByRole('table');
    const bar = () =>
      canvas.getByRole('region', { name: zhCN['label.applied.title'] });
    const implied = () =>
      bar().querySelector('[data-slot="badge"][data-implied]');

    // Nothing written: the default reading is in force, said, and not
    // removable.
    await waitFor(() => expect(implied()).not.toBeNull());
    await expect(implied()?.textContent).toContain(
      `删除状态 ${zhCN[`label.operator.${FilterOperator.DELETION}`]} ${zhCN['label.deletion.active']}`,
    );
    await expect(implied()?.querySelector('button')).toBeNull();

    // Add the field, answer it, apply.
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    await userEvent.click(
      canvas.getByRole('button', { name: zhCN['label.filter.add'] }),
    );
    await userEvent.click(
      await body.findByRole('checkbox', { name: '删除状态' }),
    );
    await userEvent.click(
      body.getByRole('button', { name: zhCN['label.filter.pick-done'] }),
    );
    await userEvent.click(
      canvas.getByRole('combobox', {
        name: formatMessage(zhCN, 'label.filter.value-of', {
          field: '删除状态',
        }),
      }),
    );
    await userEvent.click(
      await body.findByRole('option', { name: zhCN['label.deletion.all'] }),
    );
    await userEvent.click(
      canvas.getByRole('button', { name: zhCN['label.filter.apply'] }),
    );

    // Written, it is a condition like any other, and no longer the default.
    await waitFor(() =>
      expect(bar().textContent).toContain(zhCN['label.deletion.all']),
    );
    await expect(implied()).toBeNull();
    // And the rows answer it: the soft-deleted order the default hid is in.
    await waitFor(() =>
      expect(readColumn(canvas.getByRole('table'), '订单号')).toContain(
        'SO-1007',
      ),
    );
    await expect(
      within(bar()).getByRole('button', {
        name: formatMessage(zhCN, 'label.filter.unset-of', {
          condition: `删除状态 ${zhCN[`label.operator.${FilterOperator.DELETION}`]} ${zhCN['label.deletion.all']}`,
        }),
      }),
    ).toBeVisible();
  },
};

/**
 * A `withTime` field's condition carries a time of day, in the same control
 * as the calendar and with one submission (D17-1) — folded to 「整天」
 * until 「指定时刻」 is pressed (用户 2026-09-25), then typed to the minute,
 * an hour box and a minute box a bound. Each bound's × takes it back to the
 * whole day, 「移除时刻」 folds the section again, and the summary says the
 * time only where one was given, so the badge never claims a boundary the
 * query did not run to. It ends with the section open, which the story's
 * axe pass then reads.
 */
export const WithTime: Story = {
  ...DisplayWithTime,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );

    // The calendar and its clock are one control, opened from the pill.
    const trigger = await canvas.findByLabelText(DATE_PICKED);
    await userEvent.click(trigger);

    const popup = within(document.body);
    // A day to begin with: the whole of it, which the hint under it says.
    // Visible once the popover has faded in.
    await waitFor(() =>
      expect(popup.getByText(zhCN['label.date.time-whole-day'])).toBeVisible(),
    );
    const add = () =>
      popup.getByRole('button', { name: zhCN['label.date.time-add'] });
    const hour = () =>
      popup.getByRole('textbox', {
        name: `${zhCN['label.date.time-from']} 小时`,
      });
    const minute = () =>
      popup.getByRole('textbox', {
        name: `${zhCN['label.date.time-from']} 分钟`,
      });
    const shown = (utc: number, withTime: boolean) =>
      new Intl.DateTimeFormat('zh-CN', {
        dateStyle: 'medium',
        // To the minute, as it was set: 「09:05」, not 「09:05:00」.
        ...(withTime ? { timeStyle: 'short' as const } : {}),
        timeZone: 'UTC',
      }).format(utc);
    const days = `${shown(Date.UTC(2026, 8, 15), false)} – ${shown(Date.UTC(2026, 8, 17), false)}`;
    const timed = `${shown(Date.UTC(2026, 8, 15, 9, 5), true)} – ${shown(Date.UTC(2026, 8, 17), false)}`;

    // Typed, not picked: two digits of hour move on to the minutes.
    await userEvent.click(add());
    await waitFor(() => expect(hour()).toHaveFocus());
    await userEvent.keyboard('09');
    await expect(minute()).toHaveFocus();
    await userEvent.keyboard('05');
    await waitFor(() => expect(trigger.textContent).toBe(timed));

    // Its × takes the start back to the whole day, and says so.
    await userEvent.click(
      popup.getByRole('button', {
        name: formatMessage(zhCN, 'label.date.time-clear', {
          time: zhCN['label.date.time-from'],
        }),
      }),
    );
    await waitFor(() => expect(trigger.textContent).toBe(days));
    await expect(hour()).toHaveFocus();
    await expect(hour()).toHaveValue('');
    await expect(
      document.querySelector('[data-slot="date-time-status"]'),
    ).toHaveTextContent(
      formatMessage(zhCN, 'label.date.time-cleared', {
        time: zhCN['label.date.time-from'],
      }),
    );

    // 「移除时刻」 folds it all away again.
    await userEvent.keyboard('09');
    await userEvent.keyboard('05');
    await waitFor(() => expect(trigger.textContent).toBe(timed));
    await userEvent.click(
      popup.getByRole('button', { name: zhCN['label.date.time-remove'] }),
    );
    await waitFor(() => expect(trigger.textContent).toBe(days));
    await expect(add()).toHaveFocus();

    await userEvent.click(add());
    await waitFor(() => expect(hour()).toHaveFocus());
    await userEvent.keyboard('0905');
    await waitFor(() => expect(trigger.textContent).toBe(timed));
    await userEvent.keyboard('{Escape}');

    await userEvent.click(
      await canvas.findByRole('button', { name: zhCN['label.filter.apply'] }),
    );

    // And the applied badge says the same: a bound with a time of day says
    // it, one without stays a day.
    const applied = canvas.getByRole('region', {
      name: zhCN['label.applied.title'],
    });
    await waitFor(() =>
      expect(
        [...applied.querySelectorAll('[data-slot="badge"]')].map(badge =>
          badge.textContent?.trim(),
        ),
      ).toEqual([
        `创建时间 ${zhCN[`label.operator.${FilterOperator.BETWEEN}`]} ` +
          `${shown(Date.UTC(2026, 8, 15, 9, 5), true)} ~ ` +
          shown(Date.UTC(2026, 8, 17), false),
        // The definition's soft-delete dimension, left blank: said as the
        // default (D17-2).
        `删除状态 ${zhCN[`label.operator.${FilterOperator.DELETION}`]} ${zhCN['label.deletion.active']} ` +
          zhCN['label.applied.implied'],
      ]),
    );

    // Open again, the time is there to change.
    await userEvent.click(trigger);
    await waitFor(() => expect(hour()).toHaveValue('09'));
    await expect(minute()).toHaveValue('05');
  },
};

/**
 * A numeric `IN` takes as many values as the kernel compiles. The editor used
 * to borrow the range's pair of boxes, so a third value had nowhere to go —
 * and only a test that types into the editor catches that, because the kernel
 * itself never refused the array.
 */
export const NumberList: Story = {
  ...DisplayNumberList,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    // A saved view opens with its editor folded.
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );

    // Each chip's ✕ names the value it drops, in the wording in force.
    const removeLabel = (value: number) =>
      formatMessage(zhCN, 'label.filter.remove-value', {
        value: String(value),
      });
    const ANY_VALUE = new RegExp(
      `^${zhCN['label.filter.remove-value'].replace('{value}', String.raw`\d+`)}$`,
    );
    const removes = () =>
      canvas
        .queryAllByRole('button', { name: ANY_VALUE })
        .map(button => button.getAttribute('aria-label'));
    const remove = (value: number) =>
      canvas.getByRole('button', { name: removeLabel(value) });

    // Three values, which the two boxes of a range could never have held.
    await waitFor(() =>
      expect(removes()).toEqual([100, 1200, 5000].map(removeLabel)),
    );

    // A fourth, entered by hand: Enter commits it and clears the field, and
    // it does not double as the panel's apply. The entry field is named after
    // the field it adds to, which is two catalogue entries deep.
    const entry = canvas.getByLabelText(
      formatMessage(zhCN, 'label.filter.new-value-of', {
        field: formatMessage(zhCN, 'label.filter.value-of', { field: '金额' }),
      }),
    );
    await userEvent.type(entry, '8888{Enter}');
    await waitFor(() => expect(removes()).toContain(removeLabel(8888)));
    await expect(entry).toHaveValue('');

    // And one taken back out, by the button that names it.
    await userEvent.click(remove(1200));
    await waitFor(() =>
      expect(removes()).toEqual([100, 5000, 8888].map(removeLabel)),
    );
  },
};

/**
 * F-08: a condition pill keeps its value control inside its own border, and
 * off the ✕ beside it, at every width the strip is given.
 *
 * The value select asked for `min-w-40`, and 160px is a floor a flex item
 * reports upwards however little room its container has: at 1280 it ran 37px
 * under the remove button and 6px past the pill's own border, at 420 104px
 * and 73px, and the chevron was no longer the element at its own
 * coordinates. Both boxes of a range did the same from the other end — 31px
 * past the ✕ once the separator was between them. Only a real browser lays
 * this out, which is why the rule is measured here rather than asserted as a
 * class name in jsdom.
 */
export const TheValueStaysInsideItsPill: Story = {
  ...DisplayAdvanced,
  args: { instanceId: 'orders-rich', hostWidth: 420 },
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    // The view holds a condition left blank (订单号), so it opens with its
    // editor out (#6297).
    await expect(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    ).toHaveAttribute('aria-expanded', 'true');
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;

    // It mounts at the narrowest of the three and is widened from there: the
    // view list folds itself away for a narrow column at mount and stays
    // folded, so every step measures a strip and not the fold.
    for (const width of [420, 640, 1024]) {
      host.style.width = `${width}px`;
      await waitFor(() =>
        expect(
          canvasElement.querySelectorAll('[data-slot="filter-condition"]')
            .length,
        ).toBeGreaterThan(0),
      );

      for (const pill of canvasElement.querySelectorAll<HTMLElement>(
        '[data-slot="filter-condition"]',
      )) {
        const frame = pill.getBoundingClientRect();
        const buttons = [...pill.querySelectorAll('button')];
        const cross = buttons[buttons.length - 1].getBoundingClientRect();
        const value = pill.querySelector<HTMLElement>(
          '[data-slot="filter-value"]',
        )!;

        for (const control of value.querySelectorAll<HTMLElement>(
          '[data-slot="select-trigger"], [data-slot="input"], button',
        )) {
          const box = control.getBoundingClientRect();
          // Base UI keeps a hidden input beside the one on screen.
          if (box.width === 0) continue;
          const where = `${pill.getAttribute('aria-label')} @ ${width}`;
          // Inside the pill it belongs to, on both edges.
          await expect(box.right, where).toBeLessThanOrEqual(frame.right);
          await expect(box.left, where).toBeGreaterThanOrEqual(frame.left);
          // And clear of the ✕ wherever the two share a line: a control the
          // remove button covers is a control the pointer cannot reach.
          const sameLine = box.top < cross.bottom && cross.top < box.bottom;
          if (sameLine)
            await expect(box.right, `${where} vs ✕`).toBeLessThanOrEqual(
              cross.left,
            );
        }
      }
    }
  },
};

/**
 * A condition's negation and its ✕ stay on the value's line, and at the width
 * the strip's track is made for the whole sentence is one line.
 *
 * Measured at a strip of 1322px in the after-sale workbench: the track was
 * 20rem, four columns of 326px, and a simple-mode pill needs 328px of content
 * for its name, operator, value at its floor, negation and ✕. So every pill
 * was 70px tall with the ✕ alone on its second line, and a pill whose kind
 * offers a longer operator word put the negation there too. The pill is
 * tighter now and its operator only as wide as the word chosen, so a
 * condition with a short field name fits the 19.5rem floor, negated or not,
 * and what wraps where it does not fit is the answer as one: the value with
 * its two buttons.
 */
export const TheAnswerWrapsAsOne: Story = {
  ...DisplaySimple,
  args: { instanceId: 'orders-simple', hostWidth: 420 },
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    // A saved view opens with its editor folded.
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);

    // Mounted narrow and widened, as the story above: 690px and 1010px land
    // just past the 2-column and 3-column boundaries, where each column sits
    // near the 19.5rem floor.
    for (const width of [420, 640, 690, 1010, 1440]) {
      host.style.width = `${width}px`;
      await waitFor(() =>
        expect(
          canvasElement.querySelectorAll('[data-slot="filter-condition"]')
            .length,
        ).toBeGreaterThan(0),
      );
      await nextFrame();

      for (const pill of canvasElement.querySelectorAll<HTMLElement>(
        '[data-slot="filter-condition"]',
      )) {
        const where = `${pill.getAttribute('aria-label')} @ ${width}`;
        const value = pill
          .querySelector<HTMLElement>('[data-slot="filter-value"]')!
          .getBoundingClientRect();
        const answer = pill.querySelector<HTMLElement>(
          '[data-slot="filter-answer"]',
        )!;
        const trailing = [...answer.querySelectorAll('button')]
          .filter(button => !button.closest('[data-slot="filter-value"]'))
          .map(button => button.getBoundingClientRect());
        // The negation and the ✕: both are there in simple mode.
        await expect(trailing.length, where).toBe(2);
        for (const box of trailing) {
          const middle = box.top + box.height / 2;
          await expect(middle, where).toBeGreaterThan(value.top);
          await expect(middle, where).toBeLessThan(value.bottom);
        }

        // At the floor and wider, a one-input condition is one line: its
        // name and its ✕ share it.
        const frame = pill.getBoundingClientRect();
        if (frame.width < 19.5 * rem || pill.hasAttribute('data-wide'))
          continue;
        const name = pill
          .querySelector<HTMLElement>('[data-slot="tooltip-trigger"]')!
          .getBoundingClientRect();
        const cross = trailing[trailing.length - 1];
        await expect(
          name.top < cross.bottom && cross.top < name.bottom,
          `${where}: one line at ${Math.round(frame.width)}px`,
        ).toBe(true);
      }
    }
  },
};

/**
 * F-09: the calendar speaks the surface's language, and the popover is sized
 * by what is in it rather than by the grid of day numbers at the top.
 *
 * `react-day-picker` reads its words out of a date-fns `Locale` object and
 * falls back to `en-US`, so this story's trigger said «2026年9月15日 –
 * 2026年9月17日» over a popover headed `September 2026` and
 * `Su Mo Tu We Th Fr Sa`. Measured in Chromium: the popover was 212px wide,
 * narrower than its own 235px trigger, 「起始时刻」 was given 48px and broke
 * across two lines in the middle of a word, and the hint under it ran to
 * three.
 */
export const TheCalendarSpeaksTheSurfaceLanguage: Story = {
  ...DisplayWithTime,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const trigger = await canvas.findByLabelText(DATE_PICKED);
    await userEvent.click(trigger);

    const popup = within(document.body);
    const popover = await waitFor(() => {
      const found = document.body.querySelector<HTMLElement>(
        '[data-slot="popover-content"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    // A popover appears in two steps, and everything below either measures it
    // or asks whether something inside it is visible — both of which the
    // steps answer wrongly. Base UI keeps the positioner hidden until it has
    // measured where to put the popup, and the popup then fades and scales in
    // (`data-open:fade-in-0 zoom-in-95` through `animate-in`, whose
    // `animation-fill-mode: both` pins the computed opacity at 0 until the
    // first frame). So `toBeVisible` says no, and a box read mid-animation is
    // 5% short — 271px of the 272 it settles at, and 204 at the start. This
    // waits for the whole of it rather than racing it; a fixed delay is a
    // guess a slower machine loses, which is exactly how this passed here and
    // failed on CI.
    await waitFor(() => {
      expect(popover).toBeVisible();
      expect(popover.getAnimations({ subtree: true })).toHaveLength(0);
    });

    // The month and the weekday heads are `Intl` in the surface's language,
    // which is the same call the trigger above was formatted with.
    const september = new Intl.DateTimeFormat('zh-CN', {
      year: 'numeric',
      month: 'long',
    }).format(new Date(2026, 8, 15));
    // Read off the caption rather than found by text: the library also keeps
    // an `aria-live` span for announcing the month, which is empty between
    // announcements and would be the first thing a text query answered with.
    await waitFor(() =>
      expect(
        popover
          .querySelector<HTMLElement>('[class*="month_caption"]')
          ?.textContent?.trim(),
      ).toBe(september),
    );
    await expect(
      [...popover.querySelectorAll('th[aria-label]')].map(head =>
        head.textContent?.trim(),
      ),
    ).toContain(
      new Intl.DateTimeFormat('zh-CN', { weekday: 'short' }).format(
        new Date(2026, 8, 15),
      ),
    );
    // And the words no formatter produces come from the catalogue.
    await expect(
      popup.getByRole('button', { name: zhCN['label.date.calendar-next'] }),
    ).toBeVisible();

    // At least as wide as the control it belongs to: a popover narrower than
    // its own trigger reads as a different, smaller thing.
    await expect(popover.getBoundingClientRect().width).toBeGreaterThanOrEqual(
      trigger.getBoundingClientRect().width,
    );

    // Each field's name on one line. A text node's client rects are one per
    // line it occupies, which is the only way to tell a name that wrapped
    // from one that happened to be tall.
    // The times, once asked for: each field's name over its hours and
    // minutes.
    await userEvent.click(
      popup.getByRole('button', { name: zhCN['label.date.time-add'] }),
    );
    for (const key of ['label.date.time-from', 'label.date.time-to'] as const) {
      const field = popup.getByRole('group', { name: zhCN[key] });
      const name = popover.querySelector<HTMLElement>(
        `#${CSS.escape(field.getAttribute('aria-labelledby')!)}`,
      )!;
      const lines = document.createRange();
      lines.selectNodeContents(name);
      await expect(lines.getClientRects().length, zhCN[key]).toBe(1);
      // And the box under it takes the width the name is measured against,
      // rather than whatever a grid of digits left beside it.
      await expect(
        Math.round(field.getBoundingClientRect().width),
      ).toBeGreaterThanOrEqual(Math.round(name.getBoundingClientRect().width));
    }
  },
};

/** The calendar popover of the one date condition, open and settled. */
async function openCalendar(canvasElement: HTMLElement): Promise<HTMLElement> {
  const trigger = await within(canvasElement).findByLabelText(DATE_PICKED);
  await userEvent.click(trigger);
  const popover = await waitFor(() => {
    const found = document.body.querySelector<HTMLElement>(
      '[data-slot="popover-content"]',
    );
    expect(found).not.toBeNull();
    return found!;
  });
  // Fading and scaling in; see TheCalendarSpeaksTheSurfaceLanguage.
  await waitFor(() => {
    expect(popover).toBeVisible();
    expect(popover.getAnimations({ subtree: true })).toHaveLength(0);
  });
  return popover;
}

/** The day button of one day of September 2026, by its number. */
function dayButton(popover: HTMLElement, day: number): HTMLElement {
  const found = [
    ...popover.querySelectorAll<HTMLElement>('button[data-day]'),
  ].find(
    button =>
      !button.closest('[data-outside]') &&
      button.textContent?.trim() === `${day}`,
  );
  if (!found) throw new Error(`no day ${day} in the calendar`);
  return found;
}

/** What one element paints: its fill and its ink, as computed. */
function paintOf(element: HTMLElement): { fill: string; ink: string } {
  const style = getComputedStyle(element);
  return { fill: style.backgroundColor, ink: style.color };
}

/**
 * The calendar at rest after a preset or a mode is put on `<html>`: its
 * colours settled, and its days where they stay. A preset moves them — the
 * pill's `transition-all` eases its height and border widths for 150ms, and
 * the popup follows its trigger a frame behind (measured on a preset since
 * removed: the days carried 36px down, the last of it after the colours had
 * settled) — so a day
 * measured before the popup has come to rest is aimed at where it was, and
 * the mouse lands on its neighbour: `:hover` never comes (the flake on PR
 * #3855's CI). At rest means two reads a frame apart agree with no
 * transition running after them; a move that has only just begun has not
 * shown in a frame yet, but its transition has.
 */
async function calendarAtRest(popover: HTMLElement): Promise<void> {
  const boxes = () =>
    [...popover.querySelectorAll('button[data-day]')]
      .map(day => {
        const { x, y, width, height } = day.getBoundingClientRect();
        return `${x},${y},${width},${height}`;
      })
      .join(' ');
  await waitFor(async () => {
    await colorsSettled();
    const before = boxes();
    await nextFrame();
    const moving = document
      .getAnimations()
      .some(animation => animation instanceof CSSTransition);
    if (moving || boxes() !== before)
      throw new Error('The calendar is still moving.');
  });
}

/**
 * One day button under the browser's own mouse — a built event puts no real
 * `:hover` on it (`pointerDrag.ts`), and the defect lived in `:hover` — and
 * what it paints there, once its colour transition has run, read while the
 * mouse is still on it.
 */
async function hovered(button: HTMLElement): Promise<{
  fill: string;
  ink: string;
}> {
  const mouse = globalThis.storybookRealMouse!;
  const box = button.getBoundingClientRect();
  await mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await waitFor(() => expect(button.matches(':hover')).toBe(true));
  await colorsSettled();
  await expect(button.matches(':hover')).toBe(true);
  return paintOf(button);
}

/**
 * 日历里选中的日子在指针下不变色。registry 的日子是 `ghost` 按钮，它的
 * `hover:bg-muted`（暗色 `dark:hover:bg-muted/50`）与 `dark:hover:text-foreground`
 * 按源码顺序压过选中的 `bg-primary`／`text-primary-foreground`：选中的那天一悬停
 * 就成了浅灰底上的白字。区间的两端同样；区间中间保持自己的 `muted` 底。
 * 每套内置预设一个故事，各自明暗两遍：悬停前后画的一样、字对底 ≥4.5:1；没选中的日子悬停照常变底
 * ——也证明这里的悬停是真的 `:hover`。
 */
const aSelectedDayKeepsItsColours = (preset: string): Story => ({
  ...DisplayWithTime,
  play: async ({ canvasElement }) => {
    // The three stories below are every theme shown: the built-in presets
    // and the example host theme.
    await expect([...SHOWN_THEMES].sort()).toEqual([
      'contrast',
      'neutral',
      'porcelain',
    ]);
    // Storybook's own panel has no hold of the browser's mouse, and a built
    // event would prove nothing here.
    if (!globalThis.storybookRealMouse) return;
    const canvas = within(canvasElement);
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const popover = await openCalendar(canvasElement);
    // 15–17 September: the stored range's two ends and its middle.
    const start = dayButton(popover, 15);
    const middle = dayButton(popover, 16);
    const end = dayButton(popover, 17);
    await expect(start).toHaveAttribute('data-range-start', 'true');
    await expect(middle).toHaveAttribute('data-range-middle', 'true');
    await expect(end).toHaveAttribute('data-range-end', 'true');

    await keepsItsColours(preset, [
      ['range start', start],
      ['range middle', middle],
      ['range end', end],
    ]);
    await closeCalendar();

    // One day, as `大于等于` holds it: the day the range started on, drawn
    // `data-selected-single` — the case found by hand in Storybook.
    await userEvent.click(
      canvas.getByLabelText(
        formatMessage(zhCN, 'label.filter.operator-of', { field: '创建时间' }),
      ),
    );
    await userEvent.click(
      await within(document.body).findByRole('option', {
        name: zhCN[`label.operator.${FilterOperator.GTE}`],
      }),
    );
    let single = await openCalendar(canvasElement);
    if (!single.querySelector('[data-selected-single="true"]')) {
      await userEvent.click(dayButton(single, 16));
      single = await openCalendar(canvasElement);
    }
    const selected = await waitFor(() => {
      const found = single.querySelector<HTMLElement>(
        '[data-selected-single="true"]',
      );
      expect(found).not.toBeNull();
      return found!;
    });
    await keepsItsColours(preset, [['single', selected]]);
    await closeCalendar();
  },
});

// One story per preset, both modes each: all of them in one ran 9s in local
// WebKit and past the 15s budget on the nightly's Linux runner
// (2026-09-30), every hover a real mouse move and a settle.
export const ASelectedDayKeepsItsColoursInNeutral: Story =
  aSelectedDayKeepsItsColours('neutral');
export const ASelectedDayKeepsItsColoursInPorcelain: Story =
  aSelectedDayKeepsItsColours('porcelain');
export const ASelectedDayKeepsItsColoursInContrast: Story =
  aSelectedDayKeepsItsColours('contrast');

/**
 * The preset in each mode: every selected day paints the same under the
 * browser's own mouse as at rest, its words ≥4.5:1 on its fill; and a day
 * nobody chose still hovers — the witness that the `:hover` is real.
 */
async function keepsItsColours(
  name: string,
  days: readonly (readonly [string, HTMLElement])[],
): Promise<void> {
  const mouse = globalThis.storybookRealMouse!;
  const popover = days[0]![1].closest<HTMLElement>(
    '[data-slot="popover-content"]',
  )!;
  const unselected = dayButton(popover, 22);
  const html = document.documentElement;
  const preset = html.getAttribute('data-fve-preset');
  const dark = html.classList.contains('dark');
  try {
    for (const mode of [false, true]) {
      html.setAttribute('data-fve-preset', name);
      html.classList.toggle('dark', mode);
      const tag = `${name} ${mode ? 'dark' : 'light'}`;
      await mouse.away();
      await calendarAtRest(popover);
      for (const [role, day] of days) {
        const resting = paintOf(day);
        await expect(await hovered(day), `${tag} ${role}`).toEqual(resting);
        await expect(
          measureTextContrast(day).ratio,
          `${tag} ${role}`,
        ).toBeGreaterThanOrEqual(4.5);
      }
      const resting = paintOf(unselected);
      await expect(
        (await hovered(unselected)).fill,
        `${tag} unselected`,
      ).not.toBe(resting.fill);
    }
  } finally {
    await mouse.away();
    if (preset === null) html.removeAttribute('data-fve-preset');
    else html.setAttribute('data-fve-preset', preset);
    html.classList.toggle('dark', dark);
  }
}

/** Closed again, as every play that opens a popup leaves it. */
async function closeCalendar(): Promise<void> {
  await userEvent.keyboard('{Escape}');
  await waitFor(() =>
    expect(
      document.body.querySelector('[data-slot="popover-content"]'),
    ).toBeNull(),
  );
}

/**
 * A condition on a field whose kind asks for an editor the engine does not
 * have (F-06): drawn read-only with the stored value and the reason, its ✕
 * still working; the condition beside it stays editable; Apply is refused
 * with the count.
 */
export const UnknownEditor: Story = {
  ...DisplayUnknownEditor,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const unsupported = await waitFor(() => {
      const found = canvasElement.querySelector<HTMLElement>(
        '[data-slot="filter-unsupported"]',
      );
      if (!found) throw new Error('no read-only condition');
      return found;
    });
    await expect(unsupported).toHaveTextContent('#ff8800');
    await expect(unsupported).toHaveTextContent(
      formatMessage(zhCN, 'label.filter.kind-unregistered', { kind: 'swatch' }),
    );
    // Nothing in it can be typed into; the row can still be taken away.
    await expect(
      unsupported.querySelector('input, [role="combobox"]'),
    ).toBeNull();
    const pill = unsupported.closest<HTMLElement>(
      '[data-slot="filter-condition"]',
    );
    await expect(pill).not.toBeNull();
    await expect(
      within(pill!).getByRole('button', { name: /移除/ }),
    ).toBeVisible();
    // The other condition is an ordinary, editable one.
    const editable = canvasElement.querySelectorAll(
      '[data-slot="filter-condition"] [role="combobox"]',
    );
    await expect(editable.length).toBeGreaterThan(0);
    // Apply is refused, and says how many conditions want fixing.
    await expect(
      canvas.getByRole('button', { name: zhCN['label.filter.apply'] }),
    ).toBeDisabled();
  },
};

/**
 * A query the service rejected for one condition points at its row: the
 * 仓库 pill is marked invalid, the 状态 one is not, and the query strip says
 * the rule in the catalogue's words with the service's own after it (D40).
 */
export const RejectedCondition: Story = {
  ...DisplayRejectedCondition,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    await expect(
      await canvas.findByText(
        formatMessage(
          zhCN,
          `runtime.query.failed.${QueryErrorCodes.UNSUPPORTED_CAPABILITY}`,
          {
            field: '仓库',
            reason: 'Field [warehouse] does not support [EXACT_MATCH].',
          },
        ),
        { exact: false },
      ),
    ).toBeVisible();
    await userEvent.click(
      await canvas.findByRole('button', {
        name: new RegExp(`^${zhCN['label.filter.panel']}`),
      }),
    );
    const pillOf = (field: string) =>
      canvas.findByRole('group', {
        name: formatMessage(zhCN, 'label.filter.condition-of', { field }),
      });
    await waitFor(async () =>
      expect(await pillOf('仓库')).toHaveAttribute('data-invalid'),
    );
    await expect(await pillOf('状态')).not.toHaveAttribute('data-invalid');
  },
};

/**
 * A standalone `FilterPanel` in a fixed-width host, used to measure exact
 * strip widths (19.5rem track floor, 2-column / 3-column boundaries, and the
 * `data-wide` breakpoint) without workbench chrome ambiguity.
 */
function StandaloneFilterPanel({
  definition,
  filter,
  messages,
  locale,
  slot,
  source,
}: {
  definition: DataViewDefinition;
  filter: FilterTree;
  messages?: ViewMessages;
  locale?: string;
  slot?: string;
  /** What the view reads; the orders fixture when left out. */
  source?: ViewSource;
}) {
  const [view] = useState<{ engine: ViewEngine; runtime: RecordViewRuntime }>(
    () => {
      const engine = new ViewEngine({
        resources: [{ definition, source: source ?? storySource() }],
        store: new MemoryViewStore(),
        optionSource: () => ({
          search: () => Promise.resolve({ items: [], nextCursor: null }),
          resolve: () => Promise.resolve([]),
        }),
      });
      const runtime = engine.create(definition.id, {
        title: 'Layout probe',
        audience: 'personal',
        config: recordConfig({ filter }),
      });
      return { engine, runtime };
    },
  );
  useEffect(() => () => view.engine.dispose(), [view]);
  const controller = useFilterEditor(view.runtime);
  return (
    <div data-panel-probe={slot}>
      <ViewSurface messages={messages} locale={locale}>
        <FilterPanel filter={controller} />
      </ViewSurface>
    </div>
  );
}

/** An id past 2^53, which a double reads as `9007199254740992`. */
const PAST_SAFE = '9007199254740993';

/** The filters the source of `TypesAnIdPastWhatADoubleHolds` was sent. */
const sentFilters: unknown[] = [];

/**
 * #9015: a number typed into a condition on a field the source reads
 * exactly keeps every digit. The source says it reads 「流水号」 exactly
 * (`readsNumberExactly`, as wow-client's client says it by its marks), and
 * the definition says its values are whole numbers, so the condition is a
 * box that keeps the digits: no stepping, no grouping. Typed, applied and
 * sent, the operand is `'9007199254740993'`, which wow-client writes on the
 * wire as the number it spells; a double would have sent another id.
 */
export const TypesAnIdPastWhatADoubleHolds: Story = {
  render: () => {
    sentFilters.length = 0;
    const base = storySource();
    const source: ViewSource = {
      ...base,
      paged: (query, options) => {
        sentFilters.push(query.filter);
        return base.paged(query, options);
      },
      readsNumberExactly: path => path === 'serial',
    };
    const definition: DataViewDefinition = {
      ...ordersDefinition,
      fields: [
        ...ordersDefinition.fields,
        {
          name: 'serial',
          label: '流水号',
          kind: 'number',
          exactNumbers: 'integer',
        },
      ],
    };
    const filter: FilterTree = {
      op: 'and',
      children: [{ field: 'serial', operator: FilterOperator.EQ, value: null }],
    };
    return (
      <div style={{ width: 870 }}>
        <StandaloneFilterPanel
          definition={definition}
          filter={filter}
          source={source}
          {...HOST_LANGUAGE}
        />
      </div>
    );
  },
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const box = await canvas.findByRole('textbox', {
      name: formatMessage(zhCN, 'label.filter.value-of', { field: '流水号' }),
    });
    await expect(box).toHaveAttribute(
      'aria-roledescription',
      zhCN['label.filter.number-field'],
    );

    await userEvent.type(box, PAST_SAFE);
    await userEvent.tab();
    // Every digit stays, and nothing groups them.
    await expect(box).toHaveValue(PAST_SAFE);

    await userEvent.click(
      canvas.getByRole('button', { name: zhCN['label.filter.apply'] }),
    );
    await waitFor(() =>
      expect(JSON.stringify(sentFilters.at(-1))).toContain(
        `"value":"${PAST_SAFE}"`,
      ),
    );
  },
};

/**
 * #8984 (Root Cause 1): multi-select chip editors (`RemoteValue`, `ValueChips`,
 * `SuggestedList`) drop `<input>`'s default `size=20` intrinsic width and cap
 * selected chips with `max-w-full`, so non-wide chip pills stay on one line at
 * 19.5rem column widths (both 2-col and 3-col boundaries), never let long chips
 * spill over `negate`/`✕`, and stay inside the pill as one unit below 19.5rem.
 */
export const MultiSelectChipsFitAtTrackFloor: Story = {
  render: () => {
    const definition: DataViewDefinition = {
      ...ordersDefinition,
      analysis: {
        ...ordersDefinition.analysis!,
        fields: [
          ...ordersDefinition.analysis!.fields,
          {
            field: 'note',
            groups: [AggregationGroupType.TERMS],
            functions: [],
          },
        ],
      },
    };
    const filter: FilterTree = {
      op: 'and',
      children: [
        // RemoteValue multi (`inputs/remote.tsx`) with a long label chip
        {
          field: 'customer',
          operator: FilterOperator.IN,
          value: {
            items: [
              {
                id: 'c-long',
                label: '极长客户名称用于验证芯片在窄列截断不溢出按钮有限公司',
              },
            ],
          },
        },
        // ValueChips (`inputs/chips.tsx`, string IN without TERMS)
        {
          field: 'id',
          operator: FilterOperator.IN,
          value: ['SO-1001-VERY-LONG-IDENTIFIER-FOR-TRUNCATION-CHECK'],
        },
        // SuggestedList (`inputs/suggested.tsx`, string IN with TERMS)
        {
          field: 'note',
          operator: FilterOperator.IN,
          value: ['加急备注超长内容测试截断与换行边界行为'],
        },
      ],
    };
    return (
      <div data-pill-host style={{ width: 870 }}>
        <StandaloneFilterPanel
          definition={definition}
          filter={filter}
          {...HOST_LANGUAGE}
        />
      </div>
    );
  },
  play: async ({ canvasElement }) => {
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
    const twoCol = Math.ceil(39.375 * rem);
    const threeCol = Math.ceil(59.25 * rem);

    // 2-col boundary and 3-col boundary: each column = 19.5rem at both.
    for (const width of [twoCol, threeCol]) {
      host.style.width = `${width}px`;
      await nextFrame();
      await nextFrame();

      const pills = [
        ...canvasElement.querySelectorAll<HTMLElement>(
          '[data-slot="filter-condition"]',
        ),
      ];
      await expect(pills.length).toBe(3);

      for (const pill of pills) {
        const where = `${pill.getAttribute('aria-label')} @ ${width}`;
        const frame = pill.getBoundingClientRect();
        const name = pill
          .querySelector<HTMLElement>('[data-slot="tooltip-trigger"]')!
          .getBoundingClientRect();
        const answer = pill.querySelector<HTMLElement>(
          '[data-slot="filter-answer"]',
        )!;
        const trailing = [...answer.querySelectorAll('button')]
          .filter(button => !button.closest('[data-slot="filter-value"]'))
          .map(button => button.getBoundingClientRect());
        await expect(trailing.length, where).toBe(2);
        const firstTrailing = trailing[0];
        const cross = trailing[trailing.length - 1];

        // Whole pill stays on one line: name and ✕ share the same line.
        await expect(
          name.top < cross.bottom && cross.top < name.bottom,
          `${where}: single line at ${Math.round(frame.width)}px`,
        ).toBe(true);

        // Chips and input stay inside the pill and strictly clear of negate/✕.
        const value = pill.querySelector<HTMLElement>(
          '[data-slot="filter-value"]',
        )!;
        for (const el of value.querySelectorAll<HTMLElement>(
          '[data-slot="combobox-chip"], [data-slot="combobox-chip-input"]',
        )) {
          const box = el.getBoundingClientRect();
          await expect(box.left, where).toBeGreaterThanOrEqual(frame.left - 1);
          await expect(box.right, where).toBeLessThanOrEqual(frame.right + 1);
          await expect(box.right, `${where} vs buttons`).toBeLessThanOrEqual(
            firstTrailing.left + 1,
          );
        }
      }
    }

    // Below 19.5rem (narrower than one track): filter-answer stays one unit,
    // on whichever line it lands, with zero horizontal overflow.
    host.style.width = '280px';
    await nextFrame();
    await nextFrame();
    const strip = canvasElement.querySelector<HTMLElement>(
      '[data-slot="filter-conditions"]',
    )!;
    await expect(strip.scrollWidth).toBeLessThanOrEqual(strip.clientWidth + 1);
    for (const pill of canvasElement.querySelectorAll<HTMLElement>(
      '[data-slot="filter-condition"]',
    )) {
      const where = `${pill.getAttribute('aria-label')} @ 280`;
      const frame = pill.getBoundingClientRect();
      await expect(pill.scrollWidth, where).toBeLessThanOrEqual(
        pill.clientWidth + 1,
      );
      const value = pill
        .querySelector<HTMLElement>('[data-slot="filter-value"]')!
        .getBoundingClientRect();
      const answer = pill.querySelector<HTMLElement>(
        '[data-slot="filter-answer"]',
      )!;
      const trailing = [...answer.querySelectorAll('button')]
        .filter(button => !button.closest('[data-slot="filter-value"]'))
        .map(button => button.getBoundingClientRect());
      for (const box of trailing) {
        const middle = box.top + box.height / 2;
        await expect(middle, where).toBeGreaterThan(value.top);
        await expect(middle, where).toBeLessThan(value.bottom);
        await expect(box.right, where).toBeLessThanOrEqual(frame.right + 1);
      }
    }
  },
};

/**
 * #8984 (Root Cause 2): negated conditions and long localized operators in
 * both `zh-CN` (`不含其中任何一个` / `含有其中任一`) and `en-US`
 * (`does not exist` / `has no entries` / `"Deleted included"`) stay on one
 * line at 19.5rem column widths with zero operator glyph clipping and zero
 * value overflow.
 */
export const NegatedAndLongOperatorsStayOnOneLine: Story = {
  render: () => {
    const definition: DataViewDefinition = {
      ...ordersDefinition,
      fields: [
        ...ordersDefinition.fields,
        {
          name: 'labels',
          label: '标签',
          kind: 'array',
          options: [
            { value: 'vip', label: 'VIP' },
            { value: 'urgent', label: '加急' },
          ],
        },
        { name: '@deleted', label: '删除', kind: 'deletion' },
      ],
    };
    const zhFilter: FilterTree = {
      op: 'and',
      children: [
        {
          op: 'nor',
          children: [
            {
              field: 'tags',
              operator: FilterOperator.NOT_IN,
              value: ['rush', 'gift'],
            },
          ],
        },
        {
          field: 'labels',
          operator: FilterOperator.IN,
          value: ['vip', 'urgent'],
        },
        { field: '@deleted', operator: FilterOperator.DELETION, value: 'ALL' },
      ],
    };
    const enFilter: FilterTree = {
      op: 'and',
      children: [
        {
          op: 'nor',
          children: [
            { field: 'id', operator: FilterOperator.IS_NULL, value: null },
          ],
        },
        {
          op: 'nor',
          children: [
            { field: 'note', operator: FilterOperator.EQ, value: 'priority' },
          ],
        },
        {
          op: 'nor',
          children: [
            { field: 'tags', operator: FilterOperator.IS_EMPTY, value: null },
          ],
        },
        {
          op: 'nor',
          children: [
            {
              field: 'labels',
              operator: FilterOperator.IN,
              value: ['vip', 'urgent'],
            },
          ],
        },
        { field: '@deleted', operator: FilterOperator.DELETION, value: 'ALL' },
      ],
    };
    return (
      <div
        data-pill-host
        style={{
          width: 870,
          display: 'flex',
          flexDirection: 'column',
          gap: 16,
        }}
      >
        <StandaloneFilterPanel
          slot="zh"
          definition={definition}
          filter={zhFilter}
          {...HOST_LANGUAGE}
        />
        <StandaloneFilterPanel
          slot="en"
          definition={definition}
          filter={enFilter}
          locale="en-US"
        />
      </div>
    );
  },
  play: async ({ canvasElement }) => {
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
    const oneCol = Math.ceil(19.5 * rem);
    const twoCol = Math.ceil(39.375 * rem);

    for (const width of [oneCol, twoCol]) {
      host.style.width = `${width}px`;
      await nextFrame();
      await nextFrame();

      const pills = [
        ...canvasElement.querySelectorAll<HTMLElement>(
          '[data-slot="filter-condition"]',
        ),
      ];
      await expect(pills.length).toBe(8);

      for (const pill of pills) {
        const locale =
          pill
            .closest('[data-panel-probe]')
            ?.getAttribute('data-panel-probe') ?? '?';
        const where = `[${locale}] ${pill.getAttribute('aria-label')} @ ${width}`;
        const frame = pill.getBoundingClientRect();
        const name = pill
          .querySelector<HTMLElement>('[data-slot="tooltip-trigger"]')!
          .getBoundingClientRect();
        const answer = pill.querySelector<HTMLElement>(
          '[data-slot="filter-answer"]',
        )!;
        const trailing = [...answer.querySelectorAll('button')]
          .filter(button => !button.closest('[data-slot="filter-value"]'))
          .map(button => button.getBoundingClientRect());
        await expect(trailing.length, where).toBe(2);
        const firstTrailing = trailing[0];
        const cross = trailing[trailing.length - 1];

        // Single line at >= 19.5rem.
        await expect(
          name.top < cross.bottom && cross.top < name.bottom,
          `${where}: single line at ${Math.round(frame.width)}px`,
        ).toBe(true);

        // Zero glyph clipping in the operator label.
        const opValue = pill.querySelector<HTMLElement>(
          '[data-slot="filter-operator"] [data-slot="select-value"]',
        )!;
        await expect(
          opValue.scrollWidth,
          `${where} operator clipping`,
        ).toBeLessThanOrEqual(opValue.clientWidth + 1);

        // Value controls stay inside pill bounds and clear of negate/✕.
        const value = pill.querySelector<HTMLElement>(
          '[data-slot="filter-value"]',
        )!;
        for (const control of value.querySelectorAll<HTMLElement>(
          '[data-slot="select-trigger"], [data-slot="input"], button',
        )) {
          const box = control.getBoundingClientRect();
          if (box.width === 0) continue;
          await expect(box.right, where).toBeLessThanOrEqual(frame.right + 1);
          await expect(box.right, `${where} vs buttons`).toBeLessThanOrEqual(
            firstTrailing.left + 1,
          );
        }
      }
    }
  },
};

/**
 * #8984 (Root Cause 3): `data-wide` pills span 2 columns only once the strip
 * reaches `39.375rem` (`2 × 19.5rem + 0.375rem` gap), never spawning an implicit
 * 2nd column in the single-column band below it.
 */
export const WidePillsSpanOnlyWithTwoColumns: Story = {
  render: () => {
    const definition: DataViewDefinition = {
      ...ordersDefinition,
      fields: [
        ...ordersDefinition.fields,
        {
          name: 'shippedAt',
          label: '发货时间',
          kind: 'datetime',
          temporal: { type: 'date' },
        },
      ],
    };
    const filter: FilterTree = {
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.IN, value: ['CN-EAST'] },
        { field: 'amount', operator: FilterOperator.BETWEEN, value: [10, 500] },
        { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
        {
          field: 'createdAt',
          operator: FilterOperator.BETWEEN,
          value: { type: 'preset', preset: 'thisMonth' },
        },
        {
          field: 'shippedAt',
          operator: FilterOperator.EXPRESSION,
          value: {
            from: 'createdAt',
            comparison: ComparisonOperator.GT,
            value: 24,
            unit: DateDiffUnit.HOUR,
          },
        },
      ],
    };
    return (
      <div data-pill-host style={{ width: 560 }}>
        <StandaloneFilterPanel
          definition={definition}
          filter={filter}
          {...HOST_LANGUAGE}
        />
      </div>
    );
  },
  play: async ({ canvasElement }) => {
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
    const strip = canvasElement.querySelector<HTMLElement>(
      '[data-slot="filter-conditions"]',
    )!;
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
    const breakpoint = 39.375 * rem;

    // Dead zone below 39.375rem: strictly 1 column, no implicit 2nd track.
    for (const width of [560, Math.floor(breakpoint) - 10]) {
      host.style.width = `${width}px`;
      await nextFrame();
      await nextFrame();

      const tracks = getComputedStyle(strip)
        .gridTemplateColumns.trim()
        .split(/\s+/);
      await expect(tracks.length, `1 column @ ${width}`).toBe(1);

      const stripWidth = strip.getBoundingClientRect().width;
      for (const pill of strip.querySelectorAll<HTMLElement>(
        '[data-slot="filter-condition"]',
      )) {
        const pillWidth = pill.getBoundingClientRect().width;
        await expect(
          Math.abs(pillWidth - stripWidth),
          `${pill.getAttribute('aria-label')} full width @ ${width}`,
        ).toBeLessThanOrEqual(2);
      }
    }

    // From 39.375rem up to the third column at 59.25rem: 2 explicit columns,
    // wide pills span both.
    for (const width of [Math.ceil(breakpoint) + 6, 940]) {
      host.style.width = `${width}px`;
      await nextFrame();
      await nextFrame();

      const tracks = getComputedStyle(strip)
        .gridTemplateColumns.trim()
        .split(/\s+/);
      await expect(tracks.length, `2 columns @ ${width}`).toBe(2);

      const stripWidth = strip.getBoundingClientRect().width;
      const widePills = [
        ...strip.querySelectorAll<HTMLElement>(
          '[data-slot="filter-condition"][data-wide]',
        ),
      ];
      const plainPills = [
        ...strip.querySelectorAll<HTMLElement>(
          '[data-slot="filter-condition"]:not([data-wide])',
        ),
      ];
      // Amount BETWEEN, CreatedAt BETWEEN, and ShippedAt duration are all wide.
      await expect(widePills.length).toBe(3);
      await expect(plainPills.length).toBe(2);

      for (const pill of widePills) {
        const pillWidth = pill.getBoundingClientRect().width;
        await expect(
          pillWidth,
          `wide ${pill.getAttribute('aria-label')} @ ${width}`,
        ).toBeGreaterThanOrEqual(stripWidth - 2);
      }
      for (const pill of plainPills) {
        const pillWidth = pill.getBoundingClientRect().width;
        await expect(
          pillWidth,
          `plain ${pill.getAttribute('aria-label')} @ ${width}`,
        ).toBeLessThanOrEqual(stripWidth / 2);
      }
    }
  },
};

/**
 * The conditions are read in the order Tab reaches them (WCAG 1.3.2, 2.4.3):
 * down the strip row by row and along each row, whatever mix of one-cell and
 * two-cell pills it holds. A dense grid put a later plain pill into the room
 * a wide one leaves at the end of a row, so the eye met it before the wide
 * one and the keyboard after. The mix here leaves such room in two columns
 * and in three.
 */
export const PillsReadInTabOrder: Story = {
  render: () => {
    const filter: FilterTree = {
      op: 'and',
      children: [
        { field: 'warehouse', operator: FilterOperator.IN, value: ['CN-EAST'] },
        { field: 'amount', operator: FilterOperator.BETWEEN, value: [10, 500] },
        { field: 'status', operator: FilterOperator.IN, value: ['PENDING'] },
        { field: 'id', operator: FilterOperator.EQ, value: 'SO-1001' },
        {
          field: 'createdAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-12-21T18:30' },
        },
        { field: 'note', operator: FilterOperator.EQ, value: '加急' },
      ],
    };
    return (
      <div data-pill-host style={{ width: 640 }}>
        <StandaloneFilterPanel
          definition={ordersDefinition}
          filter={filter}
          {...HOST_LANGUAGE}
        />
      </div>
    );
  },
  play: async ({ canvasElement }) => {
    const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
    const strip = canvasElement.querySelector<HTMLElement>(
      '[data-slot="filter-conditions"]',
    )!;
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);

    for (const [columns, width] of [
      [1, 390],
      [2, Math.ceil(39.375 * rem)],
      [2, 768],
      [3, Math.ceil(59.25 * rem)],
      [3, 1020],
    ] as const) {
      host.style.width = `${width}px`;
      await nextFrame();
      const where = `${columns} columns @ ${width}`;
      await expect(
        getComputedStyle(strip).gridTemplateColumns.trim().split(/\s+/).length,
        where,
      ).toBe(columns);

      const pills = [
        ...strip.querySelectorAll<HTMLElement>(
          '[data-slot="filter-condition"]',
        ),
      ].map(pill => {
        const { top, left, right } = pill.getBoundingClientRect();
        return {
          name: pill.getAttribute('aria-label'),
          top: Math.round(top),
          left: Math.round(left),
          right,
        };
      });
      await expect(pills.length, where).toBe(6);
      const asSeen = [...pills].sort(
        (a, b) => a.top - b.top || a.left - b.left,
      );
      await expect(
        pills.map(pill => pill.name),
        where,
      ).toEqual(asSeen.map(pill => pill.name));

      // Room is left at the end of a row before the last one: without it a
      // dense grid would read in the same order, and this would prove nothing.
      if (columns === 1) continue;
      const stripRight = strip.getBoundingClientRect().right;
      const rows = [...new Set(pills.map(pill => pill.top))].slice(0, -1);
      const withRoom = rows.filter(
        top =>
          Math.max(
            ...pills.filter(pill => pill.top === top).map(pill => pill.right),
          ) <
          stripRight - 19 * rem,
      );
      await expect(withRoom.length, `room left, ${where}`).toBeGreaterThan(0);
    }
  },
};

/**
 * One panel in each language, over the same conditions: a date is a
 * different length in each, and so is what is said around it.
 */
function DatesInBothLanguages({
  filter,
  width,
  extraFields = [],
}: {
  filter: FilterTree;
  width: number;
  extraFields?: DataViewDefinition['fields'];
}) {
  return (
    <div
      data-pill-host
      style={{ width, display: 'flex', flexDirection: 'column', gap: 16 }}
    >
      <StandaloneFilterPanel
        slot="zh"
        definition={{
          ...ordersDefinition,
          fields: [...ordersDefinition.fields, ...extraFields],
        }}
        filter={filter}
        {...HOST_LANGUAGE}
      />
      <StandaloneFilterPanel
        slot="en"
        definition={{
          ...ordersDefinition,
          fields: [
            ...ordersDefinition.fields.map(field =>
              field.name === 'createdAt'
                ? { ...field, label: 'Created' }
                : field,
            ),
            ...extraFields,
          ],
        }}
        filter={filter}
        locale="en-US"
      />
    </div>
  );
}

/** One date condition as it is laid out, its boxes measured. */
interface DatePill {
  where: string;
  pill: HTMLElement;
  /** The button that holds the date. */
  date: DOMRect;
  /** The words on it, which end in an ellipsis where it is too narrow. */
  words: HTMLElement;
  name: DOMRect;
  answer: DOMRect;
}

/**
 * Every date condition on screen at one width, each held to what they all
 * keep: the date's button inside its pill and left of the negation and the
 * ✕, and neither the pill nor the strip scrolling sideways.
 */
async function datePillsAt(
  canvasElement: HTMLElement,
  width: number,
): Promise<DatePill[]> {
  const host = canvasElement.querySelector<HTMLElement>('[data-pill-host]')!;
  host.style.width = `${width}px`;
  await nextFrame();

  const found: DatePill[] = [];
  for (const strip of canvasElement.querySelectorAll<HTMLElement>(
    '[data-slot="filter-conditions"]',
  )) {
    const language = strip
      .closest('[data-panel-probe]')!
      .getAttribute('data-panel-probe');
    await expect(
      strip.scrollWidth,
      `[${language}] strip @ ${width}`,
    ).toBeLessThanOrEqual(strip.clientWidth + 1);

    for (const pill of strip.querySelectorAll<HTMLElement>(
      '[data-slot="filter-condition"]',
    )) {
      const where = `[${language}] ${pill.getAttribute('data-path')} @ ${width}`;
      const answer = pill.querySelector<HTMLElement>(
        '[data-slot="filter-answer"]',
      )!;
      const trigger = answer.querySelector<HTMLElement>(
        '[data-slot="popover-trigger"]',
      )!;
      const date = trigger.getBoundingClientRect();
      const frame = pill.getBoundingClientRect();
      const trailing = [...answer.querySelectorAll('button')]
        .filter(button => !button.closest('[data-slot="filter-value"]'))
        .map(button => button.getBoundingClientRect());
      // The negation and the ✕: both are there in simple mode.
      await expect(trailing.length, where).toBe(2);
      for (const button of trailing) {
        await expect(date.right, `${where} vs buttons`).toBeLessThan(
          button.left,
        );
        await expect(button.right, where).toBeLessThanOrEqual(frame.right);
      }
      await expect(date.left, where).toBeGreaterThanOrEqual(frame.left);
      await expect(pill.scrollWidth, where).toBeLessThanOrEqual(
        pill.clientWidth + 1,
      );
      const words = trigger.querySelector<HTMLElement>('span')!;
      // Cut on screen, the date is still whole in the button's name.
      await expect(trigger.getAttribute('aria-label'), where).toContain(
        words.textContent,
      );
      found.push({
        where,
        pill,
        date,
        words,
        name: pill
          .querySelector<HTMLElement>('[data-slot="tooltip-trigger"]')!
          .getBoundingClientRect(),
        answer: answer.getBoundingClientRect(),
      });
    }
  }
  return found;
}

/** A condition, and the same one negated. */
const plainAndNegated = (
  leaf: FilterTree['children'][number],
): FilterTree['children'] => [leaf, { op: 'nor', children: [leaf] }];

/**
 * One bound of time draws two controls, the shape and the date, so its pill
 * takes two columns where there are two: given one, 「2026年12月21日 18:30」
 * ran under the negation and the ✕. Plain and negated, in both languages, on
 * a phone, a tablet and a ~1020px workbench.
 */
export const ADateStaysClearOfItsButtons: Story = {
  render: () => (
    <DatesInBothLanguages
      width={390}
      filter={{
        op: 'and',
        children: plainAndNegated({
          field: 'createdAt',
          operator: FilterOperator.GTE,
          value: { type: 'absolute', from: '2026-12-21T18:30' },
        }),
      }}
    />
  ),
  play: async ({ canvasElement }) => {
    const rem = parseFloat(getComputedStyle(document.documentElement).fontSize);
    for (const width of [390, 768, 1020]) {
      const pills = await datePillsAt(canvasElement, width);
      await expect(pills.length).toBe(4);
      for (const { where, pill, words, name, date } of pills) {
        await expect(pill, where).toHaveAttribute('data-wide');
        if (width < 39.375 * rem) continue;
        // Two columns wide, the sentence is one line and the date is whole.
        await expect(
          name.top < date.bottom && date.top < name.bottom,
          `${where}: one line`,
        ).toBe(true);
        await expect(words.scrollWidth, where).toBeLessThanOrEqual(
          words.clientWidth,
        );
      }
    }
  },
};

/**
 * A span of dates in the ~338px a 390px phone leaves the strip: the answer
 * wraps under the name and the operator as one, and the button that says both
 * dates stays inside the pill and clear of the negation and the ✕. Two
 * moments on another zone's clock are longer than the strip itself, and
 * there the words give way.
 */
export const ADateSpanWrapsOnAPhone: Story = {
  render: () => (
    <DatesInBothLanguages
      width={338}
      extraFields={[{ name: 'day', label: '日期', kind: 'date' }]}
      filter={{
        op: 'and',
        children: [
          ...plainAndNegated({
            field: 'createdAt',
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from: '2026-12-21', to: '2026-12-31' },
          }),
          {
            field: 'day',
            operator: FilterOperator.BETWEEN,
            value: { type: 'absolute', from: '2026-09-21', to: '2026-09-28' },
          },
          ...plainAndNegated({
            field: 'createdAt',
            operator: FilterOperator.BETWEEN,
            value: {
              type: 'absolute',
              from: '2026-12-21T18:30',
              to: '2026-12-31T09:15',
              timeZone: 'America/St_Johns',
            },
          }),
        ],
      }}
    />
  ),
  play: async ({ canvasElement }) => {
    for (const width of [268, 338, 360, 362, 378, 388]) {
      const pills = await datePillsAt(canvasElement, width);
      await expect(pills.length).toBe(10);
      for (const { where, name, answer } of pills)
        await expect(
          answer.top,
          `${where}: the answer on its own line`,
        ).toBeGreaterThanOrEqual(name.bottom);
      // Plain date spans (including the 2-char 日期 field) read whole on 360–388px phone strips.
      if (width >= 360) {
        for (const { where, pill, words } of pills) {
          const path = pill.getAttribute('data-path');
          if (path === '0' || path === '1.0' || path === '2') {
            await expect(
              words.scrollWidth,
              `${where}: whole date span`,
            ).toBeLessThanOrEqual(words.clientWidth);
          }
        }
      }
      // The long timezone datetime spans are cut, which is what keeps them inside.
      await expect(
        pills.some(({ words }) => words.scrollWidth > words.clientWidth),
      ).toBe(true);
    }
  },
};
