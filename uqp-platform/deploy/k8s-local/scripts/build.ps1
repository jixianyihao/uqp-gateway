<#
.SYNOPSIS
  构建 UQP 的 jar 和镜像。镜像打不可变标签（构建时刻，如 20261201-193000），供 deploy.ps1 部署。

.DESCRIPTION
  - Maven 在 uqp-maven-builder:25 容器里构建：源码用 tar 拷进容器自己的文件系统（跳过 target、.generated），
    依赖缓存放在 Docker 卷 uqp-m2-cache，只把最终 jar 拷出到 uqp-platform/target/image-context。
  - 网关（trino-gateway 仓库的 gateway-ha + uqp-gateway-plugin）不构建上游自带的网页界面（设计上已停用）；
    网关镜像带 Prometheus JMX 代理（9404 端口，配置见 docker/gateway-jmx-exporter.yaml）。
  - 默认跑单元测试；网关只跑平台自己的测试（uqp-gateway-plugin 和扩展点契约测试）。
  - bd-cli 把平台内部 CA（.generated/ca.crt，公开的证书）打进 jar 作为内置信任；缺少时先生成。
  - 成功后把每个镜像的标签写进 deploy/k8s-local/.generated/image-tags.json。

.EXAMPLE
  .\build.ps1
  .\build.ps1 -Only gateway,adapter -SkipTests
#>
param(
    [ValidateSet('gateway', 'adapter', 'console', 'meter', 'client', 'parser')]
    [string[]]$Only = @('gateway', 'adapter', 'console', 'meter', 'client', 'parser'),
    [switch]$SkipTests,
    [string]$Tag = (Get-Date -Format 'yyyyMMdd-HHmmss'),
    [string]$Builder = 'uqp-maven-builder:25',
    [string]$M2Volume = 'uqp-m2-cache'
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$K8s = Split-Path -Parent $PSScriptRoot
$Platform = (Resolve-Path (Join-Path $K8s '..\..')).Path
$GatewayRepo = (Resolve-Path (Join-Path $Platform '..\trino-gateway')).Path
$DockerDir = Join-Path $K8s 'docker'
$ImageContext = Join-Path $Platform 'target\image-context'
$TagFile = Join-Path $K8s '.generated\image-tags.json'
$CaFile = Join-Path $K8s '.generated\ca.crt'
$SourceCopy = 'set -e; mkdir -p /b; tar -C /src --exclude=target --exclude=.generated --exclude=node_modules --exclude=__pycache__ -cf - . | tar -C /b -xf -; cd /b'

# component -> image name, Dockerfile and the uqp-platform Maven module it packages
$Components = [ordered]@{
    gateway = @{ Image = 'uqp-gateway';     Dockerfile = 'Dockerfile.gateway'; Module = $null }
    adapter = @{ Image = 'uqp-adapter';     Dockerfile = 'Dockerfile.adapter'; Module = 'uqp-adapter' }
    console = @{ Image = 'uqp-console';     Dockerfile = 'Dockerfile.console'; Module = 'uqp-console' }
    meter   = @{ Image = 'uqp-usage-meter'; Dockerfile = 'Dockerfile.meter';   Module = 'uqp-usage-meter' }
    client  = @{ Image = 'uqp-client';      Dockerfile = 'Dockerfile.client';  Module = 'bd-cli' }
    parser  = @{ Image = 'uqp-sql-parser';  Dockerfile = $null;                Module = $null }
}

function Invoke-Native {
    param([string]$Exe, [string[]]$Arguments)
    # Warnings on stderr are not failures (Windows PowerShell would stop on them when output is redirected);
    # the exit code decides.
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Exe @Arguments } finally { $ErrorActionPreference = $saved }
    if ($LASTEXITCODE -ne 0) { throw "$Exe 执行失败（退出码 $LASTEXITCODE）" }
}

function Write-Step([string]$Text) { Write-Host "==> $Text" -ForegroundColor Cyan }

Write-Step "镜像标签：$Tag；构建：$($Only -join ', ')"
Write-Step "准备构建镜像 $Builder"
Invoke-Native docker @('build', '-q', '-t', $Builder, '-f', (Join-Path $DockerDir 'Dockerfile.builder'), $DockerDir)

if (Test-Path $ImageContext) { Remove-Item -Recurse -Force $ImageContext }
New-Item -ItemType Directory -Force $ImageContext | Out-Null

$modules = @($Only | ForEach-Object { $Components[$_].Module } | Where-Object { $_ })
if ($modules.Count -gt 0) {
    Write-Step "Maven 构建 uqp-platform：$($modules -join ', ')"
    $tests = if ($SkipTests) { '-DskipTests' } else { '' }
    $mounts = @('-v', "${M2Volume}:/root/.m2", '-v', "${Platform}:/src:ro", '-v', "${ImageContext}:/out")
    $caProperty = ''
    if ($modules -contains 'bd-cli') {
        # bd-cli's built-in trust (LLD 10): the platform CA certificate, created here if it is still missing.
        if (-not (Test-Path $CaFile)) { Invoke-Native python @((Join-Path $PSScriptRoot 'init-certs-and-secrets.py')) }
        $mounts += @('-v', "${CaFile}:/ca/ca.crt:ro")
        $caProperty = '-Dbdcli.ca.file=/ca/ca.crt'
    }
    $copy = ($modules | ForEach-Object { "mkdir -p /out/$_/target && cp $_/target/$_-1.0.0-SNAPSHOT.jar /out/$_/target/" }) -join ' && '
    $script = "$SourceCopy; mvn -B -T 1 -pl $($modules -join ',') -am package $tests $caProperty; $copy"
    Invoke-Native docker (@('run', '--rm') + $mounts + @($Builder, 'sh', '-c', $script))
}

if ($Only -contains 'gateway') {
    Write-Step 'Maven 构建网关（gateway-ha + uqp-gateway-plugin）'
    # Only the platform's own tests: the plugin's and the fork's extension-point contract tests (upstream's
    # need Docker for Testcontainers).
    $tests = if ($SkipTests) { '-DskipTests' } else { "-Dtest='io/trino/gateway/uqp/**,io/trino/gateway/proxyserver/extension/**' -Dsurefire.failIfNoSpecifiedTests=false" }
    $copy = 'mkdir -p /out/gateway-ha/target /out/uqp-gateway-plugin/target' +
            ' && cp gateway-ha/target/gateway-ha-23-SNAPSHOT-jar-with-dependencies.jar /out/gateway-ha/target/' +
            ' && cp -r uqp-gateway-plugin/target/uqp-gateway-plugin-23-SNAPSHOT.jar uqp-gateway-plugin/target/plugin-libs /out/uqp-gateway-plugin/target/'
    # skip.installnodepnpm / skip.pnpm: the upstream web UI is switched off (HLD 3.3), so Node.js is not needed.
    # air.check.skip-all: Airbase's style and convention checks are upstream CI gates; they misfire on a
    # Windows (CRLF) checkout and uqp-gateway-plugin does not follow them (pom order, JUnit extensions).
    # The dependency plugin stays on (warnings only): the plugin's plugin-libs copy runs through it.
    $airbase = '-Dair.check.skip-all=true -Dair.check.skip-dependency=false -Dair.check.fail-dependency=false'
    # The source export has no .git directory after the move to the monorepo.
    $script = "$SourceCopy; mvn -B -T 1 -pl uqp-gateway-plugin -am package -Dmaven.gitcommitid.skip=true -Dskip.installnodepnpm -Dskip.pnpm $airbase $tests; $copy"
    Invoke-Native docker @('run', '--rm', '-v', "${M2Volume}:/root/.m2", '-v', "${GatewayRepo}:/src:ro", '-v', "${ImageContext}:/out", $Builder, 'sh', '-c', $script)
    Copy-Item (Join-Path $DockerDir 'gateway-jmx-exporter.yaml') $ImageContext
}

foreach ($name in $Only) {
    $c = $Components[$name]
    $ref = "$($c.Image):$Tag"
    Write-Step "构建镜像 $ref"
    if ($c.Dockerfile) {
        Invoke-Native docker @('build', '-q', '-t', $ref, '-f', (Join-Path $DockerDir $c.Dockerfile), $ImageContext)
    }
    else {
        Invoke-Native docker @('build', '-q', '-t', $ref, (Join-Path $Platform 'uqp-sql-parser'))
    }
}

$tags = [ordered]@{}
if (Test-Path $TagFile) {
    (Get-Content -Raw $TagFile | ConvertFrom-Json).PSObject.Properties | ForEach-Object { $tags[$_.Name] = $_.Value }
}
foreach ($name in $Only) { $tags[$Components[$name].Image] = $Tag }
New-Item -ItemType Directory -Force (Split-Path $TagFile) | Out-Null
[IO.File]::WriteAllText($TagFile, ($tags | ConvertTo-Json), (New-Object Text.UTF8Encoding $false))

Write-Step "完成。镜像标签已记入 $TagFile，下一步运行 deploy.ps1"
