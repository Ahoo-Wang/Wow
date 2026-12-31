#!/usr/bin/env bash
#
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#      http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# What the drill's own checks refuse and what they pass, without a cluster and without a network: common.sh, release.sh
# and verdict.sh sourced as drill.sh sources them, with the tools they call replaced. Run by the scripts' tests
# (.github/scripts/release-published.test.mjs), or by hand: test/rc-drill/lib/rc-drill.test.sh
set -uo pipefail

lib=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# macOS's mktemp takes TMPDIR only from a template.
tmp=$(mktemp -d "${TMPDIR:-/tmp}/rc-drill.XXXXXX") || exit 1
trap 'rm -rf "$tmp"' EXIT

# Runs each case in a process of its own, whose stubs and files no other sees, all at once; `wrong` ends a case.
run_cases() {
  local name pid pids=() failed=0
  for name in "$@"; do
    ("$name") >"$tmp/$name.log" 2>&1 &
    pids+=("$!")
  done
  for name in "$@"; do
    pid=${pids[0]}
    pids=(${pids[@]+"${pids[@]:1}"})
    if wait "$pid"; then echo "PASS: $name"; else echo "FAIL: $name" && cat "$tmp/$name.log" && failed=$((failed + 1)); fi
  done
  [ "$failed" = 0 ] || wrong "$failed of the drill's cases failed"
}

wrong() {
  echo "$*" >&2
  exit 1
}

# The drill's settings and functions, with evidence of this case's own.
drill() {
  here=$(cd "$lib/.." && pwd)
  root=$(cd "$here/../.." && pwd)
  DRILL_EVIDENCE="$tmp/${FUNCNAME[1]}"
  local part
  for part in "$here/versions.env" "$lib/common.sh" "$lib/release.sh" "$lib/verdict.sh"; do
    # shellcheck source=/dev/null
    source "$part"
  done
  # common.sh's is for the background jobs of a whole drill.
  trap - EXIT
  mkdir -p "$evidence/artifacts"
}

# Runs a function as drill.sh runs its commands, errexit on: what it printed in $said, how it ended in $status.
attempt() {
  said=$( (
    set -euo pipefail
    "$@"
  ) 2>&1)
  status=$?
}

passes() {
  attempt "$@"
  [ "$status" = 0 ] || wrong "$what: $* did not pass ($status): $said"
}

# refused WHY COMMAND…: the command fails, and says WHY.
refused() {
  local why=$1
  shift
  attempt "$@"
  [ "$status" != 0 ] || wrong "$what: $* passed: $said"
  [[ $said == *"$why"* ]] || wrong "$what: $* did not say '$why': $said"
}

# The load of a case, in place of the cluster test: its first answered order after a moment, its end at the stop file.
load_until_stopped() {
  sleep 0.3
  mkdir -p "$evidence/e2e/$2"
  echo fresh >"$evidence/e2e/$2/load.new"
  mv "$evidence/e2e/$2/load.new" "$evidence/e2e/$2/load.started"
  while [ ! -f "$evidence/e2e/$2.stop" ]; do sleep 0.05; done
}

under_load_waits_for_its_own_load() {
  drill
  e2e() { load_until_stopped "$@"; }
  checked() { cat "$evidence/e2e/fault/load.started" >>"$evidence/operation" && return "$1"; }

  what="a first run"
  passes under_load fault PT60S 0
  what="a run after it, whose marker and stop file are still there"
  echo stale >"$evidence/e2e/fault/load.started"
  [ -f "$evidence/e2e/fault.stop" ] || wrong "the run before left no stop file"
  passes under_load fault PT60S 0
  [ "$(paste -s -d ' ' - <"$evidence/operation")" = "fresh fresh" ] ||
    wrong "an operation started before its load's first order: $(cat "$evidence/operation")"

  what="an operation that fails"
  attempt under_load fault PT60S 7
  [ "$status" = 7 ] || wrong "$what: ended $status, not 7"
}

under_load_refuses_a_load_that_ends_early() {
  drill
  checked() { touch "$evidence/operation"; }
  local ended started
  mkdir -p "$evidence/e2e/fault"
  for ended in 0 7; do
    what="a load that ends with $ended before its first order"
    echo stale >"$evidence/e2e/fault/load.started"
    e2e() { return "$ended"; }
    started=$SECONDS
    refused "the load of fault ended ($ended) before its first answered order" under_load fault PT60S
    [ $((SECONDS - started)) -lt 30 ] || wrong "$what: refused only after $((SECONDS - started)) s"
    what="a load that ends with $ended right after its first order"
    rm -f "$evidence/e2e/fault.stop"
    e2e() {
      sleep 0.3
      touch "$evidence/e2e/$2/load.started"
      return "$ended"
    }
    refused "the load of fault ended ($ended) right after its first answered order" under_load fault PT60S
    [ -f "$evidence/e2e/fault.stop" ] || wrong "$what: no stop file for what it left behind"
  done
  [ ! -f "$evidence/operation" ] || wrong "an operation ran without a load"
}

under_load_stops_a_load_that_never_starts() {
  drill
  checked() { touch "$evidence/operation"; }
  # One look for the first order, not two minutes of them.
  seq() { echo 1; }
  # A load that answers no order, and what it started, which a kill of the load alone does not reach.
  e2e() {
    mkdir -p "$evidence/e2e/$2"
    (
      while [ ! -f "$evidence/e2e/$2.stop" ]; do sleep 0.05; done
      touch "$evidence/left"
    ) >/dev/null 2>&1 &
    exec sleep 60 >/dev/null 2>&1
  }
  what="a load that never starts"
  refused "the load of fault did not start" under_load fault PT60S
  [ ! -f "$evidence/operation" ] || wrong "$what: an operation ran without it"
  for _ in {1..100}; do [ -f "$evidence/left" ] || sleep 0.05; done
  [ -f "$evidence/left" ] || wrong "$what: what it started was not told to stop"
}

# The answers of Prometheus when each subscription on the standard input has caught up in [partitions] partitions, one
# that reads a topic in [topic partitions] (as many unless given): an object of the four, by what each is. A line is
# <service>|<group>|<subscription>, then |<incarnation> for a group that reads a topic, or |ledger for what only a
# ledger holds. As Prometheus does, an answer has no label whose value is empty.
all_caught_up() {
  jq -Rnc --argjson partitions "$1" --argjson topic_partitions "${2:-$1}" '
    [inputs | split("|") | {ledger: (.[3] == "ledger"),
      metric: ({service_name: .[0], wow_group: .[1], wow_subscription: .[2]}
        + if .[3] == null or .[3] == "ledger" then {} else {wow_incarnation: .[3]} end)}] as $subscriptions
    | def answer($value): {status: "success", data: {resultType: "vector",
        result: map({metric: ., value: [1767139200, $value]})}};
      def count: if .wow_group | startswith("topic:") then $topic_partitions else $partitions end;
      def each_partition: $subscriptions
        | map(select(.ledger | not) | .metric | . + {wow_partition: (range(count) | tostring)});
    {up: ([{job: "otel-collector", instance: "otel-collector:8889"}] | answer("1")),
      backlog: (each_partition | answer("0")), progress: (each_partition | answer("1")),
      parked: ($subscriptions | map(.metric) | answer("0"))}'
}

# Prometheus answers with what $answers holds, each query with its own.
prometheus_answers() {
  prom_query() {
    case "$1" in
      *'up{job="otel-collector"}'*) jq -c .up "$answers" ;;
      *wow_subscription_backlog*) jq -c .backlog "$answers" ;;
      *wow_subscription_progress*) jq -c .progress "$answers" ;;
      *wow_subscription_parked_aggregates*) jq -c .parked "$answers" ;;
      *) return 1 ;;
    esac
  }
}

SUBSCRIPTIONS='eshop-ordering-service|eshop-ordering|wow.snapshot
eshop-ordering-service|topic:wow.eshop-basket.basket.state|checkout|T1
eshop-basket-service|eshop-basket|wow.snapshot
eshop-ordering-service|eshop-ordering|wow.commands.accepted|ledger
eshop-ordering-service|eshop-ordering|wow.timers.sends|ledger
eshop-ordering-service|eshop-ordering|wow.access.walk|ledger
eshop-ordering-service|eshop-ordering|wow.snapshot.rewrite|ledger
eshop-ordering-service|eshop-ordering|wow.snapshot.rewrite:search|ledger'

caught_up_needs_every_report() {
  drill
  prometheus_answers
  local answers="$evidence/answers.json" mode why
  local services="eshop-ordering-service eshop-basket-service"
  LOG_PARTITIONS=3

  what="all caught up"
  all_caught_up 3 <<<"$SUBSCRIPTIONS" >"$answers"
  passes not_caught_up "$services"
  [ -z "$said" ] || wrong "$what: $said"

  # What Prometheus answers instead (a jq update of the four answers), and what is then said to be missing or behind.
  while IFS='~' read -r what mode why; do
    all_caught_up 3 <<<"$SUBSCRIPTIONS" | jq -c "$mode" >"$answers" || wrong "$what: no such change: $mode"
    passes not_caught_up "$services"
    [ "$said" = "$why" ] || wrong "$what: said '$said', not '$why'"
  done <<'MODES'
no collector~.up.data.result = []~up of the otel-collector target otel-collector:8889 is missing
another collector alone~.up.data.result[0].metric.instance = "other:8889"~up of the otel-collector target otel-collector:8889 is missing
a collector down~.up.data.result[0].value[1] = "0"~the otel-collector target otel-collector:8889 was down
one of two collectors down~.up.data.result += [{metric: {instance: "b"}, value: [1, "0"]}]~the otel-collector target b was down
a partition without a backlog~del(.backlog.data.result[1])~backlog of eshop-ordering-service/wow.snapshot (eshop-ordering) is missing in 1 of 3 partitions, 1
a partition without a progress~del(.progress.data.result[5])~progress of eshop-ordering-service/checkout (topic:wow.eshop-basket.basket.state#T1) is missing in 1 of 3 partitions, 2
a partition that is reported twice, and another not~.backlog.data.result[2].metric.wow_partition = "0"~backlog of eshop-ordering-service/wow.snapshot (eshop-ordering) is missing in 1 of 3 partitions, 2
a subscription without parked aggregates~del(.parked.data.result[1])~parked of eshop-ordering-service/checkout (topic:wow.eshop-basket.basket.state#T1) is missing
a backlog~.backlog.data.result[8].value[1] = "12"~backlog of eshop-basket-service/wow.snapshot (eshop-basket) is not 0 in 1 series, 12 to 12
a backlog another node reports of the same partition~.backlog.data.result += [.backlog.data.result[0] | .metric.k8s_pod_name = "b" | .value[1] = "1"]~backlog of eshop-ordering-service/wow.snapshot (eshop-ordering) is not 0 in 1 series, 1 to 1
a progress below 1~.progress.data.result[0].value[1] = "0.99999"~progress of eshop-ordering-service/wow.snapshot (eshop-ordering) is not 1 in 1 series, 0.99999 to 0.99999
parked aggregates~.parked.data.result[2].value[1] = "1"~parked of eshop-basket-service/wow.snapshot (eshop-basket) is not 0 in 1 series, 1 to 1
a lost accepted command~.parked.data.result[3].value[1] = "1"~parked of eshop-ordering-service/wow.commands.accepted (eshop-ordering) is not 0 in 1 series, 1 to 1
a timer's send~.parked.data.result[4].value[1] = "1"~parked of eshop-ordering-service/wow.timers.sends (eshop-ordering) is not 0 in 1 series, 1 to 1
a skip of the access walk~.parked.data.result[5].value[1] = "1"~parked of eshop-ordering-service/wow.access.walk (eshop-ordering) is not 0 in 1 series, 1 to 1
a skip of a rewrite~.parked.data.result[6].value[1] = "1"~parked of eshop-ordering-service/wow.snapshot.rewrite (eshop-ordering) is not 0 in 1 series, 1 to 1
a skip of a named store's rewrite~.parked.data.result[7].value[1] = "1"~parked of eshop-ordering-service/wow.snapshot.rewrite:search (eshop-ordering) is not 0 in 1 series, 1 to 1
MODES

  what="the collector under the name the drill gives it"
  all_caught_up 3 <<<"$SUBSCRIPTIONS" | jq -c '.up.data.result[0].metric.instance = "other:8889"' >"$answers"
  CAUGHT_UP_COLLECTOR_INSTANCE=other:8889
  passes not_caught_up "$services"
  [ -z "$said" ] || wrong "$what: $said"
  unset CAUGHT_UP_COLLECTOR_INSTANCE
}

caught_up_needs_every_subscription() {
  drill
  prometheus_answers
  local answers="$evidence/answers.json" metric label
  local services="eshop-ordering-service eshop-basket-service"
  local basket="topic:wow.eshop-basket.basket.state" payment="topic:wow.eshop-payment.payment.state"
  LOG_PARTITIONS=3

  # said_of LINES: not_caught_up says these lines and no other.
  said_of() {
    passes not_caught_up "$services"
    [ "$said" = "$1" ] || wrong "$what: said '$said', not '$1'"
  }

  # A subscription or a service no longer in one of the metrics, whatever else reports it.
  for metric in backlog progress parked; do
    what="a subscription without $metric"
    all_caught_up 3 <<<"$SUBSCRIPTIONS" |
      jq -c ".$metric.data.result |= map(select(.metric.wow_subscription != \"checkout\"))" >"$answers"
    said_of "$metric of eshop-ordering-service/checkout ($basket#T1) is missing"
    what="a service without $metric"
    all_caught_up 3 <<<"$SUBSCRIPTIONS" |
      jq -c ".$metric.data.result |= map(select(.metric.service_name != \"eshop-basket-service\"))" >"$answers"
    said_of "$metric of eshop-basket-service/wow.snapshot (eshop-basket) is missing"

    what="a subscription without $metric in the second of its groups"
    { echo "$SUBSCRIPTIONS" && echo "eshop-ordering-service|$payment|checkout|T2"; } | all_caught_up 3 >"$evidence/both.json"
    cp "$evidence/both.json" "$answers"
    said_of ""
    jq -c ".$metric.data.result |= map(select(.metric.wow_group != \"$payment\"))" "$evidence/both.json" >"$answers"
    said_of "$metric of eshop-ordering-service/checkout ($payment#T2) is missing"

    for label in service_name wow_subscription wow_group wow_incarnation; do
      what="a $metric that does not say its $label"
      all_caught_up 3 <<<"$SUBSCRIPTIONS" |
        jq -c "(.$metric.data.result[] | select(.metric.wow_subscription == \"checkout\") | .metric) |= del(.$label)" >"$answers"
      passes not_caught_up "$services"
      [[ $said == "a series of $metric names no service, subscription, group or incarnation: {"* ]] || wrong "$what: $said"
      [[ $said == *"$metric of eshop-ordering-service/checkout ($basket#T1) is missing"* ]] || wrong "$what: $said"
    done
  done

  what="a backlog of one incarnation of a topic, and a progress of another"
  all_caught_up 3 <<<"$SUBSCRIPTIONS" |
    jq -c '(.progress.data.result[] | select(.metric.wow_incarnation == "T1") | .metric.wow_incarnation) = "T0"' >"$answers"
  said_of "backlog of eshop-ordering-service/checkout ($basket#T0) is missing
parked of eshop-ordering-service/checkout ($basket#T0) is missing
progress of eshop-ordering-service/checkout ($basket#T1) is missing"

  # What no metric reports, and only its service or its name in CAUGHT_UP_SUBSCRIPTIONS misses.
  what="a service without any metric"
  grep ordering-service <<<"$SUBSCRIPTIONS" | all_caught_up 3 >"$answers"
  said_of "backlog of eshop-basket-service/wow.snapshot is missing
progress of eshop-basket-service/wow.snapshot is missing
parked of eshop-basket-service/wow.snapshot is missing"
  what="a service whose snapshots report nothing"
  grep -v 'eshop-ordering|wow.snapshot$' <<<"$SUBSCRIPTIONS" | all_caught_up 3 >"$answers"
  said_of "backlog of eshop-ordering-service/wow.snapshot is missing
progress of eshop-ordering-service/wow.snapshot is missing
parked of eshop-ordering-service/wow.snapshot is missing"
  what="a subscription without any metric"
  CAUGHT_UP_SUBSCRIPTIONS="eshop-ordering-service/checkout eshop-ordering-service/wow.timers.sends"
  all_caught_up 3 <<<"$SUBSCRIPTIONS" >"$answers"
  said_of ""
  grep 'wow.snapshot$' <<<"$SUBSCRIPTIONS" | all_caught_up 3 >"$answers"
  said_of "backlog of eshop-ordering-service/checkout is missing
progress of eshop-ordering-service/checkout is missing
parked of eshop-ordering-service/checkout is missing
parked of eshop-ordering-service/wow.timers.sends is missing"
}

caught_up_refuses_an_answer_that_is_none() {
  drill
  local answers="$evidence/answers.json" mode why
  LOG_PARTITIONS=3
  prometheus_answers
  while IFS='~' read -r what mode why; do
    all_caught_up 3 <<<"$SUBSCRIPTIONS" | jq -c "$mode" >"$answers" || wrong "$what: no such change: $mode"
    refused "$why" not_caught_up "eshop-ordering-service"
  done <<'MODES'
an error~.backlog = {status: "error", error: "bad_data"}~bad_data
no result~.progress = {status: "success"}~no result in
a result that is no list~.parked.data.result = {}~no result in
an answer of another kind~.up = []~jq: error
a series without a value~del(.backlog.data.result[0].value)~jq: error
a value that is no number~.progress.data.result[0].value[1] = "one"~jq: error
MODES
  all_caught_up 3 <<<"$SUBSCRIPTIONS" >"$answers"
  what="no answer"
  prom_query() { echo "curl: (7) Failed to connect" >&2 && return 7; }
  refused "Failed to connect" not_caught_up "eshop-ordering-service"
  what="an empty answer"
  prom_query() { :; }
  refused "0 answers to 4 queries" not_caught_up "eshop-ordering-service"
  what="an answer that is no JSON"
  prom_query() { echo '<html>'; }
  refused "error" not_caught_up "eshop-ordering-service"
}

# caught_up's port-forward, which forwards nothing, and no pause before a read.
port_forwards_nothing() {
  kubectl="$evidence/kubectl"
  printf '#!/bin/sh\nexec sleep 30\n' >"$kubectl"
  chmod +x "$kubectl"
  CAUGHT_UP_CONNECT_WAIT=0
  CAUGHT_UP_POLL_INTERVAL=0
}

caught_up_waits_within_its_bound() {
  drill
  local answers="$evidence/answers.json" entry
  prometheus_answers
  port_forwards_nothing

  what="every service of the drill, in the log's 64 partitions"
  for entry in "${SERVICES[@]}"; do echo "${entry%%|*}-service|log|wow.snapshot"; done >"$evidence/subscriptions"
  all_caught_up 64 <"$evidence/subscriptions" >"$answers"
  passes caught_up 60

  what="a subscription that catches up while it waits"
  jq -c '.backlog.data.result[0].value[1] = "3"' "$answers" >"$evidence/behind.json"
  local caught="$answers"
  sleep() {
    # The pause between two reads: by the next one it has caught up.
    [ "$1" != 0 ] || answers="$caught"
  }
  CAUGHT_UP_CONNECT_WAIT=1
  answers="$evidence/behind.json"
  passes caught_up 60
  [[ $said == *"1 missing or behind: backlog of eshop-catalog-service/wow.snapshot (log) is not 0"*"caught up: "* ]] ||
    wrong "$what: $said"
  unset -f sleep
  CAUGHT_UP_CONNECT_WAIT=0

  what="a service of the drill that never reports"
  grep -v '^ops-' "$evidence/subscriptions" | all_caught_up 64 >"$answers"
  refused $'did not catch up within 2s:\nbacklog of ops-service/wow.snapshot is missing' caught_up 2
  what="one partition of 64"
  all_caught_up 63 <"$evidence/subscriptions" >"$answers"
  refused "is missing in 1 of 64 partitions, 63" caught_up 2
  what="a Prometheus that does not answer"
  prom_query() { return 7; }
  refused "Prometheus gave no answer to go by" caught_up 2
}

# quiesce with everything but its two waits left out, and the topics' step, after which Prometheus answers with [added].
# Each wait is of two seconds at most: a bound of one can be over before the first read, as it counts whole seconds.
quiesce_waits_alone() {
  local step waits
  for step in k service patterns search_indices documents_upgrade gateway search_layout; do eval "$step() { :; }"; done
  waits=$(declare -f caught_up)
  eval "${waits/#caught_up /waits_for }"
  caught_up() { waits_for 2 "${@:2}"; }
  topics() {
    touch "$evidence/topics-added"
    answers=$added
  }
}

quiesce_takes_no_number_and_no_service_from_the_environment() {
  export CAUGHT_UP_PARTITIONS=1 LOG_PARTITIONS=1 CAUGHT_UP_SERVICES=eshop-ordering-service
  drill
  prometheus_answers
  port_forwards_nothing
  quiesce_waits_alone
  local answers="$evidence/answers.json" added="$evidence/all.json" entry
  for entry in "${SERVICES[@]}"; do echo "${entry%%|*}-service|log|wow.snapshot"; done >"$evidence/subscriptions"
  all_caught_up 64 <"$evidence/subscriptions" >"$added"

  what="every service, in the log's 64 partitions"
  cp "$added" "$answers"
  passes quiesce 10.0.0-rc.1 10.0.0
  rm "$evidence/topics-added"
  what="one partition, as the environment asks"
  all_caught_up 1 <"$evidence/subscriptions" >"$answers"
  refused "is missing in 63 of 64 partitions" quiesce 10.0.0-rc.1 10.0.0
  what="a service the environment does not name"
  grep -v '^eshop-basket-' "$evidence/subscriptions" | all_caught_up 64 >"$answers"
  refused "backlog of eshop-basket-service/wow.snapshot is missing" quiesce 10.0.0-rc.1 10.0.0
  [ ! -f "$evidence/topics-added" ] || wrong "$what: the topics' step ran before every subscription had caught up"
}

quiesce_takes_fewer_partitions_of_topics_alone_and_before_it_adds_them_alone() {
  drill
  prometheus_answers
  port_forwards_nothing
  quiesce_waits_alone
  local answers few="$evidence/few.json" many="$evidence/many.json" added
  local lacking="is missing in 48 of 64 partitions, 16, 17, 18, 19, 20"
  local ordering="backlog of eshop-ordering-service/wow.snapshot (eshop-ordering) $lacking"
  local checkout="backlog of eshop-ordering-service/checkout (topic:wow.eshop-basket.basket.state#T1) $lacking"
  SERVICES=("eshop-ordering|" "eshop-basket|")
  all_caught_up 64 16 <<<"$SUBSCRIPTIONS" >"$few"
  all_caught_up 64 <<<"$SUBSCRIPTIONS" >"$many"

  what="topics of 16 partitions, which their step gives the log's"
  answers=$few added=$many
  CAUGHT_UP_TOPIC_PARTITIONS=16
  passes quiesce 10.0.0-rc.1 10.0.0
  [ -f "$evidence/topics-added" ] || wrong "$what: the topics' step did not run"
  what="topics that still have 16 after their step"
  answers=$few added=$few
  refused "$checkout" quiesce 10.0.0-rc.1 10.0.0

  rm "$evidence/topics-added"
  what="topics of 16 partitions that nobody said have fewer"
  unset CAUGHT_UP_TOPIC_PARTITIONS
  answers=$few added=$many
  refused "$checkout" quiesce 10.0.0-rc.1 10.0.0
  what="a log read in 16 of its 64 partitions, where the topics have 16"
  CAUGHT_UP_TOPIC_PARTITIONS=16
  all_caught_up 16 <<<"$SUBSCRIPTIONS" >"$evidence/log.json"
  answers=$evidence/log.json added=$many
  refused "$ordering" quiesce 10.0.0-rc.1 10.0.0
  [ ! -f "$evidence/topics-added" ] || wrong "$what: the topics' step ran before every subscription had caught up"

  local invalid
  for invalid in 0 -1 abc; do
    what="CAUGHT_UP_TOPIC_PARTITIONS=$invalid"
    CAUGHT_UP_TOPIC_PARTITIONS=$invalid
    answers=$few added=$many
    refused "CAUGHT_UP_TOPIC_PARTITIONS must be a positive integer, got '$invalid'" quiesce 10.0.0-rc.1 10.0.0
    refused "invalid topic_partitions: '$invalid'" not_caught_up "eshop-ordering-service eshop-basket-service" "$invalid"
  done
}

# Kafka's topics as the case has them in $evidence/topics, <topic> <partitions> a line, and as kafka-topics.sh answers
# of them; each --alter is written to $evidence/altered.
kafka_answers() {
  k() {
    local topic partitions
    topic=$(sed -n 's/.*--topic \([^ ]*\).*/\1/p' <<<"$*")
    case "$*" in
      *--list*) cut -d' ' -f1 "$evidence/topics" ;;
      *--describe*)
        # --topic is a pattern of whole names.
        grep -E "^$topic " "$evidence/topics" | while read -r topic partitions; do
          printf 'Topic: %s\tTopicId: Zm9v\tPartitionCount: %s\tReplicationFactor: 3\tConfigs: min.insync.replicas=2\n' \
            "$topic" "$partitions"
          printf '\tTopic: %s\tPartition: 0\tLeader: 1\tReplicas: 1,2,3\tIsr: 1,2,3\n' "$topic"
        done
        ;;
      *--alter*)
        partitions=$(sed -n 's/.*--partitions \([0-9]*\).*/\1/p' <<<"$*")
        echo "$topic $partitions" >>"$evidence/altered"
        awk -v topic="$topic" -v partitions="$partitions" '{ print $1, ($1 == topic ? partitions : $2) }' \
          "$evidence/topics" >"$evidence/topics.new"
        mv "$evidence/topics.new" "$evidence/topics"
        ;;
    esac
  }
}

topics_are_expanded_and_read_back() {
  drill
  kafka_answers
  what="topics of fewer, as many and more partitions"
  cat >"$evidence/topics" <<'TOPICS'
wow.eshop-ordering.commands 16
wow-eshop-ordering.order.state 8
wow.eshop-ordering.order.state 16
wow.eshop-ordering.receipts 64
wow.eshop-basket.basket.state 128
other.state 1
TOPICS
  passes topics
  [ "$(cat "$evidence/altered")" = "wow.eshop-ordering.order.state 64" ] || wrong "altered $(cat "$evidence/altered")"
  [[ $said == *"topic wow.eshop-ordering.order.state: 16 partitions"*"altered to 64 partitions"* ]] || wrong "$said"
}

topics_stop_at_what_kafka_does_not_do() {
  drill
  kafka_answers
  local ordering="wow.eshop-ordering.order.state" answer
  answer=$(declare -f k)
  eval "${answer/#k /kafka }"

  # instead OPTION COMMANDS: one topic of 16 partitions, and COMMANDS in place of what kafka-topics.sh does with OPTION.
  instead() {
    eval "k() { case \"\$*\" in *$1*) $2 ;; *) kafka \"\$@\" ;; esac; }"
    echo "$ordering 16" >"$evidence/topics"
    rm -f "$evidence/altered"
  }

  what="topics that cannot be listed"
  instead --list 'return 1'
  refused "Kafka did not list its topics" topics
  what="no topic"
  instead --list ':'
  refused "no state or receipts topic" topics
  what="no state or receipts topic"
  instead --list 'echo other.topic'
  refused "no state or receipts topic among Kafka's: other.topic" topics
  what="a topic that cannot be described"
  instead --describe 'return 1'
  refused "Kafka did not describe the topic $ordering" topics
  local described
  for described in "" "garbage" "Topic: $ordering PartitionCount: ReplicationFactor: 3" \
    "Topic: $ordering PartitionCount: 0" "Topic: $ordering PartitionCount: many" "Topic: other.state PartitionCount: 64" \
    "Topic: $ordering PartitionCount: 99999999999999999999999"; do
    what="a topic described as '$described'"
    instead --describe "echo '$described'"
    refused "without one partition count" topics
    [ ! -f "$evidence/altered" ] || wrong "$what: altered"
  done
  what="an alter that fails"
  instead --alter 'return 1'
  refused "$ordering was not altered to 64 partitions" topics
  what="an alter that changes nothing"
  instead --alter ':'
  refused "$ordering was altered to 64 partitions, and has 16" topics
  what="an alter after which the topic cannot be described"
  # shellcheck disable=SC2016 # expanded as Kafka answers
  instead --describe '[ ! -f "$evidence/altered" ] && kafka "$@"'
  refused "Kafka did not describe the topic $ordering" topics
  [ -f "$evidence/altered" ] || wrong "$what: not altered"
}

INDEX=application/vnd.oci.image.index.v1+json
SINGLE=application/vnd.oci.image.manifest.v1+json
# Two digests a registry may give.
A=sha256:$(printf 'a%.0s' {1..64})
B=sha256:$(printf 'b%.0s' {1..64})

# The body of a manifest: of the media type $1 (none when empty), with an image's manifest for each platform that follows.
manifest_of() {
  local type=$1
  shift
  jq -nc --arg type "$type" --arg image "$SINGLE" '{schemaVersion: 2, manifests: [$ARGS.positional | to_entries[]
    | {mediaType: $image, digest: "sha256:\("\(.key)" * 64)", platform: (.value | split("/") | {os: .[0], architecture: .[1]})}]}
    + if $type == "" then {} else {mediaType: $type} end' --args "$@"
}

# A registry's answer: the content type and the digest it names, neither when empty, and the body.
registry_answers() {
  {
    printf 'HTTP/2 200 \r\n'
    [ -z "$1" ] || printf 'Content-Type: %s\r\n' "$1"
    [ -z "$2" ] || printf 'Docker-Content-Digest: %s\r\n' "$2"
    printf '\r\n'
  } >"$evidence/artifacts/headers.tmp"
  printf '%s\n' "$3"
}

# The Chart.yaml of a release, as `helm package` writes it.
published_chart() { chart_yaml=$'name: wow-service\nversion: '"$1"$'\nappVersion: '"$1"$'\n'; }

# A release whose chart, POMs and packages are there: its images are what the case has the registries answer.
published_release() {
  curl() { :; }
  npm_packages() { echo "@ahoo-wang/wow-client"; }
  published_chart "$1"
  # Pulls into the folder its last argument names.
  helm() {
    mkdir -p "${!#}/wow-service"
    printf '%s' "$chart_yaml" >"${!#}/wow-service/Chart.yaml"
  }
  whole=$(manifest_of "$INDEX" linux/amd64 linux/arm64 unknown/unknown)
  manifest() { registry_answers "$INDEX" "$A" "$whole"; }
}

artifacts_need_an_index_of_both_platforms() {
  drill
  published_release 10.0.0
  platform_images() { echo wow-analytics-insights-server; }
  what="one index on every registry"
  passes artifacts 10.0.0

  # One registry's answer in place of the others': $odd, evaluated.
  local odd
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then eval "$odd"; else registry_answers "$INDEX" "$A" "$whole"; fi
  }
  local list=application/vnd.docker.distribution.manifest.list.v2+json
  while IFS='~' read -r what odd; do
    passes artifacts 10.0.0
  done <<MODES
a Docker manifest list~registry_answers $list $A "\$(manifest_of $list linux/arm64 linux/amd64)"
a content type with a parameter~registry_answers "$INDEX; charset=utf-8" $A "\$whole"
a content type of any JSON, the body naming the index~registry_answers application/json $A "\$whole"
no content type, the body naming the index~registry_answers "" $A "\$whole"
no type anywhere, the body being an index~registry_answers "" $A "\$(manifest_of "" linux/amd64 linux/arm64)"
MODES
  # The index of the others, a jq update made of it.
  changed() { registry_answers "$INDEX" "$A" "$(jq -c "$1" <<<"$whole")"; }
  local why
  while IFS='~' read -r what odd why; do
    refused "$why" artifacts 10.0.0
  done <<MODES
an image one registry lacks~return 22~missing: ghcr.io/ahoo-wang/wow-analytics-insights-server:10.0.0
a single platform's manifest by its content type~registry_answers $SINGLE $A "\$(manifest_of "" linux/amd64 linux/arm64)"~no index of several platforms, but $SINGLE
a single platform's manifest by its own type~registry_answers application/json $A "\$(manifest_of $SINGLE linux/amd64 linux/arm64)"~no index of several platforms, but $SINGLE
a single platform's manifest called an index~registry_answers $INDEX $A "\$(manifest_of $SINGLE linux/amd64 linux/arm64)"~no index of several platforms, but $SINGLE
a type with more behind it in the body, which has no parameters~registry_answers $INDEX $A "\$(manifest_of "$INDEX;junk" linux/amd64 linux/arm64)"~no index of several platforms, but $INDEX;junk
a body mediaType of text/plain~changed '.mediaType = "text/plain"'~no index of several platforms, but text/plain
a body mediaType of false~changed '.mediaType = false'~no index of several platforms, but false
a body mediaType of null~changed '.mediaType = null'~no index of several platforms, but null
a body mediaType with a trailing newline~changed '.mediaType += "\n"'~no index of several platforms, but
a Docker manifest of one platform~registry_answers application/vnd.docker.distribution.manifest.v2+json $A "\$whole"~but application/vnd.docker.distribution.manifest.v2+json
an index with duplicate amd64 manifests~registry_answers $INDEX $A "\$(manifest_of $INDEX linux/amd64 linux/amd64 linux/arm64)"~not of linux/amd64 and linux/arm64, but of [amd64, amd64, arm64]
an index without arm64~registry_answers $INDEX $A "\$(manifest_of $INDEX linux/amd64 unknown/unknown)"~not of linux/amd64 and linux/arm64, but of [amd64]
an index without amd64~registry_answers $INDEX $A "\$(manifest_of $INDEX linux/arm64)"~but of [arm64]
an index of nothing~registry_answers $INDEX $A "\$(manifest_of $INDEX)"~but of []
one manifest that calls itself of both~changed '.manifests |= (.[:1] | map(.platform.architecture = "amd64,arm64"))'~but of [amd64,arm64]
a platform without a digest~changed 'del(.manifests[1].digest)'~its linux/arm64 is no image manifest with a digest: {"mediaType":"$SINGLE"}
a platform with a digest cut short~changed '.manifests[0].digest |= .[:-1]'~its linux/amd64 is no image manifest with a digest
a platform with a digest and more~changed '.manifests[0].digest += "\n"'~its linux/amd64 is no image manifest with a digest
a platform whose digest is no text~changed '.manifests[0].digest = 1'~its linux/amd64 is no image manifest with a digest
a platform without a type~changed 'del(.manifests[1].mediaType)'~its linux/arm64 is no image manifest with a digest
a platform that is an index~changed '.manifests[1].mediaType = "$INDEX"'~its linux/arm64 is no image manifest with a digest
an empty body~registry_answers $INDEX $A ""~no index: it lists no manifests
no manifests~registry_answers $INDEX $A '{}'~no index: it lists no manifests
manifests that are no list~registry_answers $INDEX $A '{"manifests":{"a":{"platform":{"os":"linux","architecture":"amd64"}}}}'~no index: it lists no manifests
a body that is no JSON~registry_answers $INDEX $A '<html>'~no index: it lists no manifests
no digest~registry_answers $INDEX "" "\$whole"~wow-analytics-insights-server:10.0.0 without a digest
no headers, the ones of the read before being another's~echo "\$whole"~wow-analytics-insights-server:10.0.0 without a digest
another digest~registry_answers $INDEX $B "\$whole"~the registries differ for wow-analytics-insights-server: $A $B $A
MODES
  for odd in "$A;junk" "$A junk" sha256:abc; do
    what="the digest '$odd' on one registry"
    manifest() {
      local digest=$A
      [[ $1 != ghcr.io/* ]] || digest=$odd
      registry_answers "$INDEX" "$digest" "$whole"
    }
    refused "no digest to compare: '$odd'" artifacts 10.0.0
    what="the digest '$odd' on every registry"
    manifest() { registry_answers "$INDEX" "$odd" "$whole"; }
    refused "no digest to compare: '$odd'" artifacts 10.0.0
  done
  what="no digest on any registry"
  manifest() { registry_answers "$INDEX" "" "$whole"; }
  refused "the registries differ for wow-analytics-insights-server: none" artifacts 10.0.0
  what="two distinct digest headers in the same response, the second matching the others"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/2 200 \r\nContent-Type: %s\r\nDocker-Content-Digest: %s\r\nDocker-Content-Digest: %s\r\n\r\n' \
        "$INDEX" "$B" "$A" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no digest to compare: '<ambiguous 2 docker-content-digest headers>'" artifacts 10.0.0
  what="two digest headers where the second has no space after the colon"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/2 200 \r\nContent-Type: %s\r\nDocker-Content-Digest: %s\r\nDocker-Content-Digest:%s\r\n\r\n' \
        "$INDEX" "$A" "$B" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no digest to compare: '<ambiguous 2 docker-content-digest headers>'" artifacts 10.0.0
  what="two digest headers where the second is empty"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/2 200 \r\nContent-Type: %s\r\nDocker-Content-Digest: %s\r\nDocker-Content-Digest:\r\n\r\n' \
        "$INDEX" "$A" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no digest to compare: '<ambiguous 2 docker-content-digest headers>'" artifacts 10.0.0
  what="a single-platform Content-Type with no space after the colon"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/2 200 \r\nContent-Type:%s\r\nDocker-Content-Digest: %s\r\n\r\n' \
        "$SINGLE" "$A" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no index of several platforms, but $SINGLE" artifacts 10.0.0
  what="a Content-Type with trailing non-parameter tokens"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      registry_answers "$INDEX junk" "$A" "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no index of several platforms, but $INDEX junk" artifacts 10.0.0
  what="two Content-Type headers where the first carries a parameter and the second names a single platform"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/2 200 \r\nContent-Type: %s; charset=utf-8\r\nContent-Type: %s\r\nDocker-Content-Digest: %s\r\n\r\n' \
        "$INDEX" "$SINGLE" "$A" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no index of several platforms, but <ambiguous 2 content-type headers>" artifacts 10.0.0
  what="a Content-Type carrying only a parameter with no media type"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      registry_answers "; charset=utf-8" "$A" "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  refused "no index of several platforms, but ; charset=utf-8" artifacts 10.0.0
  what="a redirect followed by a single valid digest in the final response"
  manifest() {
    if [[ $1 == ghcr.io/* ]]; then
      printf 'HTTP/1.1 302 Found\r\nDocker-Content-Digest: %s\r\n\r\nHTTP/2 200 \r\nContent-Type: %s\r\nDocker-Content-Digest: %s\r\n\r\n' \
        "$B" "$INDEX" "$A" >"$evidence/artifacts/headers.tmp"
      printf '%s\n' "$whole"
    else
      registry_answers "$INDEX" "$A" "$whole"
    fi
  }
  passes artifacts 10.0.0
}

artifacts_check_the_images_of_the_release() {
  drill
  local source=$root script=.github/scripts/release-published.mjs
  # A repository with a release from before the script that lists the images, one that published four, one that
  # publishes what this source does, and one whose list cannot be read.
  root="$evidence/repository"
  release() {
    git -C "$root" add -A &&
      git -C "$root" -c user.name=drill -c user.email=drill@example.com -c commit.gpgsign=false commit -q --allow-empty -m "$1" &&
      git -C "$root" tag --no-sign "v$1"
  }
  mkdir -p "$root/.github/scripts"
  git -C "$root" init -q && release 10.0.0-rc.1 || wrong "no repository"
  grep -v "^  'wow-analytics-insights-server',$" "$source/$script" >"$root/$script"
  release 10.0.0-rc.2 || wrong "no second release"
  cp "$source/$script" "$root/$script"
  release 10.0.0-rc.3 || wrong "no third release"
  echo "export const IMAGES = images();" >"$root/$script"
  release 10.0.0-rc.4 || wrong "no fourth release"

  local five="wow-ops-server wow-view-store-server wow-analytics-catalog-server wow-analytics-insights-server wow-migrate-data"
  local version images
  while IFS='|' read -r what version images; do
    passes platform_images "$version"
    [ "$(paste -s -d ' ' - <<<"$said")" = "$images" ] || wrong "$what: $said"
  done <<IMAGES
a release from before the list|10.0.0-rc.1|$five
a release of four images|10.0.0-rc.2|${five/wow-analytics-insights-server /}
a release of all five|10.0.0-rc.3|$five
IMAGES
  what="a release whose list cannot be read"
  refused "no IMAGES in v10.0.0-rc.4:$script" platform_images 10.0.0-rc.4
  published_release 10.0.0-rc.4
  refused "no IMAGES in v10.0.0-rc.4:$script" artifacts 10.0.0-rc.4
  what="a release without a tag"
  refused "no tag v10.0.0-rc.9" platform_images 10.0.0-rc.9

  # The registries hold every image but the insights server's.
  manifest() {
    [ "$2" != wow-analytics-insights-server ] || return 22
    registry_answers "$INDEX" "$A" "$whole"
  }
  for version in 10.0.0-rc.1 10.0.0-rc.3; do
    what="$version without the fifth image"
    published_chart "$version"
    refused "missing: docker.io/ahoowang/wow-analytics-insights-server:$version" artifacts "$version"
  done
  what="the four images of a release that published four"
  published_chart 10.0.0-rc.2
  passes artifacts 10.0.0-rc.2
}

artifacts_compare_the_charts_versions_as_text() {
  drill
  published_release 10.0.0
  platform_images() { echo wow-ops-server; }
  local version why
  # The version asked for, and the Chart.yaml pulled for it.
  while IFS='~' read -r what version chart_yaml; do
    chart_yaml=$(printf '%b_' "$chart_yaml")
    chart_yaml=${chart_yaml%_}
    passes artifacts "$version"
  done <<'CHARTS'
a stable version~10.0.0~version: 10.0.0\nappVersion: 10.0.0\n
a pre-release~10.0.0-rc.38~version: 10.0.0-rc.38\nappVersion: "10.0.0-rc.38"\n
single quotes~10.0.0~version: '10.0.0'\nappVersion: '10.0.0'\n
double quotes, carriage returns and no last line end~10.0.0~appVersion: "10.0.0"\r\nversion:  "10.0.0" \r
a dependency's version besides~10.0.0~version: 10.0.0\ndependencies:\n  - name: a\n    version: 1.0.0\nappVersion: 10.0.0\n
CHARTS
  while IFS='~' read -r what version chart_yaml why; do
    chart_yaml=$(printf '%b_' "$chart_yaml")
    chart_yaml=${chart_yaml%_}
    refused "the chart's $why is not $version" artifacts "$version"
  done <<'CHARTS'
other characters where the version has dots~10.0.0~version: 10x0y0\nappVersion: 10.0.0\n~version
the same in the appVersion~10.0.0~version: 10.0.0\nappVersion: "10x0y0"\n~appVersion
another character in a pre-release~10.0.0-rc.38~version: 10.0.0-rcX38\nappVersion: 10.0.0-rc.38\n~version
the same in the pre-release's appVersion~10.0.0-rc.38~version: 10.0.0-rc.38\nappVersion: 10.0.0-rcX38\n~appVersion
a longer version~10.0.0-rc.3~version: 10.0.0-rc.38\nappVersion: 10.0.0-rc.3\n~version
quotes that do not match~10.0.0~version: "10.0.0'\nappVersion: 10.0.0\n~version
no version but a dependency's~10.0.0~dependencies:\n  - name: a\n    version: 10.0.0\nappVersion: 10.0.0\n~version
no appVersion~10.0.0~version: 10.0.0\n~appVersion
two versions~10.0.0~version: 9.0.0\nversion: 10.0.0\nappVersion: 10.0.0\n~version
the same appVersion twice~10.0.0~version: 10.0.0\nappVersion: 10.0.0\nappVersion: 10.0.0\n~appVersion
CHARTS
}

CASES=(
  under_load_waits_for_its_own_load
  under_load_refuses_a_load_that_ends_early
  under_load_stops_a_load_that_never_starts
  caught_up_needs_every_report
  caught_up_needs_every_subscription
  caught_up_refuses_an_answer_that_is_none
  caught_up_waits_within_its_bound
  quiesce_takes_no_number_and_no_service_from_the_environment
  quiesce_takes_fewer_partitions_of_topics_alone_and_before_it_adds_them_alone
  topics_are_expanded_and_read_back
  topics_stop_at_what_kafka_does_not_do
  artifacts_need_an_index_of_both_platforms
  artifacts_check_the_images_of_the_release
  artifacts_compare_the_charts_versions_as_text
)
run_cases "${CASES[@]}"
