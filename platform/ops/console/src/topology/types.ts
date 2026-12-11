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

import type {
  GroupedCrossLink,
  L2AggregateNode,
  L2BoundaryGroup,
  L2BoundaryItem,
  L2CommandNode,
  L2EventNode,
  ProcessorGroup,
  TopoSubscription,
  TopologyRecord,
} from "./topologyGraph.ts";

export type TopologySelection =
  | { type: "context"; id: string; data: TopologyRecord }
  | { type: "l1Edge"; id: string; data: GroupedCrossLink }
  | { type: "command"; id: string; l2NodeId: string; context: string; data: L2CommandNode }
  | { type: "aggregate"; id: string; l2NodeId: string; context: string; data: L2AggregateNode }
  | { type: "event"; id: string; l2NodeId: string; context: string; data: L2EventNode }
  | { type: "processor"; id: string; l2NodeId: string; context: string; data: ProcessorGroup }
  | {
      type: "handler";
      id: string;
      l2NodeId: string;
      context: string;
      data: { processor: ProcessorGroup; handler: TopoSubscription };
    }
  | { type: "inbound"; id: string; l2NodeId: string; context: string; data: L2BoundaryItem }
  | { type: "outbound"; id: string; l2NodeId: string; context: string; data: L2BoundaryItem }
  | { type: "inboundGroup"; id: string; l2NodeId: string; context: string; data: L2BoundaryGroup }
  | { type: "outboundGroup"; id: string; l2NodeId: string; context: string; data: L2BoundaryGroup };
