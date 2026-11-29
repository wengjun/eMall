#!/usr/bin/env bash
set -euo pipefail
mode=isolated
if [[ $# == 5 && "$3" == --target ]]; then
    mode=target
elif [[ $# != 2 ]]; then
    echo "Usage: check-admission.sh VALIDATION_DIR KUBECONFIG [--target EXPECTED_CONTEXT EXPECTED_KUBE_SYSTEM_UID]" >&2
    exit 2
fi
work=$1
[[ -s "$2" ]]
sha256sum --check "$work/validated.sha256"
k=("${KUBECTL:-kubectl}" --kubeconfig "$2" --cache-dir "$work/client-cache")
context="$("${k[@]}" config current-context | tr -d '\r')"
server="$("${k[@]}" config view --minify -o 'jsonpath={.clusters[0].cluster.server}')"
if [[ "$mode" == isolated ]]; then
    [[ "$context" == kind-emall-manifest-validation || "$context" == envtest-emall-manifest-validation ]] || {
        echo "Refusing a non-test context" >&2; exit 1
    }
    [[ "${server%$'\r'}" =~ ^https://(localhost|127\.0\.0\.1):[0-9]+$ ]] || { echo "Not a loopback test API" >&2; exit 1; }
else
    [[ -n "$4" && "$context" == "$4" && "$server" == https://* ]] || { echo "Wrong target context or server" >&2; exit 1; }
    insecure="$("${k[@]}" config view --minify -o 'jsonpath={.clusters[0].cluster.insecure-skip-tls-verify}')"
    [[ "${insecure%$'\r'}" != true ]] || { echo "Target TLS verification is required" >&2; exit 1; }
fi
uid="$("${k[@]}" get namespace kube-system -o 'jsonpath={.metadata.uid}')"
uid="${uid%$'\r'}"
[[ "$uid" =~ ^[0-9a-f-]{36}$ ]]
if [[ "$mode" == target && "$uid" != "$5" ]]; then echo "Wrong target cluster UID" >&2; exit 1; fi
audit="$(mktemp -d "$work/admission-$mode.XXXXXX")"
"${k[@]}" version -o json > "$audit/kubernetes-version.json"
manager="${EMALL_FIELD_MANAGER:-kubectl}"
printf 'mode=%s\ncontext=%s\ncluster_uid=%s\nfield_manager=%s\n' "$mode" "$context" "$uid" "$manager" > "$audit/cluster.txt"
printf 'release_sha256=%s\n' "$(sha256sum < "$work/validated.sha256" | cut -c1-64)" >> "$audit/cluster.txt"

# Only install definitions in a disposable cluster; never apply the release or read real secrets.
while read -r digest gvk url || [[ -n "$digest" ]]; do
    crd="$work/crds/$gvk.yaml"
    if [[ "$mode" == isolated ]]; then "${k[@]}" apply --server-side --validate=strict -f "$crd"; fi
    "${k[@]}" wait --for=condition=Established --timeout=120s -f "$crd"
    "${k[@]}" get -f "$crd" -o 'jsonpath={.metadata.name}{"\t"}{.metadata.uid}{"\t"}{.metadata.resourceVersion}{"\n"}' \
        >> "$audit/crds.tsv"
done < "$(dirname "$0")/crds.lock"
while read -r namespace; do
    if [[ "$mode" == isolated ]]; then "${k[@]}" create namespace "$namespace"; else "${k[@]}" get namespace "$namespace"; fi
done < <(cut -f1 "$work/manifest-index.tsv" | sort -u)

while IFS=$'\t' read -r namespace manifest expected; do
    names="$("${k[@]}" apply --server-side --dry-run=server --validate=strict --field-manager "$manager" \
        -n "$namespace" -f "$manifest" -o name)"
    actual="$(printf '%s\n' "$names" | grep -c '[[:alnum:]]')"
    [[ "$actual" == "$expected" ]] || { echo "$manifest: expected $expected objects, got $actual" >&2; exit 1; }
    printf '%s: %s accepted by %s\n' "$manifest" "$actual" "$context"
    printf '%s\t%s\t%s\n' "$namespace" "$manifest" "$actual" >> "$audit/admitted.tsv"
done < "$work/manifest-index.tsv"

if [[ "$mode" == isolated ]]; then
    # TCP with a hostname is structurally valid JSON but violates the Gateway CRD's CEL listener rule.
    probe='{"apiVersion":"gateway.networking.k8s.io/v1","kind":"Gateway","metadata":{"name":"cel-probe"},"spec":{"gatewayClassName":"test","listeners":[{"name":"tcp","port":80,"protocol":"TCP","hostname":"example.org"}]}}'
    path='/apis/gateway.networking.k8s.io/v1/namespaces/emall/gateways?dryRun=All&fieldValidation=Strict'
    if reason="$(printf '%s' "$probe" | MSYS2_ARG_CONV_EXCL=/apis/ "${k[@]}" create --raw "$path" -f - 2>&1)"; then
        echo "API accepted an invalid Gateway" >&2; exit 1
    fi
    [[ "$reason" == *"hostname must not be specified"* ]] || { printf '%s\n' "$reason" >&2; exit 1; }
    remaining="$("${k[@]}" get rollouts.argoproj.io,externalsecrets.external-secrets.io,gateways.gateway.networking.k8s.io -A -o name)"
    [[ -z "$remaining" ]] || { echo "Dry-run persisted a release object" >&2; exit 1; }
    echo "CEL rejected the negative control; no rollout, external secret or gateway was persisted."
fi
sha256sum --check "$work/validated.sha256" >/dev/null
date -u +%FT%TZ > "$audit/PASS"
printf 'Admission evidence: %s\n' "$audit"
