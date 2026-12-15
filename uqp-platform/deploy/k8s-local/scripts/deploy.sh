#!/usr/bin/env bash
set -euo pipefail

export PYTHONIOENCODING=utf-8

usage() {
  cat <<'EOF'
用法: ./deploy.sh [选项]

把 UQP 按固定顺序部署到本机 Kubernetes（默认上下文 docker-desktop）。

说明:
  1. 生成缺少的证书、密钥和密码（已有的一律保留），并核对集群里正在用的主密钥、PostgreSQL 超级用户密码、
     console 签名私钥和内部 CA 没有被换掉；不一致就停下，避免数据源密码解不开、数据库进不去。
  2. 命名空间、Secret 和网络隔离规则 -> PostgreSQL、Redis、Kafka 等基础服务 -> 建 Kafka 审计主题
     -> 建库建用户任务与 Trino -> 平台服务 -> 删除已退役的 Secret。
  3. 平台镜像用 build.sh 记下的标签（或 --tag 指定的标签），每一步都等就绪后再继续。
  4. 请先用 ./build.sh --only airflow 准备固定版本的 Airflow 3.4.1。原 Airflow 环境保留供回退。

选项:
  --tag <tag>          使用指定标签部署 5 个业务镜像（默认读取 image-tags.json），不影响 Airflow
  --context <context>  kubectl 上下文名称（默认 docker-desktop）
  -h, --help           显示此帮助信息

示例:
  ./deploy.sh
  ./deploy.sh --tag 20261201-193000
EOF
}

write_step() {
  if [[ -t 1 ]]; then
    printf '\033[36m==> %s\033[0m\n' "$1"
  else
    printf '==> %s\n' "$1"
  fi
}

write_warn() {
  if [[ -t 2 ]]; then
    printf '\033[33m警告: %s\033[0m\n' "$1" >&2
  else
    printf '警告: %s\n' "$1" >&2
  fi
}

die() {
  printf '错误: %s\n' "$1" >&2
  exit "${2:-1}"
}

join_by() {
  local sep="$1"
  shift
  local out=""
  local first=1
  local item
  for item in "$@"; do
    if ((first)); then
      out="$item"
      first=0
    else
      out="${out}${sep}${item}"
    fi
  done
  printf '%s' "$out"
}

detect_python() {
  if [[ -n "${PYTHON_BIN:-}" ]]; then
    command -v "$PYTHON_BIN" >/dev/null 2>&1 || die "指定的 PYTHON_BIN 不可用: $PYTHON_BIN"
    printf '%s' "$PYTHON_BIN"
    return
  fi
  if command -v python3 >/dev/null 2>&1; then
    printf 'python3'
  elif command -v python >/dev/null 2>&1; then
    printf 'python'
  else
    die "未找到 python3 或 python，请先安装 Python 3"
  fi
}

TAG=""
CONTEXT="docker-desktop"

while (($# > 0)); do
  case "$1" in
    -h|--help)
      usage
      exit 0
      ;;
    --tag)
      (($# >= 2)) || die "--tag 需要参数值" 2
      TAG="$2"
      shift 2
      ;;
    --tag=*)
      TAG="${1#--tag=}"
      shift
      ;;
    --context)
      (($# >= 2)) || die "--context 需要参数值" 2
      CONTEXT="$2"
      shift 2
      ;;
    --context=*)
      CONTEXT="${1#--context=}"
      shift
      ;;
    -*)
      die "未知选项: $1（使用 --help 查看用法）" 2
      ;;
    *)
      die "不支持的位置参数: $1（使用 --help 查看用法）" 2
      ;;
  esac
done

[[ -n "$CONTEXT" ]] || die "--context 不能为空" 2

PYTHON_CMD="$(detect_python)"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
K8S="$(cd "$SCRIPT_DIR/.." && pwd)"
INFRA="$K8S/infra"
GENERATED="$K8S/.generated"
BUNDLE="$GENERATED/00-secrets.yaml"
TAG_FILE="$GENERATED/image-tags.json"

PLATFORM_IMAGES=(uqp-gateway uqp-console uqp-workspace uqp-usage-meter uqp-client)
RETIRED_WORKLOADS=(uqp-gateway-serving uqp-db-adapter-analytic uqp-db-adapter-serving uqp-spark-adapter uqp-sql-parser)
# Secrets no workload mounts any more
RETIRED_SECRETS=(uqp-internal-api-token uqp-mysql-secret)

kube() {
  kubectl --context "$CONTEXT" -n uqp "$@"
}

wait_rollout() {
  local timeout="$1"
  shift
  local r
  for r in "$@"; do
    kube rollout status "$r" "--timeout=$timeout"
  done
}

# A Job's template cannot change, so each deploy replaces the previous run.
start_setup_job() {
  local name="$1"
  local file="$2"
  kube delete "job/$name" --ignore-not-found --wait=true
  kube apply -f "$INFRA/$file"
}

# Pods whose volumes still use the Secret (a pod restarted later could not start once it is gone).
get_secret_users() {
  local secret="$1"
  local mounts
  mounts="$(kube get pods -o 'jsonpath={range .items[*]}{.metadata.name}={.spec.volumes[*].secret.secretName};{end}')"
  "$PYTHON_CMD" - "$secret" "$mounts" <<'PY'
import sys

secret = sys.argv[1]
mounts = sys.argv[2]
users = []
for entry in mounts.split(";"):
    if "=" not in entry:
        continue
    pod, secrets = entry.split("=", 1)
    if secret in secrets.split():
        users.append(pod)
print(",".join(users))
PY
}

wait_setup_job() {
  local name="$1"
  local minutes="$2"
  local deadline=$(( $(date +%s) + minutes * 60 ))
  local job_json state
  while true; do
    job_json="$(kube get "job/$name" -o json)"
    state="$("$PYTHON_CMD" - "$job_json" <<'PY'
import json
import sys

job = json.loads(sys.argv[1])
conditions = job.get("status", {}).get("conditions") or []
if any(c.get("type") == "Complete" and c.get("status") == "True" for c in conditions):
    print("complete")
elif any(c.get("type") == "Failed" and c.get("status") == "True" for c in conditions):
    print("failed")
else:
    print("pending")
PY
)"
    if [[ "$state" == "complete" ]]; then
      return 0
    fi
    if [[ "$state" == "failed" ]] || (($(date +%s) > deadline)); then
      kube logs "job/$name" --tail=40 || true
      die "任务 $name 失败，日志见上"
    fi
    sleep 5
  done
}

# ---- 0. 检查上下文与镜像 ------------------------------------------------------------------------------
kubectl config get-contexts "$CONTEXT" >/dev/null 2>&1 || die "kubectl 里没有上下文 $CONTEXT"

declare -A IMAGE_TAGS=()
if [[ -n "$TAG" ]]; then
  for img in "${PLATFORM_IMAGES[@]}"; do
    IMAGE_TAGS["$img"]="$TAG"
  done
else
  [[ -f "$TAG_FILE" ]] || die "没有找到 $TAG_FILE，请先运行 ./build.sh（或用 --tag 指定标签）"
  while IFS=$'\t' read -r img img_tag; do
    [[ -n "$img" ]] && IMAGE_TAGS["$img"]="$img_tag"
  done < <("$PYTHON_CMD" - "$TAG_FILE" <<'PY'
import json
import sys
from pathlib import Path

data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
for k, v in data.items():
    print(f"{k}\t{v}")
PY
)
fi

IMAGE_REFS=()
for img in "${PLATFORM_IMAGES[@]}"; do
  img_tag="${IMAGE_TAGS[$img]:-}"
  [[ -n "$img_tag" ]] || die "镜像 $img 还没有构建过，请先运行 ./build.sh"
  docker image inspect "${img}:${img_tag}" >/dev/null 2>&1 || die "本机没有镜像 ${img}:${img_tag}，请先运行 ./build.sh"
  IMAGE_REFS+=("${img}:${img_tag}")
done

airflow_image="$(bash "$SCRIPT_DIR/build.sh" --check-airflow)"
# Read the named container only. Other containers in this manifest use separate images.
airflow_resources="$(kube create --dry-run=client --validate=false -f "$INFRA/11-airflow.yaml" \
  -o 'jsonpath={.kind}/{.metadata.name}{"="}{.spec.template.spec.containers[?(@.name=="airflow")].image}{"\n"}')"
grep -Fxq "Deployment/uqp-airflow3=$airflow_image" <<< "$airflow_resources" ||
  die "11-airflow.yaml 的 uqp-airflow3 部署必须使用 $airflow_image"
grep -Fxq 'Service/uqp-airflow3=' <<< "$airflow_resources" ||
  die "11-airflow.yaml 缺少 Service/uqp-airflow3"
IMAGE_REFS+=("$airflow_image")
airflow_files=()
for file in execute.py hosted.py sync_releases.py; do
  [[ -s "$K8S/airflow3/$file" ]] || die "缺少 Airflow 3 脚本 $K8S/airflow3/$file"
  airflow_files+=("--from-file=$file=$K8S/airflow3/$file")
done

write_step "部署到 $CONTEXT，镜像：$(join_by ', ' "${IMAGE_REFS[@]}")"

# ---- 1. 证书、密钥与密码，网络隔离 -------------------------------------------------------------------------
write_step '生成缺少的证书、密钥和密码（已有的保留），核对集群里正在用的没被换掉'
# The script stops (exit code 2) if the bundle would replace or drop the master key, the console signing key,
# the PostgreSQL superuser password or the CA in use; adding a rotated version or retiring an old one passes.
"$PYTHON_CMD" "$SCRIPT_DIR/init-certs-and-secrets.py" --check-live "$CONTEXT"

kube apply -f "$INFRA/00-namespace.yaml"
kube apply -f "$BUNDLE"
# Applied first, so the readiness waits below also prove the allowed connections work.
kube apply -f "$INFRA/10-network-policies.yaml"

# ---- 2. 基础服务 -----------------------------------------------------------------------------------------
# Redis and Kafka used to be Deployments without volumes; they are StatefulSets with volumes now.
kube delete deployment/uqp-redis deployment/uqp-kafka --ignore-not-found
# The former platform MySQL may hold unmigrated data. Its retirement is a separate operator action.
write_step '部署 PostgreSQL 15、Redis、Kafka、Spark Connect 和模拟的企业服务'
kube apply \
  -f "$INFRA/01-postgres.yaml" \
  -f "$INFRA/02-redis.yaml" \
  -f "$INFRA/03-kafka.yaml" \
  -f "$INFRA/05-mock-enterprise.yaml" \
  -f "$INFRA/06-biz-mysql.yaml" \
  -f "$INFRA/07-spark-connect.yaml"
wait_rollout 10m statefulset/uqp-postgres statefulset/uqp-kafka

# ---- 3. Kafka 审计主题（Trino 和平台服务往里写，自动建主题已关） -----------------------------------------------
write_step '建 Kafka 审计主题'
start_setup_job uqp-kafka-topics 09-kafka-topics.yaml
wait_setup_job uqp-kafka-topics 10

# ---- 4. 建库建用户 + Trino（任务会等 Trino 建好资源组表再写初始配置） -------------------------------------
write_step '建库建用户，启动 Trino'
start_setup_job uqp-postgres-setup 08-postgres-setup.yaml
trino_cfg_before=""
if kube get configmap/uqp-trino-config >/dev/null 2>&1; then
  trino_cfg_before="$(kube get configmap/uqp-trino-config -o 'jsonpath={.metadata.resourceVersion}')"
fi
kube apply -f "$INFRA/04-trino.yaml"
trino_cfg_after="$(kube get configmap/uqp-trino-config -o 'jsonpath={.metadata.resourceVersion}')"
if [[ -n "$trino_cfg_before" && "$trino_cfg_before" != "$trino_cfg_after" ]]; then
  # subPath mounts never hot-reload; restart Trino when uqp-trino-config changed.
  kube rollout restart deployment/uqp-trino
fi
wait_setup_job uqp-postgres-setup 15
write_step '部署 Apache Airflow 3.4.1 调度器与 JupyterLab 实例'
# Running Python processes retain imported modules. Ignore ConfigMap metadata-only updates.
airflow_template_before="$(kube get deployment/uqp-airflow3 --ignore-not-found -o 'jsonpath={.spec.template}')"
airflow_code_before="$(kube get configmap/uqp-airflow3-code --ignore-not-found -o 'jsonpath={.data}')"
kube create configmap uqp-airflow3-code "${airflow_files[@]}" --dry-run=client -o yaml | kube apply -f -
kube apply \
  -f "$INFRA/11-airflow.yaml" \
  -f "$INFRA/12-jupyter.yaml"
if [[ -n "$airflow_template_before" ]]; then
  airflow_code_after="$(kube get configmap/uqp-airflow3-code -o 'jsonpath={.data}')"
  airflow_template_after="$(kube get deployment/uqp-airflow3 -o 'jsonpath={.spec.template}')"
  if [[ "$airflow_code_before" != "$airflow_code_after" && "$airflow_template_before" == "$airflow_template_after" ]]; then
    kube rollout restart deployment/uqp-airflow3
  fi
fi
wait_rollout 10m \
  deployment/uqp-trino \
  statefulset/uqp-redis \
  deployment/uqp-mock-enterprise \
  deployment/uqp-biz-mysql \
  deployment/uqp-spark-connect \
  deployment/uqp-airflow3 \
  deployment/uqp-jupyter

# ---- 5. 平台服务（kustomize 覆盖层写入镜像标签） ------------------------------------------------------------
write_step '部署平台服务'
release_dir="$GENERATED/release"
mkdir -p "$release_dir"
{
  printf 'apiVersion: kustomize.config.k8s.io/v1beta1\n'
  printf 'kind: Kustomization\n'
  printf 'resources:\n'
  printf '  - ../../apps\n'
  printf 'images:\n'
  for img in "${PLATFORM_IMAGES[@]}"; do
    printf '  - name: %s\n' "$img"
    printf '    newTag: "%s"\n' "${IMAGE_TAGS[$img]}"
  done
} > "$release_dir/kustomization.yaml"

kube apply -k "$release_dir"
for retired in "${RETIRED_WORKLOADS[@]}"; do
  kube delete "deployment/$retired" "service/$retired" "networkpolicy/$retired" --ignore-not-found
done
kube delete configmap/uqp-gateway-serving-config --ignore-not-found
wait_rollout 10m \
  deployment/uqp-console \
  deployment/uqp-workspace \
  deployment/uqp-gateway \
  deployment/uqp-usage-meter \
  deployment/uqp-client

# ---- 6. 删除已退役的 Secret（还有 Pod 挂载时保留并提示） -------------------------------------------------------
for s in "${RETIRED_SECRETS[@]}"; do
  users_csv="$(get_secret_users "$s")"
  if [[ -n "$users_csv" ]]; then
    write_warn "Secret $s 仍被这些 Pod 挂载，暂不删除：${users_csv//,/, }（改掉它们的清单后重新部署）"
    continue
  fi
  kube delete "secret/$s" --ignore-not-found
done

write_step '部署完成'
