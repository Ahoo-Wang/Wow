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

import type { ReadFreshness } from "@ahoo-wang/wow-client";
import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { TopologyStatusBanners } from "./TopologyReadStatus.tsx";
import { topologyFreshnessOf } from "./topologyService.ts";
import { TOPOLOGY_WORDS } from "./topologyWords.ts";

const NOTICE = "topology-snapshot-freshness";

function renderBanners(
  snapshot: ReadFreshness | undefined,
  { imported = false, locale = "en" as "en" | "zh-CN" } = {},
) {
  return render(
    <TopologyStatusBanners
      errors={[]}
      cutAt={null}
      freshness={topologyFreshnessOf(
        imported,
        Object.assign([], { snapshot }),
        false,
      )}
      words={TOPOLOGY_WORDS[locale]}
    />,
  );
}

describe("the notice of the topology snapshots' freshness", () => {
  it.each(["en", "zh-CN"] as const)(
    "says in %s that the snapshots are rebuilding, behind or of unknown freshness, each in its own words",
    (locale) => {
      const said = (["rebuilding", "behind", "unknown"] as const).map(
        (snapshot) => {
          const { unmount } = renderBanners(snapshot, { locale });
          const notice = screen.getByTestId(NOTICE);
          expect(notice).toHaveTextContent(
            TOPOLOGY_WORDS[locale].snapshotFreshness[snapshot],
          );
          const { textContent } = notice;
          unmount();
          return textContent;
        },
      );
      expect(new Set(said).size).toBe(3);
    },
  );

  it("says nothing of snapshots that are current, or that no read said anything of", () => {
    for (const snapshot of ["current", undefined] as const) {
      const { unmount } = renderBanners(snapshot);
      expect(screen.queryByTestId(NOTICE)).toBeNull();
      unmount();
    }
  });

  it("says nothing over an imported Manifest, which comes from no snapshot", () => {
    renderBanners("rebuilding", { imported: true });
    expect(screen.queryByTestId(NOTICE)).toBeNull();
  });
});
