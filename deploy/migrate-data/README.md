# migrate-data on Kubernetes

Plain manifests that run `migrate-data`, the tool that moves a 9.x service's data into Wow 10, inside the cluster, next to the stores it reads and writes. Each command is a Job of the `wow-migrate-data` image, and the tail is a one-replica Deployment. [Migrate the data](https://wow.ahoo.me/migrate/data) is the procedure; [the reference](https://wow.ahoo.me/reference/migrate-data) lists every command and setting.

| File | What it holds |
| --- | --- |
| `kustomization.yaml` | The shared part: `kubectl apply -k deploy/migrate-data` |
| `migrate-data.json` | The configuration, an example: in-cluster store addresses, the checkpoint kept in the target, the class path the init container fills |
| `migration-map.json` | The migration map, an example: replace it with your service's map |
| `secret.yaml` | The secrets the configuration reads as `env:NAME`, example values |
| `networkpolicy.yaml` | No ingress, and egress only to DNS and the stores |
| `job/` | The Job every command runs as: an init container that copies the service's `lib` from its own image, then the tool |
| `check/`, `import/`, `import-final/`, `compare/`, `snapshot/` | One Job per command: `kubectl create -k deploy/migrate-data/<command>` |
| `tail/` | The tail, a Deployment of one replica that follows 9.x until the cut-over |

## Before you apply

1. **The image.** Use the released one, `ahoowang/wow-migrate-data:<version>`, of the Wow version your service runs on, or build it from the repository root:

   ```bash
   ./gradlew :migrate-data:installDist
   docker build -t wow-migrate-data:local migration/migrate-data
   ```

   For a local cluster, load the image into it (`kind load docker-image wow-migrate-data:local`). Otherwise set `image` in `job/job.yaml` and `tail/deployment.yaml`.

2. **The service's classes.** `compare`, `snapshot` and `check --decode` rebuild states with the service's own V10 models, and the tool reads the service's Manifest from the fragments its modules carry. Neither is in the tool's image. The init container `service` copies the service's distribution `lib` from the image the service's nodes run into a shared volume, which `classpath` names (`/service/lib`). Set its `image` and the path of the distribution in that image (`/opt/<service>/lib` for an image built as the platform images are). The image needs `cp`. Leave `manifests` out of the configuration: the tool assembles the Manifest from the fragments on `classpath` as the node does at startup, and fails, naming the context, when one the map imports into is not there.

3. **The configuration and the map.** Put your map in `migration-map.json`, and set the store addresses, the database names, the partitions and the compensation service in `migrate-data.json`. Both are mounted read-only at `/config`.

4. **The secrets.** `secret.yaml` holds example values. Create the secret from your own store instead, with the names the configuration reads (`env:NINEX_MONGO_URI`, `env:TARGET_PG_PASSWORD`).

5. **The network.** Set the selectors in `networkpolicy.yaml` to your stores' pods, or use an `ipBlock` for a store outside the cluster. The pods reach DNS, the 9.x MongoDB (the source, and the compensation database's server), and the V10 target. They serve no port. The stores' own policies must admit them, by `app.kubernetes.io/name: migrate-data`, as [`deploy/mongodb`](../mongodb/README.md) does.

## The checkpoint

A Pod may restart on another node, so the configuration keeps the checkpoints in the V10 target, beside the log: `"checkpoint": "target:order-service"`. The default, a file next to the configuration, would be lost with the Pod, and `/config` is read-only.

Only one run of each kind writes a checkpoint at a time:

- one `import`, `import --final`, `tail` or `export`;
- one `compare`;
- one `snapshot`.

Runs of different kinds share it: a `compare` Job runs beside the tail. Each run holds a lease in the target's lease store, renewed every 10 seconds. A Pod that was replaced mid-run left a lease that expires within 30 seconds, and the next run waits for it. A run that finds the lease renewed by a live run fails, naming it:

```text
FAILED The checkpoint target:order-service is in use: tail on migrate-data-tail-5c7d9 (pid 1, run 019a…) holds its import lease, renewed while it runs (now until 2026-11-03T10:15:30Z). One import, import --final, tail or export runs on a checkpoint at a time: stop that run, or wait for it to end.
```

## Run the commands

```bash
kubectl apply -k deploy/migrate-data
kubectl create -k deploy/migrate-data/check
```

Every Job first runs the init container `service`, which copies the service's classes (`job/job.yaml`). Right after `kubectl create`, before `migrate-data` starts, `kubectl logs -f` can therefore exit with an error that names `PodInitializing`. Wait for the initialization, then follow the log:

```bash
kubectl wait --for=condition=Initialized pod -l job-name=migrate-data-check --timeout=5m
kubectl logs -f job/migrate-data-check
```

The wait fails with `no matching resources found` while the Job has no Pod yet, and the container may take a moment more to start after it: run the command that failed again.

`kubectl logs -f` only streams a log. It follows one Pod, so not the Pod of a retry, and it exits `0` once the stream ends, even when the container failed: never take its exit code for the Job's outcome. Wait for the Job, then read how the `migrate-data` container of each of its Pods ended:

```bash
kubectl wait --for=condition=complete job/migrate-data-check --timeout=10m
kubectl get job migrate-data-check
kubectl get pods -l job-name=migrate-data-check --sort-by=.metadata.creationTimestamp \
  -o jsonpath='{range .items[*]}{.metadata.name}{"\t"}{.status.containerStatuses[?(@.name=="migrate-data")].state.terminated.exitCode}{"\n"}{end}'
```

`kubectl wait` exits `0` once the Job is complete. A failed Job never becomes complete, so the wait then runs to its timeout and fails, as it does while the command still runs: `kubectl get job` shows where the Job stands, and `--for=condition=failed` waits for a failure instead. Set the timeout to what the command may take. The last command prints a line per Pod, one for each attempt, the latest last; a container that has not ended has no exit code yet. What each exit code means:

| Exit code | Meaning | The Job |
| --- | --- | --- |
| `0` | Done. | Completes. |
| `1` | Failed: a refusal of the tool's (a check, a step that stopped, `import --final` refused), a configuration it cannot read, or a defect. | Fails at once: running it again changes nothing, or imports a batch again before anyone looks. |
| `2` | Usage error. | Fails at once. |
| `3` | The JVM's, on an `OutOfMemoryError` (the image's `-XX:+ExitOnOutOfMemoryError`). | Runs a new Pod, which resumes from the checkpoint. |
| `4` | `compare` or `export` found differences. | Fails at once. |
| `143` | The JVM's for the stop signal (`SIGTERM`, a deleted or evicted Pod): the run stopped where it recorded its checkpoint (`STOPPED`). | Runs a new Pod, which resumes from the checkpoint; a drained node's is not counted against the retries. |
| `5` | A store or the network was unavailable or timed out: a dropped or refused connection, a timeout, a store the driver could not reach. | Runs a new Pod, which resumes from the checkpoint. |

A Pod lost to its node or killed for its memory limit is run again too, and a drained node or a preempted Pod is not counted against the retries (`backoffLimit: 3`). A store named wrongly reads as one that is down, since a driver reports both as unreachable: it is tried three more times before the Job fails.

To run a command again, delete its Job first:

```bash
kubectl delete -k deploy/migrate-data/check
kubectl create -k deploy/migrate-data/check
```

The offline path runs `import`, `compare` and `snapshot` one after the other, once 9.x has stopped writing. Check how each Job ended, as above, before you create the next.

The online path runs `import` while 9.x serves, then the tail until the cut-over, then the final pass. Run its three steps one at a time. Within a block, `&&` stops at the first command that fails. Follow a Job's log from another terminal, as above.

1. The first import, while 9.x serves:

   ```bash
   kubectl create -k deploy/migrate-data/import &&
     kubectl wait --for=condition=complete job/migrate-data-import --timeout=10m
   ```

2. The dual run, only once the import's Job is complete:

   ```bash
   kubectl apply -k deploy/migrate-data/tail &&
     kubectl rollout status deployment/migrate-data-tail --timeout=5m
   ```

   The rollout shows only that the container started: the Deployment has no readiness probe, and a tail that refuses to start exits and is restarted. So check its log too, before you stop 9.x's writes:

   ```bash
   kubectl logs -f deployment/migrate-data-tail -c migrate-data
   ```

   A tail that keeps up prints a `done` line for each aggregate at every pass, one pass after another. It refuses to start while a 9.x event stream collection lacks the `(createTime, _id)` index, and prints the command that creates it: create the index beforehand, or set `source.createCommitTimeIndex` to `true` in `migrate-data.json` to let the tail create it, a write to the 9.x store. Do not stop 9.x's writes or start the cut-over until the log shows the tail keeping up: if the tail never ran successfully, `import --final` refuses, after the writes have already stopped ([Migrate the data](https://wow.ahoo.me/migrate/data) gives the recovery path).

3. The cut-over, only once the tail keeps up (step 2) and 9.x has then stopped writing. The final pass is created only once the tail's Pod is gone:

   ```bash
   kubectl delete -k deploy/migrate-data/tail &&
     kubectl wait --for=delete pod -l app.kubernetes.io/name=migrate-data,app.kubernetes.io/component=tail --timeout=180s &&
     kubectl create -k deploy/migrate-data/import-final &&
     kubectl wait --for=condition=complete job/migrate-data-import-final --timeout=10m
   ```

Go on after `import`, and after `import-final`, only when the Job is complete and its container's exit code is `0`: check both as `check` above, under their own Job names, never by the exit code of `kubectl logs -f`. Once `import-final` finishes with exit code `0`, run `compare`, then `snapshot`, before switching traffic over ([Migrate the data](https://wow.ahoo.me/migrate/data)).

Deleting the tail stops it after its current pass: the Pod receives `SIGTERM`, has two minutes to end the pass (`terminationGracePeriodSeconds: 120`), and releases the checkpoint's import lease as it ends. `kubectl delete` returns before that, once the Deployment is gone, so the block waits for the Pod too. When that wait fails, no final pass was created: run the block again from the wait, as the Deployment is already deleted. An `import --final` that finds the tail still renewing the lease fails with exit code `1`, and its Job is not retried: wait for the tail's Pod to go, delete the Job, and create it again.

Another command, such as `export` for a rollback, is a directory like `check/`, with its arguments in the patch.

## Choices

- **Memory.** The image sets `JAVA_OPTS=-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError`: the heap is three quarters of the container's limit, 2 GiB here, and an `OutOfMemoryError` ends the process with exit code 3, so the Job runs it again from its checkpoint instead of leaving it hung. An import holds a page of instances with their streams, at most ten streams per instance (`pageSize`), so give a larger page more. One that runs over an earlier import's checkpoint, and `compare`, also hold the keys of every instance 9.x committed to since, about 350 bytes each. A `JAVA_OPTS` of your own replaces the image's.
- **Time zone.** `compare` rebuilds states in the time zone 9.x ran in when domain code turns dates into instants with the system's zone: set `TZ`.
- **Retries.** A Job retries only what a new Pod can fix. The tool's own verdicts fail it at once (`podFailurePolicy`), and an evicted Pod is not counted against its retries.
