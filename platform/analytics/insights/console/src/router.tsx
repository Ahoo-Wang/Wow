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

import { Navigate, type RouteObject } from "react-router";
import { CallerGate } from "@/app/CallerGate.tsx";
import { InsightsShell } from "@/app/InsightsShell.tsx";
import { RouteError } from "@/app/RouteError.tsx";
import { CallerPage } from "@/pages/CallerPage.tsx";
import { DataPlazaPage } from "@/pages/DataPlazaPage.tsx";
import { DashboardsPage } from "@/pages/DashboardsPage.tsx";
import { EmbedCenterPage } from "@/pages/EmbedCenterPage.tsx";
import { ExplorePage } from "@/pages/ExplorePage.tsx";

export const insightsRoutes: RouteObject[] = [
  {
    path: "/",
    element: <InsightsShell />,
    errorElement: <RouteError />,
    children: [
      { path: "caller", element: <CallerPage /> },
      {
        element: <CallerGate />,
        children: [
          { index: true, element: <Navigate to="/plaza" replace /> },
          { path: "plaza", element: <DataPlazaPage /> },
          { path: "explore", element: <ExplorePage /> },
          { path: "dashboards", element: <DashboardsPage /> },
          { path: "embed", element: <EmbedCenterPage /> },
          { path: "*", element: <Navigate to="/plaza" replace /> },
        ],
      },
    ],
  },
];
