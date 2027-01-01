{{/*
The service's name, its spring.application.name: every object of the chart is named after it, as the peers' default
SRV name (_internal._tcp.<name>-cluster.<namespace>.svc) and the service's contract expect.
*/}}
{{- define "wow-service.name" -}}
{{- required "service.name is required: the service's spring.application.name, as the values the Wow Gradle plugin generates (generateWowHelmValues) give it" .Values.service.name -}}
{{- end -}}

{{/* The labels that select the service's pods: its name alone, as the peers and the tools find them. */}}
{{- define "wow-service.selectorLabels" -}}
app.kubernetes.io/name: {{ include "wow-service.name" . }}
{{- end -}}

{{/* The labels of every object. */}}
{{- define "wow-service.labels" -}}
{{ include "wow-service.selectorLabels" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ include "wow-service.tag" . | trunc 63 | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 }}
wow.ahoo.me/service: {{ include "wow-service.name" . }}
{{- with .Values.partOf }}
app.kubernetes.io/part-of: {{ . }}
wow.ahoo.me/platform: {{ . }}
{{- end }}
{{- end -}}

{{/* The image's tag: its own, else the chart's appVersion, the Wow version the chart was released with. */}}
{{- define "wow-service.tag" -}}
{{- .Values.image.tag | default .Chart.AppVersion -}}
{{- end -}}

{{- define "wow-service.image" -}}
{{- $repository := required "image.repository is required: the service's image" .Values.image.repository -}}
{{- if .Values.image.digest -}}
{{- printf "%s@%s" $repository .Values.image.digest -}}
{{- else -}}
{{- printf "%s:%s" $repository (include "wow-service.tag" .) -}}
{{- end -}}
{{- end -}}

{{- define "wow-service.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- .Values.serviceAccount.name | default (include "wow-service.name" .) -}}
{{- else -}}
{{- .Values.serviceAccount.name | default "default" -}}
{{- end -}}
{{- end -}}

{{/*
The node's shutdown, in seconds, its steps one after the other: the preStop pause; the public server's graceful
shutdown, which lasts as long as its longest request, a wait (wow.wait.max-timeout); the node's stop, up to its stop
bound; then a margin. The stop bound is the formula of ServiceNodeOptions.stopBound (core/runtime), which the host's
shutdown phase is set from too: max(wait.max-timeout, 2 x subscription.stop-timeout + cluster.drain-timeout)
+ 3 x cluster.drain-timeout, its waits measured from the node's own stop. Change it there first.
*/}}
{{- define "wow-service.terminationGracePeriodSeconds" -}}
{{- $s := .Values.shutdown -}}
{{- $handOff := add (mul 2 $s.subscriptionStopTimeoutSeconds) $s.drainTimeoutSeconds -}}
{{- $stopBound := add (max $s.waitMaxTimeoutSeconds $handOff) (mul 3 $s.drainTimeoutSeconds) -}}
{{- add $s.preStopSeconds $s.waitMaxTimeoutSeconds $stopBound $s.marginSeconds -}}
{{- end -}}

{{/* The name of the port the metrics are scraped on: the HTTP port's when they share it (Actuator), else its own. */}}
{{- define "wow-service.metricsPort" -}}
{{- if eq (int .Values.metrics.port) (int .Values.ports.http) -}}http{{- else -}}metrics{{- end -}}
{{- end -}}

{{- define "wow-service.metricsEnabled" -}}
{{- if or .Values.metrics.serviceMonitor.enabled .Values.metrics.podMonitor.enabled -}}true{{- end -}}
{{- end -}}

{{/*
The service's peers, as a JSON list: those the build generated (service.contractPeers, the peers its code calls), then
the deployment's (service.peers), one entry a service, the deployment's taking the place of a generated one of the same
service (its namespace, say), in the generated order, the deployment's own after them (#6933). Helm replaces a list
whole, so the two lists are two keys: a values file that gives one peer its namespace keeps the generated others.
*/}}
{{- define "wow-service.peers" -}}
{{- $peers := list -}}
{{- $own := dict -}}
{{- range .Values.service.peers -}}
{{- $_ := set $own (.service | default .context | default "") . -}}
{{- end -}}
{{- $listed := dict -}}
{{- range .Values.service.contractPeers -}}
{{- $key := .service | default .context | default "" -}}
{{- $peers = append $peers (get $own $key | default .) -}}
{{- $_ := set $listed $key true -}}
{{- end -}}
{{- range .Values.service.peers -}}
{{- if not (hasKey $listed (.service | default .context | default "")) -}}
{{- $peers = append $peers . -}}
{{- end -}}
{{- end -}}
{{- toJson $peers -}}
{{- end -}}

{{/*
The Spring settings the chart gives as SPRING_APPLICATION_JSON: the values' settings, with each peer placed in another
namespace (a peer's namespace, wow-service.peers) as wow.peer.dns.namespaces.<service>.
*/}}
{{- define "wow-service.settings" -}}
{{- $settings := deepCopy (.Values.settings | default dict) -}}
{{- $namespaces := dict -}}
{{- range include "wow-service.peers" . | fromJsonArray -}}
{{- if and .namespace .service (ne .namespace $.Release.Namespace) -}}
{{- $_ := set $namespaces .service .namespace -}}
{{- end -}}
{{- end -}}
{{- if $namespaces -}}
{{- $settings = mergeOverwrite (dict "wow" (dict "peer" (dict "dns" (dict "namespaces" $namespaces)))) $settings -}}
{{- end -}}
{{- if $settings -}}{{- toJson $settings -}}{{- end -}}
{{- end -}}

{{/*
The keys the chart sets itself, each as Spring's relaxed binding reads it (its letters and digits, upper case), with why:
config, settings and env refuse them (#6934).
*/}}
{{- define "wow-service.ownedKeys" -}}
SERVERPORT: ", from ports.http, which the probes and the Services follow: remove it"
WOWINTERNALPORT: ", from ports.internal, which the peers' SRV records and the policy follow: remove it"
WOWINTERNALHOST: ", the pod's address: remove it"
WOWNODEID: ", the pod's name: remove it"
WOWPEERDNSNAMESPACE: ", the pod's namespace: give a peer's under service.peers instead"
WOWWAITMAXTIMEOUT: ": set shutdown.waitMaxTimeoutSeconds instead, which the grace period counts"
WOWCLUSTERDRAINTIMEOUT: ": set shutdown.drainTimeoutSeconds instead, which the grace period counts"
WOWSUBSCRIPTIONSTOPTIMEOUT: ": set shutdown.subscriptionStopTimeoutSeconds instead, which the grace period counts"
{{- end -}}

{{/* The paths of the leaves of a settings tree, .map under .prefix, one a line. */}}
{{- define "wow-service.settingPaths" -}}
{{- $prefix := .prefix -}}
{{- range $key, $value := .map -}}
{{- $path := ternary (toString $key) (printf "%s.%s" $prefix $key) (eq $prefix "") -}}
{{- if kindIs "map" $value -}}
{{- include "wow-service.settingPaths" (dict "prefix" $path "map" $value) -}}
{{- else -}}
{{- printf "%s\n" $path -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/*
A value of config as the text of its variable. YAML reads every number of a values file as floating point, which
toString writes in exponent form from a million (1e+06), and Spring cannot bind that to an integer (#6936): a whole
number is written as its digits, whatever its size; a fraction, a boolean or a text as it is.
*/}}
{{- define "wow-service.configValue" -}}
{{- if and (kindIs "float64" .) (eq . (floor .)) -}}
{{- printf "%.0f" . -}}
{{- else -}}
{{- toString . -}}
{{- end -}}
{{- end -}}

{{/*
"true" when networkPolicy.public.from is still the chart's default placeholder entry (empty gateway namespace with the
default gateway pod selector); empty otherwise.
*/}}
{{- define "wow-service.isDefaultPublicFrom" -}}
{{- $from := .Values.networkPolicy.public.from -}}
{{- if and (kindIs "slice" $from) (eq (len $from) 1) -}}
{{- $entry := index $from 0 -}}
{{- if and (kindIs "map" $entry) (eq (len $entry) 2) (hasKey $entry "namespaceSelector") (hasKey $entry "podSelector") -}}
{{- $ns := $entry.namespaceSelector -}}
{{- $pod := $entry.podSelector -}}
{{- if and (kindIs "map" $ns) (eq (len $ns) 1) (hasKey $ns "matchLabels") (kindIs "map" $pod) (eq (len $pod) 1) (hasKey $pod "matchLabels") -}}
{{- $nsLabels := $ns.matchLabels -}}
{{- $podLabels := $pod.matchLabels -}}
{{- if and (kindIs "map" $nsLabels) (eq (len $nsLabels) 1) (hasKey $nsLabels "kubernetes.io/metadata.name") (eq (toString (get $nsLabels "kubernetes.io/metadata.name")) "") (kindIs "map" $podLabels) (eq (len $podLabels) 1) (hasKey $podLabels "app.kubernetes.io/component") (eq (toString (get $podLabels "app.kubernetes.io/component")) "gateway") -}}
true
{{- end -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/*
The effective networkPolicy.public.from list, as JSON: when networkPolicy.public.from is the chart's default placeholder
and gatewayNamespace or sameNamespace is set, resolves the default gateway podSelector with that namespace (or none, for
the release's own namespace); otherwise returns networkPolicy.public.from as given.
*/}}
{{- define "wow-service.publicFrom" -}}
{{- $gwNs := trim (toString (.Values.networkPolicy.public.gatewayNamespace | default "")) -}}
{{- $sameNs := .Values.networkPolicy.public.sameNamespace | default false -}}
{{- if include "wow-service.isDefaultPublicFrom" . -}}
{{- if $sameNs -}}
{{- toJson (list (dict "podSelector" (dict "matchLabels" (dict "app.kubernetes.io/component" "gateway")))) -}}
{{- else if $gwNs -}}
{{- toJson (list (dict "namespaceSelector" (dict "matchLabels" (dict "kubernetes.io/metadata.name" $gwNs)) "podSelector" (dict "matchLabels" (dict "app.kubernetes.io/component" "gateway")))) -}}
{{- else -}}
{{- toJson .Values.networkPolicy.public.from -}}
{{- end -}}
{{- else -}}
{{- toJson (.Values.networkPolicy.public.from | default list) -}}
{{- end -}}
{{- end -}}

{{/*
"true" when the entry of networkPolicy.public.from given names one namespace: it has no namespaceSelector (the
release's own namespace), or its namespaceSelector requires kubernetes.io/metadata.name to be a name it gives, in
matchLabels or as an In expression with non-empty values; empty otherwise.
*/}}
{{- define "wow-service.namesNamespace" -}}
{{- if not (hasKey . "namespaceSelector") -}}
true
{{- else if kindIs "map" .namespaceSelector -}}
{{- $named := false -}}
{{- with .namespaceSelector.matchLabels -}}
{{- if trim (toString (get . "kubernetes.io/metadata.name" | default "")) -}}{{- $named = true -}}{{- end -}}
{{- end -}}
{{- range .namespaceSelector.matchExpressions | default list -}}
{{- if and (eq .key "kubernetes.io/metadata.name") (eq .operator "In") (kindIs "slice" .values) -}}
{{- $allNamed := gt (len .values) 0 -}}
{{- range .values -}}
{{- if not (trim (toString .)) -}}{{- $allNamed = false -}}{{- end -}}
{{- end -}}
{{- if $allNamed -}}{{- $named = true -}}{{- end -}}
{{- end -}}
{{- end -}}
{{- if $named -}}true{{- end -}}
{{- end -}}
{{- end -}}

{{/*
"true" when the entry of networkPolicy.public.from given names pods positively by their labels: its podSelector has
at least one matchLabels entry, or a matchExpressions entry with a non-empty key and operator Exists or In (with
non-empty values). Negative-only selectors (DoesNotExist, NotIn) admit every unlabelled pod and return empty.
*/}}
{{- define "wow-service.namesPods" -}}
{{- if kindIs "map" .podSelector -}}
{{- $named := false -}}
{{- if and (kindIs "map" .podSelector.matchLabels) (gt (len .podSelector.matchLabels) 0) -}}
{{- $named = true -}}
{{- end -}}
{{- range .podSelector.matchExpressions | default list -}}
{{- if trim (toString (.key | default "")) -}}
{{- if eq .operator "Exists" -}}
{{- $named = true -}}
{{- else if and (eq .operator "In") (kindIs "slice" .values) -}}
{{- $hasValues := gt (len .values) 0 -}}
{{- range .values -}}
{{- if not (trim (toString .)) -}}{{- $hasValues = false -}}{{- end -}}
{{- end -}}
{{- if $hasValues -}}{{- $named = true -}}{{- end -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- if $named -}}true{{- end -}}
{{- end -}}
{{- end -}}

{{/*
The sources (config, settings, env) that state CoSec's boundary themselves, as a JSON array, under any spelling
Spring's relaxed binding reads (COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH,
COSEC_PIPELINE_IDENTITY_ONLY_GATEWAY_CAN_REACH, cosec.pipeline.identity.only-gateway-can-reach, ...): either
cosec.pipeline.identity.only-gateway-can-reach, or cosec.pipeline.identity.only-trusted-callers-can-reach, which a host
that services call directly states instead and which CoSec refuses beside the first.
*/}}
{{- define "wow-service.onlyGatewaySources" -}}
{{- $keys := list "COSECPIPELINEIDENTITYONLYGATEWAYCANREACH" "COSECPIPELINEIDENTITYONLYTRUSTEDCALLERSCANREACH" -}}
{{- $sources := list -}}
{{- $found := false -}}
{{- range $name, $_ := (.Values.config | default dict) -}}
{{- if has (regexReplaceAll "[^A-Za-z0-9]" $name "" | upper) $keys -}}{{- $found = true -}}{{- end -}}
{{- end -}}
{{- if $found -}}{{- $sources = append $sources "config" -}}{{- end -}}
{{- $found = false -}}
{{- range include "wow-service.settingPaths" (dict "prefix" "" "map" (.Values.settings | default dict)) | splitList "\n" | compact -}}
{{- if has (regexReplaceAll "[^A-Za-z0-9]" . "" | upper) $keys -}}{{- $found = true -}}{{- end -}}
{{- end -}}
{{- if $found -}}{{- $sources = append $sources "settings" -}}{{- end -}}
{{- $found = false -}}
{{- range .Values.env -}}
{{- if has (regexReplaceAll "[^A-Za-z0-9]" (.name | default "") "" | upper) $keys -}}{{- $found = true -}}{{- end -}}
{{- end -}}
{{- if $found -}}{{- $sources = append $sources "env" -}}{{- end -}}
{{- toJson $sources -}}
{{- end -}}

{{/*
"true" when config, settings or env states CoSec's boundary itself; empty otherwise.
*/}}
{{- define "wow-service.configSetsOnlyGateway" -}}
{{- if include "wow-service.onlyGatewaySources" . | fromJsonArray -}}true{{- end -}}
{{- end -}}

{{/*
"true" when the chart itself states to CoSec that only the gateway reaches the public port
(COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH): the public NetworkPolicy is on, networkPolicy.public.onlyGateway says
its from names the gateway's pods alone, and neither config, settings nor env states it itself. The ConfigMap writes
it, the validation checks it and the notes say what it rests on, all under this one condition (#8456).
*/}}
{{- define "wow-service.chartStatesOnlyGateway" -}}
{{- if and .Values.networkPolicy.enabled .Values.networkPolicy.public.onlyGateway (not (include "wow-service.configSetsOnlyGateway" .)) -}}true{{- end -}}
{{- end -}}

{{/*
"true" when config, settings or env set how the service reads forwarded headers, under any spelling Spring's relaxed
binding reads: server.request.header.forwarded.strategy, or server.forward-headers-strategy, which Spring Boot 4.2
deprecates and beside which it does not start; empty otherwise.
*/}}
{{- define "wow-service.statesForwardedStrategy" -}}
{{- $keys := list "SERVERREQUESTHEADERFORWARDEDSTRATEGY" "SERVERFORWARDHEADERSSTRATEGY" -}}
{{- $names := keys (.Values.config | default dict) -}}
{{- $names = concat $names (include "wow-service.settingPaths" (dict "prefix" "" "map" (.Values.settings | default dict)) | splitList "\n" | compact) -}}
{{- range .Values.env -}}
{{- $names = append $names (.name | default "") -}}
{{- end -}}
{{- $found := false -}}
{{- range $names -}}
{{- if has (regexReplaceAll "[^A-Za-z0-9]" . "" | upper) $keys -}}{{- $found = true -}}{{- end -}}
{{- end -}}
{{- if $found -}}true{{- end -}}
{{- end -}}

{{/* The JVM's options (JAVA_OPTS): javaOpts, with ZGC's soft heap limit after them when softMaxHeapSize gives one. */}}
{{- define "wow-service.javaOpts" -}}
{{- if .Values.softMaxHeapSize -}}
{{- printf "%s -XX:SoftMaxHeapSize=%s" (trim (.Values.javaOpts | default "")) .Values.softMaxHeapSize -}}
{{- else -}}
{{- .Values.javaOpts | default "" -}}
{{- end -}}
{{- end -}}

{{/*
What the gateway-only statement rests on that the chart cannot see, as the notes and the ConfigMap say it.
*/}}
{{- define "wow-service.onlyGatewayUnseen" -}}
that the pods networkPolicy.public.from names are the gateway's alone; a network plugin that enforces
NetworkPolicy; no other policy that admits more to these pods (NetworkPolicies add up); no second network attached to
them; nothing on the pods' own nodes you do not trust as the gateway (NetworkPolicy always admits a pod's own node);
and no one the cluster's RBAC lets port-forward to the pods or exec into them
{{- end -}}

{{/*
The ConfigMap's data entries (configmap.yaml), rendered on their own so deployment.yaml's checksum/config hashes only
the shared settings and never the ConfigMap's metadata labels (helm.sh/chart, app.kubernetes.io/version).
*/}}
{{- define "wow-service.configData" -}}
{{- $name := include "wow-service.name" . -}}
{{- with include "wow-service.javaOpts" . }}
JAVA_OPTS: {{ . | quote }}
{{- end }}
{{- if not (hasKey .Values.config "OTEL_SERVICE_NAME") }}
OTEL_SERVICE_NAME: {{ $name | quote }}
{{- end }}
# The shutdown's bounds, which terminationGracePeriodSeconds counts (shutdown.*).
WOW_WAIT_MAXTIMEOUT: {{ printf "%ds" (int .Values.shutdown.waitMaxTimeoutSeconds) | quote }}
WOW_CLUSTER_DRAINTIMEOUT: {{ printf "%ds" (int .Values.shutdown.drainTimeoutSeconds) | quote }}
WOW_SUBSCRIPTION_STOPTIMEOUT: {{ printf "%ds" (int .Values.shutdown.subscriptionStopTimeoutSeconds) | quote }}
{{- if include "wow-service.chartStatesOnlyGateway" . }}
# The statement CoSec asks of a service behind its gateway (wow.cosec.mode: gateway), which believes the CoSec-Identity
# header it is sent: only the gateway can reach the public port, which the public NetworkPolicy makes true while
# networkPolicy.public.from names the gateway's pods alone (networkPolicy.public.onlyGateway says so), the public
# Service is ClusterIP, no monitor scrapes that port and the internal port has a number of its own
# (wow-service.validate refuses the rest). It also rests on what the chart cannot see:
{{- include "wow-service.onlyGatewayUnseen" . | nindent 0 | replace "\n" "\n# " }}.
# A service that does not run CoSec in gateway mode reads nothing of it.
COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH: "true"
{{- if not (include "wow-service.statesForwardedStrategy" .) }}
# The caller's address and scheme, from the forwarded headers of the gateway, the only one that reaches the port. The
# gateway must overwrite those a client sends: where it does not, set this key to none in config.
SERVER_REQUEST_HEADER_FORWARDED_STRATEGY: web-server
{{- end }}
{{- else if not (include "wow-service.configSetsOnlyGateway" .) }}
{{- if .Values.networkPolicy.enabled }}
# No statement to CoSec that only the gateway can reach the public port: networkPolicy.public.onlyGateway is off (by
# default), a fact about the network the chart cannot see. A service in wow.cosec.mode: gateway does not start without
# it: set onlyGateway true once networkPolicy.public.from admits the gateway's pods alone, the cluster's network
# plugin enforces NetworkPolicy and nothing reaches the pods around the pod network.
{{- else }}
# No statement to CoSec that only the gateway can reach the public port: the NetworkPolicies are off. A service in
# wow.cosec.mode: gateway does not start without it: turn them on and set networkPolicy.public.onlyGateway true once
# its conditions hold, or state it yourself in config where your network makes it true.
{{- end }}
{{- end }}
{{- range $key, $value := .Values.config }}
{{ $key }}: {{ include "wow-service.configValue" $value | quote }}
{{- end }}
{{- with include "wow-service.settings" . }}
SPRING_APPLICATION_JSON: {{ . | quote }}
{{- end }}
{{- end -}}

{{/* Refuses values that cannot work together; each template that renders them includes it, so one rendered alone (helm template -s) refuses them too. */}}
{{- define "wow-service.validate" -}}
{{- if and .Values.autoscaling.hpa.enabled .Values.autoscaling.keda.enabled -}}
{{- fail "autoscaling.hpa.enabled and autoscaling.keda.enabled are both true: KEDA creates the HPA of its ScaledObject itself, so enable one of them" -}}
{{- end -}}
{{- range $key := list "SERVER_PORT" "WOW_INTERNAL_PORT" "WOW_INTERNAL_HOST" "WOW_NODE_ID" "WOW_PEER_DNS_NAMESPACE" -}}
{{- if hasKey $.Values.config $key -}}
{{- fail (printf "config.%s is set by the chart itself, from ports and the pod: remove it" $key) -}}
{{- end -}}
{{- end -}}
{{- if hasKey .Values.config "WOW_WAIT_MAXTIMEOUT" -}}
{{- fail "config.WOW_WAIT_MAXTIMEOUT: set shutdown.waitMaxTimeoutSeconds instead, which the grace period counts" -}}
{{- end -}}
{{- if hasKey .Values.config "WOW_CLUSTER_DRAINTIMEOUT" -}}
{{- fail "config.WOW_CLUSTER_DRAINTIMEOUT: set shutdown.drainTimeoutSeconds instead, which the grace period counts" -}}
{{- end -}}
{{- if hasKey .Values.config "WOW_SUBSCRIPTION_STOPTIMEOUT" -}}
{{- fail "config.WOW_SUBSCRIPTION_STOPTIMEOUT: set shutdown.subscriptionStopTimeoutSeconds instead, which the grace period counts" -}}
{{- end -}}
{{- if hasKey .Values.config "SPRING_APPLICATION_JSON" -}}
{{- fail "config.SPRING_APPLICATION_JSON: put those keys under settings, which the chart renders as SPRING_APPLICATION_JSON" -}}
{{- end -}}
{{- if hasKey .Values.config "JAVA_OPTS" -}}
{{- fail "config.JAVA_OPTS: set javaOpts instead" -}}
{{- end -}}
{{- if .Values.softMaxHeapSize -}}
{{- $opts := .Values.javaOpts | default "" -}}
{{- if not (regexMatch "(^|\\s)-XX:\\+UseZGC(\\s|$)" $opts) -}}
{{- fail "softMaxHeapSize is ZGC's: add -XX:+UseZGC to javaOpts, or leave softMaxHeapSize empty" -}}
{{- end -}}
{{- if contains "-XX:SoftMaxHeapSize" $opts -}}
{{- fail "softMaxHeapSize and javaOpts both set -XX:SoftMaxHeapSize: set it in one of them" -}}
{{- end -}}
{{- end -}}
{{- /*
The same keys through settings, which SPRING_APPLICATION_JSON makes override every variable, or through env, which
overrides the ConfigMap (#6934): each key read as Spring's relaxed binding reads it, its letters and digits alone.
*/ -}}
{{- $owned := include "wow-service.ownedKeys" . | fromYaml -}}
{{- range $path := include "wow-service.settingPaths" (dict "prefix" "" "map" (.Values.settings | default dict)) | splitList "\n" | compact -}}
{{- with get $owned (regexReplaceAll "[^A-Za-z0-9]" $path "" | upper) -}}
{{- fail (printf "settings.%s is set by the chart itself%s" $path .) -}}
{{- end -}}
{{- end -}}
{{- $envOnly := dict "PODNAME" ", the pod's name, which WOW_NODE_ID is: remove it" "PODIP" ", the pod's address, which WOW_INTERNAL_HOST is: remove it" "SPRINGAPPLICATIONJSON" ": put those keys under settings, which the chart renders as SPRING_APPLICATION_JSON" "JAVAOPTS" ", from javaOpts and softMaxHeapSize: set javaOpts instead" -}}
{{- range .Values.env -}}
{{- $name := .name | default "" -}}
{{- $key := regexReplaceAll "[^A-Za-z0-9]" $name "" | upper -}}
{{- with get $owned $key | default (get $envOnly $key) -}}
{{- fail (printf "env %s is set by the chart itself%s" $name .) -}}
{{- end -}}
{{- end -}}
{{- /* A config key spelled otherwise than the names above (WOW_WAIT_MAX_TIMEOUT, server_port), read as Spring reads it. */ -}}
{{- range $name, $value := .Values.config -}}
{{- with get $owned (regexReplaceAll "[^A-Za-z0-9]" $name "" | upper) | default (get $envOnly (regexReplaceAll "[^A-Za-z0-9]" $name "" | upper)) -}}
{{- fail (printf "config.%s is set by the chart itself%s" $name .) -}}
{{- end -}}
{{- end -}}
{{- /*
The chart's labels are the chart's: a map of labels the values lay over them (the pods', the monitors') sets none of
them. The pods are selected by app.kubernetes.io/name, and the internal NetworkPolicies admit the service's own nodes,
its peers and its platform's pods by wow.ahoo.me/service and wow.ahoo.me/platform: a pod label of the same key would
leave the Deployment's selector without its pods, which the API server refuses, and the Services, the disruption budget
and the policies without theirs; any other would be a second key of the same name, which a strict YAML reader refuses.
*/ -}}
{{- $own := include "wow-service.labels" . | fromYaml -}}
{{- $_ := set $own "app.kubernetes.io/part-of" "" -}}
{{- $_ := set $own "wow.ahoo.me/platform" "" -}}
{{- $why := dict
  "app.kubernetes.io/name" ", from service.name, and selects the service's pods by it (the Deployment, the Services, the PodDisruptionBudget, the NetworkPolicies, the monitors, the topology spread): remove it"
  "wow.ahoo.me/service" ", from service.name, and the internal NetworkPolicies admit the service's own nodes and its peers' pods by it: remove it"
  "app.kubernetes.io/part-of" ", from partOf: set partOf instead"
  "wow.ahoo.me/platform" ", from partOf, and the platform's internal NetworkPolicies admit its pods by it: set partOf instead"
-}}
{{- range $values, $labels := dict "podLabels" .Values.podLabels "metrics.serviceMonitor.labels" .Values.metrics.serviceMonitor.labels "metrics.podMonitor.labels" .Values.metrics.podMonitor.labels -}}
{{- range $key, $value := $labels -}}
{{- if hasKey $own $key -}}
{{- fail (printf "%s.%s is a label the chart sets itself%s" $values $key (get $why $key | default ": remove it")) -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- /*
The chart's pod annotations are the chart's: podAnnotations sets neither checksum/config (which triggers a rolling
update when the shared settings change) nor wow.ahoo.me/manifest (which service.manifest.route sets). A duplicate
key would either shadow the chart's value or be refused by a strict YAML reader.
*/ -}}
{{- $ownAnnotations := dict
  "checksum/config" ", the digest of the shared settings that rolls the nodes when config changes: remove it"
  "wow.ahoo.me/manifest" ", from service.manifest.route: set service.manifest.route instead"
-}}
{{- range $key, $value := .Values.podAnnotations -}}
{{- if hasKey $ownAnnotations $key -}}
{{- fail (printf "podAnnotations.%s is an annotation the chart sets itself%s" $key (get $ownAnnotations $key)) -}}
{{- end -}}
{{- end -}}
{{- if .Values.networkPolicy.enabled -}}
{{- if not (kindIs "slice" .Values.networkPolicy.public.from) -}}
{{- fail "networkPolicy.public.from is null: name the gateway's pods, or write [] to admit every source to the public port" -}}
{{- end -}}
{{- $gwNs := trim (toString (.Values.networkPolicy.public.gatewayNamespace | default "")) -}}
{{- $sameNs := .Values.networkPolicy.public.sameNamespace | default false -}}
{{- if and $gwNs $sameNs -}}
{{- fail "networkPolicy.public.gatewayNamespace and networkPolicy.public.sameNamespace are both set: set gatewayNamespace when the gateway runs in another namespace, or sameNamespace: true when it runs in the release's own namespace" -}}
{{- end -}}
{{- if and (or $gwNs $sameNs) (not (include "wow-service.isDefaultPublicFrom" .)) -}}
{{- if $sameNs -}}
{{- fail "networkPolicy.public.sameNamespace cannot be combined with a custom networkPolicy.public.from: set sameNamespace: false or remove the custom from" -}}
{{- else -}}
{{- fail "networkPolicy.public.gatewayNamespace cannot be combined with a custom networkPolicy.public.from: remove gatewayNamespace or remove the custom from" -}}
{{- end -}}
{{- end -}}
{{- $publicFrom := include "wow-service.publicFrom" . | fromJsonArray -}}
{{- /*
An empty from admits every source to the public port, as a service without a gateway wants: the internal policy still
holds, which turning the NetworkPolicies off would take away. It contradicts onlyGateway, whoever makes the statement.
*/ -}}
{{- if and (not $publicFrom) .Values.networkPolicy.public.onlyGateway -}}
{{- fail "networkPolicy.public.from is empty, which admits every source to the public port, so the statement that only the gateway reaches it (networkPolicy.public.onlyGateway) would not hold: name the gateway's pods with gatewayNamespace, sameNamespace or from, or set onlyGateway: false" -}}
{{- end -}}
{{- if and (include "wow-service.metricsEnabled" .) (eq (include "wow-service.metricsPort" .) "metrics") (not .Values.networkPolicy.metrics.from) -}}
{{- fail "networkPolicy.metrics.from is empty, which would admit every pod to the metrics port: name Prometheus' pods, or disable the monitors" -}}
{{- end -}}
{{- /*
The default from names the gateway's namespace as "", for you to name: a policy that selects the namespace "" admits no
pod at all, so it is refused whether or not the chart makes the gateway-only statement.
*/ -}}
{{- range $index, $from := $publicFrom -}}
{{- $labels := (($from.namespaceSelector | default dict).matchLabels) | default dict -}}
{{- if and (hasKey $labels "kubernetes.io/metadata.name") (not (get $labels "kubernetes.io/metadata.name")) -}}
{{- fail (printf "networkPolicy.public.from[%d] names the gateway's namespace as \"\", which admits no pod: set networkPolicy.public.gatewayNamespace to the namespace your gateway runs in, set networkPolicy.public.sameNamespace: true for the release's own namespace, or configure networkPolicy.public.from" $index) -}}
{{- end -}}
{{- end -}}
{{- /*
The gateway-only statement (#6935) holds only while every entry of from names pods by their labels: one with an empty
or no podSelector admits every pod of its namespaces, a namespaceSelector alone those of every namespace it selects, and
an ipBlock whatever has an address in it; each of them can then claim any identity. It holds only while every entry
names its namespace too: pod labels are their namespace's owner's to set, so a rule by labels in any namespace, or in
the namespaces some other label selects, lets the owner of each such namespace pass as the gateway. An entry names its
namespace by kubernetes.io/metadata.name, the label Kubernetes sets to the namespace's name, in its namespaceSelector's
matchLabels or as an In expression; an entry without a namespaceSelector selects the pods of the release's own.
*/ -}}
{{- if include "wow-service.chartStatesOnlyGateway" . -}}
{{- /*
Nor does it hold where the chart's own objects let something else reach the public port (#8456). A NodePort or
LoadBalancer Service forwards to it what reaches a node's port or the load balancer: past the policy where the network
plugin does not enforce it, and, where it does, commonly as host traffic, which plugins tend to admit (suspected, not
tested). A monitor on the HTTP port needs its scraper admitted there, through from, as one more pod that can claim any
identity. An internal port of the HTTP port's number would let the internal policy admit the platform's pods and the
peers to it. A statement the operator writes in config is theirs: the chart checks none of it. An empty type is the
API server's ClusterIP, as the Service renders it.
*/ -}}
{{- $type := toString (.Values.publicService.type | default "ClusterIP") -}}
{{- if ne $type "ClusterIP" -}}
{{- fail (printf "publicService.type is %s: the Service forwards to the public port what reaches a node's port or the load balancer, around the gateway, past its policy where the network plugin does not enforce it and, where it does, possibly as traffic from a node, so the statement that only the gateway reaches the public port (networkPolicy.public.onlyGateway) would not hold; keep publicService.type ClusterIP and expose the gateway instead, or set onlyGateway: false and, where your network keeps everything but the gateway off that port, state it yourself in config (COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH)" $type) -}}
{{- end -}}
{{- if and (include "wow-service.metricsEnabled" .) (eq (include "wow-service.metricsPort" .) "http") -}}
{{- fail "metrics.port is the HTTP port and a monitor scrapes it: its scraper must be admitted to the public port, where it could claim any identity, so the statement that only the gateway reaches the public port (networkPolicy.public.onlyGateway) would not hold; serve the meters on a port of their own (metrics.port 9464, the agent's exporter), or set onlyGateway: false and, where you vouch for what the scraper sends, state it yourself in config (COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH)" -}}
{{- end -}}
{{- if eq (int .Values.ports.internal) (int .Values.ports.http) -}}
{{- fail "ports.internal is ports.http: the internal NetworkPolicy would admit the service's own nodes, its platform's pods and its peers to the public port's number, so the statement that only the gateway reaches the public port (networkPolicy.public.onlyGateway) would not hold; give the internal port a number of its own" -}}
{{- end -}}
{{- range $index, $from := $publicFrom -}}
{{- if not (include "wow-service.namesPods" $from) -}}
{{- fail (printf "networkPolicy.public.from[%d] names no pods by their labels, so it admits every pod it reaches: the statement that only the gateway reaches the public port (networkPolicy.public.onlyGateway) would not hold, and each such pod could claim any identity; name the gateway's pods with a podSelector, or set onlyGateway: false" $index) -}}
{{- end -}}
{{- if not (include "wow-service.namesNamespace" $from) -}}
{{- fail (printf "networkPolicy.public.from[%d] names no namespace, so the owner of any namespace it selects could label a pod as the gateway's: the statement that only the gateway reaches the public port (networkPolicy.public.onlyGateway) would not hold; name the gateway's namespace with namespaceSelector.matchLabels.kubernetes.io/metadata.name, leave the namespaceSelector out for the release's own namespace, or set onlyGateway: false" $index) -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- if and (or .Values.metrics.serviceMonitor.enabled .Values.metrics.podMonitor.enabled) (eq (int .Values.metrics.port) (int .Values.ports.internal)) -}}
{{- fail "metrics.port is the internal port: the metrics are scraped on the HTTP port or a port of their own, never the internal one" -}}
{{- end -}}
{{- end -}}
