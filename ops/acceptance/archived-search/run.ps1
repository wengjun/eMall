param(
    [Parameter(Mandatory = $true)][string]$ElasticsearchHome,
    [ValidateRange(1000, 10000000)][int]$DocumentCount = 1000000,
    [string]$MavenRepository,
    [switch]$Unpatched
)
$ErrorActionPreference = "Stop"
$revision = "540bdcc6e8f7ef6c9bc7db35858b7957dce090ef"
$root = (Resolve-Path (Join-Path $PSScriptRoot "../../..")).Path
$dist = (Resolve-Path -LiteralPath $ElasticsearchHome).Path
if (-not (Test-Path -LiteralPath "$dist/bin/elasticsearch.bat") -or
    -not (Test-Path -LiteralPath "$dist/plugins/analysis-ik/plugin-descriptor.properties")) {
    throw "Supply an isolated Elasticsearch 8.13.4 Windows distribution with analysis-ik installed."
}
$cluster = "archived-search-" + [guid]::NewGuid().ToString("N")
$work = (New-Item -ItemType Directory -Path (Join-Path $root "target/$cluster")).FullName
Write-Host "Search acceptance artifacts: $work"
$src = (New-Item -ItemType Directory -Path "$work/source").FullName
& git -C $root archive --format=zip "--output=$work/source.zip" $revision -- pom.xml ":(glob)**/pom.xml" common search checkstyle.xml eclipse-formatter.xml
if ($LASTEXITCODE -ne 0) { throw "Cannot export pinned search sources." }
& tar.exe -xf "$work/source.zip" -C $src
if ($LASTEXITCODE -ne 0) { throw "Cannot extract search sources." }
if (-not $Unpatched) {
    & git -C $root apply "--directory=target/$cluster/source" "$PSScriptRoot/search.patch"
    if ($LASTEXITCODE -ne 0) { throw "Cannot apply backport to pinned search sources." }
    Copy-Item -LiteralPath "$PSScriptRoot/ArchivedSearchWriterTest.java" -Destination "$src/search/src/test/java/com/emall/search/repository"
}
Copy-Item -LiteralPath "$PSScriptRoot/ArchivedSearchScaleIT.java" -Destination "$src/search/src/test/java/com/emall/search/repository"
Copy-Item -LiteralPath "$dist/config" -Destination "$work/config" -Recurse
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$listener.Start()
try { $port = $listener.LocalEndpoint.Port } finally { $listener.Stop() }
$yamlPath = $work.Replace("\", "/").Replace("'", "''")
$settings = @"
cluster.name: $cluster
node.name: drill
network.host: 127.0.0.1
http.port: $port
transport.port: 0
discovery.type: single-node
plugin.mandatory: analysis-ik
path.data: '$yamlPath/data'
path.logs: '$yamlPath/logs'
xpack.security.enabled: false
xpack.security.autoconfiguration.enabled: false
xpack.ml.enabled: false
ingest.geoip.downloader.enabled: false
"@
[IO.File]::WriteAllText("$work/config/elasticsearch.yml", $settings)
$savedConf = $env:ES_PATH_CONF
$savedOpts = $env:ES_JAVA_OPTS
$node = $null
try {
    try {
        $env:ES_PATH_CONF = "$work/config"
        $env:ES_JAVA_OPTS = "-Xms768m -Xmx768m"
        $node = Start-Process -FilePath $env:ComSpec -ArgumentList "/d /c bin\elasticsearch.bat" -WorkingDirectory $dist -WindowStyle Hidden -RedirectStandardOutput "$work/node.stdout" -RedirectStandardError "$work/node.stderr" -PassThru
    } finally {
        $env:ES_PATH_CONF = $savedConf
        $env:ES_JAVA_OPTS = $savedOpts
    }
    $uri = "http://127.0.0.1:$port"
    $deadline = [datetime]::UtcNow.AddMinutes(3)
    $ready = $false
    while (-not $node.HasExited -and [datetime]::UtcNow -lt $deadline) {
        try { $info = Invoke-RestMethod -Uri $uri -TimeoutSec 2 } catch { Start-Sleep -Milliseconds 500; continue }
        if ($info.cluster_name -ne $cluster -or $info.version.number -ne "8.13.4") {
            throw "Endpoint identity mismatch; refusing to run."
        }
        $ready = $true
        break
    }
    if (-not $ready) { throw "Node did not start. Inspect $work/node.stderr and $work/logs." }
    Push-Location $src
    try {
        $repoArgs = @()
        if ($MavenRepository) { $repoArgs += "-Dmaven.repo.local=$((Resolve-Path -LiteralPath $MavenRepository).Path)" }
        & mvn @repoArgs -B -ntp -Pall-modules -pl search -am "-Dspring.elasticsearch.uris=$uri" "-Demall.search.drill.cluster=$cluster" "-Demall.search.it.document-count=$DocumentCount" "-Dit.test=ArchivedSearchScaleIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify -l "$work/maven.log"
        if ($LASTEXITCODE -ne 0) { throw "Search acceptance failed. Inspect $work/maven.log." }
        $report = [xml](Get-Content -Raw -LiteralPath "$src/search/target/failsafe-reports/TEST-com.emall.search.repository.ArchivedSearchScaleIT.xml")
        if ($report.testsuite.tests -ne "1" -or $report.testsuite.skipped -ne "0" -or
            $report.testsuite.failures -ne "0" -or $report.testsuite.errors -ne "0") { throw "Drill did not pass." }
        Select-String -LiteralPath "$work/maven.log" -Pattern "SEARCH_DRILL "
    } finally { Pop-Location }
} finally {
    if ($node -and -not $node.HasExited) {
        & taskkill.exe /PID $node.Id /T /F
        if (-not $node.WaitForExit(15000)) { throw "Could not stop test node $($node.Id)." }
    }
}
