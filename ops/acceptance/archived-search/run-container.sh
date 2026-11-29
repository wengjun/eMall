#!/usr/bin/env bash
set -euo pipefail

root=$(git rev-parse --show-toplevel)
cd "$root"
tools=ops/acceptance/archived-search
revision=540bdcc6e8f7ef6c9bc7db35858b7957dce090ef
image=docker.elastic.co/elasticsearch/elasticsearch:8.13.4
cluster=archived-search-$(tr -d '-' </proc/sys/kernel/random/uuid)
work="target/$cluster"
mkdir -p "$work/source"
printf 'Search acceptance artifacts: %s\n' "$root/$work"
container=
finish() {
    if [[ "$container" =~ ^[[:xdigit:]]{64}$ ]]; then
        docker logs "$container" >"$work/node.log" 2>&1 || true
        docker rm --force --volumes "$container" >/dev/null
    fi
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Never publish a plaintext test endpoint on a remote daemon.
endpoint=${DOCKER_HOST:-$(docker context inspect --format '{{.Endpoints.docker.Host}}')}
[[ "$endpoint" == unix:///* ]] || { echo "A local Docker Unix socket is required" >&2; exit 1; }
export DOCKER_HOST="$endpoint"
unset DOCKER_CONTEXT
docker info >/dev/null
git archive "$revision" -- pom.xml ':(glob)**/pom.xml' common search checkstyle.xml eclipse-formatter.xml |
    tar -x -C "$work/source"
git apply --directory="$work/source" "$tools/search.patch"
cp "$tools/ArchivedSearchWriterTest.java" "$tools/ArchivedSearchScaleIT.java" \
    "$work/source/search/src/test/java/com/emall/search/repository/"
curl --proto '=https' --proto-redir '=https' --fail --location --silent --show-error --retry 2 \
    --connect-timeout 10 --max-time 120 -o "$work/analysis-ik.zip" https://get.infini.cloud/elasticsearch/analysis-ik/8.13.4
printf '%s  %s\n' 9fa37bad9da16a7d5b256bb5d3542eec5300b041c539c461fa9c24c4c41abd09 "$work/analysis-ik.zip" |
    sha256sum --check
chmod 644 "$work/analysis-ik.zip"

container=$(docker create --name "$cluster" --publish 127.0.0.1::9200 \
    --env "DRILL_CLUSTER=$cluster" --env 'ES_JAVA_OPTS=-Xms768m -Xmx768m' \
    --mount "type=bind,src=$root/$work/analysis-ik.zip,dst=/tmp/drill-analysis-ik.zip,readonly" \
    --entrypoint /bin/bash "$image" -ec '
        bin/elasticsearch-plugin install --batch file:///tmp/drill-analysis-ik.zip
        exec bin/elasticsearch -Ecluster.name="$DRILL_CLUSTER" -Enode.name=drill -Ediscovery.type=single-node \
            -Ehttp.host=0.0.0.0 -Etransport.host=127.0.0.1 -Eplugin.mandatory=analysis-ik \
            -Expack.security.enabled=false -Expack.security.autoconfiguration.enabled=false \
            -Expack.ml.enabled=false -Eingest.geoip.downloader.enabled=false')
docker start "$container" >/dev/null
address=$(docker port "$container" 9200/tcp)
[[ "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]
uri="http://$address"
for ((i=0; i<180; i++)); do
    if curl --silent --fail --max-time 2 "$uri" -o "$work/node.json"; then break; fi
    [[ "$(docker inspect --format '{{.State.Running}}' "$container")" == true ]] || break
    sleep 1
done
python3 - "$work/node.json" "$cluster" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as source:
    node = json.load(source)
if node["cluster_name"] != sys.argv[2] or node["version"]["number"] != "8.13.4":
    sys.exit("Unexpected test endpoint")
PY
docker inspect --format '{{.Image}}' "$container" >"$work/image-id"
(
    cd "$work/source"
    mvn -B -ntp -Pall-modules -pl search -am "-Dspring.elasticsearch.uris=$uri" \
        "-Demall.search.drill.cluster=$cluster" -Demall.search.it.document-count=1000000 \
        -Dit.test=ArchivedSearchScaleIT -Dfailsafe.failIfNoSpecifiedTests=false verify -l "$root/$work/maven.log"
)
report="$work/source/search/target/failsafe-reports/TEST-com.emall.search.repository.ArchivedSearchScaleIT.xml"
python3 - "$report" <<'PY'
import sys, xml.etree.ElementTree as ET
suite = ET.parse(sys.argv[1]).getroot()
if [suite.get(k) for k in ("tests", "failures", "errors", "skipped")] != ["1", "0", "0", "0"]:
    sys.exit("Missing successful search integration test")
PY
grep 'SEARCH_DRILL documents=1000002 recall=257/257 pageSamples=140 ' "$work/maven.log"
