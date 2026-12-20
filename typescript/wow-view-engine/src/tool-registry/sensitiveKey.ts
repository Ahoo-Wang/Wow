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

/** What a credential's key holds somewhere, in any case. */
const CREDENTIAL_TEXT =
  /confidential|password|passwd|passphrase|passcode|pwd|secret|token|credential|authori[sz]ation/;

/** A credential named by two words, joined or run together in any way. */
const CREDENTIAL_PAIR =
  /(?:api|private)[^a-z\d]*key|(?:^|[^a-z])pass[^a-z\d]+(?:word|phrase|code|wd)/i;

/** The same second words after `pass` in camel case (`passCode`). */
const PASS_PAIR =
  /(?:(?:^|[^A-Za-z])pass|Pass|PASS)(?:W(?:ord|ORD)|P(?:hrase|HRASE)|C(?:ode|ODE)|W[dD])/;

/** English words that hold one of those and name no credential. */
const ORDINARY_WORDS =
  /secretar(?:y|ies|ials?|iats?)|confidentialit(?:y|ies)|tokeni[sz](?:e|ed|er|ers|ation)/g;

/** Words after `token` that make a key a count of tokens, not one. */
const COUNTING_AFTER: ReadonlySet<string> = new Set([
  'budget',
  'count',
  'counts',
  'limit',
  'limits',
  'remaining',
  'size',
  'total',
  'usage',
  'used',
]);

/** Words before `tokens` that make a key a count of tokens, not a list. */
const COUNTING_BEFORE: ReadonlySet<string> = new Set([
  'cached',
  'completion',
  'input',
  'max',
  'min',
  'output',
  'prompt',
  'reasoning',
  'remaining',
  'total',
  'used',
]);

/** How long a name is read as one; what stands beside a longer text is not named by it. */
const MAX_NAME_LENGTH = 256;

/** A key's words: split on camel case, digits, `_`, `-`, `.` and spaces. */
function wordsOf(key: string): string[] {
  return key
    .replace(/([a-z\d])([A-Z])/g, '$1 $2')
    .replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2')
    .split(/[^A-Za-z]+/)
    .filter(word => word !== '')
    .map(word => word.toLowerCase());
}

/** A run of capitals ending in a credential, before a small letter (`PASSWORDhash`). */
const CREDENTIAL_RUN = new RegExp(`(?:${CREDENTIAL_TEXT.source})s?$`);

/**
 * Whether a property name names a credential. A key holding confidential,
 * password, passwd, passphrase, passcode, pwd, secret, token, credential,
 * authorization, api key or private key anywhere does (`accesstoken`,
 * `clientSecrets`, `dbpassword`, `apiKeys`, `pass_code`), save where that text
 * is only part of an ordinary word (`secretary`, `confidentiality`,
 * `tokenizer`) or a count of tokens: `token` before a counting word
 * (`tokenCount`), or `tokens` after or before one (`inputTokens`,
 * `max_tokens`). A credential is never returned by its name being taken for
 * an ordinary word (#9879).
 *
 * wow-client's tools and the view engine's withhold by this one rule. The view
 * engine's tool registry loads no wow-client code, so it holds a copy of this
 * file, which its tests hold to wow-client's.
 */
export function isSensitiveKey(key: string): boolean {
  // Longer than any name: its words are not told apart, which takes time.
  if (key.length > MAX_NAME_LENGTH)
    return CREDENTIAL_TEXT.test(key.toLowerCase());
  if (CREDENTIAL_PAIR.test(key) || PASS_PAIR.test(key)) return true;
  const runs = key.match(/[A-Z]{3,}(?=[a-z])/g) ?? [];
  if (runs.some(run => CREDENTIAL_RUN.test(run.toLowerCase()))) return true;
  const words = wordsOf(key);
  return words.some((word, at) => {
    const rest = word.replace(ORDINARY_WORDS, ' ');
    if (!CREDENTIAL_TEXT.test(rest)) return false;
    const before = words[at - 1] ?? '';
    const after = words[at + 1] ?? '';
    if (rest === 'token' && COUNTING_AFTER.has(after)) return false;
    return !(
      rest === 'tokens' &&
      (COUNTING_BEFORE.has(before) || COUNTING_AFTER.has(after))
    );
  });
}

/** The members an entry says its name under, beside its `value`. */
const NAME_MEMBERS = ['name', 'key', 'field'] as const;

/** The members an entry, or a change of one, holds its value under. */
const VALUE_MEMBERS: ReadonlySet<string> = new Set([
  'value',
  'oldValue',
  'newValue',
]);

/**
 * Whether `value` beside the name `name` is a credential's. A number and a
 * boolean are none: a breakdown's rows are such entries too, and one of its
 * groups may be called `AUTHORIZATION`.
 */
function isCredential(name: unknown, value: unknown): boolean {
  return (
    typeof name === 'string' &&
    name.length <= MAX_NAME_LENGTH &&
    isSensitiveKey(name) &&
    (typeof value === 'string' || (typeof value === 'object' && value !== null))
  );
}

/**
 * Whether `entry` holds under `member` the value of a credential it names
 * beside it: `{ name: 'Authorization', value: 'Bearer …' }`.
 */
export function holdsNamedCredential(
  entry: Readonly<Record<string, unknown>>,
  member: string,
): boolean {
  return (
    VALUE_MEMBERS.has(member) &&
    NAME_MEMBERS.some(name => isCredential(entry[name], entry[member]))
  );
}

/**
 * The places in `list` of the pairs that hold a credential, where `list` is a
 * map written as `[key, value]` pairs: `[['password', '…'], ['city', '…']]`.
 */
export function credentialPairs(list: readonly unknown[]): ReadonlySet<number> {
  const isPair = (item: unknown): item is readonly [string, unknown] =>
    Array.isArray(item) && item.length === 2 && typeof item[0] === 'string';
  return new Set(
    list.every(isPair)
      ? list.flatMap(([key, value], at) =>
          isCredential(key, value) ? [at] : [],
        )
      : [],
  );
}

/** How deep a JSON text is looked through; one deeper is withheld unread. */
const MAX_JSON_DEPTH = 64;

/**
 * Whether `text` is JSON with a credential in it. It is withheld whole:
 * written back, its numbers could read other than they did.
 */
export function holdsCredentialJson(text: string): boolean {
  if (!/^\s*[[{]/.test(text)) return false;
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    // Not JSON: text, shown as it is.
    return false;
  }
  return holdsCredential(parsed, 0);
}

function holdsCredential(value: unknown, depth: number): boolean {
  if (typeof value === 'string') return holdsCredentialJson(value);
  if (typeof value !== 'object' || value === null) return false;
  if (depth > MAX_JSON_DEPTH) return true;
  if (Array.isArray(value))
    return (
      credentialPairs(value).size > 0 ||
      value.some(item => holdsCredential(item, depth + 1))
    );
  const entry = value as Readonly<Record<string, unknown>>;
  return Object.keys(entry).some(
    key =>
      (entry[key] !== null &&
        typeof entry[key] !== 'boolean' &&
        isSensitiveKey(key)) ||
      holdsNamedCredential(entry, key) ||
      holdsCredential(entry[key], depth + 1),
  );
}
