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

import {
  marksNothing,
  parseJson,
  readJson,
  type TextNumbers,
} from './exactJson.js';

/**
 * A call's response: its JSON is read only with the exact numbers the call
 * declared ({@link Call.numbers}), here or by a stream reader given it.
 */
export class Answer {
  /**
   * @param response - The response
   * @param numbers - The exact numbers of its JSON, or of each event's
   * @param wide - Whether every other number a `number` does not hold is its
   *   digits too ({@link RequestOptions.wideNumbersAsText})
   */
  constructor(
    readonly response: Response,
    readonly numbers: TextNumbers | undefined,
    private readonly wide = false,
  ) {}

  /** The JSON body, its exact numbers as their text. */
  async json<T>(): Promise<T> {
    return (
      !this.wide && marksNothing(this.numbers)
        ? await this.response.json()
        : this.read(await this.response.text())
    ) as T;
  }

  /** A JSON text of the answer, its body or an event's data, read by `numbers`. */
  read(text: string, numbers = this.numbers): unknown {
    return this.wide ? readJson(text, numbers, true) : parseJson(text, numbers);
  }
}
