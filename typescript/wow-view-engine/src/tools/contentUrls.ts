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

import { fromMarkdown } from 'mdast-util-from-markdown';
import { isSafeContentUrl } from '../dashboard/index.js';
import { URL_PLACEHOLDER } from '../dashboard/placeholders.js';

/**
 * Where a URL a tool's caller writes may lead: a path inside the application
 * or a `#fragment`, and an absolute URL only to an origin the host named
 * (`CreateViewEngineToolsOptions.allowedContentOrigins`). The board's own
 * check (`isSafeContentUrl`) holds first; this is the stricter rule a tool
 * adds on top of it, because the caller is a model and not the board's author.
 */
export interface ContentUrlRule {
  /** Each an `http(s)://host[:port]` origin, as `URL.origin` spells it. */
  readonly origins: ReadonlySet<string>;
}

/** A rule that lets no absolute URL through. */
export const IN_APP_ONLY: ContentUrlRule = { origins: new Set() };

// A base no request ever reaches: what resolves against it and keeps its
// origin is a path inside the application.
const IN_APP_ORIGIN = 'https://in-app.invalid';
const IN_APP_BASE = `${IN_APP_ORIGIN}/`;

const SCHEME = /^[A-Za-z][A-Za-z0-9+.-]*:/;

/**
 * The host's list of origins as a rule. An entry that is not an http or
 * https origin — a path, a query, a fragment, credentials, another scheme —
 * throws: a host that misspells its list learns it when the tools are made,
 * not when a link it meant to allow is refused.
 */
export function contentUrlRuleOf(
  allowed: readonly string[] | undefined,
): ContentUrlRule {
  if (allowed === undefined || allowed.length === 0) return IN_APP_ONLY;
  const origins = new Set<string>();
  for (const entry of allowed) {
    const origin = originEntry(entry);
    if (origin === null) {
      throw new TypeError(
        `allowedContentOrigins: "${entry}" is not an http or https origin (scheme://host[:port], nothing after it).`,
      );
    }
    origins.add(origin);
  }
  return { origins };
}

function originEntry(entry: unknown): string | null {
  if (typeof entry !== 'string') return null;
  let url: URL;
  try {
    url = new URL(entry);
  } catch {
    return null;
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') return null;
  if (url.username !== '' || url.password !== '') return null;
  if (
    url.pathname !== '/' ||
    url.search !== '' ||
    url.hash !== '' ||
    /[?#]/.test(entry)
  ) {
    return null;
  }
  return url.origin;
}

/** What the rule says of one URL: where it leads, or why it is refused. */
type UrlVerdict =
  | { readonly ok: true; readonly origin: string }
  | { readonly ok: false; readonly reason: string };

/**
 * `routed`: the value is handed to the host's router (a page click), which
 * may keep a path as it is; drawn as an href or a src it is not, and a
 * browser resolves `/.//x` to a path of this origin.
 */
function judge(raw: string, rule: ContentUrlRule, routed = false): UrlVerdict {
  if (!isSafeContentUrl(raw)) {
    return { ok: false, reason: 'it is not a link a board may open' };
  }
  const value = raw.trim();
  if (value.startsWith('\\')) {
    return { ok: false, reason: 'it starts with a backslash' };
  }
  let url: URL;
  try {
    url = new URL(value, IN_APP_BASE);
  } catch {
    return { ok: false, reason: 'it is not a URL' };
  }
  if (!SCHEME.test(value)) {
    // `foo_bar:x` is a path to a parser and a scheme to a reader; a path
    // whose first segment holds a colon is written `./foo_bar:x`.
    const head = value.split(/[/?#]/, 1)[0];
    if (head.includes(':')) {
      return { ok: false, reason: 'its first segment holds a colon' };
    }
    return leavesApplication(url, routed)
      ? { ok: false, reason: 'it leaves the application' }
      : { ok: true, origin: IN_APP_ORIGIN };
  }
  if (
    (url.protocol === 'http:' || url.protocol === 'https:') &&
    rule.origins.has(url.origin)
  ) {
    return { ok: true, origin: url.origin };
  }
  return { ok: false, reason: 'its origin is not one the host allows' };
}

/**
 * Whether a value resolved against the in-app base leaves it: another
 * origin, or — for a value a router takes — a path whose dot segments
 * resolve to `//host`, which a router that keeps the path as it is would
 * read as another host.
 */
function leavesApplication(url: URL, routed: boolean): boolean {
  return (
    url.origin !== IN_APP_ORIGIN || (routed && url.pathname.startsWith('//'))
  );
}

/** What a refusal tells the caller it may write instead. */
export function allowedUrlsText(rule: ContentUrlRule): string {
  const origins = [...rule.origins];
  return origins.length === 0
    ? 'Only a path inside this application (such as /orders/42 or docs.html) or a #fragment is allowed; the host allows no absolute URL.'
    : `Only a path inside this application (such as /orders/42 or docs.html), a #fragment, or an http(s) URL on ${origins.join(', ')} is allowed.`;
}

/**
 * Why `raw` may not be written into a panel, or `null` when it may: a path
 * inside the application, a `#fragment`, or an http(s) URL on an origin of
 * `rule`. A `mailto:` link has no origin and is refused with the rest.
 */
export function contentUrlProblem(
  raw: string,
  rule: ContentUrlRule,
): string | null {
  const verdict = judge(raw, rule);
  return verdict.ok ? null : verdict.reason;
}

// What a press may fill a `{{field}}` with, as the template is judged: a
// value, nothing, and the dot segments that `encodeURIComponent` keeps.
const PRESS_VALUES = ['p0', '', '.', '..'] as const;

/** The most distinct `{{field}}`s a template may name: 4^6 fills judged. */
export const MAX_CLICK_URL_FIELDS = 6;

/** Every way a press may fill `names`, each name apart from the others. */
function pressFills(names: readonly string[]): Record<string, string>[] {
  let fills: Record<string, string>[] = [{}];
  for (const name of names) {
    fills = fills.flatMap(fill =>
      PRESS_VALUES.map(value => ({ ...fill, [name]: value })),
    );
  }
  return fills;
}

/**
 * Why a page click's URL template may not be written, or `null`. A value a
 * press fills in is encoded as one component, but next to the host it still
 * lengthens the host (`https://a.example{{f}}`), and `.` or `..` still move
 * the path: so the template is judged with every fill of its `{{field}}`s,
 * each apart, from `PRESS_VALUES` — a fill `fillUrl` opens nothing for
 * (`""`, `//…`) aside, the one with a value in every field never — and
 * every fill must pass, as a value the host's router takes, and lead to
 * one origin.
 */
export function clickUrlProblem(
  template: string,
  rule: ContentUrlRule,
): string | null {
  const names = [
    ...new Set([...template.matchAll(URL_PLACEHOLDER)].map(match => match[1])),
  ];
  if (names.length > MAX_CLICK_URL_FIELDS) {
    return `it names more than ${MAX_CLICK_URL_FIELDS} {{field}}s`;
  }
  let origin: string | null = null;
  for (const fill of pressFills(names)) {
    const filled = template.replace(
      URL_PLACEHOLDER,
      (_whole, name: string) => fill[name],
    );
    const valued = names.every(name => fill[name] === 'p0');
    // `fillUrl` answers `null` for such a fill: the press opens nothing.
    if (!valued && !isSafeContentUrl(filled)) continue;
    const verdict = judge(filled, rule, true);
    if (!verdict.ok) return verdict.reason;
    if (origin !== null && verdict.origin !== origin) {
      return 'a {{field}} in it changes where it leads';
    }
    origin = verdict.origin;
  }
  return null;
}

/**
 * Why `path` may not be handed to the host's router, or `null` when it may:
 * a path inside the application, starting with a single `/`, with no
 * scheme, no backslash, no control character and no leading or trailing
 * space.
 */
export function inAppPathProblem(path: string): string | null {
  if (!path.startsWith('/') || path.startsWith('//')) {
    return 'it does not start with a single "/"';
  }
  if (path.includes('\\')) return 'it holds a backslash';
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f-\u009f]/.test(path)) {
    return 'it holds a control character';
  }
  if (path !== path.trim()) return 'it starts or ends with a space';
  let url: URL;
  try {
    url = new URL(path, IN_APP_BASE);
  } catch {
    return 'it is not a path';
  }
  return leavesApplication(url, true) ? 'it leaves the application' : null;
}

// --- markdown ---------------------------------------------------------------

/** What a link check reads of the parser's tree: a node's `url`, its children. */
interface MarkdownNode {
  readonly type: string;
  readonly url?: string;
  readonly children?: readonly MarkdownNode[];
}

/**
 * Every link and image destination a markdown note draws, read with the
 * parser the panel renders it with (`react-markdown` parses CommonMark
 * through `mdast-util-from-markdown`, with no extension): each link's,
 * image's and reference definition's `url`, decoded as the parser decodes it
 * (escapes and character references undone, before it percent-encodes), in
 * the order they stand. An empty destination links nowhere and is left out;
 * raw HTML is not drawn and holds none. Every check of a note's URLs reads
 * them here, so what is checked is what the panel renders.
 */
export function markdownLinks(content: string): string[] {
  const urls: string[] = [];
  // Walked with a stack of its own: a note may nest deeper than the call
  // stack holds.
  const pending: MarkdownNode[] = [fromMarkdown(content)];
  for (let node = pending.pop(); node; node = pending.pop()) {
    if (typeof node.url === 'string' && node.url !== '') urls.push(node.url);
    const children = node.children ?? [];
    for (let i = children.length - 1; i >= 0; i -= 1) pending.push(children[i]);
  }
  return urls;
}

// The marks of a text key (`model/text.ts`): a panel says each key away
// before its renderer parses the note, so the text parsed would not be the
// text drawn.
const TEXT_KEY_MARK = /[\uE000\uE001]/;

/**
 * The first link or image in a markdown note the rule refuses, with why, or
 * `null`; `url` is empty when the note as a whole is refused.
 */
export function markdownUrlProblem(
  content: string,
  rule: ContentUrlRule,
): { readonly url: string; readonly reason: string } | null {
  if (TEXT_KEY_MARK.test(content)) {
    return {
      url: '',
      reason:
        'the note holds a text key mark (U+E000 or U+E001), which the panel removes before it reads the links',
    };
  }
  for (const url of markdownLinks(content)) {
    // The renderer writes a backslash as `%5C`, where a URL parser reads `/`:
    // in a URL with a scheme, what is judged would not be what is drawn.
    if (SCHEME.test(url) && url.includes('\\')) {
      return { url, reason: 'it holds a backslash; write "/" or %5C' };
    }
    const reason = contentUrlProblem(url, rule);
    if (reason !== null) return { url, reason };
  }
  return null;
}
