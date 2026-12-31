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
# The blue-green migration rehearsal (design 07 §3, decision D32): one complete 9.x → V10 cut-over of the 9.x
# example and of the view store it embeds, with both rollbacks, and before it an offline cut-over of the same data, the
# default way (decision D267 ⑳). Two V10 hosts take over: the rehearsal host (context example) and the V10 view store
# service (context view-store, platform/view-store), both on one database: on MongoDB at one cut-over and on PostgreSQL
# at the other (OFFLINE_STORE). Every step is timed into $WORK/steps.jsonl; report.py renders $WORK/report.md.
#
#   1. seed      the 9.x example-server (v10-9x-baseline) with ORDERS orders and their carts, half the orders tagged
#                (9.x's tags command: a region, teams, some tagged again or cleared), VIEWS views (saved, renamed,
#                shared and claimed, deleted), its users' preferences and its tenants' dataset wordings, the 9.x
#                compensation service's database with unresolved CartSaga executions, and the hostile rows: views
#                seed-hostile.js writes straight into the 9.x store, holding values 9.x is never sent. Each cut-over
#                compares them with hostile-expected.json, a file no decoder wrote (driver hostile)
#   1b. offline  the offline cut-over, into its own database (offline): 9.x stops (the write stop starts), import,
#                compare and snapshot, and the V10 hosts start and serve (the write stop ends); their
#                sampled states equal 9.x's before it stopped. The snapshot stamped the imported orders and recorded
#                their access walk (no order stream without attributes, the host walks nothing), so a caller of one
#                region reads that region's orders alone, states and events, at once (driver access). They stop
#                and 9.x starts again for the online cut-over
#   2. import    migrate-data check and import into the V10 log of the online cut-over (database example)
#   3. dual-run  the V10 hosts start on standby (wow.node.standby): they serve reads and refuse commands while 9.x keeps
#                taking writes (orders, carts, view renames) for DUAL_RUN_SECONDS and migrate-data tail follows them;
#                the lag is how long V10 takes to read what 9.x last wrote once the writes stop
#   4. cut-over  9.x stops (the write stop starts); the final pass (import --final: the tail from its checkpoint,
#                or import --restart with FINAL_PASS=restart), compare and snapshot, which stamps what the final pass
#                changed, so no order stream is without attributes and a caller of one region reads its orders alone
#                on the standby hosts already; the operator activates the V10 hosts on their internal ports, and they
#                serve writes (the write stop ends), the same reads at once, and walk nothing
#   5. rollback before V10 writes: export --dry-run finds nothing to write back, 9.x starts again on its own store,
#                and its states (orders, views) equal V10's; then the cut-over again
#   6. V10 traffic for V10_SECONDS: orders moved on, carts filled, views renamed; every user's preferences and every
#                wording set again, on the version after the imported one
#   7. rollback after V10 writes: V10 stops, export writes its streams back, 9.x starts, its order states equal
#                V10's, it renames every view and sets every preferences and wording V10 wrote on the version V10
#                left, and it takes writes again
#   8. refusal   V10 creates orders and views (OrderCreated and ViewCreated at revision 2, which 9.x cannot read)
#                and export --dry-run refuses
#
# MIGRATE_IN says where migrate-data and the stores run: runner (the default), the stores in containers (compose.yml)
# and the tool from MIGRATE_HOME; or kind, the stores in the kind cluster the workflow created and every command run by
# the wow-migrate-data image inside it as deploy/migrate-data runs it (kind/kind.sh), then the same import timed by
# where it runs after the offline cut-over (where_timings).
#
# MODE=bench (kind only) seeds and checks, stops 9.x, then times the import of two migrate-data images, a baseline and
# a candidate, A B B A (bench_imports), and ends there: the cut-overs and rollbacks do not run. MODE=cutover (kind
# only) seeds and checks, then times the write stop of an online cut-over by the two images, A B B A, each after its
# own import and dual run (cutover_bench), and ends there too. MODE=hostile runs the hostile rows alone, without 9.x:
# written, imported into either store, compared, and read from the V10 view store.
#
# Environment: NINEX_HOME (the 9.x example-server's installDist; not with MODE=hostile), WORK (an empty directory); this
# checkout's own builds unless named otherwise: V10_HOME (:migration-rehearsal's installDist), VIEWS_HOME
# (:view-store-server's), MIGRATE_HOME (:migrate-data's), MANIFEST (the rehearsal host's Manifest), VIEWS_MANIFEST (the
# view store service's); OFFLINE_STORE (mongo: the offline cut-over imports into MongoDB and the online one into
# PostgreSQL; postgres: the other way round; the kind arm imports into PostgreSQL alone), ORDERS (200),
# VIEWS (ORDERS / 4), DUAL_RUN_SECONDS (20), V10_SECONDS (20), CONCURRENCY (32), EXECUTIONS (ORDERS / 20), SAMPLE
# (every n-th order and view compared, 1), FINAL_PASS (final: import --final; restart: import --restart), MIGRATE_IN
# (runner); NINEX_JAVA_HOME, the JDK the 9.x stand-in runs on, and V10_JAVA_HOME, the one the V10 hosts, migrate-data's
# installation and the driver run on (each JAVA_HOME by default). The migrate-data image brings its own.
set -euo pipefail

REHEARSAL="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$REHEARSAL/../../.." && pwd)"
MODE="${MODE:-rehearsal}"
[ "$MODE" = hostile ] || : "${NINEX_HOME:?the 9.x example-server installation}"
: "${WORK:?a work directory}"
V10_HOME="${V10_HOME:-$ROOT/test/migration-rehearsal/build/install/migration-rehearsal}"
VIEWS_HOME="${VIEWS_HOME:-$ROOT/platform/view-store/view-store-server/build/install/view-store-server}"
MIGRATE_HOME="${MIGRATE_HOME:-$ROOT/migration/migrate-data/build/install/migrate-data}"
MANIFEST="${MANIFEST:-$ROOT/test/migration-rehearsal/build/wow/manifest-fragment/META-INF/wow/manifest/example/migration-rehearsal.json}"
VIEWS_MANIFEST="${VIEWS_MANIFEST:-$ROOT/platform/view-store/view-store-server/manifest/baseline.json}"
ORDERS="${ORDERS:-200}"
VIEWS="${VIEWS:-$((ORDERS / 4 > 0 ? ORDERS / 4 : 1))}"
DUAL_RUN_SECONDS="${DUAL_RUN_SECONDS:-20}"
V10_SECONDS="${V10_SECONDS:-20}"
CONCURRENCY="${CONCURRENCY:-32}"
EXECUTIONS="${EXECUTIONS:-$((ORDERS / 20 > 0 ? ORDERS / 20 : 1))}"
SAMPLE="${SAMPLE:-1}"
FINAL_PASS="${FINAL_PASS:-final}"
MIGRATE_IN="${MIGRATE_IN:-runner}"
OFFLINE_STORE="${OFFLINE_STORE:-mongo}"
case "$OFFLINE_STORE" in
  mongo) ONLINE_STORE=postgres ;;
  postgres) ONLINE_STORE=mongo ;;
  *)
    echo "OFFLINE_STORE=$OFFLINE_STORE is no V10 store: mongo or postgres" >&2
    exit 1
    ;;
esac
if { [ "$MODE" = bench ] || [ "$MODE" = cutover ]; } && [ "$MIGRATE_IN" != kind ]; then
  echo "MODE=$MODE runs on the kind arm alone (MIGRATE_IN=kind)" >&2
  exit 1
fi
MONGO_PORT="${REHEARSAL_MONGO_PORT:-27017}"
POSTGRES_PORT="${REHEARSAL_POSTGRES_PORT:-5432}"
TARGET_MONGO_PORT="${REHEARSAL_TARGET_MONGO_PORT:-27018}"
TARGET_MONGO_URI="mongodb://localhost:$TARGET_MONGO_PORT/?replicaSet=rs0"
NINEX_PORT="${NINEX_PORT:-18080}"
V10_PORT="${V10_PORT:-18090}"
V10_INTERNAL_PORT="${V10_INTERNAL_PORT:-19090}"
VIEWS_PORT="${VIEWS_PORT:-18091}"
VIEWS_INTERNAL_PORT="${VIEWS_INTERNAL_PORT:-19091}"
# The database of the V10 log the hosts and migrate-data use: example, or offline through the offline cut-over.
TARGET_DB=example
NINEX_URL="http://localhost:$NINEX_PORT"
V10_URL="http://localhost:$V10_PORT"
V10_INTERNAL_URL="http://localhost:$V10_INTERNAL_PORT"
VIEWS_URL="http://localhost:$VIEWS_PORT"
VIEWS_INTERNAL_URL="http://localhost:$VIEWS_INTERNAL_PORT"
# The services of the V10 hosts: their internal ports, the activation among their routes, take a request that names the
# node's own service (Wow-Service, decision D300).
V10_SERVICE=example-service
VIEWS_SERVICE=view-store-service
mkdir -p "$WORK"
STEPS="$WORK/steps.jsonl"
: >"$STEPS"

log() { echo "[rehearsal] $*" >&2; }
now_ms() { python3 -c 'import time; print(int(time.time() * 1000))'; }
compose() { docker compose -f "$REHEARSAL/compose.yml" "$@"; }
mongosh_run() { docker exec wow-rehearsal-mongo mongosh --quiet "$@"; }
stores_up() {
  compose down -v >/dev/null 2>&1 || true
  compose up -d --wait
}
stores_down() { compose down -v >/dev/null 2>&1 || true; }
# store_of DB: the store the V10 database DB is in, mongo or postgres: the offline cut-over's or the online one's.
store_of() { if [ "$1" = offline ]; then echo "$OFFLINE_STORE"; else echo "$ONLINE_STORE"; fi; }
# createdb DB: an empty V10 database. MongoDB makes one as it is first written.
createdb() { [ "$(store_of "$1")" = mongo ] || docker exec wow-rehearsal-postgres createdb -U postgres "$1"; }
psql_run() { docker exec wow-rehearsal-postgres psql -U postgres -At "$@"; }
target_mongosh_run() { docker exec wow-rehearsal-target-mongo mongosh --quiet --port "$TARGET_MONGO_PORT" "$@"; }

# record NAME START_MS EXIT [JSON]: one line of steps.jsonl.
record() {
  local name="$1" start="$2" code="$3" data="${4:-}"
  local end
  end="$(now_ms)"
  [ -n "$data" ] || data='{}'
  printf '{"step":"%s","startMs":%s,"millis":%s,"exit":%s,"data":%s}\n' "$name" "$start" "$((end - start))" "$code" "$data" >>"$STEPS"
  log "$name: exit $code, $((end - start)) ms"
}

# step NAME EXPECTED CMD…: runs CMD, its output to $WORK/NAME.log, its last JSON line as the step's data; fails the
# rehearsal unless it exits with EXPECTED.
step() {
  local name="$1" expected="$2"
  shift 2
  local start code data
  start="$(now_ms)"
  set +e
  "$@" >"$WORK/$name.log" 2>&1
  code=$?
  set -e
  data="$(grep -E '^\{.*\}$' "$WORK/$name.log" | tail -1 || true)"
  record "$name" "$start" "$code" "$data"
  if [ "$expected" != any ] && [ "$code" != "$expected" ]; then
    log "$name exited with $code, not $expected; its log:"
    tail -40 "$WORK/$name.log" >&2
    exit 1
  fi
}

# The kinds of difference compare may report, by aggregate, each explained and signed off (design 07 §3 step 4):
# - example-service.order:$access.province: 9.x merged the tags its extractor derived into the ones it kept, so an
#   order whose address changed after its last tags kept its former province among them; V10's province attribute
#   is the current one (D390 F). An intended change: the check warns of those snapshots.
# - view-store.dataset_wording:@deleted, every difference of a wording 9.x deleted: 9.x's ClearDatasetWording was a
#   DeleteAggregate, which kept the wording's last values and let it never be set again; V10 clears it
#   (DatasetWordingCleared, mapped from the 9.x deletion), keeps it, and sets it again. An intended change.
# - view-store.view:config.decimals[] and config.doubles[], of the hostile row alone: NaN and the infinities, numbers in
#   BSON, which JSON has not; V10 keeps their names as text (#8147). An intended change.
EXPLAINED_KINDS="${EXPLAINED_KINDS:-example-service.order:\$access.province view-store.dataset_wording:@deleted \
view-store.view:config.decimals[] view-store.view:config.doubles[]}"

# compared NAME CMD…: a comparison that passes, or whose every DIFFERS line is a state that differs only in what
# EXPLAINED_KINDS explains for its aggregate: a field (aggregate:field, an element's index left out, as compare's summary
# writes a kind), or anything of an instance 9.x deleted (aggregate:@deleted). A stream the log lacks (MISSING), and a
# reserved key or an execution that differs, is never explained. Nor is what the log does not show: every part of a
# DIFFERS line has to read as a whole difference, both its values included, and the summary has to count as many
# instances as the lines name, of the same aggregates, so a log cut short or empty explains nothing.
compared() {
  local name="$1"
  shift
  step "$name" any "$@"
  local code
  code="$(tail -1 "$STEPS" | python3 -c 'import json, sys; print(json.load(sys.stdin)["exit"])')"
  [ "$code" = 0 ] && return 0
  if [ "$code" != 4 ]; then
    log "$name exited with $code; its log:"
    tail -40 "$WORK/$name.log" >&2
    exit 1
  fi
  if ! python3 - "$WORK/$name.log" "$EXPLAINED_KINDS" <<'PY'
import json, re, sys
explained = set(sys.argv[2].split())
unexplained = set()
differing = set()
summaries = []
json_value = json.JSONDecoder().raw_decode


def value_at(text, at):
    """The value compare rendered at [at], "(none)" or JSON, and where it ends; a ValueError when none is whole."""
    if text.startswith("(none)", at):
        return None, at + len("(none)")
    return json_value(text, at)


def differences_of(rendered):
    """The path and the 9.x value of each difference of a line, "<path>: 9.x <value>, V10 <value>" joined by "; "."""
    differences = []
    at = 0
    while True:
        part = rendered[at:].split("; ", 1)[0]
        path = re.match(r"(\S.*?): 9\.x ", part)
        try:
            if not path:
                raise ValueError
            nine_x, end = value_at(rendered, at + path.end())
            if not rendered.startswith(", V10 ", end):
                raise ValueError
            _, end = value_at(rendered, end + len(", V10 "))
            if end != len(rendered) and not rendered.startswith("; ", end):
                raise ValueError
        except ValueError:
            raise ValueError(f"no difference to read in {part!r}") from None
        differences.append((path.group(1), nine_x))
        if end == len(rendered):
            return differences
        at = end + len("; ")


for line in open(sys.argv[1], encoding="utf-8", errors="replace"):
    line = line.rstrip("\n")
    summary = re.match(r"^Comparison done: (\d+) instances of \[(.*)\] differ\.", line)
    if summary:
        summaries.append((int(summary.group(1)), sorted(summary.group(2).split(", "))))
        continue
    if not line.startswith(("DIFFERS ", "MISSING ", "FAILED ", "Comparison done: ")):
        continue
    match = re.match(r"^DIFFERS (\S+) (\S+) v\d+: (.+)$", line)
    if not match:
        unexplained.add(line)
        continue
    aggregate, instance, rendered = match.groups()
    differing.add((aggregate, instance))
    try:
        differences = differences_of(rendered)
    except ValueError as unread:
        unexplained.add(f"{unread} of {line}")
        continue
    if f"{aggregate}:@deleted" in explained and any(path == "$deleted" and nine_x is True for path, nine_x in differences):
        continue
    for path, _ in differences:
        kind = re.sub(r"\[\d+\]", "[]", path)
        if f"{aggregate}:{kind}" not in explained:
            unexplained.add(f"{aggregate}:{kind}")
if not differing or [count for count, _ in summaries] != [len(differing)]:
    counted = " and ".join(str(count) for count, _ in summaries) or "no"
    unexplained.add(f"the summary counts {counted} instances that differ, and the DIFFERS lines name {len(differing)}")
aggregates = sorted({aggregate for aggregate, _ in differing})
for _, named in summaries:
    if named != aggregates:
        unexplained.add(f"the summary names [{', '.join(named)}], and the DIFFERS lines [{', '.join(aggregates)}]")
if unexplained:
    print("\n".join(sorted(unexplained)[:40]))
    sys.exit(1)
PY
  then
    log "$name: its log does not explain every difference (above)"
    exit 1
  fi
  log "$name: every difference is an explained kind ($EXPLAINED_KINDS)"
}

ninex_java() { echo "${NINEX_JAVA_HOME:-${JAVA_HOME:?JAVA_HOME or NINEX_JAVA_HOME (the JDK of the 9.x stand-in)}}"; }
v10_java() { echo "${V10_JAVA_HOME:-${JAVA_HOME:?JAVA_HOME or V10_JAVA_HOME (the JDK of the V10 side)}}"; }
driver() { "$(v10_java)/bin/java" -cp "$V10_HOME/lib/*" me.ahoo.wow.rehearsal.driver.RehearsalDriverKt "$@" --concurrency="$CONCURRENCY"; }
migrate() { JAVA_HOME="$(v10_java)" JAVA_OPTS="-Xmx2g" "$MIGRATE_HOME/bin/migrate-data" "$1" --config "$WORK/migrate-data-$TARGET_DB.json" "${@:2}"; }
# jvms_json: the full version of each JVM the rehearsal runs, as a JSON object: the 9.x stand-in's, the V10 side's
# and, on the kind arm, the migrate-data images'.
jvms_json() {
  local images=()
  if [ "$MIGRATE_IN" = kind ]; then
    images=(wow-migrate-data:local)
    if docker image inspect wow-migrate-data:baseline >/dev/null 2>&1; then images+=(wow-migrate-data:baseline); fi
  fi
  {
    printf 'ninex\t%s\n' "$("$(ninex_java)/bin/java" -version 2>&1 | tr '\n' ' ')"
    printf 'v10\t%s\n' "$("$(v10_java)/bin/java" -version 2>&1 | tr '\n' ' ')"
    local image
    for image in "${images[@]+"${images[@]}"}"; do
      # shellcheck disable=SC2016 # expanded by the image's shell
      printf '%s\t%s\n' "$image" "$(docker run --rm --entrypoint sh "$image" -c '"${JAVA_HOME:+$JAVA_HOME/bin/}java" -version' 2>&1 | tr '\n' ' ')"
    done
  } | python3 -c 'import json, sys; print(json.dumps(dict(line.rstrip("\n").split("\t", 1) for line in sys.stdin)))'
}
# The tail, until tail_stop; its log in $WORK/tail.log.
tail_start() {
  JAVA_HOME="$(v10_java)" JAVA_OPTS="-Xmx2g" "$MIGRATE_HOME/bin/migrate-data" tail --config "$WORK/migrate-data-example.json" >"$WORK/tail.log" 2>&1 &
  echo $! >"$WORK/tail.pid"
}
tail_stop() { stop_pid tail; }

await_http() {
  local url="$1" name="$2"
  for _ in $(seq 1 120); do
    if curl -sf "$url/actuator/health" >/dev/null 2>&1; then return 0; fi
    sleep 1
  done
  log "$name did not come up; its log:"
  tail -60 "$WORK/$name.out" >&2
  return 1
}

start_ninex() {
  (
    cd "$NINEX_HOME"
    env JAVA_HOME="$(ninex_java)" JAVA_OPTS="-Dcom.sun.management.jmxremote.port=0" \
      SERVER_PORT="$NINEX_PORT" \
      SPRING_MONGODB_URI="mongodb://localhost:$MONGO_PORT/wow_example_db" \
      SPRING_AUTOCONFIGURE_EXCLUDE="org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchClientAutoConfiguration,org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchRestClientAutoConfiguration" \
      WOW_EVENTSOURCING_STORE_STORAGE=mongo WOW_EVENTSOURCING_SNAPSHOT_STORAGE=mongo \
      LOGGING_LEVEL_ME_AHOO_WOW=WARN \
      ./bin/example-server >>"$WORK/ninex.out" 2>&1 &
    echo $! >"$WORK/ninex.pid"
  )
  await_http "$NINEX_URL" ninex
}

# on_target PROFILES CMD…: runs CMD, a V10 host, on TARGET_DB: with the profile of its store and PROFILES (",dev", say),
# and the store's address. It takes the shell's place, so its caller's $! is the host's.
on_target() {
  local profiles="$1"
  shift
  if [ "$(store_of "$TARGET_DB")" = mongo ]; then
    exec "$@" --spring.profiles.active="mongo$profiles" --spring.mongodb.uri="$TARGET_MONGO_URI" \
      --wow.mongo.database="$TARGET_DB"
  else
    exec "$@" --spring.profiles.active="postgres$profiles" \
      --spring.datasource.url="jdbc:postgresql://localhost:$POSTGRES_PORT/$TARGET_DB"
  fi
}

# launch_v10 [standby]: the V10 host on TARGET_DB; on standby (wow.node.standby) when asked, until activate_hosts.
launch_v10() {
  local standby="${1:-}"
  (
    cd "$V10_HOME" || exit
    on_target "" env JAVA_HOME="$(v10_java)" JAVA_OPTS="-Xmx1g" ./bin/migration-rehearsal \
      --server.port="$V10_PORT" --wow.internal.port="$V10_INTERNAL_PORT" \
      --wow.node.standby="$([ "$standby" = standby ] && echo true || echo false)" \
      >>"$WORK/v10.out" 2>&1 &
    echo $! >"$WORK/v10.pid"
  )
}

# launch_views [standby]: the V10 view store service, on the rehearsal host's database; on standby when asked. It takes
# its callers from the headers (Wow-User, Wow-Owner, Wow-Tenant, Wow-App), as a development run of it does.
launch_views() {
  local standby="${1:-}"
  (
    cd "$VIEWS_HOME" || exit
    on_target ",dev" env JAVA_HOME="$(v10_java)" JAVA_OPTS="-Xmx1g" ./bin/view-store-server \
      --server.port="$VIEWS_PORT" --wow.internal.port="$VIEWS_INTERNAL_PORT" --wow.internal.host=127.0.0.1 \
      --wow.node.standby="$([ "$standby" = standby ] && echo true || echo false)" \
      --logging.level.root=warn \
      >>"$WORK/views.out" 2>&1 &
    echo $! >"$WORK/views.pid"
  )
}

# start_hosts [standby]: both V10 hosts, started together; returns once both are healthy, and fails when either is not.
# A step runs it without errexit, so each host's failure is kept until the end: the other's health does not hide it.
start_hosts() {
  local v10=0 views=0
  launch_v10 "${1:-}" || v10=$?
  launch_views "${1:-}" || views=$?
  [ "$v10" != 0 ] || await_http "$V10_URL" v10 || v10=$?
  [ "$views" != 0 ] || await_http "$VIEWS_URL" views || views=$?
  [ "$v10" = 0 ] && [ "$views" = 0 ]
}
stop_hosts() { stop_pid v10; stop_pid views; }

# internal URL SERVICE METHOD PATH [BODY]: a call to a V10 host's internal port as a node of SERVICE; prints the answer.
internal() {
  curl -sS -f -X "$3" "$1$4" -H "Wow-Service: $2" -H "Content-Type: application/json" ${5:+-d "$5"}
}

# activate_hosts: the operator's activation of both V10 hosts at the cut-over (deployment run book), at once, as an operator
# activates every node of every service; prints their status.
activate_hosts() {
  local body='{"by":"rehearsal","reason":"8c.1 cut-over"}' v10 views v10_code=0 views_code=0 activated=0
  internal "$V10_INTERNAL_URL" "$V10_SERVICE" POST /wow/node/activate "$body" >"$WORK/activate-v10.json" &
  v10=$!
  internal "$VIEWS_INTERNAL_URL" "$VIEWS_SERVICE" POST /wow/node/activate "$body" >"$WORK/activate-views.json" &
  views=$!
  wait "$v10" || v10_code=$?
  wait "$views" || views_code=$?
  cat "$WORK/activate-v10.json"
  echo
  cat "$WORK/activate-views.json"
  echo
  if [ "$v10_code" = 0 ] && grep -Eq '"standby"[[:space:]]*:[[:space:]]*false' "$WORK/activate-v10.json"; then
    activated=$((activated + 1))
  fi
  if [ "$views_code" = 0 ] && grep -Eq '"standby"[[:space:]]*:[[:space:]]*false' "$WORK/activate-views.json"; then
    activated=$((activated + 1))
  fi
  printf '{"activated":%d}\n' "$activated"
  [ "$v10_code" = 0 ] && [ "$views_code" = 0 ] && [ "$activated" = 2 ]
}

# standby_refuses: a command sent to the V10 host on standby is refused with wow.node.standby (503); prints the status.
standby_refuses() {
  local v10_standby views_standby answer code status=0
  v10_standby="$(internal "$V10_INTERNAL_URL" "$V10_SERVICE" GET /wow/node/standby)" || status=1
  echo "$v10_standby"
  grep -Eq '"standby"[[:space:]]*:[[:space:]]*true' <<<"$v10_standby" || status=1
  views_standby="$(internal "$VIEWS_INTERNAL_URL" "$VIEWS_SERVICE" GET /wow/node/standby)" || status=1
  echo "$views_standby"
  grep -Eq '"standby"[[:space:]]*:[[:space:]]*true' <<<"$views_standby" || status=1
  answer="$(curl -sS -o - -w '\n%{http_code}' -X POST "$V10_URL/example/cart/standby-probe/add-cart-item" \
    -H "Content-Type: application/json" -H "X-Rehearsal-Owner: standby-probe" \
    -d '{"productId":"probe","quantity":1}')" || status=1
  code="$(tail -1 <<<"$answer")"
  if [[ "$code" =~ ^[0-9]+$ ]]; then
    code=$((10#$code))
  else
    code=0
  fi
  echo "$answer"
  printf '{"refused":%d}\n' "$code"
  [ "$status" = 0 ] && [ "$code" = 503 ] && grep -q 'wow.node.standby' <<<"$answer"
}

# exports_nothing: export's dry run finds no stream V10 wrote; prints its log and how many it found, null when the log
# does not say so exactly once. A dry run exits with 0 whatever it would export, so its exit code alone shows nothing.
exports_nothing() {
  local out="$WORK/exports-nothing.out" code=0 streams
  # In this shell, not in $(…) or a pipe: the kind arm's migrate counts its Jobs, whose names must differ (KIND_JOBS).
  migrate export --dry-run >"$out" 2>&1 || code=$?
  cat "$out"
  streams="$(sed -nE 's/^Dry run done: ([0-9]+) streams would be exported; nothing was written\.$/\1/p' "$out")"
  # Two summaries are two lines here, which is no number.
  [[ "$streams" =~ ^(0|[1-9][0-9]*)$ ]] || streams=
  printf '{"streams":%s}\n' "${streams:-null}"
  [ "$code" = 0 ] && [ "$streams" = 0 ]
}

# export_refused: export's dry run refuses for the new orders and for the new views, each by its own event and its own
# verdict, and for no stream 9.x wrote besides (CONFLICT); prints its log and what it refused. An export that fails for
# another reason exits with 1 as well, so its exit code alone shows nothing.
export_refused() {
  local out="$WORK/export-refused.out" code=0 refused=false orders=false views=false conflicts
  # In this shell, as in exports_nothing: the kind arm's migrate counts its Jobs (KIND_JOBS).
  migrate export --dry-run >"$out" 2>&1 || code=$?
  cat "$out"
  if grep -q '^Export refused: 9\.x cannot read what is REFUSED above, or keep both streams of a CONFLICT; nothing was written\.' "$out"; then
    refused=true
  fi
  if grep -q '^ *REFUSED the V10 event example\.order\.OrderCreated@2 of example\.order has no 9\.x event in the map (' "$out" &&
    grep -q '^VERDICT example: no rollback by export: the window closed at ' "$out"; then
    orders=true
  fi
  if grep -q '^ *REFUSED the V10 event view-store\.view\.ViewCreated@2 of view-store\.view has no 9\.x event in the map (' "$out" &&
    grep -q '^VERDICT view-store: no rollback by export: the window closed at ' "$out"; then
    views=true
  fi
  conflicts="$(grep -c '^ *CONFLICT ' "$out" || true)"
  printf '{"exit":%d,"refused":%s,"orders":%s,"views":%s,"conflicts":%d}\n' "$code" "$refused" "$orders" "$views" "$conflicts"
  [ "$code" = 1 ] && [ "$refused" = true ] && [ "$orders" = true ] && [ "$views" = true ] && [ "$conflicts" = 0 ]
}

# v10_lines: how many lines the rehearsal host has logged, so a wait reads what it logs after.
v10_lines() { if [ -f "$WORK/v10.out" ]; then wc -l <"$WORK/v10.out" | tr -d ' '; else echo 0; fi; }

# unstamped_count: how many of the order's streams in the V10 log of TARGET_DB carry no access attributes. PostgreSQL
# refuses a table that is not there; MongoDB counts none in it, so a log without order streams fails.
unstamped_count() {
  if [ "$(store_of "$TARGET_DB")" = mongo ]; then
    target_mongosh_run "$TARGET_DB" --eval '
      const log = db.getCollection("wow_log__example__order");
      if (log.countDocuments({ version: { $exists: true } }) === 0) throw new Error("no order streams");
      print(log.countDocuments({ version: { $exists: true }, access: { $exists: false } }));'
  else
    psql_run -d "$TARGET_DB" -c "SELECT count(*) FROM wow_log__example__order WHERE version IS NOT NULL AND access IS NULL"
  fi
}

# unstamped NAME: records NAME with how many of the order's streams in the V10 log carry no access attributes, the ones
# a policy hides, and fails the rehearsal unless none: migrate-data's snapshot stamped them (D390 X-76).
unstamped() {
  local name="$1" start count
  start="$(now_ms)"
  count="$(unstamped_count)"
  if [ "$count" != 0 ]; then
    record "$name" "$start" 1 "{\"unstamped\":${count:-null}}"
    log "$name: ${count:-?} order streams carry no access attributes"
    exit 1
  fi
  record "$name" "$start" 0 '{"unstamped":0}'
}

# not_walked NAME FROM_LINE: fails the rehearsal when the rehearsal host claimed the order's access walk after line
# FROM_LINE of its log: migrate-data's snapshot recorded it as completed, so the host has nothing to walk.
not_walked() {
  local name="$1" from_line="$2" start claims
  start="$(now_ms)"
  claims="$(tail -n "+$((from_line + 1))" "$WORK/v10.out" | grep -c 'The access walk of example.order is claimed' || true)"
  record "$name" "$start" "$([ "$claims" = 0 ] && echo 0 || echo 1)" "{\"claims\":$claims}"
  if [ "$claims" != 0 ]; then
    log "$name: the host claimed the order's access walk again"
    exit 1
  fi
}

stop_pid() {
  local file="$WORK/$1.pid"
  [ -f "$file" ] || return 0
  local pid
  pid="$(cat "$file")"
  # The launchers exec java: their pid is the JVM's. A graceful stop drains what is in flight.
  kill "$pid" 2>/dev/null || true
  for _ in $(seq 1 60); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
  kill -9 "$pid" 2>/dev/null || true
  rm -f "$file"
}

ninex_streams() {
  mongosh_run wow_example_db --eval 'print(JSON.stringify({orders: db.order_event_stream.countDocuments({}), carts: db.cart_event_stream.countDocuments({}), views: db.view_event_stream.countDocuments({}), preferences: db.view_preferences_event_stream.countDocuments({}), wordings: db.dataset_wording_event_stream.countDocuments({})}))'
}

# The view store's traffic runs beside the orders' through a window: views_traffic_start VERSION BASE SECONDS NAME,
# then views_traffic_join NAME, which records it as a step.
views_traffic_start() {
  views_traffic_started="$(now_ms)"
  driver views traffic --version="$1" --base="$2" --book="$WORK/views.tsv" --seconds="$3" --touched="$WORK/$4-touched.tsv" \
    >"$WORK/$4.log" 2>&1 &
  echo $! >"$WORK/views-traffic.pid"
}
views_traffic_join() {
  local code=0
  wait "$(cat "$WORK/views-traffic.pid")" || code=$?
  rm -f "$WORK/views-traffic.pid"
  record "$1" "$views_traffic_started" "$code" "$(grep -E '^\{.*\}$' "$WORK/$1.log" | tail -1 || true)"
  [ "$code" = 0 ] || { tail -40 "$WORK/$1.log" >&2; exit 1; }
}

cleanup() {
  tail_stop || true
  stop_pid views-traffic || true
  stop_pid v10 || true
  stop_pid views || true
  stop_pid ninex || true
  if [ "${KEEP_STORES:-false}" != "true" ]; then stores_down; fi
}
trap cleanup EXIT

# write_map STORE: the map of an import into STORE, migration-map-STORE.json: migration-map.json, less the hostile rows
# STORE cannot hold (refusedBy in hostile-expected.json), each excluded by name with its reason, as an operator leaves
# out an instance V10 cannot take.
write_map() {
  python3 - "$REHEARSAL" "$1" >"$WORK/migration-map-$1.json" <<'PY'
import json, pathlib, sys
rehearsal, store = pathlib.Path(sys.argv[1]), sys.argv[2]
migration = json.loads((rehearsal / "migration-map.json").read_text())
views = json.loads((rehearsal / "hostile-expected.json").read_text())["views"]
migration["excluded"] = [
    {"aggregate": "view-store.view", "stream": view, "reason": row["refusedBy"][store]}
    for view, row in views.items()
    if store in row.get("refusedBy", {})
]
print(json.dumps(migration, indent=2))
PY
}

# target_json DB: the target of migrate-data's configuration for the V10 log in database DB, on its store.
target_json() {
  if [ "$(store_of "$1")" = mongo ]; then
    printf '{ "type": "mongo", "uri": "%s", "database": "%s" }' "$TARGET_MONGO_URI" "$1"
  else
    printf '{ "type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:%s/%s", "username": "postgres", "password": "postgres" }' \
      "$POSTGRES_PORT" "$1"
  fi
}

# write_config DB: migrate-data's configuration for the V10 log in database DB, with its own checkpoint. The tail's
# look-back follows the final pass's sizing rule (twice the larger of the clock skew and the slowest 9.x commit
# latency): at 5 s, a commit a loaded runner made visible later than that was never read by the tail (run 39577349352).
write_config() {
  local db="$1" store
  store="$(store_of "$db")"
  write_map "$store"
  cp "$MANIFEST" "$WORK/manifest.json"
  cp "$VIEWS_MANIFEST" "$WORK/views-manifest.json"
  cat >"$WORK/migrate-data-$db.json" <<EOF
{
  "map": "migration-map-$store.json",
  "manifests": ["manifest.json", "views-manifest.json"],
  "checkpoint": "migrate-data-$db.checkpoint.json",
  "source": { "uri": "mongodb://localhost:$MONGO_PORT", "database": "wow_example_db", "createCommitTimeIndex": true },
  "target": $(target_json "$db"),
  "partitions": { "example": 64, "view-store": 64 },
  "classpath": ["$V10_HOME/lib", "$VIEWS_HOME/lib"],
  "compensation": { "database": "compensation_db", "service": "example-service" },
  "lookbackMillis": 20000,
  "pollIntervalMillis": 500,
  "final": { "lookbackMillis": 60000, "maxTailAgeMillis": 600000 }
}
EOF
}

if [ "$MIGRATE_IN" = kind ]; then
  # shellcheck source=kind/kind.sh
  source "$REHEARSAL/kind/kind.sh"
fi

# seed_hostile: the hostile rows, straight into the 9.x store.
seed_hostile() { step seed-hostile 0 mongosh_run --eval "var example = 'wow_example_db'" /rehearsal/seed-hostile.js; }

# refused_by_name NAME: check, with a map that leaves out none of the hostile rows, before anything is imported. It fails
# with a PROBLEM that names each row TARGET_DB's store cannot hold; where there is none, it passes.
# Any other outcome ends the rehearsal: a check that never ran, or failed for another reason, has shown nothing. The
# runner arm's: the kind arm runs one map.
refused_by_name() {
  local name="$1" start code=0 data
  [ "$MIGRATE_IN" = runner ] || return 0
  cp "$REHEARSAL/migration-map.json" "$WORK/migration-map.json"
  python3 - "$WORK/migrate-data-$TARGET_DB" <<'PY'
import json, sys
with open(f"{sys.argv[1]}.json") as written:
    config = json.load(written)
config["map"] = "migration-map.json"
with open(f"{sys.argv[1]}-whole.json", "w") as whole:
    json.dump(config, whole, indent=2)
PY
  start="$(now_ms)"
  TARGET_DB="$TARGET_DB-whole" migrate check >"$WORK/$name.log" 2>&1 || code=$?
  if ! data="$(
    python3 - "$REHEARSAL/hostile-expected.json" "$(store_of "$TARGET_DB")" "$WORK/$name.log" "$code" <<'PY'
import json, sys
expected, store, log, code = sys.argv[1:]
views = json.load(open(expected))["views"]
problems = [line for line in open(log) if line.startswith("PROBLEM ")]
refused = {view for view, row in views.items() if store in row.get("refusedBy", {})}
named = {view for view in refused if any(view in problem for problem in problems)}
wanted = "1" if refused else "0"
broken = [f"P1 {view}: {store} cannot hold it, and check does not name it" for view in sorted(refused - named)]
if code != wanted:
    broken.append(f"check exited with {code}, not {wanted}")
for problem in broken:
    print(problem, file=sys.stderr)
print(json.dumps({"refused": len(refused), "named": len(named)}))
sys.exit(bool(broken))
PY
  )"; then
    record "$name" "$start" 1 "$data"
    log "$name: check's log:"
    tail -40 "$WORK/$name.log" >&2
    exit 1
  fi
  record "$name" "$start" 0 "$data"
}

# hostile NAME: the hostile rows as the V10 view store answers them on TARGET_DB, against the states a person wrote down.
hostile() {
  step "$1" 0 driver hostile --base="$VIEWS_URL" --expected="$REHEARSAL/hostile-expected.json" \
    --store="$(store_of "$TARGET_DB")"
}

log "stores up ($MIGRATE_IN)"
record jvms "$(now_ms)" 0 "$(jvms_json)"
record stores "$(now_ms)" 0 "{\"offline\":\"$OFFLINE_STORE\",\"online\":\"$ONLINE_STORE\"}"
stores_up
createdb offline
write_config example
write_config offline

if [ "$MODE" = hostile ]; then
  seed_hostile
  for TARGET_DB in offline example; do
    refused_by_name "$TARGET_DB-refused"
    step "$TARGET_DB-import" 0 migrate import
    compared "$TARGET_DB-compare" migrate compare
    step "$TARGET_DB-snapshot" 0 migrate snapshot
    step "$TARGET_DB-start" 0 start_hosts
    hostile "$TARGET_DB-hostile"
    stop_hosts
  done
  log "done: $STEPS"
  exit 0
fi

# 1. seed
start_ninex
step seed 0 driver seed --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --orders="$ORDERS"
step seed-views 0 driver views seed --base="$NINEX_URL" --book="$WORK/views.tsv" --settings="$WORK/settings.tsv" --views="$VIEWS"
step seed-compensation 0 mongosh_run --eval "var count = $EXECUTIONS, example = 'wow_example_db', compensation = 'compensation_db'" /rehearsal/seed-compensation.js
# A benchmark's baseline image may be older than what these rows need.
[ "$MODE" != rehearsal ] || seed_hostile
step ninex-seeded 0 ninex_streams
step check 0 migrate check
if [ "$MODE" = bench ] || [ "$MODE" = cutover ]; then
  if [ "$MODE" = bench ]; then
    stop_pid ninex
    bench_imports
  else
    cutover_bench
  fi
  log "done: $STEPS"
  python3 "$REHEARSAL/report.py" "$WORK" >"$WORK/report.md"
  cat "$WORK/report.md"
  exit 0
fi

# 1b. offline: the write stop runs from 9.x stopping to V10 serving, with no tail and no standby
step offline-9x-states 0 driver states --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/9x-offline.json"
step offline-9x-views-states 0 driver views states --version=9x --base="$NINEX_URL" --book="$WORK/views.tsv" --sample="$SAMPLE" --out="$WORK/9x-views-offline.json"
TARGET_DB=offline
refused_by_name offline-refused
offline_started="$(now_ms)"
stop_pid ninex
step offline-import 0 migrate import
compared offline-compare migrate compare
step offline-snapshot 0 migrate snapshot
# The snapshots stamped the imported orders and recorded their walk: a region's caller reads its orders alone at once.
unstamped offline-unstamped
offline_lines="$(v10_lines)"
step offline-start 0 start_hosts
record offline-write-stop "$offline_started" 0
step offline-access 0 driver access --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE"
step offline-v10-states 0 driver states --version=v10 --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/v10-offline.json"
step offline-states-compare 0 driver compare "$WORK/v10-offline.json" "$WORK/9x-offline.json"
step offline-v10-views-states 0 driver views states --version=v10 --base="$VIEWS_URL" --book="$WORK/views.tsv" --sample="$SAMPLE" --out="$WORK/v10-views-offline.json"
step offline-views-compare 0 driver compare "$WORK/v10-views-offline.json" "$WORK/9x-views-offline.json"
hostile offline-hostile
not_walked offline-not-walked "$offline_lines"
stop_hosts
TARGET_DB=example
if [ "$MIGRATE_IN" = kind ]; then
  where_timings
fi
start_ninex

# 2. import
refused_by_name refused
step import 0 migrate import

# 3. dual-run
start_hosts standby
step standby-refuses 0 standby_refuses
tail_start
views_traffic_start 9x "$NINEX_URL" "$DUAL_RUN_SECONDS" dual-run-views
step dual-run-traffic 0 driver traffic --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --seconds="$DUAL_RUN_SECONDS" --touched="$WORK/dual-run-touched.tsv"
views_traffic_join dual-run-views
writes_stopped="$(now_ms)"
step dual-run-lag 0 driver await --base="$V10_URL" --touched="$WORK/dual-run-touched.tsv"
step dual-run-views-lag 0 driver views await --base="$VIEWS_URL" --touched="$WORK/dual-run-views-touched.tsv"
tail_stop

# 4. cut-over: the write stop runs from 9.x stopping to V10 serving
cutover_started="$(now_ms)"
stop_pid ninex
step final-import 0 migrate import "--$FINAL_PASS"
compared compare migrate compare
step snapshot 0 migrate snapshot
# The final pass's snapshot stamped what it changed: no imported order waits for the activation. The standby hosts
# serve the policy's reads already, and the activated ones walk nothing.
unstamped unstamped
step standby-access 0 driver access --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE"
activated_lines="$(v10_lines)"
step activate 0 activate_hosts
record write-stop "$cutover_started" 0 "{\"writesStoppedMs\":$writes_stopped}"
step access 0 driver access --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE"
step v10-states 0 driver states --version=v10 --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/v10-cutover.json"
step v10-views-states 0 driver views states --version=v10 --base="$VIEWS_URL" --book="$WORK/views.tsv" --sample="$SAMPLE" --out="$WORK/v10-views-cutover.json"
hostile hostile

# 5. rollback before V10 writes
not_walked not-walked "$activated_lines"
stop_hosts
step rollback-before-dry-run 0 exports_nothing
start_ninex
step rollback-before-states 0 driver states --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/9x-rollback-before.json"
step rollback-before-compare 0 driver compare "$WORK/v10-cutover.json" "$WORK/9x-rollback-before.json"
step rollback-before-views-states 0 driver views states --version=9x --base="$NINEX_URL" --book="$WORK/views.tsv" --sample="$SAMPLE" --out="$WORK/9x-views-rollback-before.json"
step rollback-before-views-compare 0 driver compare "$WORK/v10-views-cutover.json" "$WORK/9x-views-rollback-before.json"
stop_pid ninex
start_hosts

# 6. V10 traffic
views_traffic_start v10 "$VIEWS_URL" "$V10_SECONDS" v10-views
step v10-traffic 0 driver traffic --version=v10 --base="$V10_URL" --book="$WORK/book.tsv" --seconds="$V10_SECONDS" --touched="$WORK/v10-touched.tsv"
views_traffic_join v10-views
# V10's derived ids find the imported preferences and wordings: each set lands on the version after 9.x's.
step v10-settings 0 driver views settings --version=v10 --base="$VIEWS_URL" --settings="$WORK/settings.tsv"
# A state read answers the snapshot, which V10's subscriptions write after the commit: each order the traffic touched
# is read once it reaches its booked version. A host started on the migrated history may still be catching up on it.
step v10-lag 0 driver await --base="$V10_URL" --touched="$WORK/v10-touched.tsv"
step v10-states-after 0 driver states --version=v10 --base="$V10_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/v10-after.json"

# 7. rollback after V10 writes
rollback_started="$(now_ms)"
stop_hosts
step export-dry-run 0 migrate export --dry-run
step export 0 migrate export
start_ninex
record rollback-after "$rollback_started" 0
step rollback-after-states 0 driver states --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --sample="$SAMPLE" --out="$WORK/9x-rollback-after.json"
step rollback-after-compare 0 driver compare "$WORK/v10-after.json" "$WORK/9x-rollback-after.json"
# 9.x reads the views' export: each view V10 renamed takes a 9.x rename on the version V10 left.
step rollback-after-views 0 driver views verify --base="$NINEX_URL" --touched="$WORK/v10-views-touched.tsv"
step rollback-after-settings 0 driver views settings --version=9x --base="$NINEX_URL" --settings="$WORK/settings.tsv"
step ninex-after-rollback-traffic 0 driver traffic --version=9x --base="$NINEX_URL" --book="$WORK/book.tsv" --seconds=5
step ninex-after-rollback 0 ninex_streams

# 8. refusal: V10 writes types 9.x cannot read
stop_pid ninex
start_hosts
step v10-new-orders 0 driver traffic --version=v10 --base="$V10_URL" --book="$WORK/book.tsv" --seconds=3 --create=5
step v10-new-views 0 driver views traffic --version=v10 --base="$VIEWS_URL" --book="$WORK/views.tsv" --seconds=3 --create=5
stop_hosts
step export-refused 0 export_refused

log "done: $STEPS"
python3 "$REHEARSAL/report.py" "$WORK" >"$WORK/report.md"
cat "$WORK/report.md"
