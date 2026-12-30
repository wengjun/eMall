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
"${EMALL_HELM_EXECUTABLE:-helm}" template emall ops/helm/emall --namespace "$namespace" \
    --set migration.overrides.payment.retryGeneration=1 > "$work/retry.yaml"
"${PYTHON:-python}" -X utf8 - "$manifest" "$work" <<'PY'
import copy, json, pathlib, sys, yaml
def release(path):
    return {(d["kind"], d["metadata"]["name"]): d for d in yaml.safe_load_all(
        path.read_text(encoding="utf-8")) if d}
out = pathlib.Path(sys.argv[2])
docs = release(pathlib.Path(sys.argv[1]))
retry = release(out / "retry.yaml")
def write(name, doc):
    (out / name).write_text(json.dumps(doc), encoding="utf-8")
def gate_job(objects, service):
    gate, = objects["Rollout", service]["spec"]["template"]["spec"]["initContainers"]
    jobarg, = (arg for arg in gate["args"] if arg.startswith("job/"))
    name = objects["Job", jobarg[4:]]["metadata"]["name"]
    if objects["Role", service + "-migration-gate"]["rules"][0]["resourceNames"] != [name]:
        raise ValueError("migration gate and role disagree")
    return name
for service in ("order", "payment"):
    for kind in ("ServiceAccount", "Role", "RoleBinding"):
        name = service if kind == "ServiceAccount" else service + "-migration-gate"
        write(service + "-" + kind + ".json", docs[kind, name])
spec = docs["Rollout", "order"]["spec"]["template"]["spec"]
gate, = spec["initContainers"]
order = gate_job(docs, "order")
failed = gate_job(docs, "payment")
replacement = gate_job(retry, "payment")
if gate_job(retry, "order") != order or failed == replacement:
    raise ValueError("retry must replace only the payment gate")
write("retry-Role.json", retry["Role", "payment-migration-gate"])
finish = {"name": "finish", "image": gate["image"], "command": gate["command"],
          "args": ["version", "--client"], "securityContext": gate["securityContext"]}
for key, job in (("order", order), ("payment", failed), ("retry", replacement)):
    (out / (key + "-name")).write_text(job, encoding="ascii")
    container = copy.deepcopy(finish)
    if key == "payment":
        container["args"] = ["version", "--invalid-test-flag"]
    write(key + "-job.json", {"apiVersion": "batch/v1", "kind": "Job", "metadata": {"name": job},
          "spec": {"suspend": True, "backoffLimit": 0, "template": {"spec": {"restartPolicy": "Never",
                   "automountServiceAccountToken": False, "securityContext": spec["securityContext"],
                   "containers": [container]}}}})
pod = {key: spec[key] for key in ("serviceAccountName", "automountServiceAccountToken", "securityContext",
                                  "enableServiceLinks", "initContainers", "volumes")}
pod.update(restartPolicy="Never", containers=[finish])
write("probe.json", {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "migration-gate-probe"}, "spec": pod})
PY
job="$(cat "$work/order-name")"
failed="$(cat "$work/payment-name")"
replacement="$(cat "$work/retry-name")"
for service in order payment; do
    for file in ServiceAccount Role RoleBinding job; do "${k[@]}" create -f "$work/$service-$file.json"; done
done
as=("${k[@]}" --as=system:serviceaccount:emall:order --as-group=system:authenticated)
payment=("${k[@]}" --as=system:serviceaccount:emall:payment --as-group=system:authenticated)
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

run_job() {
    local name=$1 outcome=$2 stamp status
    "${k[@]}" patch "job/$name" --type=merge -p '{"spec":{"suspend":false}}'
    if [[ "$context" == envtest-emall-manifest-validation ]]; then
        # Only the loopback API without a controller needs synthetic status updates.
        stamp="$("${k[@]}" get "job/$name" -o 'jsonpath={.metadata.creationTimestamp}' | tr -d '\r')"
        if [[ "$outcome" == complete ]]; then
            status="$(printf '{"status":{"startTime":"%s","completionTime":"%s","succeeded":1,"conditions":[{"type":"SuccessCriteriaMet","status":"True"},{"type":"Complete","status":"True"}]}}' "$stamp" "$stamp")"
        else
            status="$(printf '{"status":{"startTime":"%s","failed":1,"conditions":[{"type":"FailureTarget","status":"True"},{"type":"Failed","status":"True"}]}}' "$stamp")"
        fi
        "${k[@]}" patch "job/$name" --subresource=status --type=merge -p "$status"
    fi
    "${k[@]}" wait "--for=condition=$outcome" "job/$name" --timeout=150s
}
run_job "$failed" failed
expect_error "timed out" "${payment[@]}" wait --for=condition=complete "job/$failed" --timeout=2s
expect_error Forbidden "${payment[@]}" get "job/$job"
if [[ "$context" == kind-emall-manifest-validation ]]; then
    "${k[@]}" create -f "$work/probe.json"
    "${k[@]}" wait '--for=jsonpath={.status.initContainerStatuses[0].state.running.startedAt}' pod/migration-gate-probe --timeout=150s
fi
run_job "$job" complete
if [[ "$context" == kind-emall-manifest-validation ]]; then
    "${k[@]}" wait '--for=jsonpath={.status.phase}=Succeeded' pod/migration-gate-probe --timeout=150s
fi
"${as[@]}" wait --for=condition=complete "job/$job" --timeout=10s
"${k[@]}" create -f "$work/retry-job.json"
expect_error Forbidden "${payment[@]}" get "job/$replacement"
"${k[@]}" apply -f "$work/retry-Role.json"
expect_error Forbidden "${payment[@]}" get "job/$failed"
expect_error "timed out" "${payment[@]}" wait --for=condition=complete "job/$replacement" --timeout=2s
run_job "$replacement" complete
"${payment[@]}" wait --for=condition=complete "job/$replacement" --timeout=10s
expect_error Forbidden "${as[@]}" get "job/$replacement"
printf 'failed payment job isolated; scoped retry succeeded\n'
sha256sum --check "$1/validated.sha256" >/dev/null
printf 'context=%s\ncluster_uid=%s\nrelease_sha256=%s\njob=%s\n' "$context" "$uid" "$fingerprint" "$job" > "$work/receipt"
printf 'failed_job=%s\nretry_job=%s\n' "$failed" "$replacement" >> "$work/receipt"
if [[ "$context" == kind-emall-manifest-validation ]]; then
    "${k[@]}" get pod migration-gate-probe -o 'jsonpath={.metadata.uid}{"\t"}{.status.initContainerStatuses[0].imageID}{"\t"}{.status.initContainerStatuses[0].state.terminated.exitCode}{"\n"}' >> "$work/receipt"
fi
date -u +%FT%TZ > "$work/PASS"
printf '%s: scoped migration gate passed for %s\n' "$context" "$job"
