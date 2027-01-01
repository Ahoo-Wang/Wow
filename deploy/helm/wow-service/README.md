# wow-service

The Helm chart of one Wow service: its nodes, the Services of its public and internal ports, their network policies, its disruption budget, and optionally an autoscaler and the Prometheus Operator's monitors. It is released with Wow, at Wow's version, as an OCI chart. [Operate › Kubernetes](https://wow.ahoo.me/operate/kubernetes) explains the choices behind it.

## Install

The service's build writes the values it knows, from its contract (`./gradlew :<service>:generateWowHelmValues`): the service's name, the peers whose contracts are on its class path (`service.contractPeers`) and its Manifest's route, in `build/wow/helm/values.yaml`. Your own values file adds the deployment's: the image, the replicas, the resources, the profiles and the stores, and where your gateway runs, which the chart does not render without (`networkPolicy.public.gatewayNamespace`, `networkPolicy.public.sameNamespace: true`, or an explicit `networkPolicy.public.from`; [Network policies](https://wow.ahoo.me/operate/kubernetes#network-policies)). A service in CoSec's gateway mode also needs `networkPolicy.public.onlyGateway: true`, your statement that only the gateway reaches it, or it does not start ([Run services in gateway mode](https://wow.ahoo.me/operate/security#run-services-in-gateway-mode)). Pass it after the generated one, so it overrides it:

```bash
helm install ordering oci://ghcr.io/ahoo-wang/wow-service --version <wow-version> \
  -f ordering-server/build/wow/helm/values.yaml \
  -f ordering-values.yaml
```

`values.schema.json` holds the values to the keys of `values.yaml`: a misspelt key fails the install, as Wow refuses a `wow.*` key it does not know.

## What it renders

Every object is named after `service.name`, the service's `spring.application.name`, never after the release:

| Object | Name | Holds |
| --- | --- | --- |
| Deployment | `<name>` | The nodes: the probes, the preStop pause, `maxUnavailable: 0`, a grace period of `shutdown.*`, the node id and address from the pod, the namespace from the downward API, a read-only root filesystem with a writable `/tmp` `emptyDir`, and the spread over zones and hosts |
| ConfigMap | `<name>-config` | `config` as environment variables, `settings` as `SPRING_APPLICATION_JSON`, the JVM's options and the shutdown's bounds. CoSec's statement that only the gateway can reach the public port (`COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`, which a service in `wow.cosec.mode: gateway` needs to start) only once you set `networkPolicy.public.onlyGateway: true` (off by default) with the public NetworkPolicy on, and neither `config`, `settings` nor `env` states CoSec's boundary itself. Setting it, you vouch that `networkPolicy.public.from` admits the gateway's pods alone: each pod it admits can claim any identity to such a service. The chart refuses the statement for an entry of `from` that names no pods by their labels or no namespace, a `publicService.type` other than `ClusterIP`, a monitor on the HTTP port and an internal port of the HTTP port's number; leave `onlyGateway` off when `from` admits anything else. It also rests on what the chart cannot see: a network plugin that enforces NetworkPolicy; no other policy that admits more to these pods (NetworkPolicies add up); no second network attached to them; nothing on the pods' own nodes you do not trust as the gateway (NetworkPolicy always admits a pod's own node); and no one the cluster's RBAC lets port-forward to the pods or exec into them. The install notes and the ConfigMap's comment say so, and what to set when no statement is made. With the statement comes `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY=web-server`, so the service records the client's address and not the gateway's, unless `config`, `settings` or `env` set a strategy, under that key or the deprecated `server.forward-headers-strategy`; the gateway must overwrite the forwarded headers a client sends. The chart does not see a strategy set in the image, in `envFrom` or as a `-D` option in `javaOpts`: name it in `config` too. `softMaxHeapSize`, ZGC's soft heap limit as a size (`640m`), is appended to `javaOpts`, which must turn ZGC on |
| Service | `<name>` | The public HTTP port |
| Service | `<name>-cluster` | The internal port, headless, every node ready or not: the SRV records `_internal._tcp.<name>-cluster.<namespace>.svc` the peers find the nodes by |
| NetworkPolicy | `<name>-public`, `<name>-internal` | The gateway's pods, in the namespace `networkPolicy.public.gatewayNamespace`, `networkPolicy.public.sameNamespace`, or `networkPolicy.public.from` names (the chart renders nothing until it is named), to the public port, or every source with `networkPolicy.public.from: []`, which needs `onlyGateway` off; the service's own nodes (`wow.ahoo.me/service`), its platform (`wow.ahoo.me/platform`, from `partOf`), its peers (`wow.ahoo.me/service`, in their namespaces; NetworkPolicy works at L4, so an admitted peer reaches the whole internal port, not the signal path alone) and `networkPolicy.internal.from` to the internal port |
| PodDisruptionBudget | `<name>` | One node at a time by default |
| ServiceAccount | `<name>` | No token mounted |
| HorizontalPodAutoscaler | `<name>` | With `autoscaling.hpa.enabled`: CPU, a slow scale-down |
| ScaledObject | `<name>` | With `autoscaling.keda.enabled` and KEDA installed: the subscriptions' backlog through Prometheus |
| ServiceMonitor, PodMonitor | `<name>` | With `metrics.serviceMonitor.enabled` or `metrics.podMonitor.enabled` and the Prometheus Operator installed |

A peer in another namespace takes `namespace` in `service.peers`, in your values file: the node looks it up there (`wow.peer.dns.namespaces`) and the internal policy admits its pods from there. The chart joins `service.peers` with the generated `service.contractPeers` by service, so the generated peers your file does not name stay. The keys the chart sets itself (the ports, the node's identity, the shutdown's bounds, and `JAVA_OPTS` in `config` and `env`) are refused. `podAnnotations` refuses the chart's reserved pod annotations (`checksum/config`, `wow.ahoo.me/manifest`).

## Labels

Every object carries the chart's labels: Kubernetes' recommended labels (`app.kubernetes.io/name`, `app.kubernetes.io/instance`, `app.kubernetes.io/version`, `app.kubernetes.io/managed-by`, `helm.sh/chart`, and `app.kubernetes.io/part-of` with `partOf`) and Wow's own (`wow.ahoo.me/service`, and `wow.ahoo.me/platform` with `partOf`). Every object selector selects the pods by `app.kubernetes.io/name`, the service's name; the internal NetworkPolicy admits pods by Wow's own labels (`wow.ahoo.me/service` and `wow.ahoo.me/platform`), which third-party charts do not set. `podLabels` adds labels of your own to the pods, `metrics.serviceMonitor.labels` and `metrics.podMonitor.labels` to the monitors; none of them may set one of the chart's labels (`app.kubernetes.io/name`, `wow.ahoo.me/service`, `app.kubernetes.io/part-of` and `wow.ahoo.me/platform`, which `partOf` sets, `app.kubernetes.io/instance`, `app.kubernetes.io/version`, `app.kubernetes.io/managed-by`, `helm.sh/chart`): the render fails, naming the key.

## In an umbrella chart

Add it once per service, under an alias, and nest each service's values under its alias:

```yaml
dependencies:
  - name: wow-service
    version: <wow-version>
    repository: oci://ghcr.io/ahoo-wang
    alias: ordering
  - name: wow-service
    version: <wow-version>
    repository: oci://ghcr.io/ahoo-wang
    alias: basket
```

The schema accepts the umbrella's `global` values, which the chart does not read.

## With Kustomize

Render the chart and lay your patches over the output, instead of keeping a second set of manifests:

```bash
helm template eshop-ordering oci://ghcr.io/ahoo-wang/wow-service --version <wow-version> \
  --namespace shop -f generated-values.yaml -f values.yaml > base/eshop-ordering.yaml
```

Then list `eshop-ordering.yaml` among the `resources` of `base/kustomization.yaml`. Render it again on each Wow upgrade. Keep what the chart derives in the values, not in a patch: the chart checks its gateway-only statement against the public Service's type and the monitors it renders, and a patch that changes the type or adds a monitor on the HTTP port escapes that check. `helm template` prints no notes; the ConfigMap's comment says what the statement rests on, or, when none is made, what a service in gateway mode needs.

## Tests

`tests/` holds the chart's unit tests ([helm-unittest](https://github.com/helm-unittest/helm-unittest)) and `ci/` the value sets CI lints, renders and validates; neither is packaged. `ci.yml` runs them, and installs the chart on kind.
