import { act, cleanup, render, renderHook, screen, waitFor } from '@testing-library/react';
import { afterEach, it } from 'vitest';
import { actions, text, type RecordRow } from '../src/index.js';
import { useRecordActions } from '../src/react/index.js';
import { MessagesProvider } from '../src/ui/index.js';
import { ActionDialog } from '../src/ui/actions/ActionDialog.js';
import { BulkStatus } from '../src/ui/actions/BulkStatus.js';
import { askedBy } from '../src/tools/actionInput.js';
import { splitFor } from '../src/runtime/actions.js';
afterEach(cleanup);
const rows = (n: number) => Array.from({ length: n }, (_, i) => ({ key: `o-${i}`, data: { id: `o-${i}` } }) as RecordRow);
function Host({ a, n, place, input, go, sel }: any) {
  const rs = rows(n);
  const t = { rows: sel ? [] : rs, selection: rs.map(r => r.key), selectedRows: sel ? [] : rs, select() {}, refresh() {} };
  const c = useRecordActions({ actions: a, table: t as any });
  go.c = c; go.start = () => c.start('a', place, place === 'bulk' ? undefined : rs[0], input);
  return <><ActionDialog pending={c.pending} onInput={() => {}} onOnlyAble={() => {}} onConfirm={c.confirm} onCancel={c.cancel} />
    <div data-testid="s"><BulkStatus command={c as any} /></div></>;
}
async function one(name: string, action: any, { n = 1, place = 'row', input = {}, locale = 'en', words = {}, press = {}, sel = false }: any) {
  const a = actions([{ id: 'a', label: 'Act', run: () => Promise.resolve(), ...action }]);
  const go: any = {};
  let dialog = '', line = '';
  const err = console.error; console.error = () => {};
  try {
    render(<MessagesProvider messages={words} locale={locale}><Host a={a} n={n} place={place} input={input} go={go} sel={sel} /></MessagesProvider>);
    act(() => go.start());
    dialog = document.querySelector('[data-slot=action-dialog]')?.textContent ?? '(none)';
    await act(async () => { go.c.confirm(); });
    await waitFor(() => { if (!screen.getByTestId('s').textContent) throw 1; });
    line = screen.getByTestId('s').textContent!;
  } catch (e) { dialog += ` !!THROWS ${String(e).slice(0, 120)}`; }
  console.error = err;
  let prompt = '';
  try { prompt = JSON.stringify(askedBy(a[0], { ok: true, input, ...press } as any, rows(n), undefined, k => (words as any)[k])); } catch (e) { prompt = `THROWS ${e}`; }
  console.log(`## ${name}\n dialog: ${dialog}\n line:   ${line}\n prompt: ${prompt}`);
  cleanup();
}
it('probe', async () => {
  const q = (title: string, values?: any, action?: string) => ({ confirm: () => ({ title, values, ...(action ? { action } : {}) }) });
  await one('null value', q('In {where}?', { where: null }), {});
  await one('undefined value', q('In {where}?', { where: undefined }), {});
  await one('number value', q('In {where}?', { where: 12345 }), {});
  await one('boolean value', q('In {where}?', { where: true }), {});
  await one('object value', q('In {where}?', { where: { a: 1 } }), {});
  await one('date value', q('In {where}?', { where: new Date(0) }), {});
  await one('braces', q('In {where}?', { where: '{count} {record}' }), {});
  await one('marker data', q('In {where}?', { where: 'x\uE000secret.key\uE001y\uE000' }), { words: { 'secret.key': 'SAID' } });
  await one('ru few', q(text('t')), { n: 2, place: 'bulk', locale: 'ru', words: { t: '{count} MANY?', 't-few': '{count} FEW?', 't-one': 'ONE' } });
  await one('ru 21', q(text('t')), { n: 21, place: 'bulk', locale: 'ru', words: { t: '{count} MANY?', 't-few': '{count} FEW?', 't-one': '{count} ONE?' } });
  await one('zh one', q(text('t')), { locale: 'zh-CN', words: { t: '{count} GENERAL?', 't-one': '{count} ONE?' } });
  await one('1200', q(text('t')), { n: 1200, place: 'bulk', words: { t: '{count} orders?' } });
  await one('move no form', { moves: 'status', ...q('Move {record} to {value}?') }, { input: { status: 'shipped' }, press: { lane: { field: 'status', value: 'shipped', label: 'Shipped' } } });
  await one('operator', q('Use {operator} {fn}?', { operator: 'eq', fn: 'avg' }), {});
  await one('embedded', q(`Ops: ${text('t')}`, { where: 'W' }), { words: { t: '{count} in {where}?' } });
  await one('answer count', q('T?', { count: '99', record: 'R' }, 'Skip {count} {record}'), { n: 3, place: 'bulk' });
  await one('answer count plain', q('T?', {}, 'Skip {count} {record}'), {});
  await one('unheld selection', { confirm: (_: any, r: any[]) => ({ title: 'Parked in {w}. {count}', values: { w: r.map(x => x.key).join() } }) }, { n: 3, place: 'bulk', sel: true });
  await one('lists', q('In {where}?', { where: 'a\u001fb' }), {});
}, 60000);
