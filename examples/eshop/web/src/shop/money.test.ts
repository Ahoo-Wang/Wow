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


import { describe, expect, it } from "vitest";
import { money, moneySum } from "./useLoad";

describe("moneySum", () => {
  it.each([
    [[{ amount: "1.115", times: 3 }], "3.345"],
    [[{ amount: "0.1" }, { amount: "0.2" }], "0.3"],
    [[{ amount: 8.5, times: 2 }, { amount: 12 }], "29.0"],
    [[{ amount: "1E+2" }, { amount: "-0.25" }], "99.75"],
    [[{ amount: "-0.25", times: 1 }], "-0.25"],
    [[{ amount: ".5", times: 2 }], "1.0"],
    [[], "0"],
    [[{ amount: "abc" }], "NaN"],
    [[{ amount: "." }], "NaN"],
  ])("sums %j exactly as %s", (amounts, expected) => {
    expect(moneySum(amounts)).toBe(expected);
  });

  it("is formatted from its digits", () => {
    expect(money(moneySum([{ amount: "0.145", times: 3 }]))).toBe("$0.44");
  });
});
