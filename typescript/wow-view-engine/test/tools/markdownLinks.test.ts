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
 * `markdownLinks` reads a note's links and images as the panel's renderer
 * does (CommonMark, as `react-markdown` parses it): each row is a note and
 * the destinations the renderer draws for it, decoded, before it
 * percent-encodes them.
 */

import { describe, expect, it } from 'vitest';
import { markdownLinks } from '../../src/tools/contentUrls.js';

const OK = 'https://ok.example';

/** [what the row is, the note, the destinations the renderer draws] */
const ROWS: [string, string, string[]][] = [
  // A destination on a block quote's or a list item's continuation line:
  // the parser strips the container's prefix before it reads the link.
  [
    'an image whose destination is on the quote’s next line',
    '> ![a](\n> https://evil.example/p.png)',
    ['https://evil.example/p.png'],
  ],
  [
    'a link whose destination is on the quote’s next line',
    '> [a](\n> https://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'a definition whose destination is on the quote’s next line',
    '> [x]:\n> https://evil.example/\n\n> [x]',
    ['https://evil.example/'],
  ],
  [
    'a link in a list in a quote, continued',
    '> - [a](\n>   https://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'a link in a nested quote, continued',
    '>> [a](\n>> https://evil.example/x)',
    ['https://evil.example/x'],
  ],
  // An autolink's body ends only at an ASCII space, a control or `<`/`>`.
  [
    'an autolink holding a no-break space',
    '<https://evil.example/\u00a0>',
    ['https://evil.example/\u00a0'],
  ],
  [
    'an autolink holding a line separator',
    '<https://evil.example/\u2028>',
    ['https://evil.example/\u2028'],
  ],
  [
    'an autolink holding an ideographic space',
    '<https://evil.example/\u3000x>',
    ['https://evil.example/\u3000x'],
  ],
  // A raw destination ends only at an ASCII space or control, not at C1.
  [
    'a link holding a C1 character before userinfo',
    `[a](${OK}\u0085@evil.example/)`,
    [`${OK}\u0085@evil.example/`],
  ],
  [
    'an image holding a C1 character before userinfo',
    `![a](${OK}\u0085@evil.example/p.png)`,
    [`${OK}\u0085@evil.example/p.png`],
  ],
  // Line endings, lazy continuation and tabs inside containers.
  [
    'a quote continued after a CR',
    '> [a](\r> https://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'a quote continued after a CRLF',
    '> [a](\r\n> https://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'a lazy continuation line',
    '> [a](\nhttps://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'a tab after each ">"',
    '>\t[a](\n>\thttps://evil.example/)',
    ['https://evil.example/'],
  ],
  [
    'an image inside a link',
    '[![a](https://evil.example/x.png)](/ok)',
    ['/ok', 'https://evil.example/x.png'],
  ],
  [
    'a definition in a quote used outside it',
    '> [x]:\n> https://evil.example/\n\n[x]',
    ['https://evil.example/'],
  ],
  // A definition is read whether or not a reference uses it.
  [
    'an unused definition',
    '[r]: https://evil.example',
    ['https://evil.example'],
  ],
  [
    'an email autolink',
    '<someone@evil.example>',
    ['mailto:someone@evil.example'],
  ],
  [
    'a C1 character in an autolink',
    `<${OK}\u0085@evil.example/>`,
    [`${OK}\u0085@evil.example/`],
  ],
  // An autolink keeps a character reference as written.
  [
    'a reference inside an autolink',
    '<https://ok.example/&#64;x>',
    ['https://ok.example/&#64;x'],
  ],
  ['a NUL, which the parser replaces', '[a](/x\u0000y)', ['/x\ufffdy']],
  [
    'an escaped backslash',
    `[a](${OK}\\\\@evil.example/)`,
    [`${OK}\\@evil.example/`],
  ],
  // Text that is no link draws none.
  ['a link inside a code span', '`[x](https://evil.example/)`', []],
  [
    'a link inside an HTML block',
    '<div>\n[a](https://evil.example/)\n</div>',
    [],
  ],
  ['a link in an indented code block', '    [a](https://evil.example/)', []],
  ['a "]:" in prose', 'values[0]: c:\\temp', []],
  ['raw HTML, which is not drawn', '<a href="https://evil.example">x</a>', []],
  // Character references and escapes decoded as the parser decodes them.
  ['an entity in a query', '[a](/s?a=1&amp;b=2)', ['/s?a=1&b=2']],
  [
    'a numeric colon',
    '[a](https&#58;//evil.example)',
    ['https://evil.example'],
  ],
  ['an escaped parenthesis', '[a](/x\\)y)', ['/x)y']],
  [
    'plain links and an image',
    '[a](/x) [b](#y) ![c](img/c.png)',
    ['/x', '#y', 'img/c.png'],
  ],
];

describe('markdownLinks reads a note’s links as the renderer does', () => {
  it.each(ROWS)('%s', (_name, content, urls) => {
    expect(markdownLinks(content)).toEqual(urls);
  });
});
