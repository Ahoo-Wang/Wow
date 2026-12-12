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
 * The mistakes the fake services found in a test's own fixtures. A fake
 * service answers inside `fetch`, so what it throws reaches the page as a
 * service that did not answer, never the test: it records the mistake here
 * too, and the setup fails the test once it has run (`setupTests.ts`).
 */
const errors: string[] = [];

/** Records a fixture's mistake, and returns it to throw. */
export function fixtureError(message: string): Error {
  errors.push(message);
  return new Error(message);
}

/** The mistakes recorded since the last call, which it clears. */
export function takeFixtureErrors(): string[] {
  return errors.splice(0);
}
