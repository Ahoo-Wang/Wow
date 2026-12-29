# From commands to actions

A command on a record is declared, not drawn. The host says **what**: which commands, when each is available, what a refusal says, whether to ask first and what to ask for. The engine does **where and how**: the row's button and menu, the selection bar, the record detail, the question and the form, a selection partly able to take it, a few at a time with progress and stop, the outcome, the refresh. In depth: [Actions](https://wow.ahoo.me/typescript/view-engine/actions) (declaring, `rowFields`, placement, confirmation and forms, bulk, outcomes, slots, `actionHarness`).

## Decide, command by command

| Decision | How to decide | Declare |
| --- | --- | --- |
| Does it reach the screen? | A person issues it on a record in the course of the work the view supports. Commands a process or a saga issues, creation, and edits of many fields belong elsewhere (a form page of the host's own). | One entry in `actions([...])` |
| Which one is pressed most? | The next step of the queue (ship a paid order, retry a failure). At most one per resource. | `primary: true` |
| When is it available? | The aggregate's own rule, read from the record's state: the same condition the command handler checks. Do not invent a stricter one; the server keeps the last word. | `available: (row, { now, input }) => true \| reason` |
| What does a refusal say? | Why not, in the audience's words, and what to do instead where there is something (「只有已付款的订单能发货」). Never a code or a constant. | a `text(key)` reason |
| Does it read fields the view may not show? | The rule reads state fields; a row carries only the shown columns, the row key, card fields and the fields sorts and summaries read. A development build (`NODE_ENV=development`) warns `record.action.unfetched` through `onIssue` when a rule reads a field the row did not fetch: open each view with actions once while developing. There the rules see each row through a read-watching proxy (`structuredClone` of it throws); production passes rows as they are. | the definition's `record.rowFields` (ask `wow-view-definition`) |
| Does availability change with time alone? | A hold that expires, a timeout passing. | `changesAt: (row, { now }) => Date \| null` (`now` is a `Date` too); the engine asks again then, keep no timer |
| May this person do it at all? | A role the host knows. | `hidden: row => …` (absent), as against `available` (disabled with why) |
| Does it lose something? | Cancelling, refunding, deleting, forcing past a limit: what is lost does not come back. | `tone: 'danger'` and `confirm: { title, body }` saying the consequence — or `confirm: (input, rows = []) => ({ title, body, values })` where the key alone does not tell records apart, `values` filling the words' `{name}`s from the rows; `ask` left out (`'always'`), so one record is asked too |
| Is it a routine step that cannot be undone? | Shipping a paid order: irreversible, but the next step of the work, not a loss. | `confirm: { title }` with `ask` left out (`'always'`): one record is asked too; no danger tone |
| Is it undone as easily as done, but worth counting for many? | Changing a warehouse, a priority. | `confirm: { title, ask: 'bulk' }`: one record runs at a press, a selection is counted first |
| May a selection take it? | Only if running it on many at once is something people do and recoverable. | `on: ['row', 'detail']` to keep it off the selection bar |
| What else does it need? | A value the command carries: a reason, a new value. One field of options becomes a choice in the menu (with a `confirm` asked once after the pick, unless `ask: 'bulk'`); anything else a form in the question. | `form: { name: { label, options \| input, required, initial } }`; `run(row, input, { signal })` |
| Which record does it go to? | The aggregate id, whatever the row key is. With a business `rowKey` (an order number), read the id off the row; the definition lists it in `record.rowFields`. | `run: row => commands.ship(idOf(row))` |
| When is it done? | Only once the read model shows it, so the refresh after shows the new state. | `run` sends with the wait plan `WaitPlan.SNAPSHOT` (the `Wow-Wait` header; or the projection's stage the view reads) and throws on refusal |
| What if no answer comes back? | A timeout, an abort or a dropped connection after sending leaves the outcome unknown, and so does a 5xx that says nothing of the command: one without a `code` of the service's, a gateway's own, or `http.<status>`, a peer's that the service passed on. So does a command that failed or was rejected past its own commit (`wow.subscription.parked`, a handler's rejection, a command a saga derived): it may have been carried out. The engine says 「结果未知，先刷新核对」 and lets go of those rows, and the reader may press again after checking. So the command must be idempotent. | `run` sends the aggregate version the row showed — `expectedVersion` (`If-Match`; the definition lists `version` in `record.rowFields`) — so a second send after the first took is refused as a conflict rather than applied twice; the client gives each send a request id (`Wow-Request-Id`), by which the service answers a retry of that send with the first outcome; `timeout: ms` where a hung request should stop holding the surface |

`run` takes one record; the engine runs a selection a few at a time. What `run` throws is the host's monitoring's too: the environment's `onError` hears it as `kind: 'action'`, with the action's id and the record. There is no batch `runMany` until the service has a batch command. Slots (`slots: { row, bulk, global }`) are for what a declaration cannot say — a link out, a control of the host's own — and a slot that sends a command calls the context's `run` so it reports on the same line.

## An example

The order aggregate takes `ShipOrder` (only when paid), `CancelOrder` (only before it ships, with a reason) and `ChangeWarehouse`. The definition (`wow-view-definition`) keys rows by the order number and lists `aggregateId`, `state.status` and `state.warehouse` in `record.rowFields`.

<!-- typecheck: file=orderCommands.ts -->

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import { CommandClient, WaitPlan } from '@ahoo-wang/wow-client';

/** The commands a person issues on one order, by aggregate id. Each resolves once the snapshot shows it. */
export interface OrderCommands {
  ship(id: string): Promise<void>;
  cancel(id: string, reason: string): Promise<void>;
  moveTo(id: string, warehouse: string): Promise<void>;
}

export function orderCommands(fetcher: Fetcher): OrderCommands {
  // Prefer the generated `<Aggregate>CommandClient` (or pass `{ manifest: <Context>Manifest }`), which sends without
  // fetching `GET /wow/manifest` (disabled on the public port unless `wow.http.manifest.enabled: true`).
  const commands = new CommandClient({ fetcher });
  // `Wow-Wait: snapshot`: the engine reads the view again right after `run` resolves.
  const plan = WaitPlan.SNAPSHOT;
  const send = async (name: string, id: string, body: object = {}) => {
    // The route, `/sales/order/{id}/ship-order`, is derived from the full type name and the
    // service's Manifest, which the client fetches once; it encodes the id. A refused command rejects; the engine reports the service's
    // reason and leaves the order selected.
    await commands.wait({ command: `sales.order.${name}`, body, aggregateId: id, wait: plan });
  };
  return {
    ship: id => send('ShipOrder', id),
    cancel: (id, reason) => send('CancelOrder', id, { reason }),
    moveTo: (id, warehouse) => send('ChangeWarehouse', id, { warehouse }),
  };
}
```

<!-- typecheck: file=orderActions.ts -->

```ts
import { actions, text, type RecordRow } from '@ahoo-wang/wow-view-engine';
import type { OrderCommands } from './orderCommands';

interface OrderState {
  status?: string;
  warehouse?: string;
}

/** The fields below are the definition's `record.rowFields`. */
const stateOf = (row: RecordRow) => (row.data.state ?? {}) as OrderState;
/** The aggregate id: `row.key` is the order number people look up. */
const idOf = (row: RecordRow) => String(row.data.aggregateId);

export const orderActions = (commands: OrderCommands) =>
  actions([
    {
      id: 'ship',
      label: text('orders.ship'),
      primary: true,
      available: row =>
        stateOf(row).status === 'PAID' ? true : text('orders.shipNotPaid'),
      // Routine but not undone: asked for one order too (`ask` left at
      // 'always'), with no danger tone.
      confirm: { title: text('orders.shipTitle') },
      run: row => commands.ship(idOf(row)),
    },
    {
      id: 'cancel',
      label: text('orders.cancel'),
      // A loss: asked for one order too, and the consequence said.
      tone: 'danger',
      available: row =>
        ['PENDING_PAYMENT', 'PAID'].includes(stateOf(row).status ?? '')
          ? true
          : text('orders.cancelShipped'),
      confirm: {
        title: text('orders.cancelTitle'),
        body: text('orders.cancelBody'),
      },
      form: {
        reason: { label: text('orders.cancelReason'), input: 'text' },
      },
      // Not over a selection: each cancellation has its own reason.
      on: ['row', 'detail'],
      run: (row, { reason }) => commands.cancel(idOf(row), String(reason)),
    },
    {
      id: 'warehouse',
      label: text('orders.moveTo'),
      // One field of options: a choice in the menu, no form.
      form: {
        warehouse: {
          label: text('orders.warehouse'),
          options: [
            { value: 'SH', label: text('orders.shanghai') },
            { value: 'GZ', label: text('orders.guangzhou') },
          ],
        },
      },
      // The warehouse the order already ships from is not offered again.
      available: (row, { input }) =>
        input?.warehouse !== undefined &&
        input.warehouse === stateOf(row).warehouse
          ? text('orders.sameWarehouse')
          : true,
      // Undone as easily: one order moves at its pick; a selection is
      // counted first. Without `ask: 'bulk'` the pick would ask once.
      confirm: { title: text('orders.moveTitle'), ask: 'bulk' },
      run: (row, { warehouse }) =>
        commands.moveTo(idOf(row), String(warehouse)),
    },
  ]);
```

Bind them on the resource: `bind('orders', { route, actions: orderActions(orderCommands(appFetcher)) })`.

Every word is a key; their words go beside the definition's (`ORDER_WORDS`), and `ViewHost`'s `messages` takes both. A question is said with `{count}`, the records it goes to, and for a choice `{value}`, the picked option's own words (its `label` said in the reader's language). Where a language says one apart, add a `-one` key; Chinese does not, so its table has none:

<!-- typecheck: file=orderActionWords.ts -->

```ts
export const ORDER_ACTION_WORDS = {
  'zh-CN': {
    'orders.ship': '发货',
    'orders.shipNotPaid': '只有已付款的订单能发货',
    'orders.shipTitle': '发货 {count} 个订单？',
    'orders.cancel': '取消订单',
    'orders.cancelShipped': '已发货的订单不能取消，请走退货',
    'orders.cancelTitle': '取消这个订单？',
    'orders.cancelBody': '取消后买家的付款原路退回，订单不能恢复。',
    'orders.cancelReason': '取消原因',
    'orders.moveTo': '改发货仓',
    'orders.shanghai': '上海仓',
    'orders.guangzhou': '广州仓',
    'orders.sameWarehouse': '订单已在这个仓',
    'orders.moveTitle': '把 {count} 个订单改到{value}？',
  },
  en: {
    'orders.ship': 'Ship',
    'orders.shipNotPaid': 'Only a paid order can ship',
    'orders.shipTitle': 'Ship {count} orders?',
    'orders.shipTitle-one': 'Ship this order?',
    'orders.cancel': 'Cancel order',
    'orders.cancelShipped': 'A shipped order cannot be cancelled; start a return',
    'orders.cancelTitle': 'Cancel this order?',
    'orders.cancelBody':
      "The buyer's payment is refunded, and the order cannot be restored.",
    'orders.cancelReason': 'Reason',
    'orders.moveTo': 'Change warehouse',
    'orders.shanghai': 'Shanghai',
    'orders.guangzhou': 'Guangzhou',
    'orders.sameWarehouse': 'The order already ships from there',
    'orders.moveTitle': 'Move {count} orders to {value}?',
    'orders.moveTitle-one': 'Move this order to {value}?',
  },
} as const;
```

## The harness test

`actionHarness` reads the declarations by the engine's own rules, without a screen. Cover each rule on representative rows, what each place offers, what a press asks, and that `run` sends the right command to the right id. It runs in Node, like `admit` (the Node Vitest config and how to point Vitest at it are under "Where the tests run" below).

<!-- typecheck-context
import { orderActions } from './orderActions';
import type { OrderCommands } from './orderCommands';
declare function expect(value: unknown): { toEqual(expected: unknown): void; toBe(expected: unknown): void; toHaveBeenCalledWith(...args: unknown[]): void };
declare const vi: { fn<T extends (...args: never[]) => unknown>(impl: T): T };
-->

```ts
import { text, type RecordRow } from '@ahoo-wang/wow-view-engine';
import { actionHarness } from '@ahoo-wang/wow-view-engine/testing';

// Keyed by the order number, as the definition's `rowKey`; the id in data.
const row = (no: string, status: string): RecordRow => ({
  key: no,
  data: { aggregateId: `id-${no}`, state: { status, warehouse: 'SH' } },
});
const commands: OrderCommands = {
  ship: vi.fn(() => Promise.resolve()),
  cancel: vi.fn(() => Promise.resolve()),
  moveTo: vi.fn(() => Promise.resolve()),
};
const orders = actionHarness(
  orderActions(commands),
  [row('O-1', 'PAID'), row('O-2', 'SHIPPED')],
  { now: () => new Date('2026-09-30T00:00:00Z') },
);

// Where each is offered, and why a record does not take one.
expect(orders.at('bulk')).toEqual(['ship', 'warehouse']);
expect(orders.state('ship', 'O-2')).toEqual({
  hidden: false,
  available: false,
  reason: text('orders.shipNotPaid'),
});
// A selection splits into the able and the refused, grouped by reason.
expect(orders.bulk('ship').able).toEqual(['O-1']);
expect(orders.bulk('ship').reasons).toEqual([
  { reason: text('orders.shipNotPaid'), count: 1, keys: ['O-2'] },
]);
// What a press asks: `{ asks, confirm }`, the declared question or null.
expect(orders.asks('ship', 'row').asks).toBe(true);
// `ask: 'bulk'` on one record: not asked, though the question is declared.
expect(orders.asks('warehouse', 'row', { warehouse: 'GZ' })).toEqual({
  asks: false,
  confirm: { title: text('orders.moveTitle'), ask: 'bulk' },
});
expect(orders.asks('cancel', 'row')).toEqual({
  asks: true,
  confirm: {
    title: text('orders.cancelTitle'),
    body: text('orders.cancelBody'),
  },
});
// A choice's options, a form's blank required fields.
expect(orders.choice('warehouse')?.map(option => option.value)).toEqual([
  'SH',
  'GZ',
]);
expect(orders.state('warehouse', 'O-1', { warehouse: 'SH' }).reason).toBe(
  text('orders.sameWarehouse'),
);
expect(orders.missing('cancel', {})).toEqual(['reason']);
// No rule here flips with time alone.
expect(orders.changesAt()).toBe(null);
// `run` sends to the aggregate id, not the row key.
await orders.run('cancel', 'O-1', { reason: '买家要求' });
expect(commands.cancel).toHaveBeenCalledWith('id-O-1', '买家要求');
```

`run` on a record the action does not take rejects with `ActionRefusedError` and its reason, as the engine would refuse to send it.

### Every action word, in every language

`admit` reads definitions only; the actions' words are checked here. `withText` walks the declarations for every key written in them (labels, questions, forms, options) and reports each one without words; a refusal is returned by `available`, so read it off the harness and look its key up with `textKeyOf`:

<!-- typecheck-context
import type { ActionHarness } from '@ahoo-wang/wow-view-engine/testing';
import { orderActions } from './orderActions';
import { ORDER_ACTION_WORDS } from './orderActionWords';
import type { OrderCommands } from './orderCommands';
declare const commands: OrderCommands;
/** The harness above. */
declare const orders: ActionHarness;
declare const ORDER_WORDS: Record<'zh-CN' | 'en', Record<string, string>>;
declare function expect(value: unknown): { toEqual(expected: unknown): void };
declare const it: { each<T>(cases: readonly T[]): (name: string, body: (value: T) => void) => void };
-->

```ts
import { textKeyOf, withText } from '@ahoo-wang/wow-view-engine';

it.each(['zh-CN', 'en'] as const)('every action key has words in %s', locale => {
  const words: Record<string, string> = { ...ORDER_WORDS[locale], ...ORDER_ACTION_WORDS[locale] };
  const missing = new Set<string>();
  withText(orderActions(commands), key => words[key], key => missing.add(key));
  // One refusal of each rule, on the rows that meet it.
  for (const { reason } of [
    orders.state('ship', 'O-2'),
    orders.state('cancel', 'O-2'),
    orders.state('warehouse', 'O-1', { warehouse: 'SH' }),
  ]) {
    const key = reason === null ? null : textKeyOf(reason);
    if (key !== null && words[key] === undefined) missing.add(key);
  }
  expect([...missing]).toEqual([]);
});
```

### The command client

Test the commands themselves against a stubbed `fetch` (`vi.stubGlobal('fetch', …)` returning `Response.json({ status: 'succeeded' })`): the path with the id encoded in it (`a/1` → `a%2F1`), the body, and the `Wow-Wait` header the plan writes.

### Where the tests run

The harness, these checks and `admit` need no browser. Where the package's Vitest config is a browser project (Storybook's, a jsdom app's with setup files), give them a Node config of their own, `src/views/vitest.config.ts` with `defineConfig({ test: { name: 'views', environment: 'node', include: ['**/*.test.ts'] } })`, and run `vitest run --root src/views` (Vitest takes the config of the root it is pointed at, and `include` is relative to it; with the config elsewhere, `vitest run --config vitest.views.config.ts`).

Type-check them with the host's own `tsconfig.json` where it covers `src/views`; otherwise a small one beside them (`tsc -p src/views`) with `strict`, `"module": "ESNext"` and `"moduleResolution": "Bundler"` (it reads the package's subpath exports such as `/testing`; TypeScript refuses Bundler without an ES module setting, TS5095), `"jsx": "react-jsx"`, `resolveJsonModule` (a definition imports its committed descriptor), `skipLibCheck` and `noEmit`.

## Report

- The resources registered, the store and why, the routes, and the theme path.
- Per resource: the commands that became actions and those left off (and why), each rule and the state fields it reads (`record.rowFields`), each refusal's words, which ones confirm and which run over a selection, and the wait stage `run` uses.
- Each check with its command and result: the harness tests, the route test, `admit`, type check and lint; anything not run, stated as missing evidence.
