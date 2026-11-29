#!/usr/bin/env bash
set -euo pipefail
[[ $# -ge 3 && $(( $# % 2 )) == 1 ]] || {
    echo "Usage: check-manifests.sh NEW_OUTPUT_DIR NAMESPACE MANIFEST [NAMESPACE MANIFEST ...]" >&2
    exit 2
}
lock="$(dirname "$0")/crds.lock"
output=$1
mkdir -- "$1"
work="$(cd "$1" && pwd)"
shift
mkdir -- "$work/crds" "$work/schemas" "$work/export" "$work/cache"
python="${PYTHON:-python3}"
kubeconform="${KUBECONFORM:-kubeconform}"

fetch() {
    curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error \
        --retry 2 --connect-timeout 10 --max-time 90 --output "$3" "$2"
    printf '%s  %s\n' "$1" "$3" | sha256sum --check
}

fetch d145babfbb765004030764e1b4e518bfb7a4bd7f111691a08fa57983b81881f3 \
    https://raw.githubusercontent.com/yannh/kubeconform/v0.7.0/scripts/openapi2jsonschema.py "$work/convert.py"
while read -r digest gvk url || [[ -n "$digest" ]]; do
    url="${url%$'\r'}"
    [[ "$digest" =~ ^[0-9a-f]{64}$ && "$gvk" =~ ^[a-z0-9][a-z0-9.-]*$ && ! -e "$work/crds/$gvk.yaml" ]]
    fetch "$digest" "$url" "$work/crds/$gvk.yaml"
    "$python" -X utf8 -c 'import sys,yaml
doc = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
s = doc["spec"]
keys = {"{}-{}-{}".format(s["names"]["kind"], s["group"], v["name"]).lower() for v in s["versions"] if v["served"]}
sys.exit(0 if doc["kind"] == "CustomResourceDefinition" and sys.argv[2] in keys else "Unserved or mismatched GVK")' \
        "$work/crds/$gvk.yaml" "$gvk"
    # Export in isolation: upstream also emits unserved versions; publish only the locked GVK.
    mkdir -- "$work/export/$gvk"
    (cd "$work/export/$gvk" && FILENAME_FORMAT='{kind}-{fullgroup}-{version}' \
        "$python" -X utf8 "$work/convert.py" "$work/crds/$gvk.yaml")
    cp -- "$work/export/$gvk/$gvk.json" "$work/schemas/"
done < "$lock"

native='https://raw.githubusercontent.com/yannh/kubernetes-json-schema/e62c03bd5a52fd34ff6ac28d083e2a300e0ae7c1'
sha256sum -- "$lock" "$output"/crds/*.yaml > "$work/validated.sha256"
while (($#)); do
    namespace=$1
    manifest=$2
    shift 2
    [[ "$namespace" =~ ^[a-z0-9][a-z0-9-]*$ && "$manifest" != *$'\t'* && "$manifest" != *$'\n'* ]]
    [[ -f "$manifest" && -s "$manifest" ]]
    sha256sum -- "$manifest" >> "$work/validated.sha256"
    report="$("$kubeconform" -strict -summary -output json -kubernetes-version 1.32.2 -cache "$work/cache" \
        -schema-location "$work/schemas/{{.ResourceKind}}-{{.Group}}-{{.ResourceAPIVersion}}.json" \
        -schema-location "$native/{{.NormalizedKubernetesVersion}}-standalone{{.StrictSuffix}}/{{.ResourceKind}}{{.KindSuffix}}.json" \
        "$manifest")" || { printf '%s\n' "$report" >&2; exit 1; }
    count="$(printf '%s\n' "$report" | "$python" -c 'import json,sys
s = json.load(sys.stdin)["summary"]
print(s["valid"])
sys.exit(0 if s["valid"] > 0 and s["invalid"] == s["errors"] == s["skipped"] == 0 else 1)')"
    count="${count%$'\r'}"
    printf '%s\t%s\t%s\n' "$namespace" "$manifest" "$count" >> "$work/manifest-index.tsv"
    printf '%s: %s valid, no skips\n' "$manifest" "$count"
done
sha256sum -- "$output/manifest-index.tsv" >> "$work/validated.sha256"
sha256sum --check "$work/validated.sha256"
