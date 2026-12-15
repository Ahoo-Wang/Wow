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

export {
  INSIGHTS_NOW,
  RETAIL_DATASET_IDS,
  SCOPED_SALES_ACCESS,
  type RetailDatasetId,
  type RetailDatasetSeed,
} from './retailSchemaHelpers.js';
export {
  buildLiveOrderLedgerSeed,
  buildSalesPanoramaSeed,
} from './salesAndLedgerData.js';
export {
  buildMemberRetentionSeed,
  buildRefundAttributionSeed,
} from './refundAndMemberData.js';

import type { RetailDatasetSeed } from './retailSchemaHelpers.js';
import {
  buildLiveOrderLedgerSeed,
  buildSalesPanoramaSeed,
} from './salesAndLedgerData.js';
import {
  buildMemberRetentionSeed,
  buildRefundAttributionSeed,
} from './refundAndMemberData.js';

export function allRetailDatasetSeeds(): RetailDatasetSeed[] {
  return [
    buildSalesPanoramaSeed(),
    buildRefundAttributionSeed(),
    buildMemberRetentionSeed(),
    buildLiveOrderLedgerSeed(),
  ];
}
