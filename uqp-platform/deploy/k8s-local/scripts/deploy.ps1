<#
.SYNOPSIS
  把 UQP 按固定顺序部署到本机 Kubernetes（默认上下文 docker-desktop）。

.DESCRIPTION
  1. 生成缺少的证书、密钥和密码（已有的一律保留），并核对集群里正在用的主密钥、PostgreSQL 超级用户密码、
     console 签名私钥和内部 CA 没有被换掉；不一致就停下，避免数据源密码解不开、数据库进不去。
  2. 命名空间、Secret 和网络隔离规则 -> PostgreSQL、Redis、Kafka 等基础服务 -> 建 Kafka 审计主题
     -> 建库建用户任务与 Trino -> 平台服务 -> 删除已退役的 Secret。
  3. 平台镜像用 build.ps1 记下的标签（或 -Tag 指定的标签），每一步都等就绪后再继续。

.EXAMPLE
  .\deploy.ps1
  .\deploy.ps1 -Tag 20261201-193000
#>
param(
    [string]$Tag,
    [string]$Context = 'docker-desktop'
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
[Console]::OutputEncoding = [Text.Encoding]::UTF8
$env:PYTHONIOENCODING = 'utf-8'

$K8s = Split-Path -Parent $PSScriptRoot
$Infra = Join-Path $K8s 'infra'
$Generated = Join-Path $K8s '.generated'
$Bundle = Join-Path $Generated '00-secrets.yaml'
$TagFile = Join-Path $Generated 'image-tags.json'
$PlatformImages = @('uqp-gateway', 'uqp-adapter', 'uqp-console', 'uqp-usage-meter', 'uqp-client', 'uqp-sql-parser')
# Secrets no workload mounts any more
$RetiredSecrets = @('uqp-internal-api-token', 'uqp-mysql-secret')

function Invoke-Native {
    param([string]$Exe, [string[]]$Arguments)
    # Warnings on stderr are not failures (Windows PowerShell would stop on them when output is redirected);
    # the exit code decides.
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Exe @Arguments } finally { $ErrorActionPreference = $saved }
    if ($LASTEXITCODE -ne 0) { throw "$Exe 执行失败（退出码 $LASTEXITCODE）：$($Arguments -join ' ')" }
}

function Test-Native {
    param([string]$Exe, [string[]]$Arguments)
    $saved = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $Exe @Arguments *> $null } finally { $ErrorActionPreference = $saved }
    return ($LASTEXITCODE -eq 0)
}

function Invoke-Kubectl { Invoke-Native kubectl (@('--context', $Context, '-n', 'uqp') + $args) }

function Write-Step([string]$Text) { Write-Host "==> $Text" -ForegroundColor Cyan }

function Wait-Rollout([string[]]$Resources, [string]$Timeout = '10m') {
    foreach ($r in $Resources) { Invoke-Kubectl rollout status $r "--timeout=$Timeout" }
}

# A Job's template cannot change, so each deploy replaces the previous run.
function Start-SetupJob([string]$Name, [string]$File) {
    Invoke-Kubectl delete "job/$Name" --ignore-not-found --wait=true
    Invoke-Kubectl apply -f (Join-Path $Infra $File)
}

# Pods whose volumes still use the Secret (a pod restarted later could not start once it is gone).
function Get-SecretUsers([string]$Secret) {
    $mounts = (Invoke-Kubectl get pods -o 'jsonpath={range .items[*]}{.metadata.name}={.spec.volumes[*].secret.secretName};{end}') -join ''
    $users = @()
    foreach ($entry in ($mounts -split ';')) {
        $parts = $entry -split '=', 2
        if ($parts.Count -eq 2 -and (($parts[1] -split ' ') -contains $Secret)) { $users += $parts[0] }
    }
    return ,$users
}

function Wait-SetupJob([string]$Name, [int]$Minutes) {
    $deadline = (Get-Date).AddMinutes($Minutes)
    while ($true) {
        $job = ConvertFrom-Json ((Invoke-Kubectl get "job/$Name" -o json) -join "`n")
        $conditions = @(if ($job.status.PSObject.Properties['conditions']) { $job.status.conditions } else { @() })
        if ($conditions | Where-Object { $_.type -eq 'Complete' -and $_.status -eq 'True' }) { return }
        if (($conditions | Where-Object { $_.type -eq 'Failed' -and $_.status -eq 'True' }) -or (Get-Date) -gt $deadline) {
            Invoke-Kubectl logs "job/$Name" --tail=40
            throw "任务 $Name 失败，日志见上"
        }
        Start-Sleep -Seconds 5
    }
}

# ---- 0. 检查上下文与镜像 ------------------------------------------------------------------------------
if (-not (Test-Native kubectl @('config', 'get-contexts', $Context))) { throw "kubectl 里没有上下文 $Context" }
$adapterGroups = @('uqp-db-adapter-analytic', 'uqp-db-adapter-serving', 'uqp-spark-adapter')
foreach ($group in $adapterGroups) {
    $count = (Invoke-Kubectl get "statefulset/$group" --ignore-not-found -o 'jsonpath={.spec.replicas}') -join ''
    if ($count -and [int]$count -gt 0) {
        throw "请先停止新 Adapter 查询并排空旧查询，将 StatefulSet $group 缩到零，等待旧 Pod 退出后再部署。"
    }
}
$legacySelector = 'app in (' + ($adapterGroups -join ',') + '),statefulset.kubernetes.io/pod-name'
$legacyPods = Invoke-Kubectl get pods -l $legacySelector -o name
if ($legacyPods) { throw "请先等待旧 Adapter Pod 退出后再部署：$($legacyPods -join ', ')" }
$tags = @{}
if ($Tag) {
    foreach ($i in $PlatformImages) { $tags[$i] = $Tag }
}
else {
    if (-not (Test-Path $TagFile)) { throw "没有找到 $TagFile，请先运行 build.ps1（或用 -Tag 指定标签）" }
    (Get-Content -Raw $TagFile | ConvertFrom-Json).PSObject.Properties | ForEach-Object { $tags[$_.Name] = $_.Value }
}
foreach ($i in $PlatformImages) {
    if (-not $tags.ContainsKey($i)) { throw "镜像 $i 还没有构建过，请先运行 build.ps1" }
    if (-not (Test-Native docker @('image', 'inspect', "${i}:$($tags[$i])"))) { throw "本机没有镜像 ${i}:$($tags[$i])，请先运行 build.ps1" }
}
Write-Step ("部署到 $Context，镜像：" + (($PlatformImages | ForEach-Object { "${_}:$($tags[$_])" }) -join ', '))

# ---- 1. 证书、密钥与密码，网络隔离 -------------------------------------------------------------------------
Write-Step '生成缺少的证书、密钥和密码（已有的保留），核对集群里正在用的没被换掉'
# The script stops (exit code 2) if the bundle would replace or drop the master key, the console signing key,
# the MySQL root password or the CA in use; adding a rotated version or retiring an old one passes.
Invoke-Native python @((Join-Path $PSScriptRoot 'init-certs-and-secrets.py'), '--check-live', $Context)

Invoke-Kubectl apply -f (Join-Path $Infra '00-namespace.yaml')
Invoke-Kubectl apply -f $Bundle
# Applied first, so the readiness waits below also prove the allowed connections work.
Invoke-Kubectl apply -f (Join-Path $Infra '10-network-policies.yaml')

# ---- 2. 基础服务 -----------------------------------------------------------------------------------------
# Redis and Kafka used to be Deployments without volumes; they are StatefulSets with volumes now.
Invoke-Kubectl delete deployment/uqp-redis deployment/uqp-kafka --ignore-not-found
# The former platform MySQL may hold unmigrated data. Its retirement is a separate operator action.
Write-Step '部署 PostgreSQL 15、Redis、Kafka、Spark Connect 和模拟的企业服务'
Invoke-Kubectl apply -f (Join-Path $Infra '01-postgres.yaml') -f (Join-Path $Infra '02-redis.yaml') -f (Join-Path $Infra '03-kafka.yaml') `
    -f (Join-Path $Infra '05-mock-enterprise.yaml') -f (Join-Path $Infra '06-biz-mysql.yaml') -f (Join-Path $Infra '07-spark-connect.yaml')
Wait-Rollout @('statefulset/uqp-postgres', 'statefulset/uqp-kafka')

# ---- 3. Kafka 审计主题（Trino 和平台服务往里写，自动建主题已关） -----------------------------------------------
Write-Step '建 Kafka 审计主题'
Start-SetupJob 'uqp-kafka-topics' '09-kafka-topics.yaml'
Wait-SetupJob 'uqp-kafka-topics' 10

# ---- 4. 建库建用户 + Trino（任务会等 Trino 建好资源组表再写初始配置） -------------------------------------
Write-Step '建库建用户，启动 Trino'
Start-SetupJob 'uqp-postgres-setup' '08-postgres-setup.yaml'
$trinoCfgBefore = ''
if (Test-Native kubectl @('--context', $Context, '-n', 'uqp', 'get', 'configmap/uqp-trino-config')) {
    $trinoCfgBefore = (Invoke-Kubectl get configmap/uqp-trino-config -o 'jsonpath={.metadata.resourceVersion}') -join ''
}
Invoke-Kubectl apply -f (Join-Path $Infra '04-trino.yaml')
$trinoCfgAfter = (Invoke-Kubectl get configmap/uqp-trino-config -o 'jsonpath={.metadata.resourceVersion}') -join ''
if ($trinoCfgBefore -and ($trinoCfgBefore -ne $trinoCfgAfter)) {
    # subPath mounts never hot-reload; restart Trino when uqp-trino-config changed.
    Invoke-Kubectl rollout restart deployment/uqp-trino
}
Wait-SetupJob 'uqp-postgres-setup' 15
Wait-Rollout @('deployment/uqp-trino', 'statefulset/uqp-redis', 'deployment/uqp-mock-enterprise',
    'deployment/uqp-biz-mysql', 'deployment/uqp-spark-connect')

# ---- 5. 平台服务（kustomize 覆盖层写入镜像标签） ------------------------------------------------------------
Write-Step '部署平台服务'
$release = Join-Path $Generated 'release'
New-Item -ItemType Directory -Force $release | Out-Null
$overlay = @('apiVersion: kustomize.config.k8s.io/v1beta1', 'kind: Kustomization', 'resources:', '  - ../../apps', 'images:')
foreach ($i in $PlatformImages) { $overlay += @("  - name: $i", "    newTag: `"$($tags[$i])`"") }
[IO.File]::WriteAllText((Join-Path $release 'kustomization.yaml'), (($overlay -join "`n") + "`n"), (New-Object Text.UTF8Encoding $false))
Invoke-Kubectl apply -k $release
Wait-Rollout @('deployment/uqp-console', 'deployment/uqp-sql-parser', 'deployment/uqp-gateway', 'deployment/uqp-gateway-serving',
    'deployment/uqp-db-adapter-analytic', 'deployment/uqp-db-adapter-serving', 'deployment/uqp-usage-meter', 'deployment/uqp-client')
Wait-Rollout @('deployment/uqp-spark-adapter') '40m'

# ---- 6. 删除已退役的 Secret（还有 Pod 挂载时保留并提示） -------------------------------------------------------
foreach ($s in $RetiredSecrets) {
    $users = Get-SecretUsers $s
    if ($users.Count -gt 0) { Write-Warning "Secret $s 仍被这些 Pod 挂载，暂不删除：$($users -join ', ')（改掉它们的清单后重新部署）"; continue }
    Invoke-Kubectl delete "secret/$s" --ignore-not-found
}

Write-Step '部署完成'
