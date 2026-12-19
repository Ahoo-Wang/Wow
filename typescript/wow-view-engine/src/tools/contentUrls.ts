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

// eslint-disable-next-line no-control-regex
const CONTROL_OR_SPACE = /[\u0000-\u0020\u007f-\u009f]/;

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

function judge(raw: string, rule: ContentUrlRule): UrlVerdict {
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
    return leavesApplication(url)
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
 * origin, or a path whose dot segments resolve to `//host`, which a router
 * that keeps the path as it is would read as another host.
 */
function leavesApplication(url: URL): boolean {
  return url.origin !== IN_APP_ORIGIN || url.pathname.startsWith('//');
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

/**
 * Why a page click's URL template may not be written, or `null`. A value a
 * press fills in is encoded as one component, but next to the host it still
 * lengthens the host (`https://a.example{{f}}`): so the template is judged
 * filled, and judged with its `{{field}}`s left empty unless `fillUrl` would
 * open nothing then (`""`, `//…`); both must pass and lead to one origin.
 */
export function clickUrlProblem(
  template: string,
  rule: ContentUrlRule,
): string | null {
  const filled = judge(template.replace(URL_PLACEHOLDER, 'p0'), rule);
  if (!filled.ok) return filled.reason;
  const emptied = template.replace(URL_PLACEHOLDER, '');
  // `fillUrl` answers `null` for such a fill: the press opens nothing.
  if (!isSafeContentUrl(emptied)) return null;
  const empty = judge(emptied, rule);
  if (!empty.ok) return empty.reason;
  return empty.origin === filled.origin
    ? null
    : 'a {{field}} in it changes where it leads';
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
  return leavesApplication(url) ? 'it leaves the application' : null;
}

// --- markdown ---------------------------------------------------------------

const ASCII_PUNCTUATION = /[!-/:-@[-`{-~]/;

// A character reference a CommonMark parser decodes inside a destination:
// `&colon;`, `&#58;`, `&#x3A;`. A URL hidden in one is refused, not decoded.
const CHARACTER_REFERENCE =
  /&(?:[A-Za-z][A-Za-z0-9]{0,31}|#[0-9]{1,7}|#[xX][0-9A-Fa-f]{1,6});/;

const AUTOLINK = /<([A-Za-z][A-Za-z0-9+.-]{1,31}:[^\s<>]*)>/g;
const EMAIL_AUTOLINK =
  /<([A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*)>/g;
const HTML_URL_ATTRIBUTE =
  /\b(?:href|src)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/gi;

/**
 * The destination starting at `start` (just after `](` or `]:`), as a
 * CommonMark parser reads it: after any white space, either `<…>` up to the
 * first unescaped `>`, or a run up to white space or a control character in
 * which parentheses balance, a backslash escaping the punctuation after it.
 * Every white space is skipped where the parser allows one line ending: a
 * superset of the links it finds, which is the side to err on.
 */
function destinationAt(text: string, start: number): string {
  let i = start;
  while (i < text.length && /\s/.test(text[i])) i += 1;
  if (text[i] === '<') {
    let j = i + 1;
    while (j < text.length && text[j] !== '>' && text[j] !== '\n') {
      j += text[j] === '\\' ? 2 : 1;
    }
    if (text[j] === '>') return text.slice(i + 1, j);
  }
  let depth = 0;
  let j = i;
  while (j < text.length && !CONTROL_OR_SPACE.test(text[j])) {
    const char = text[j];
    if (char === '\\' && j + 1 < text.length) {
      j += 2;
      continue;
    }
    if (char === '(') depth += 1;
    if (char === ')') {
      if (depth === 0) break;
      depth -= 1;
    }
    j += 1;
  }
  return text.slice(i, j);
}

function unescapeDestination(raw: string): string {
  let out = '';
  for (let i = 0; i < raw.length; i += 1) {
    if (
      raw[i] === '\\' &&
      i + 1 < raw.length &&
      ASCII_PUNCTUATION.test(raw[i + 1])
    ) {
      out += raw[i + 1];
      i += 1;
    } else {
      out += raw[i];
    }
  }
  return out;
}

/**
 * Every destination a markdown note may link to or load from, as written:
 * each inline link's or image's (`](…)`), each reference definition's
 * (`]: …`), each autolink's (`<scheme:…>`, `<name@host>` as `mailto:`), and
 * each `href` or `src` attribute of raw HTML.
 */
function writtenDestinations(content: string): string[] {
  const found: string[] = [];
  for (const marker of ['](', ']:']) {
    let at = content.indexOf(marker);
    while (at !== -1) {
      found.push(destinationAt(content, at + marker.length));
      at = content.indexOf(marker, at + 1);
    }
  }
  for (const match of content.matchAll(AUTOLINK)) found.push(match[1]);
  for (const match of content.matchAll(EMAIL_AUTOLINK)) {
    found.push(`mailto:${match[1]}`);
  }
  for (const match of content.matchAll(HTML_URL_ATTRIBUTE)) {
    found.push(match[1] ?? match[2] ?? match[3] ?? '');
  }
  return found;
}

/**
 * What a markdown panel's renderer reads out of a note: every link's and
 * image's destination, decoded as the parser decodes it (escapes and
 * character references undone, before it percent-encodes) — or, when this
 * reading cannot decode one exactly as the renderer does, the text it could
 * not read.
 */
export type MarkdownLinks =
  | { readonly ok: true; readonly urls: readonly string[] }
  | { readonly ok: false; readonly unreadable: string };

/**
 * The links and images a markdown note draws (`MarkdownLinks`). Every check
 * of a note's URLs reads them here, and only here, so that what is checked
 * is what the panel renders.
 */
export function markdownLinks(content: string): MarkdownLinks {
  const urls: string[] = [];
  for (const written of writtenDestinations(content)) {
    if (written === '') continue;
    if (CHARACTER_REFERENCE.test(written)) {
      return { ok: false, unreadable: written };
    }
    urls.push(unescapeDestination(written));
  }
  return { ok: true, urls };
}

/**
 * The first link or image in a markdown note the rule refuses, with why, or
 * `null`. A note whose links cannot be read as the panel renders them is
 * refused as a whole.
 */
export function markdownUrlProblem(
  content: string,
  rule: ContentUrlRule,
): { readonly url: string; readonly reason: string } | null {
  const links = markdownLinks(content);
  if (!links.ok) {
    return {
      url: links.unreadable,
      reason:
        'it cannot be read as the panel draws it; write the URL plainly, without character references',
    };
  }
  for (const url of links.urls) {
    const reason = contentUrlProblem(url, rule);
    if (reason !== null) return { url, reason };
  }
  return null;
}
