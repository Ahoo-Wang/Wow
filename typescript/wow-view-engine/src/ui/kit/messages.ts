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

import type { Issue } from '../../model/index.js';
import { LIST_PARAM_SEPARATOR, PANEL_PLACE_PREFIX } from '../../model/issue.js';
import { formatNumber } from '../../runtime/reading/numbers.js';
import { en, type MessageKey } from '../messages/en.js';

export type { MessageKey } from '../messages/en.js';

/**
 * Wording, by key.
 *
 * The model carries `code` and `params` and no copy at all, which is what
 * lets an application translate or reword any of it. This is the other half
 * of that decision: without a catalogue the codes reach the screen, and
 * `record.summary.unsupported` is not a sentence anybody should read.
 *
 * Two namespaces share one flat map: an issue's `code`, and a `label.*` key
 * for the text a component writes itself. A missing key falls back to the key,
 * so a gap shows up as the code it always used to show rather than as nothing.
 *
 * A host's overrides stay a plain string map: it may key wording of its own
 * off the same catalogue, and nothing here ever reads a key it did not ship.
 */
export type ViewMessages = Readonly<Record<string, string>>;

/**
 * A host's rewording of the engine's own keys, checked against them: write
 * an override as `{ … } satisfies MessageOverrides`, and a key the engine
 * renames or drops is a compile error rather than wording that silently
 * falls back to the engine's sentence. Keys of the host's own (a
 * definition's `text(key)`) go beside it in a `ViewMessages`, which stays
 * open. The keys are public surface, listed in `test/surface/messages.txt`.
 */
export type MessageOverrides = Partial<Record<MessageKey, string>>;

/** `{field}` and friends are replaced from `Issue.params`. */
const PLACEHOLDER = /\{(\w+)\}/g;

/**
 * The params that carry a Wow value or a word's key, and the catalogue
 * prefix that words each: a finding raised in the model holds `fn: 'avg'`,
 * and the reader sees the catalogue's 「Average」, never the wire value. An
 * empty prefix means each item is itself a key (`dropped`). A value the
 * catalogue does not word stays as it came.
 */
const WORDED: Readonly<Record<string, string>> = {
  operator: 'label.operator',
  operators: 'label.operator',
  fn: 'label.summary.fn',
  dropped: '',
};

const WRITE_ACTION_KEYS = new Set([
  'view.system.read-only',
  'view.write.unknown-pending',
  'view.write.conflict-pending',
  'view.write.rejected-pending',
  'label.dashboard.write-conflict-pending',
  'label.dashboard.system-read-only',
]);

const VIEW_KIND_KEYS = new Set([
  'view.open.wrong-kind',
  'label.dashboard.wrong-kind',
]);

/** One param item in the catalogue's words, where its name says how. */
function worded(
  messages: ViewMessages,
  key: string,
  name: string,
  item: string,
  locale?: string,
): string {
  if (name === 'panels' && item.startsWith(PANEL_PLACE_PREFIX)) {
    const index = Number(item.slice(PANEL_PLACE_PREFIX.length));
    if (Number.isFinite(index))
      return formatMessage(messages, 'label.panel.untitled', { index }, locale);
  }
  if (name === 'action' && WRITE_ACTION_KEYS.has(key))
    return messages[`label.write.noun.${item}`] ?? item;
  if (name === 'kind' && VIEW_KIND_KEYS.has(key))
    return messages[`label.kind.${item}`] ?? item;
  const prefix = WORDED[name];
  if (prefix === undefined) return item;
  return messages[prefix ? `${prefix}.${item}` : item] ?? item;
}

/**
 * One entry with its params filled in.
 *
 * A param that is a number is a quantity — a count, a total, a page, a
 * limit — and it is printed the way every other number on the surface is
 * (`formatNumber`, in `locale`): 「共 624,082 条记录」 beside a summary that
 * reads 「534,897」, not 「共 624082 条记录」. A caller whose number is a name
 * rather than an amount — an id, a year, a row key — hands it over as a
 * string, and a string is left exactly as it came.
 * @experimental
 */
export function formatMessage(
  messages: ViewMessages,
  key: string,
  params?: Issue['params'],
  locale?: string,
): string {
  const template =
    pluralForm(messages, key, params?.count, locale) ?? lookup(messages, key);
  if (template === undefined) return key;
  if (!params) return template;
  return template.replace(PLACEHOLDER, (whole, name: string) => {
    const value = params[name];
    if (value === undefined) return whole;
    if (typeof value === 'number')
      return formatNumber(value, undefined, locale);
    // A list parameter (`listParam`), joined as the wording's language joins
    // a list: the locale set, else the catalogue's own language.
    return value.includes(LIST_PARAM_SEPARATOR)
      ? listFormat(locale ?? messages['label.language']).format(
          value
            .split(LIST_PARAM_SEPARATOR)
            .map(item => worded(messages, key, name, item, locale)),
        )
      : worded(messages, key, name, value, locale);
  });
}

/**
 * `Intl.ListFormat`, typed here: the package compiles against a library
 * older than ES2021, which declares it, and every runtime it supports
 * ships it. One without it joins with `, `.
 */
interface ListFormatter {
  format(items: readonly string[]): string;
}
type ListFormatConstructor = new (
  locale: string,
  options: { type: 'conjunction' },
) => ListFormatter;

const LIST_FORMAT = (Intl as unknown as { ListFormat?: ListFormatConstructor })
  .ListFormat;

const LISTS = new Map<string, ListFormatter>();

/** A conjunction list in `locale`, English where it is unset or unreadable. */
function listFormat(locale = 'en'): ListFormatter {
  let found = LISTS.get(locale);
  if (!found) {
    if (!LIST_FORMAT) return { format: items => items.join(', ') };
    try {
      found = new LIST_FORMAT(locale, { type: 'conjunction' });
    } catch {
      found = new LIST_FORMAT('en', { type: 'conjunction' });
    }
    LISTS.set(locale, found);
  }
  return found;
}

/**
 * The entry for how many `count` says, where the catalogue words it apart.
 *
 * English says 「1 record」 and 「2 records」, Chinese 「1 条」 and 「2 条」,
 * and other languages cut more ways still — so which form a number takes is
 * the language's rule (`Intl.PluralRules`), and the wording of each form is
 * the catalogue's: `key` is the general form (`other`), and `key-one`,
 * `key-two`, `key-few`, `key-many` or `key-zero` the others, each present
 * only where the language says that form differently. Any sentence with a
 * number in `count` is looked up this way, so a caller never picks a form
 * itself. The rule is `locale`'s, English where none is set — the language
 * of the catalogue this package ships; the Chinese one has only the general
 * form. A form the catalogue does not word falls back to the general one.
 */
function pluralForm(
  messages: ViewMessages,
  key: string,
  count: unknown,
  locale: string | undefined,
): string | undefined {
  if (typeof count !== 'number' || !Number.isFinite(count)) return undefined;
  const form = pluralRules(messages['label.language'] ?? locale).select(count);
  return form === 'other' ? undefined : messages[`${key}-${form}`];
}

const RULES = new Map<string, Intl.PluralRules>();

function pluralRules(locale = 'en'): Intl.PluralRules {
  let rules = RULES.get(locale);
  if (!rules) {
    try {
      rules = new Intl.PluralRules(locale);
    } catch {
      // A locale the runtime cannot read counts as the catalogue's own.
      rules = new Intl.PluralRules('en');
    }
    RULES.set(locale, rules);
  }
  return rules;
}

/**
 * The closest entry: the key itself, else the longest prefix that has one.
 *
 * `/react` composes a code from a command and what the store said, as in
 * `view.open.failed.not-found`, so the catalogue would otherwise need an
 * entry for every command crossed with every store code. Falling back along
 * the dots keeps it to the commands, and an application that wants to name
 * one of those combinations still can, by adding the longer key.
 */
function lookup(messages: ViewMessages, key: string): string | undefined {
  let candidate = key;
  for (;;) {
    const found = messages[candidate];
    if (found !== undefined) return found;
    const cut = candidate.lastIndexOf('.');
    if (cut < 0) return undefined;
    candidate = candidate.slice(0, cut);
  }
}

/**
 * One issue as a sentence.
 * @experimental
 */
export function formatIssue(
  messages: ViewMessages,
  issue: Issue,
  locale?: string,
): string {
  return formatMessage(messages, issue.code, issue.params, locale);
}

/** Several issues, in order, joined for one alert. */
export function formatIssues(
  messages: ViewMessages,
  issues: readonly Issue[],
  locale?: string,
): string {
  return issues.map(found => formatIssue(messages, found, locale)).join(' ');
}

/**
 * The English catalogue, which is what every component reads until a host
 * says otherwise. The keys live in `messages/`, one file per prefix family.
 */
export const defaultMessages: ViewMessages = Object.freeze(en);
