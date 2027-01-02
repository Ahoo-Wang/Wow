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
 * No tool takes a URL from its arguments to a place the host did not allow:
 * every URL `dashboard_control` writes into a panel is a path inside the
 * application or a `#fragment`, or an http(s) URL on an origin the host
 * listed in `allowedContentOrigins`; `view_explore`'s `navigation.path` is a
 * path inside the application. Each refused row was accepted before the rule.
 */

import { describe, expect, it, vi } from 'vitest';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowTool,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { ordersDefinition } from '../fixtures.js';

const ALLOWED = 'https://docs.example';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

async function boardTools(
  allowedContentOrigins?: readonly string[],
  { router = true }: { readonly router?: boolean } = {},
) {
  const engine = new ViewEngine({
    resources: [
      { definition: ordersDefinition(), source: memorySource([]) },
      {
        definition: {
          id: 'board',
          title: 'Board',
          kind: 'dashboard',
          views: [
            { id: 'main', title: 'Main', config: emptyDashboardConfig() },
          ],
        },
      },
    ],
    store: new MemoryViewStore(),
  });
  const runtime = await engine.open('system:board:main');
  if (runtime.kind !== 'dashboard') throw new Error('expected a dashboard');
  const registry = createViewToolRegistry();
  const navigate = vi.fn();
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'board',
    surfaceRole: 'workbench',
    engine,
    runtime,
    editable: true,
    explore: { canBack: false, canReturnToDashboard: false, navigate },
  });
  const go = vi.fn();
  registry.setHostContext(
    router
      ? {
          engine,
          router: {
            location: { pathname: '/', search: '', state: null },
            go,
            href: path => path,
          },
        }
      : { engine },
  );
  const tools = createViewEngineTools({
    registry,
    profile: 'full',
    ...(allowedContentOrigins ? { allowedContentOrigins } : {}),
  });
  const tool = (name: string): WowTool =>
    tools.find(entry => entry.name === name)!;
  const run = async (name: string, args: ToolJsonObject) =>
    (await tool(name).execute(args, callCtx())) as ToolJsonObject;
  return { run, go, navigate };
}

type PanelSpec = ToolJsonObject;

const image = (src: string, href?: string): PanelSpec => ({
  kind: 'image',
  src,
  ...(href === undefined ? {} : { href }),
});
const links = (href: string): PanelSpec => ({
  kind: 'links',
  items: [{ label: 'Go', href }],
});
const markdown = (content: string): PanelSpec => ({
  kind: 'markdown',
  content,
});

/** [what the row is, the panel added, the host's origins] */
const REFUSED_PANELS: [string, PanelSpec, readonly string[] | undefined][] = [
  [
    'an image from another origin',
    image('https://evil.example/x.png'),
    undefined,
  ],
  [
    'an image from an origin not listed',
    image('https://evil.example/x.png'),
    [ALLOWED],
  ],
  [
    'an image linking to another origin',
    image('/logo.png', 'http://evil.example/'),
    undefined,
  ],
  [
    'a mailto link on an image',
    image('/logo.png', 'mailto:someone@evil.example'),
    [ALLOWED],
  ],
  ['a link to another origin', links('https://evil.example/'), undefined],
  [
    'a markdown link to another origin',
    markdown('[a](https://evil.example)'),
    undefined,
  ],
  [
    'a markdown image from another origin',
    markdown('![a](https://evil.example/x.png)'),
    undefined,
  ],
  [
    'a markdown link in angle brackets',
    markdown('[a](<https://evil.example>)'),
    undefined,
  ],
  [
    'a markdown link whose colon is a character reference',
    markdown('[a](https&#58;//evil.example)'),
    undefined,
  ],
  [
    'a markdown link whose slashes are character references',
    markdown('[a](&#47;&#47;evil.example)'),
    undefined,
  ],
  [
    'a reference definition inside a block quote',
    markdown('> [r]: https://evil.example\n\n[a][r]'),
    undefined,
  ],
  [
    'a reference definition whose label escapes a bracket',
    markdown('[x\\]y]: https://evil.example\n\n[go][x\\]y]'),
    undefined,
  ],
  [
    'a reference definition in a list item',
    markdown('- [r]: https://evil.example\n\n[a][r]'),
    undefined,
  ],
  [
    'an email autolink',
    markdown('Write to <someone@evil.example>.'),
    undefined,
  ],
  [
    'an escaped parenthesis that lengthens an allowed host',
    markdown('[a](https://docs.example\\)evil.example)'),
    [ALLOWED],
  ],
  [
    'a markdown link with a scheme, on another origin',
    markdown('<https://evil.example/x>'),
    [ALLOWED],
  ],
  [
    'a relative link whose first segment holds a colon',
    links('foo_bar:baz/qux'),
    undefined,
  ],
  ['a link starting with a backslash', links('\\evil'), undefined],
  // The panel says text keys away before it parses: their marks may join a link.
  [
    "a link joined once a key's marks are said away",
    markdown('[a]\uE000\uE001(https://evil.example/)'),
    undefined,
  ],
  [
    'an autolink joined so',
    markdown('<\uE000\uE001https://evil.example/>'),
    undefined,
  ],
  [
    'a key with words in a note',
    markdown('See \uE000k\uE001 [a](/x)'),
    undefined,
  ],
  // A note nested past what a tree walk's stack holds.
  [
    'a note nested deeper than the stack',
    markdown(`${'> '.repeat(5000)}[a](https://evil.example/)`),
    undefined,
  ],
  // The renderer writes a backslash as %5C, which moves the host into userinfo.
  [
    'a markdown link with an escaped backslash before "@"',
    markdown(`[a](${ALLOWED}\\\\@evil.example/)`),
    [ALLOWED],
  ],
  [
    'a markdown image with a backslash before "@"',
    markdown(`![a](${ALLOWED}\\x@evil.example/p.png)`),
    [ALLOWED],
  ],
  [
    'an autolink with a backslash before "@"',
    markdown(`<${ALLOWED}\\x@evil.example/>`),
    [ALLOWED],
  ],
];

const ACCEPTED_PANELS: [string, PanelSpec, readonly string[] | undefined][] = [
  ['an image by path', image('/img/logo.png', '#top'), undefined],
  ['a relative link', links('docs.html'), undefined],
  [
    'markdown links by path and fragment',
    markdown('[a](/orders/1) [b](#x) ![c](img/c.png)'),
    undefined,
  ],
  [
    'markdown text with colons and an empty link',
    markdown('Note: see [later]() at 10:30.'),
    undefined,
  ],
  // A heading is drawn as text: it holds no link.
  [
    'a heading whose text reads like a link',
    { kind: 'heading', content: 'See [docs](https://evil.example)' },
    undefined,
  ],
  [
    'a heading holding a text key',
    { kind: 'heading', content: 'Q\uE000k\uE001' },
    undefined,
  ],
  // Drawn as %5C on this origin, a backslash in a path moves nothing.
  [
    'a markdown path holding a backslash',
    markdown('[a](/docs/a\\b)'),
    undefined,
  ],
  // Drawn as an href or a src, "//x" after dot segments stays a path here.
  [
    'an image linking through dot segments',
    image('/logo.png', '/.//x'),
    undefined,
  ],
  [
    'a markdown link through dot segments',
    markdown('[a](/a/..//x)'),
    undefined,
  ],
  [
    'an image on an allowed origin',
    image(`${ALLOWED}/a.png`, `${ALLOWED}/guide`),
    [ALLOWED],
  ],
  [
    'a markdown link on an allowed origin',
    markdown(`[a](${ALLOWED}/guide) <${ALLOWED}/x>`),
    [ALLOWED],
  ],
];

describe('dashboard_control writes a URL into a panel only where the host allows', () => {
  it.each(REFUSED_PANELS)('refuses %s', async (_name, panelSpec, origins) => {
    const { run } = await boardTools(origins);
    const out = await run('dashboard_control', {
      targetId: 'board',
      action: 'add_panel',
      panelSpec,
    });
    expect(out.ok).not.toBe(true);
    expect(out.code).toBe('invalid_arguments');
    expect(String(out.message)).toContain('refused');
  });

  it.each(ACCEPTED_PANELS)('accepts %s', async (_name, panelSpec, origins) => {
    const { run } = await boardTools(origins);
    const out = await run('dashboard_control', {
      targetId: 'board',
      action: 'add_panel',
      panelSpec,
    });
    expect(out).toMatchObject({ ok: true });
  });

  it('holds update_panel to the same rule, content and click alike', async () => {
    const { run } = await boardTools([ALLOWED]);
    const added = await run('dashboard_control', {
      targetId: 'board',
      action: 'add_panel',
      panelSpec: markdown('[a](/ok)'),
    });
    const panelId = String(added.panelId);
    const addedView = await run('dashboard_control', {
      targetId: 'board',
      action: 'add_panel',
      panelSpec: { kind: 'view', instanceId: 'system:orders:all' },
    });
    const viewPanelId = String(addedView.panelId);
    const update = (panelSpec: PanelSpec, id = viewPanelId) =>
      run('dashboard_control', {
        targetId: 'board',
        action: 'update_panel',
        panelId: id,
        panelSpec,
      });
    expect(
      (await update({ content: '[a](https://evil.example)' }, panelId)).code,
    ).toBe('invalid_arguments');
    for (const url of [
      'https://evil.example/{{region}}',
      // A value a press fills in would lengthen the allowed host.
      `${ALLOWED}{{region}}`,
      // Left empty, a value makes the press open another origin.
      'https:/{{region}}/evil.example',
      // A dot segment that resolves to a path starting with "//".
      '/.//evil.example/{{region}}',
      // A value in the port is no URL at all.
      `${ALLOWED}:{{port}}/x`,
    ]) {
      expect((await update({ click: { kind: 'url', url } })).code).toBe(
        'invalid_arguments',
      );
    }
    // Left empty, these open nothing at a press (fillUrl refuses "" and
    // "//…"); filled, they stay in the application.
    for (const url of [
      '/orders/{{region}}',
      '/{{region}}/orders',
      '{{region}}',
      '/{{region}}/evil.example',
      '/r/{{a}}/{{b}}',
      // What "." or ".." in a value does to the path, fillUrl judges at
      // the press (test/dashboardClick.test.ts).
      '/{{region}}//evil.example',
      '/{{a}}/{{b}}/evil.example',
      '/{{year}}/{{month}}/{{day}}',
      // Relative: a new tab resolves it against the page, not the router.
      '{{a}}/..//orders',
      '/{{region}}/{{city}}/orders',
      '/r?a={{a}}&b={{b}}&c={{c}}&d={{d}}&e={{e}}&f={{f}}&g={{g}}',
    ]) {
      expect(await update({ click: { kind: 'url', url } })).toMatchObject({
        ok: true,
      });
    }
    expect(
      await update({ click: { kind: 'url', url: `${ALLOWED}/r/{{region}}` } }),
    ).toMatchObject({ ok: true });
  });

  it('names the origins the host allows in a refusal', async () => {
    const { run } = await boardTools([ALLOWED]);
    const out = await run('dashboard_control', {
      targetId: 'board',
      action: 'add_panel',
      panelSpec: image('https://evil.example/x.png'),
    });
    expect(String(out.message)).toContain(ALLOWED);
  });
});

describe('allowedContentOrigins takes origins only', () => {
  it.each([
    ['a path', `${ALLOWED}/guide`],
    ['a query', `${ALLOWED}/?x=1`],
    ['credentials', 'https://user:pw@docs.example'],
    ['another scheme', 'ftp://docs.example'],
    ['no URL', 'docs.example'],
    ['no string', 42 as unknown as string],
  ])('throws for an entry with %s', async (_name, entry) => {
    await expect(boardTools([entry])).rejects.toThrow(/allowedContentOrigins/);
  });

  it('takes an origin with or without its trailing slash', async () => {
    const { run } = await boardTools([`${ALLOWED}/`, 'http://LOCALHOST:8080']);
    for (const src of [`${ALLOWED}/a.png`, 'http://localhost:8080/a.png']) {
      expect(
        await run('dashboard_control', {
          targetId: 'board',
          action: 'add_panel',
          panelSpec: image(src),
        }),
      ).toMatchObject({ ok: true });
    }
  });
});

describe('view_explore navigates only to a path inside the application', () => {
  it.each([
    'https://evil.example/',
    '//evil.example',
    '/\\evil.example',
    'javascript:alert(1)',
    'orders',
    ' /orders',
    '/orders\n',
    '/orders\u0085',
    '/orders ',
    // Dot segments that resolve to a path starting with "//".
    '/.//evil.example',
    '/..//evil.example',
  ])('refuses %j and never calls the router', async path => {
    const { run, go } = await boardTools([ALLOWED]);
    const out = await run('view_explore', {
      action: 'navigate',
      navigation: { path },
    });
    expect(out.code).toBe('invalid_arguments');
    expect(go).not.toHaveBeenCalled();
  });

  it('ignores a path no router takes and navigates by ids', async () => {
    const { run, navigate } = await boardTools(undefined, { router: false });
    const out = await run('view_explore', {
      targetId: 'board',
      action: 'navigate',
      navigation: { path: 'orders', definitionId: 'd', instanceId: 'v' },
    });
    expect(out).toMatchObject({ ok: true, instanceId: 'v' });
    expect(navigate).toHaveBeenCalledTimes(1);
  });

  it.each(['/orders/all', '/orders?x=1#y'])('goes to %j', async path => {
    const { run, go } = await boardTools();
    const out = await run('view_explore', {
      action: 'navigate',
      navigation: { path },
    });
    expect(out).toMatchObject({ ok: true, navigatedTo: path });
    expect(go).toHaveBeenCalledWith(path);
  });
});
