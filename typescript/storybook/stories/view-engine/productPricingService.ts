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

import type { RecordData } from '@ahoo-wang/wow-view-engine';
import { PRICING_EVENT } from './productPricingEvents.js';
import { installRecordedWowService } from './recordedWowService.js';
import { DeletionState } from '@ahoo-wang/wow-client/dsl';

/**
 * The hosts the product pricing consoles' regression stories point at. No
 * network answers them: the installers below do, in the page.
 */
export const RECORDED_PRICING_HOST = 'https://pricing.example.test';
export const RECORDED_PRICING_EVENTS_HOST =
  'https://pricing-events.example.test';

/** 2026-05-20 10:00 in Shanghai: every time below is counted from it. */
const START = Date.parse('2026-05-20T02:00:00.000Z');
const DAY_MS = 86_400_000;
const at = (days: number, seconds = 0) =>
  START + days * DAY_MS + seconds * 1000;

/** A product as a pricing holds it: `searchCode` is its code and its brand. */
function product(
  id: string,
  brandId: string,
  brandName: string,
  code: string,
  bizId: string,
) {
  return {
    id,
    brandId,
    code,
    isComposite: false,
    brandName,
    bizId,
    orderNo: '',
    searchCode: `${code.replace(/[^A-Z0-9]/g, '')}||${brandName}`,
  };
}

/** The products the recorded pricings price. */
const SKU = {
  'SK-1': product('SK-1', 'B1', '示例电器', 'BTN-22Y/DC6V Y', ''),
  'SK-2': product('SK-2', 'B1', '示例电器', 'BTN-22R', '1001'),
  'SK-3': product('SK-3', 'B1', '示例电器', 'BTN-22W/AC220V S', '1002'),
  'SK-4': product('SK-4', 'B3', '示例断路器', 'MCB-3P-32A', '3001'),
  'SK-5': product('SK-5', 'B2', '示例传感', 'ANG 12N/L', '2001'),
} as const;

type SkuId = keyof typeof SKU;

/**
 * The last millisecond of the day `days` from today, which is how the
 * service writes a deadline. The views compare deadlines against today —
 * in force, lapsing within six months — so the recorded deadlines are kept
 * as distances from the day the twin runs, and answer the same on any day.
 */
function deadlineIn(days: number): number {
  const end = new Date();
  end.setHours(23, 59, 59, 999);
  return end.getTime() + days * DAY_MS;
}

/**
 * Pricings shaped like the snapshots the pricing service returns for
 * `product_pricing`, with the brands, the products, the ids, the prices and
 * the times made up: one forward product's four quantity tiers, one proxy
 * spot product's three, and one pricing each of three more products — one
 * of them stopped and one lapsed, for the status views to have something to
 * show.
 */
export const RECORDED_PRICINGS: RecordData[] = [
  pricing('PP-SK-2-FORWARD-1000', 'SK-2', 1000, 3200, {
    eventTime: at(120, 13),
  }),
  pricing('PP-SK-2-FORWARD-100', 'SK-2', 100, 3600, {
    eventTime: at(120, 9),
  }),
  pricing('PP-SK-2-FORWARD-10', 'SK-2', 10, 3900, {
    eventTime: at(120, 4),
  }),
  pricing('PP-SK-2-FORWARD-1', 'SK-2', 1, 4400, {
    eventTime: at(120),
  }),
  pricing('PP-SK-3-PROXY-500', 'SK-3', 500, 84.5, {
    eventTime: at(119, 8),
  }),
  pricing('PP-SK-3-PROXY-50', 'SK-3', 50, 96.4, {
    eventTime: at(119, 4),
  }),
  pricing('PP-SK-3-PROXY-1', 'SK-3', 1, 139.9, {
    eventTime: at(119),
  }),
  pricing('PP-SK-5-PROXY-10', 'SK-5', 10, 126.25, {
    firstEventTime: at(0),
    eventTime: at(70, 300),
    version: 4,
    deadline: deadlineIn(60),
  }),
  pricing('PP-SK-4-PROXY-1', 'SK-4', 1, 95, {
    eventTime: at(0, 1),
    status: 'INACTIVE',
    deadline: deadlineIn(250),
  }),
  pricing('PP-SK-1-SPOT-1', 'SK-1', 1, 130, {
    firstEventTime: at(45),
    eventTime: at(45, 6002),
    version: 9,
    status: 'EXPIRED',
    deadline: deadlineIn(-10),
  }),
];

/** A pricing's delivery, which its id spells: forward 8–12 weeks, proxy spot or spot. */
function deliveryOf(id: string) {
  if (id.includes('-FORWARD-'))
    return { type: 'FORWARD', deliveryCycle: { start: 8, end: 12 } };
  if (id.includes('-PROXY-'))
    return { type: 'PROXY_SPOT', deliveryCycle: { start: 0, end: 0 } };
  return { type: 'SPOT', deliveryCycle: { start: 0, end: 0 } };
}

function pricing(
  id: string,
  sku: SkuId,
  minOrderQuantity: number,
  price: number,
  {
    eventTime,
    firstEventTime = eventTime,
    version = 1,
    status = DeletionState.ACTIVE,
    deadline = deadlineIn(460),
  }: {
    eventTime: number;
    firstEventTime?: number;
    version?: number;
    status?: string;
    deadline?: number;
  },
): RecordData {
  return {
    contextName: 'pricing-service',
    aggregateName: 'product_pricing',
    tenantId: 'tenant-a',
    ownerId: '',
    spaceId: '',
    version,
    firstOperator: '(0)',
    operator: '(0)',
    firstEventTime,
    eventTime,
    state: {
      id,
      skuId: SKU[sku],
      deliveryTime: deliveryOf(id),
      minOrderQuantity,
      price,
      status,
      deadline,
      productCostId: null,
      productCostVersion: null,
    },
    snapshotTime: eventTime,
    tags: {},
    deleted: false,
    aggregateId: id,
  };
}

type EventKind = keyof typeof PRICING_EVENT;

/** Wow names an event by its type, in snake case. */
const EVENT_NAME: Record<EventKind, string> = {
  saved: 'product_pricing_saved',
  statusChanged: 'product_pricing_status_changed',
  tagsApplied: 'default_resource_tags_applied',
};

/** What a saved pricing says: the product, its delivery, quantity and price. */
function saved(
  id: string,
  sku: SkuId,
  minOrderQuantity: number,
  price: number,
  deadline: number,
) {
  return {
    skuId: SKU[sku],
    deliveryTime: deliveryOf(id),
    minOrderQuantity,
    price,
    deadline,
  };
}

const TAGS = { tags: { 'example.namespace': ['default'] } };
const ACTIVE = { status: DeletionState.ACTIVE };

/** The two pricings saved more than once, and what a save says of each. */
const SPOT = 'PP-SK-1-SPOT-1';
const REPRICED = 'PP-SK-5-PROXY-10';
const saveSpot = () => saved(SPOT, 'SK-1', 1, 130, at(410));
const reprice = (price: number) => saved(REPRICED, 'SK-5', 10, price, at(225));

/**
 * The event streams of five of those pricings, shaped like the ones the
 * service returns for `product_pricing` — the caller's headers left out:
 * one saved three times over, each save followed by its tags and its
 * status; one repriced from 104.6 to 126.25; two of one product's tiers;
 * and one saved once.
 */
export const RECORDED_PRICING_EVENTS: RecordData[] = [
  stream(SPOT, 1, at(45), 'saved', saveSpot()),
  stream(SPOT, 2, at(45, 1), 'tagsApplied', TAGS),
  stream(SPOT, 3, at(45, 2), 'statusChanged', ACTIVE),
  stream(SPOT, 4, at(45, 5900), 'saved', saveSpot()),
  stream(SPOT, 5, at(45, 5901), 'tagsApplied', TAGS),
  stream(SPOT, 6, at(45, 5902), 'statusChanged', ACTIVE),
  stream(SPOT, 7, at(45, 6000), 'saved', saveSpot()),
  stream(SPOT, 8, at(45, 6001), 'tagsApplied', TAGS),
  stream(SPOT, 9, at(45, 6002), 'statusChanged', ACTIVE),
  stream(
    'PP-SK-2-FORWARD-1',
    1,
    at(120),
    'saved',
    saved('PP-SK-2-FORWARD-1', 'SK-2', 1, 4400, at(590)),
  ),
  stream(
    'PP-SK-2-FORWARD-10',
    1,
    at(120, 4),
    'saved',
    saved('PP-SK-2-FORWARD-10', 'SK-2', 10, 3900, at(590)),
  ),
  stream(
    'PP-SK-4-PROXY-1',
    1,
    at(0, 1),
    'saved',
    saved('PP-SK-4-PROXY-1', 'SK-4', 1, 95, at(310)),
  ),
  stream(REPRICED, 1, at(0), 'saved', reprice(104.6)),
  stream(REPRICED, 2, at(70), 'saved', reprice(126.25)),
  stream(REPRICED, 3, at(70, 1), 'saved', reprice(126.25)),
  stream(REPRICED, 4, at(70, 300), 'saved', reprice(126.25)),
];

/** One stream: what one command appended to one pricing. */
function stream(
  aggregateId: string,
  version: number,
  createTime: number,
  kind: EventKind,
  body: object,
): RecordData {
  const id = `${aggregateId}-v${version}`;
  return {
    contextName: 'pricing-service',
    aggregateName: 'product_pricing',
    header: { upstream_name: EVENT_NAME[kind] },
    aggregateId,
    tenantId: 'tenant-a',
    ownerId: '',
    spaceId: '',
    commandId: `${id}-command`,
    requestId: `${id}-request`,
    version,
    body: [
      {
        id: `${id}-event`,
        name: EVENT_NAME[kind],
        revision: '0.0.1',
        bodyType: PRICING_EVENT[kind],
        body,
      },
    ],
    createTime,
    size: 1,
    id,
  };
}

/**
 * Answers the snapshot queries the pricing console sends to the recorded
 * host. The console is read-only, so there is no command to answer.
 *
 * Returns the uninstaller, as `beforeEach` expects.
 */
export function installRecordedPricingService(): () => void {
  return installRecordedWowService({
    host: RECORDED_PRICING_HOST,
    route: '/pricing/product_pricing/snapshot/query',
    documents: RECORDED_PRICINGS,
  });
}

/**
 * Answers the event stream queries the pricing event console sends to the
 * recorded host.
 *
 * Returns the uninstaller, as `beforeEach` expects.
 */
export function installRecordedPricingEventService(): () => void {
  return installRecordedWowService({
    host: RECORDED_PRICING_EVENTS_HOST,
    route: '/pricing/product_pricing/events/query',
    documents: RECORDED_PRICING_EVENTS,
  });
}
