{{- define "emall.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "emall.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "emall.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{- define "emall.labels" -}}
app.kubernetes.io/name: {{ include "emall.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{/* Reserve one full draining generation in addition to the live pods and surge. */}}
{{- define "emall.replicaPlan" -}}
{{- $root := .root.Values -}}
{{- $svc := .service -}}
{{- $tier := index $root.capacityTiers (default $root.serviceDefaults.tier $svc.tier) -}}
{{- $hpa := mustMergeOverwrite (deepCopy $root.serviceDefaults.autoscaling) (default dict $tier.autoscaling) (default dict $svc.autoscaling) -}}
{{- $desired := int (default (default $root.serviceDefaults.replicas $tier.replicas) $svc.replicas) -}}
{{- $peak := $desired -}}
{{- $connections := 0 -}}
{{- $perPod := int64 0 -}}
{{- $podLimit := int64 0 -}}
{{- $resource := "shard connection" -}}
{{- if and $svc.sharding (eq $svc.database false) -}}{{ fail "sharded service requires a database" }}{{- end -}}
{{- if eq $svc.name "gateway" -}}
  {{- if ne $svc.database false -}}{{ fail "gateway must not own a database" }}{{- end -}}
  {{- $cfg := $root.gatewayConcurrency -}}
  {{- if gt (int $cfg.perRoute) (int $cfg.perPod) -}}{{ fail "gateway route limit exceeds pod limit" }}{{- end -}}
  {{- $podLimit = div $cfg.sharedBudget $cfg.perPod -}}
  {{- $resource = "gateway concurrency" -}}
{{- else if ne $svc.database false -}}
  {{- $cfg := $root.database.shardConnections -}}
  {{- $allowance := int (default $cfg.serviceBudget $svc.shardConnectionBudget) -}}
  {{- $perPod = int64 $cfg.unshardedPoolSize -}}
  {{- if $svc.sharding -}}
    {{- $shards := int $root.global.env.EMALL_DB_SHARD_COUNT -}}
    {{- if lt $shards 1 -}}{{ fail "EMALL_DB_SHARD_COUNT must be positive" }}{{- end -}}
    {{- $perPod = mul $shards (int $cfg.poolSize) -}}
  {{- end -}}
  {{- if gt $perPod (int64 $cfg.podBudget) -}}{{ fail (printf "%s: pod connection budget exceeded" $svc.name) }}{{- end -}}
  {{- $podLimit = div (mul $allowance (sub 100 $cfg.headroomPercent)) (mul 100 $perPod) -}}
{{- end -}}
{{- if or (ne $svc.database false) (eq $svc.name "gateway") -}}
  {{- $podLimit = div $podLimit 2 -}}
  {{- $surge := toString $root.progressiveDelivery.maxSurge -}}
  {{- $fixed := 0 -}}
  {{- $pct := 0 -}}
  {{- if regexMatch "^[0-9]+%$" $surge -}}
    {{- $pct = int (trimSuffix "%" $surge) -}}
  {{- else if regexMatch "^[0-9]+$" $surge -}}
    {{- $fixed = int $surge -}}
  {{- else -}}{{ fail "invalid progressiveDelivery.maxSurge" }}{{- end -}}
  {{- $limit := div (mul (sub $podLimit $fixed) 100) (add 100 $pct) -}}
  {{- if or (gt $desired $limit) (and $hpa.enabled (gt (int $hpa.minReplicas) $limit)) -}}
    {{- fail (printf "%s: %s budget cannot fit required replicas and surge plus draining pods" $svc.name $resource) -}}
  {{- end -}}
  {{- if $hpa.enabled -}}
    {{- $_ := set $hpa "maxReplicas" (min $hpa.maxReplicas $limit) -}}
    {{- if gt (int $hpa.minReplicas) (int $hpa.maxReplicas) -}}{{ fail "HPA minimum exceeds maximum" }}{{- end -}}
    {{- $peak = max $desired $hpa.maxReplicas -}}
  {{- end -}}
  {{- $peak = mul 2 (add $peak $fixed (div (add 99 (mul $peak $pct)) 100)) -}}
  {{- $connections = mul $peak $perPod -}}
{{- end -}}
{{- dict "autoscaling" $hpa "desired" $desired "peak" $peak "connections" $connections | toJson -}}
{{- end -}}
