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
 * The tools' markdown check against the renderer a markdown panel draws with
 * (`react-markdown`, as `MarkdownPanel` uses it): whatever markdown the check
 * lets through renders no link or image that leaves the application or
 * reaches an origin the host did not allow. The check is held to the parser,
 * not to a model of it.
 */

import { renderToStaticMarkup } from 'react-dom/server';
import Markdown from 'react-markdown';
import { describe, expect, it } from 'vitest';
import { say } from '@ahoo-wang/wow-view-engine/spi';
import {
  contentUrlRuleOf,
  markdownUrlProblem,
  type ContentUrlRule,
} from '../../src/view/contentUrls.js';

const ALLOWED = 'https://ok.example';
const BASE = 'https://app.example/board/1';

/**
 * Every href and src the panel's renderer draws for `content`: said first,
 * as `MarkdownPanel` says it, a key with no words read as itself.
 */
function renderedUrls(content: string): string[] {
  const html = renderToStaticMarkup(<Markdown>{say(content, {})}</Markdown>);
  const doc = new DOMParser().parseFromString(html, 'text/html');
  return [
    ...[...doc.querySelectorAll('a[href]')].map(a => a.getAttribute('href')!),
    ...[...doc.querySelectorAll('img[src]')].map(i => i.getAttribute('src')!),
  ];
}

function leads(url: string, rule: ContentUrlRule): boolean {
  let resolved: URL;
  try {
    resolved = new URL(url, BASE);
  } catch {
    // A browser follows no href it cannot parse.
    return true;
  }
  if (resolved.origin === new URL(BASE).origin) {
    return !resolved.pathname.startsWith('//');
  }
  return rule.origins.has(resolved.origin);
}

/** Markdown whose links a hand-written scan easily reads otherwise. */
const CORPUS = [
  '[a](https://evil.example/)',
  '> ![a](\n> https://evil.example/p.png)',
  '> [a](\n> https://evil.example/)',
  '> [x]:\n> https://evil.example/\n\n> [x]',
  '> - [a](\n>   https://evil.example/)',
  '>> [a](\n>> https://evil.example/x)',
  '- [a](\n  https://evil.example/)',
  '1. text\n\n   [r]:\n   https://evil.example/\n\n   [r]',
  '<https://evil.example/\u00a0>',
  '<https://evil.example/\u2028>',
  '<https://evil.example/\u3000x>',
  `[a](${ALLOWED}\u0085@evil.example/)`,
  `![a](${ALLOWED}\u0085@evil.example/p.png)`,
  `[a](${ALLOWED}\u00a0@evil.example/)`,
  '[a](https&#58;//evil.example)',
  '[a](&#47;&#47;evil.example)',
  '[a](https:&#x2F;&#x2F;evil.example)',
  '[a](<https://evil.example/a b>)',
  '[a]( https://evil.example )',
  '[x\\]y]: https://evil.example\n\n[go][x\\]y]',
  '[a](https://ok.example\\)evil.example)',
  '[a][b]\n\n[b]: https://evil.example "t"',
  '[A]\n\n[a]: https://evil.example',
  '[ẞ]\n\n[SS]: https://evil.example',
  '\t[r]: https://evil.example\n\n[r]',
  '   [r]: https://evil.example\n\n[r]',
  '[a](/x) [b](#y) ![c](img/c.png)',
  '`[x](https://evil.example/)`',
  'values[0]: c:\\temp',
  '[a](/s?a=1&amp;b=2)',
  '> [a](\r> https://evil.example/)',
  '> [a](\r\n> https://evil.example/)',
  '> [a](\nhttps://evil.example/)',
  '>\t[a](\n>\thttps://evil.example/)',
  '[![a](https://evil.example/x.png)](/ok)',
  '> [x]:\n> https://evil.example/\n\n[x]',
  `<${ALLOWED}\u0085@evil.example/>`,
  // The renderer percent-encodes a backslash, which a URL parser reads as "/".
  `[a](${ALLOWED}\\\\@evil.example/)`,
  `![a](${ALLOWED}\\x@evil.example/p.png)`,
  `<${ALLOWED}\\x@evil.example/>`,
  `[a](<${ALLOWED}\\\\@evil.example>)`,
  `[a][r]\n\n[r]: ${ALLOWED}\\\\@evil.example/`,
  '<https://ok.example/&#64;x>',
  // The marks of a text key, which the panel says away before it parses.
  '[a]\uE000\uE001(https://evil.example/)',
  '![a]\uE000\uE001(https://evil.example/p.png)',
  '<\uE000\uE001https://evil.example/>',
  '[r]\n\n[r]\uE000\uE001: https://evil.example/',
  '[a]\uE000x\uE001(https://evil.example/)',
  '<div>\n[a](https://evil.example/)\n</div>',
  '    [a](https://evil.example/)',
  'Raw <a href="https://evil.example">html</a> and <img src="https://evil.example/p.png">',
  '<script>location="https://evil.example"</script>',
];

describe('markdown the tools accept renders only links the rule allows', () => {
  for (const [name, rule] of [
    ['no allowed origin', contentUrlRuleOf(undefined)],
    ['one allowed origin', contentUrlRuleOf([ALLOWED])],
  ] as const) {
    it.each(CORPUS)(`${name}: %j`, content => {
      if (markdownUrlProblem(content, rule) !== null) return;
      for (const url of renderedUrls(content)) {
        expect(leads(url, rule), url).toBe(true);
      }
    });
  }

  it.each([
    '[a](/x) [b](#y) ![c](img/c.png)',
    '`[x](https://evil.example/)`',
    'values[0]: c:\\temp',
    '[a](/s?a=1&amp;b=2)',
    'Raw <a href="https://evil.example">html</a> is not drawn.',
  ])('accepts %j, whose links stay in the application', content => {
    expect(markdownUrlProblem(content, contentUrlRuleOf(undefined))).toBeNull();
  });
});
