#!/usr/bin/env bash
set -euo pipefail
[[ $# == 2 && -s "$2" ]]
sha256sum --check "$1/validated.sha256" >/dev/null
IFS=$'\t' read -r namespace manifest count < "$1/manifest-index.tsv"
[[ "$namespace" == emall && "$count" =~ ^[1-9][0-9]*$ ]]
k=("${KUBECTL:-kubectl}" --kubeconfig "$2")
context="$("${k[@]}" config current-context | tr -d '\r')"
server="$("${k[@]}" config view --minify -o 'jsonpath={.clusters[0].cluster.server}' | tr -d '\r')"
[[ "$context" == kind-emall-manifest-validation || "$context" == envtest-emall-manifest-validation ]] || {
    echo "Refusing a non-test context" >&2; exit 1
}
[[ "$server" =~ ^https://(localhost|127\.0\.0\.1):[0-9]+$ ]] || { echo "Not a loopback test API" >&2; exit 1; }
work="$(mktemp -d "$1/migration-gate.XXXXXX")"
k+=(--cache-dir "$work/cache" -n "$namespace")
uid="$("${k[@]}" get namespace kube-system -o 'jsonpath={.metadata.uid}' | tr -d '\r')"
[[ "$uid" =~ ^[a-f0-9-]{36}$ ]]
fingerprint="$(sha256sum < "$1/validated.sha256" | cut -c1-64)"
matched=false
for pass in "$1"/admission-isolated.*/PASS; do
    [[ -s "$pass" ]] || continue
    receipt="${pass%/*}/cluster.txt"
    if grep -Fxq "mode=isolated" "$receipt" && grep -Fxq "context=$context" "$receipt" &&
        grep -Fxq "cluster_uid=$uid" "$receipt" && grep -Fxq "release_sha256=$fingerprint" "$receipt"; then matched=true; break; fi
done
[[ "$matched" == true ]] || { echo "Missing isolated admission receipt for this cluster and release" >&2; exit 1; }

# Keep the real gate, mount, identity and RBAC; never use the production migration command or credentials.
"${PYTHON:-python}" -X utf8 - "$manifest" "$work" <<'PY'
import json, pathlib, sys, yaml
docs = {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(
    pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")) if d}
out = pathlib.Path(sys.argv[2])
def write(name, doc):
    (out / name).write_text(json.dumps(doc), encoding="utf-8")
for kind, name in (("ServiceAccount", "order"), ("Role", "order-migration-gate"), ("RoleBinding", "order-migration-gate")):
    write(kind + ".json", docs[kind, name])
spec = docs["Rollout", "order"]["spec"]["template"]["spec"]
gate, = spec["initContainers"]
jobarg, = (arg for arg in gate["args"] if arg.startswith("job/"))
job = docs["Job", jobarg[4:]]["metadata"]["name"]
(out / "job-name").write_text(job, encoding="ascii")
finish = {"name": "finish", "image": gate["image"], "command": gate["command"],
          "args": ["version", "--client"], "securityContext": gate["securityContext"]}
write("job.json", {"apiVersion": "batch/v1", "kind": "Job", "metadata": {"name": job},
      "spec": {"suspend": True, "backoffLimit": 0, "template": {"spec": {"restartPolicy": "Never",
               "automountServiceAccountToken": False, "securityContext": spec["securityContext"], "containers": [finish]}}}})
pod = {key: spec[key] for key in ("serviceAccountName", "automountServiceAccountToken", "securityContext",
                                  "enableServiceLinks", "initContainers", "volumes")}
pod.update(restartPolicy="Never", containers=[finish])
write("probe.json", {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "migration-gate-probe"}, "spec": pod})
PY
job="$(cat "$work/job-name")"
for file in ServiceAccount Role RoleBinding job; do "${k[@]}" create -f "$work/$file.json"; done
as=("${k[@]}" --as=system:serviceaccount:emall:order --as-group=system:authenticated)
expect_error() {
    local message=$1 result
    shift
    if result="$("$@" 2>&1)"; then echo "Expected rejection: $message" >&2; return 1; fi
    [[ "$result" == *"$message"* ]] || { printf '%s\n' "$result" >&2; return 1; }
}
expect_error Forbidden "${as[@]}" get jobs
expect_error Forbidden "${as[@]}" get job another-migration
expect_error Forbidden "${as[@]}" get secrets
[[ "$("${as[@]}" get jobs --field-selector "metadata.name=$job" -o name | tr -d '\r')" == "job.batch/$job" ]]
expect_error "timed out" "${as[@]}" wait --for=condition=complete "job/$job" --timeout=2s

if [[ "$context" == kind-emall-manifest-validation ]]; then
    "${k[@]}" create -f "$work/probe.json"
    "${k[@]}" wait '--for=jsonpath={.status.initContainerStatuses[0].state.running.startedAt}' pod/migration-gate-probe --timeout=150s
    "${k[@]}" patch "job/$job" --type=merge -p '{"spec":{"suspend":false}}'
    "${k[@]}" wait '--for=jsonpath={.status.phase}=Succeeded' pod/migration-gate-probe --timeout=150s
else
    # Envtest has no kubelet or Job controller. Supply only the controller's status transition.
    "${k[@]}" patch "job/$job" --type=merge -p '{"spec":{"suspend":false}}'
    stamp="$("${k[@]}" get "job/$job" -o 'jsonpath={.metadata.creationTimestamp}' | tr -d '\r')"
    status="$(printf '{"status":{"startTime":"%s","completionTime":"%s","succeeded":1,"conditions":[{"type":"SuccessCriteriaMet","status":"True"},{"type":"Complete","status":"True"}]}}' "$stamp" "$stamp")"
    "${k[@]}" patch "job/$job" --subresource=status --type=merge -p "$status"
fi
"${as[@]}" wait --for=condition=complete "job/$job" --timeout=10s
sha256sum --check "$1/validated.sha256" >/dev/null
printf 'context=%s\ncluster_uid=%s\nrelease_sha256=%s\njob=%s\n' "$context" "$uid" "$fingerprint" "$job" > "$work/receipt"
if [[ "$context" == kind-emall-manifest-validation ]]; then
    "${k[@]}" get pod migration-gate-probe -o 'jsonpath={.metadata.uid}{"\t"}{.status.initContainerStatuses[0].imageID}{"\t"}{.status.initContainerStatuses[0].state.terminated.exitCode}{"\n"}' >> "$work/receipt"
fi
date -u +%FT%TZ > "$work/PASS"
printf '%s: scoped migration gate passed for %s\n' "$context" "$job"
