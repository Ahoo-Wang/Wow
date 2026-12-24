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

import { XIcon } from 'lucide-react';
import type { ComponentType } from 'react';
import {
  withMovedTo,
  withSlot,
  stageValues,
  withStageOrder,
} from '../../analysis/index.js';
import { chartFamilyOf } from '../../analysis/chartSkeleton.js';
import {
  METRIC_AGAINST,
  METRIC_HEADLINES,
  type ChartFamily,
  type FunnelSpec,
  type MetricCardSpec,
} from '../../model/index.js';
import { without } from '../../model/index.js';
import { IconButton } from '../kit/IconButton.js';
import { useViewMessages } from '../kit/MessagesProvider.js';
import { useListFocus } from './listFocus.js';
import { OrderedCards } from './OrderedCards.js';
import { TreemapSlots, WaterfallSlots } from './CompositionOptions.js';
import { CalendarSlots, LevelSlots, RiverSlots } from './LevelOptions.js';
import { MapSlots } from './MapOptions.js';
import {
  BoxplotSlots,
  CandlestickSlots,
  GaugeSlots,
  ProfileSlots,
} from './StatisticalOptions.js';
import { SeriesList } from './SeriesList.js';
import { UnplacedStages } from './UnplacedStages.js';
import {
  ChoiceField,
  NameField,
  OptionalSlotSelect,
  OptionsSection,
  SlotSelect,
  type Choice,
  type OptionsPageProps,
} from './optionControls.js';

/**
 * The data page: the chart's slots, each filled from the one
 * list that fits it — a position slot lists the dimensions, a measure slot
 * the metrics — so a slot cannot be filled with the wrong kind of column.
 * Entering, every slot is already filled by `fitChartSlots`; the analyst
 * changes the one that is not to their liking.
 */
export function DataTab(props: OptionsPageProps) {
  const family = chartFamilyOf(props.chart.type);
  const Page = family ? DATA_PAGES[family] : undefined;
  return Page ? <Page {...props} /> : null;
}

/**
 * Each family's data page. The compiler holds it to `ChartFamily`, as it
 * holds the kernel's `FAMILY_RULES` and the drawing's `FAMILY_VIEWS`; a type
 * this package does not have has no page.
 */
const DATA_PAGES = {
  cartesian: CartesianData,
  pie: PieData,
  heatmap: HeatmapData,
  scatter: ScatterData,
  funnel: FunnelData,
  metric: MetricData,
  waterfall: WaterfallSlots,
  treemap: TreemapSlots,
  boxplot: BoxplotSlots,
  candlestick: CandlestickSlots,
  gauge: GaugeSlots,
  radar: ProfileSlots,
  parallel: ProfileSlots,
  sunburst: LevelSlots,
  tree: LevelSlots,
  sankey: LevelSlots,
  calendar: CalendarSlots,
  themeRiver: RiverSlots,
  map: MapSlots,
} satisfies Record<ChartFamily, ComponentType<OptionsPageProps>>;

function CartesianData({ chart, shape, onChange }: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.cartesian;
  if (!spec) return null;
  const update = (next: typeof spec) => onChange({ ...chart, cartesian: next });
  return (
    <>
      <SlotSelect
        label={messages.label('label.chart.slot.x')}
        items={shape.groups}
        value={spec.x}
        onChange={alias => update(withSlot(spec, 'x', 'splitBy', alias))}
      />
      {spec.splitBy !== undefined && (
        <SlotSelect
          label={messages.label('label.chart.slot.split')}
          items={shape.groups}
          value={spec.splitBy}
          onChange={alias => update(withSlot(spec, 'splitBy', 'x', alias))}
        />
      )}
      <SeriesList
        type={chart.type}
        spec={spec}
        metrics={shape.quantities}
        measures={shape.measures}
        onChange={update}
      />
    </>
  );
}

function PieData({ chart, shape, onChange }: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.pie;
  if (!spec) return null;
  return (
    <>
      <SlotSelect
        label={messages.label('label.chart.slot.category')}
        items={shape.groups}
        value={spec.category}
        onChange={category =>
          onChange({ ...chart, pie: { ...spec, category } })
        }
      />
      {/* A slice is a share of a whole: only a count or a sum has one
          (`chart.pie.not-additive`, D33 Q56). */}
      <SlotSelect
        label={messages.label('label.chart.slot.value')}
        items={shape.quantities.filter(metric =>
          shape.additive.has(metric.value),
        )}
        value={spec.value}
        onChange={value => onChange({ ...chart, pie: { ...spec, value } })}
      />
    </>
  );
}

function HeatmapData({ chart, shape, onChange }: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.heatmap;
  if (!spec) return null;
  return (
    <>
      <SlotSelect
        label={messages.label('label.chart.slot.rows')}
        items={shape.groups}
        value={spec.y}
        onChange={alias =>
          onChange({ ...chart, heatmap: withSlot(spec, 'y', 'x', alias) })
        }
      />
      <SlotSelect
        label={messages.label('label.chart.slot.columns')}
        items={shape.groups}
        value={spec.x}
        onChange={alias =>
          onChange({ ...chart, heatmap: withSlot(spec, 'x', 'y', alias) })
        }
      />
      <SlotSelect
        label={messages.label('label.chart.slot.value')}
        items={shape.quantities}
        value={spec.value}
        onChange={value => onChange({ ...chart, heatmap: { ...spec, value } })}
      />
    </>
  );
}

function ScatterData({ chart, shape, onChange }: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.scatter;
  if (!spec) return null;
  return (
    <>
      <SlotSelect
        label={messages.label('label.chart.slot.point')}
        items={shape.groups}
        value={spec.category}
        onChange={category =>
          onChange({ ...chart, scatter: { ...spec, category } })
        }
      />
      <SlotSelect
        label={messages.label('label.chart.slot.x-metric')}
        items={shape.quantities}
        value={spec.x}
        onChange={alias =>
          onChange({ ...chart, scatter: withSlot(spec, 'x', 'y', alias) })
        }
      />
      <SlotSelect
        label={messages.label('label.chart.slot.y-metric')}
        items={shape.quantities}
        value={spec.y}
        onChange={alias =>
          onChange({ ...chart, scatter: withSlot(spec, 'y', 'x', alias) })
        }
      />
      <OptionalSlotSelect
        label={messages.label('label.chart.slot.size')}
        none={messages.label('label.chart.slot.none')}
        items={shape.quantities}
        value={spec.size}
        onChange={size =>
          onChange({
            ...chart,
            scatter:
              size === undefined ? without(spec, 'size') : { ...spec, size },
          })
        }
      />
    </>
  );
}

/**
 * A funnel's stages are either the metrics, one each, or the values of one
 * dimension; both are a list in business order, which nothing but the
 * analyst knows, so both lists can be reordered by hand.
 */
function FunnelData({ chart, shape, rows, label, onChange }: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.funnel;
  if (!spec) return null;
  const update = (next: FunnelSpec) => onChange({ ...chart, funnel: next });
  if (spec.stages.from === 'metrics') {
    const { items } = spec.stages;
    const setItems = (next: typeof items) =>
      update({
        ...spec,
        stages: { ...spec.stages, from: 'metrics', items: next },
      });
    return (
      <StageList
        title={messages.label('label.chart.slot.stages')}
        stages={items.map(item => ({
          key: item.metric,
          name:
            shape.metrics.find(metric => metric.value === item.metric)?.label ??
            item.metric,
          given: item.label,
        }))}
        onReorder={(from, to) => setItems(withMovedTo(items, from, to))}
        /**
         * What the stage is called on the drawing. A metric's column title
         * names what was measured — 「金额的总和」 — and a funnel's stage
         * names a step of a business — 「下单」 — which is rarely the same
         * sentence and is knowledge only the analyst has. An emptied box
         * takes the name back rather than storing a blank, so the drawing
         * falls to the column title again.
         */
        onName={(index, given) =>
          setItems(
            items.map((item, at) =>
              at !== index
                ? item
                : given === undefined
                  ? without(item, 'label')
                  : { ...item, label: given },
            ),
          )
        }
      />
    );
  }
  const stages = spec.stages;
  // An order of two or more is the analyst's, and the funnel draws it and
  // nothing else: a value it does not name is listed apart, as not drawn,
  // with a way to add it (#9955). Short of that the funnel is completed
  // from the rows (`withStagesFrom`), so their values are its stages.
  const placed = stages.order.length >= 2;
  const unplaced = stageValues(rows, stages.category).filter(
    value => !stages.order.includes(value),
  );
  const order = placed ? stages.order : [...stages.order, ...unplaced];
  return (
    <>
      <SlotSelect
        label={messages.label('label.chart.slot.stage-of')}
        items={shape.groups}
        value={stages.category}
        onChange={category =>
          update(
            withStageOrder({ ...spec, stages: { ...stages, category } }, []),
          )
        }
      />
      {/* A stage counts what entered and remained: only a metric that adds
          up is one (`chart.funnel.not-additive`). */}
      <SlotSelect
        label={messages.label('label.chart.slot.value')}
        items={shape.quantities.filter(metric =>
          shape.additive.has(metric.value),
        )}
        value={stages.value}
        onChange={value => update({ ...spec, stages: { ...stages, value } })}
      />
      <StageList
        title={messages.label('label.chart.slot.stage-order')}
        stages={order.map(value => ({
          key: value,
          name: label(stages.category, value),
        }))}
        onReorder={(from, to) =>
          update(withStageOrder(spec, withMovedTo(order, from, to)))
        }
        onRemove={index =>
          update(
            withStageOrder(
              spec,
              order.filter((_value, at) => at !== index),
            ),
          )
        }
      />
      <UnplacedStages
        values={placed ? unplaced : []}
        name={value => label(stages.category, value)}
        onAdd={value => update(withStageOrder(spec, [...stages.order, value]))}
      />
    </>
  );
}

/**
 * The stages in the order they are drawn in, carried by the handle every
 * ordered list here is (`OrderedCards`).
 *
 * A stage that comes from a metric also carries a name of its own
 * ({@link onName}), written in a box that is always there rather than
 * behind a menu the way a tray card's name is (`CardMenu.tsx` `CardName`):
 * this panel is a page of boxes and selects — an axis title, a reference
 * line's caption — and a stage's name is one more of them, while a tray
 * card's name is its *heading* and the card has no room left for a box. A
 * fourth icon per stage, opening a menu of one item, would cost a tab stop
 * per stage to say what the box says by standing there.
 */
function StageList({
  title,
  stages,
  onReorder,
  onName,
  onRemove,
}: {
  title: string;
  /** `name` is what the stage is called by default; `given`, what was typed. */
  stages: { key: string; name: string; given?: string }[];
  onReorder(from: number, to: number): void;
  /** Names a stage, or takes the name back on an emptied box. */
  onName?(index: number, given: string | undefined): void;
  onRemove?(index: number): void;
}) {
  const messages = useViewMessages();
  // A stage that goes leaves the keyboard on the stage that took its place
  // (`listFocus.ts`); one that moves keeps it on its handle, which moves
  // with it.
  const focus = useListFocus({
    list: '[data-slot="chart-options-stages"]',
    item: '[data-slot="stage-card"]',
  });
  return (
    <OptionsSection name="stages" title={title}>
      <OrderedCards
        slot="stage-card"
        mark="stage"
        voice="stage-announcement"
        label={title}
        // The handle and the voice name the stage as it reads on screen:
        // once it has been given a name, that is the stage as far as the
        // analyst is concerned.
        items={stages.map(stage => ({
          ...stage,
          name:
            stage.given === undefined ? stage.name : messages.say(stage.given),
          fallback: stage.name,
        }))}
        onReorder={onReorder}
      >
        {(stage, index) => (
          <>
            {onName ? (
              <NameField
                label={messages.label('label.chart.stage-name', {
                  name: stage.fallback,
                })}
                placeholder={stage.fallback}
                value={stage.given}
                onChange={given => onName(index, given)}
              />
            ) : (
              // Cut off at the card's width; `title` is how a pointer
              // reads the rest of it.
              <span
                data-slot="stage-name"
                className="fve:truncate fve:font-medium"
                title={stage.name}
              >
                {stage.name}
              </span>
            )}
            {onRemove && (
              <IconButton
                label={messages.label('label.chart.remove-stage', {
                  name: stage.name,
                })}
                variant="ghost"
                size="icon-xs"
                className="fve:ml-auto"
                disabled={stages.length <= 2}
                onClick={event => {
                  focus.removing(event, index);
                  onRemove(index);
                }}
              >
                <XIcon />
              </IconButton>
            )}
          </>
        )}
      </OrderedCards>
    </OptionsSection>
  );
}

function MetricData({
  chart,
  shape,
  onChange,
  yearAgoGapOf,
}: OptionsPageProps) {
  const messages = useViewMessages();
  const spec = chart.metric;
  if (!spec) return null;
  const update = (next: MetricCardSpec) => onChange({ ...chart, metric: next });
  const others: Choice[] = shape.quantities.filter(
    metric => metric.value !== spec.metric,
  );
  // A headline that is a moment is written out as it is: nothing is
  // compared with it (`chart.metric.moment`), so the comparison is not asked.
  const moment = shape.moments.has(spec.metric);
  const trend = spec.trend;
  const headline = trend?.headline === 'whole' ? 'whole' : 'last';
  // What the last period is measured against (D90): the period before, or
  // the same period a year earlier where the source computes it. A source
  // that cannot keeps the choice on screen, greyed, and says why — unless a
  // stored card already holds it, which stays choosable to be undone.
  const against =
    trend?.against === 'previous-year' ? 'previous-year' : 'previous';
  const yearGap = moment ? 'not-measured' : yearAgoGapOf?.(spec.metric);
  return (
    <>
      {/*
        What the big number is, over a trend: the last period that has ended
        (the default) or the whole range. First, because it decides what
        the comparison and the target below are measured over, and its hint
        says so for the reading chosen.
      */}
      {trend && (
        <ChoiceField
          data-slot="metric-headline"
          label={messages.label('label.chart.headline')}
          hint={messages.label(`label.chart.headline.${headline}.hint`)}
          items={METRIC_HEADLINES.map(value => ({
            value,
            label: messages.label(`label.chart.headline.${value}`),
          }))}
          value={headline}
          onChange={next =>
            update({
              ...spec,
              trend:
                next === 'whole'
                  ? { ...trend, headline: next }
                  : without(trend, 'headline'),
            })
          }
        />
      )}
      {trend && headline === 'last' && yearAgoGapOf && (
        <ChoiceField
          data-slot="metric-against"
          label={messages.label('label.chart.against')}
          hint={messages.label(
            yearGap === undefined
              ? `label.chart.against.${against}.hint`
              : `label.chart.against.gap.${yearGap}`,
          )}
          items={METRIC_AGAINST.map(value => ({
            value,
            label: messages.label(`label.chart.against.${value}`),
            disabled:
              value === 'previous-year' &&
              yearGap !== undefined &&
              against !== 'previous-year',
          }))}
          value={against}
          onChange={next =>
            update({
              ...spec,
              trend:
                next === 'previous-year'
                  ? { ...trend, against: next }
                  : without(trend, 'against'),
            })
          }
        />
      )}
      <SlotSelect
        label={messages.label('label.chart.slot.value')}
        items={shape.metrics}
        value={spec.metric}
        onChange={metric =>
          // The comparison names another metric; the headline moving onto
          // it leaves nothing to compare with. Moving onto a moment leaves
          // nothing to compare, aim at or format.
          update(
            shape.moments.has(metric)
              ? {
                  ...without(
                    without(without(spec, 'compare'), 'target'),
                    'format',
                  ),
                  metric,
                }
              : spec.compare?.metric === metric
                ? { ...without(spec, 'compare'), metric }
                : { ...spec, metric },
          )
        }
      />
      {!moment && (
        <OptionalSlotSelect
          label={messages.label('label.chart.compare-with')}
          none={messages.label('label.chart.slot.none')}
          items={others}
          value={spec.compare?.metric}
          onChange={metric =>
            update(
              metric === undefined
                ? without(spec, 'compare')
                : {
                    ...spec,
                    compare: {
                      ...spec.compare,
                      metric,
                      mode: spec.compare?.mode ?? 'delta',
                    },
                  },
            )
          }
        />
      )}
      {spec.compare && (
        <ChoiceField
          label={messages.label('label.chart.compare-mode')}
          items={(['delta', 'percent'] as const).map(mode => ({
            value: mode,
            label: messages.label(`label.chart.compare.${mode}`),
          }))}
          value={spec.compare.mode}
          onChange={mode =>
            update({ ...spec, compare: { ...spec.compare!, mode } })
          }
        />
      )}
    </>
  );
}
