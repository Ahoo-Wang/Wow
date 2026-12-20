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
const PASS_PAIR = /(?:(?:^|[^A-Za-z])pass|Pass|PASS)(?:Word|Phrase|Code|Wd)/;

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

/**
 * A key's words: split on camel case, digits, `_`, `-`, `.` and spaces. A run
 * of capitals before a small letter ends either before its last one
 * (`APIToken`) or with it (`PASSWORDhash`): `capitals` says which.
 */
function wordsOf(key: string, capitals: RegExp): string[] {
  return key
    .replace(/([a-z\d])([A-Z])/g, '$1 $2')
    .replace(capitals, '$1 $2')
    .split(/[^A-Za-z]+/)
    .filter(word => word !== '')
    .map(word => word.toLowerCase());
}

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
  if (CREDENTIAL_PAIR.test(key) || PASS_PAIR.test(key)) return true;
  return (
    holdsCredential(wordsOf(key, /([A-Z]+)([A-Z][a-z])/g)) ||
    holdsCredential(wordsOf(key, /([A-Z]{2,})([a-z])/g))
  );
}

function holdsCredential(words: readonly string[]): boolean {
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
