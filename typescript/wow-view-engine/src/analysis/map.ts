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

import type {
  AnalysisViewConfig,
  MapSpec,
  RecordData,
} from '../model/index.js';
import {
  hasAnyCurrency,
  hasDistinctCurrencies,
  registerChartCurrencies,
} from './chartCurrencies.js';
import { measure, measuredRows, type RowReader } from './chartRows.js';
import { amountCurrency, heldCurrency } from './currency.js';

/** One region of a map: a value of the region dimension and its number. */
export interface MapRegion {
  /** The group value it stands for. */
  group: unknown;
  value: number;
}

/**
 * What a map chart draws: a value per region.
 * @experimental
 */
export interface MapData {
  type: 'map';
  /** The measured regions, largest first — the order the reading lists them. */
  regions: MapRegion[];
  /** The smallest and the largest measured number: the colour scale's ends. */
  low: number;
  high: number;
  /**
   * How many rows have no number: a region with nothing measured is no
   * shade, and is left out rather than drawn as 0.
   */
  omitted: number;
}

/**
 * A map's regions: each row a region and its number, largest first. Which of
 * them the map has an area for is the map's to say, and the drawing counts
 * the ones it could not place (`drawnRegions` in `/ui`); the scale's ends
 * are measured regions only, never a 0 written in.
 */
export function shapeMap(
  spec: MapSpec,
  rows: readonly RecordData[],
  read: RowReader = measure,
  config?: Pick<AnalysisViewConfig, 'metrics'>,
): MapData {
  const { drawn, omitted } = measuredRows(rows, [spec.value], read);
  const pairs = drawn.map(({ row, values }) => ({
    region: { group: row[spec.region], value: values[0] },
    currency: config ? amountCurrency(spec.value, config, row) : undefined,
    held: config ? heldCurrency(spec.value, config, row) : undefined,
  }));
  pairs.sort((a, b) => b.region.value - a.region.value);
  const regions = pairs.map(pair => pair.region);
  const values = regions.map(region => region.value);
  const data: MapData = {
    type: 'map',
    regions,
    low: values.length > 0 ? Math.min(...values) : 0,
    high: values.length > 0 ? Math.max(...values) : 0,
    omitted,
  };
  const held = pairs.map(pair => pair.held);
  if (hasAnyCurrency(held)) {
    registerChartCurrencies(data, {
      type: 'map',
      regions: pairs.map(pair => pair.currency),
      mixed: hasDistinctCurrencies(held),
    });
  }
  return data;
}
