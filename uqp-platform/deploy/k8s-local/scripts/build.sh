#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat <<'EOF'
用法: ./build.sh [选项]

构建 UQP 的 jar 和镜像。镜像打不可变标签（构建时刻，如 20261201-193000），供 deploy.sh 部署。

说明:
  - 构建 console 或 workspace 时，优先用 pnpm 按锁文件安装并构建。只有 npm 时，需已在对应 web 目录安装依赖。
  - Maven 在 uqp-maven-builder:25 容器里构建：源码用 tar 拷进容器自己的文件系统（跳过 target、.generated），
    依赖缓存放在 Docker 卷 uqp-m2-cache，只把最终 jar 拷出到 uqp-platform/target/image-context。
  - 网关从 uqp-platform/trino-gateway 构建 gateway-ha、uqp-gateway-plugin 和公共库 uqp-authorization，跳过上游网页界面；
    网关镜像带 Prometheus JMX 代理（9404 端口，配置见 docker/gateway-jmx-exporter.yaml）。
  - 默认跑单元测试；网关只跑平台自己的测试（uqp-gateway-plugin 和扩展点契约测试）。
  - bd-cli 把平台内部 CA（.generated/ca.crt，公开的证书）打进 jar 作为内置信任；缺少时先生成。
  - 五个业务镜像的标签写进 deploy/k8s-local/.generated/image-tags.json。
  - Airflow 固定为 3.4.1（Python 3.12、Linux x86_64），使用官方 slim 镜像构建，不推送。
    默认下载两份锁定的 PostgreSQL 驱动。可设置 UQP_AIRFLOW_WHEEL_DIR 使用已下载的 wheel。

选项:
  --only <list>        只构建指定组件（逗号分隔，可重复），可选:
                       gateway, console, workspace, meter, client, jupyter, airflow
                       （默认构建前 5 个业务镜像；jupyter/airflow 按需显式指定）
  --skip-tests         跳过单元测试
  --tag <tag>          业务镜像标签（默认当前时间 yyyyMMdd-HHmmss）
  --check-airflow      单独核对本地 Airflow 镜像版本，成功时输出完整镜像名
  --builder <image>    Maven 构建镜像（默认 uqp-maven-builder:25）
  --m2-volume <volume> Maven 依赖缓存 Docker 卷（默认 uqp-m2-cache）
  -h, --help           显示此帮助信息

示例:
  ./build.sh
  ./build.sh --only gateway,workspace --skip-tests
  ./build.sh --only airflow
EOF
}

write_step() {
  if [[ -t 1 ]]; then
    printf '\033[36m==> %s\033[0m\n' "$1"
  else
    printf '==> %s\n' "$1"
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

component_image() {
  case "$1" in
    gateway) printf 'uqp-gateway' ;;
    console) printf 'uqp-console' ;;
    workspace) printf 'uqp-workspace' ;;
    meter) printf 'uqp-usage-meter' ;;
    client) printf 'uqp-client' ;;
    jupyter) printf 'localhost:30500/uqp-jupyter' ;;
    airflow) printf 'localhost:30500/uqp-airflow' ;;
    *) return 1 ;;
  esac
}

readonly AIRFLOW_LOCAL_IMAGE='localhost:30500/uqp-airflow:3.4.1'

# Inspect installed distributions, not the tag. Never pull an image during deployment.
check_airflow_image() {
  local image="$1" installed
  installed="$(docker run --rm --pull=never --network=none --entrypoint python "$image" -c '
from importlib.metadata import version
import asyncpg, psycopg2
import sys
print(version("apache-airflow"), version("apache-airflow-core"), "%d.%d" % sys.version_info[:2],
      version("asyncpg"), version("psycopg2-binary"))
')" || die "无法验证本机镜像 $image，请先运行 ./build.sh --only airflow"
  [[ "$installed" == "3.4.1 3.4.1 3.12 0.32.0 2.9.13" ]] ||
    die "镜像 $image 需要 Airflow 和 Core 3.4.1、Python 3.12、asyncpg 0.32.0、psycopg2-binary 2.9.13，检测到 $installed"
}

build_airflow_image() {
  local wheel_dir="${UQP_AIRFLOW_WHEEL_DIR:-}" wheel image
  local -a inputs=(-C "$DOCKER_DIR" Dockerfile.airflow airflow-postgres.txt)
  local -a options=(--platform=linux/amd64 -f Dockerfile.airflow)
  [[ -z "${UQP_AIRFLOW_BASE_IMAGE:-}" ]] ||
    die "Airflow 3.4.1 已锁定官方 slim 基础镜像，请移除 UQP_AIRFLOW_BASE_IMAGE 覆盖"
  if [[ -n "$wheel_dir" ]]; then
    wheel_dir="$(cd "$wheel_dir" && pwd)" || die "找不到 Airflow 驱动目录"
    inputs+=(-C "$wheel_dir")
    for wheel in asyncpg-0.32.0-cp312-cp312-manylinux_2_28_x86_64.whl \
        psycopg2_binary-2.9.13-cp312-cp312-manylinux2014_x86_64.manylinux_2_17_x86_64.whl; do
      [[ -s "$wheel_dir/$wheel" && ! -L "$wheel_dir/$wheel" ]] || die "缺少本地驱动文件 $wheel"
      inputs+=("$wheel")
    done
    options+=(--build-arg OFFLINE_WHEELS=1 --network=none)
  fi
  # No mutable local tag until the built image itself passes the deployment probe.
  image="$(tar -cf - "${inputs[@]}" | docker build -q "${options[@]}" -)"
  check_airflow_image "$image"
  docker tag "$image" "$AIRFLOW_LOCAL_IMAGE"
}

if [[ "${1:-}" == "--check-airflow" ]]; then
  (($# == 1)) || die "--check-airflow 不接受其他选项" 2
  check_airflow_image "$AIRFLOW_LOCAL_IMAGE"
  printf '%s\n' "$AIRFLOW_LOCAL_IMAGE"
  exit 0
fi

component_dockerfile() {
  case "$1" in
    gateway) printf 'Dockerfile.gateway' ;;
    console) printf 'Dockerfile.console' ;;
    workspace) printf 'Dockerfile.workspace' ;;
    meter) printf 'Dockerfile.meter' ;;
    client) printf 'Dockerfile.client' ;;
    jupyter) printf 'Dockerfile.jupyter' ;;
    airflow) printf 'Dockerfile.airflow' ;;
    *) return 1 ;;
  esac
}

component_module() {
  case "$1" in
    gateway) printf '' ;;
    console) printf 'uqp-console' ;;
    workspace) printf 'uqp-workspace' ;;
    meter) printf 'uqp-usage-meter' ;;
    client) printf 'bd-cli' ;;
    jupyter) printf '' ;;
    airflow) printf '' ;;
    *) return 1 ;;
  esac
}

is_valid_component() {
  case "$1" in
    gateway|console|workspace|meter|client|jupyter|airflow) return 0 ;;
    *) return 1 ;;
  esac
}

append_only_items() {
  local raw="$1"
  [[ -n "$raw" ]] || die "--only 不能为空" 2
  local -a parts=()
  IFS=',' read -r -a parts <<< "$raw"
  local item existing dup
  for item in "${parts[@]}"; do
    is_valid_component "$item" || die "未知组件 '$item'（可选: gateway, console, workspace, meter, client, jupyter, airflow）" 2
    dup=0
    for existing in "${ONLY[@]+"${ONLY[@]}"}"; do
      if [[ "$existing" == "$item" ]]; then
        dup=1
        break
      fi
    done
    if ((!dup)); then
      ONLY+=("$item")
    fi
  done
}

ONLY=()
ONLY_SET=0
SKIP_TESTS=0
TAG="$(date +%Y%m%d-%H%M%S)"
BUILDER="uqp-maven-builder:25"
M2_VOLUME="uqp-m2-cache"

while (($# > 0)); do
  case "$1" in
    -h|--help)
      usage
      exit 0
      ;;
    --only)
      (($# >= 2)) || die "--only 需要参数值" 2
      ONLY_SET=1
      append_only_items "$2"
      shift 2
      ;;
    --only=*)
      ONLY_SET=1
      append_only_items "${1#--only=}"
      shift
      ;;
    --skip-tests)
      SKIP_TESTS=1
      shift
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
    --builder)
      (($# >= 2)) || die "--builder 需要参数值" 2
      BUILDER="$2"
      shift 2
      ;;
    --builder=*)
      BUILDER="${1#--builder=}"
      shift
      ;;
    --m2-volume)
      (($# >= 2)) || die "--m2-volume 需要参数值" 2
      M2_VOLUME="$2"
      shift 2
      ;;
    --m2-volume=*)
      M2_VOLUME="${1#--m2-volume=}"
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

if ((!ONLY_SET)); then
  ONLY=(gateway console workspace meter client)
fi
((${#ONLY[@]} > 0)) || die "--only 不能为空" 2
[[ -n "$TAG" ]] || die "--tag 不能为空" 2
[[ -n "$BUILDER" ]] || die "--builder 不能为空" 2
[[ -n "$M2_VOLUME" ]] || die "--m2-volume 不能为空" 2

PYTHON_CMD="$(detect_python)"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
K8S="$(cd "$SCRIPT_DIR/.." && pwd)"
PLATFORM="$(cd "$K8S/../.." && pwd)"
GATEWAY_DIR="$PLATFORM/trino-gateway"
DOCKER_DIR="$K8S/docker"
IMAGE_CONTEXT="$PLATFORM/target/image-context"
TAG_FILE="$K8S/.generated/image-tags.json"
CA_FILE="$K8S/.generated/ca.crt"
HOST_UID="$(id -u)"
HOST_GID="$(id -g)"
# The builder receives tar options and platform-relative source paths as positional arguments.
SOURCE_COPY='set -e; mkdir -p /b; tar -C /src --exclude=target --exclude=.generated --exclude=node_modules --exclude=web/dist --exclude=__pycache__ -cf - "$@" | tar -C /b -xf -; cd /b'

MODULES=()
HAS_BD_CLI=0
HAS_GATEWAY=0
for name in "${ONLY[@]}"; do
  if [[ "$name" == "gateway" ]]; then
    [[ -f "$GATEWAY_DIR/pom.xml" ]] || die "找不到网关 Maven 工程：$GATEWAY_DIR/pom.xml"
    HAS_GATEWAY=1
  fi
  mod="$(component_module "$name")"
  if [[ -n "$mod" ]]; then
    MODULES+=("$mod")
    if [[ "$mod" == "bd-cli" ]]; then
      HAS_BD_CLI=1
    fi
  fi
done

NEED_BUILDER=0
if ((HAS_GATEWAY || ${#MODULES[@]} > 0)); then
  NEED_BUILDER=1
fi

write_step "镜像标签：$TAG；构建：$(join_by ', ' "${ONLY[@]}")"
if ((NEED_BUILDER)); then
  write_step "准备构建镜像 $BUILDER"
  docker build -q -t "$BUILDER" -f "$DOCKER_DIR/Dockerfile.builder" "$DOCKER_DIR"

  if [[ -e "$IMAGE_CONTEXT" ]] && ! rm -rf "$IMAGE_CONTEXT" 2>/dev/null; then
    docker run --rm -v "${IMAGE_CONTEXT}:/out" "$BUILDER" sh -c 'rm -rf /out/* /out/.[!.]* /out/..?*'
    rm -rf "$IMAGE_CONTEXT"
  fi
  mkdir -p "$IMAGE_CONTEXT"
fi

if ((${#MODULES[@]} > 0)); then
  for mod in "${MODULES[@]}"; do
    [[ "$mod" == "uqp-console" || "$mod" == "uqp-workspace" ]] || continue
    web_dir="$PLATFORM/$mod/web"
    [[ -f "$web_dir/package.json" ]] || die "找不到前端工程：$web_dir/package.json"
    write_step "构建 $mod 前端"
    if command -v pnpm >/dev/null 2>&1; then
      pnpm --dir "$web_dir" install --frozen-lockfile
      VITE_OUT_DIR="$PLATFORM/$mod/src/main/resources/ui" pnpm --dir "$web_dir" run build
    elif command -v npm >/dev/null 2>&1 && [[ -d "$web_dir/node_modules" ]]; then
      VITE_OUT_DIR="$PLATFORM/$mod/src/main/resources/ui" npm --prefix "$web_dir" run build
    else
      die "构建 $mod 前端需要 pnpm，或 npm 和已安装的 $web_dir/node_modules"
    fi
  done

  write_step "Maven 构建 uqp-platform：$(join_by ', ' "${MODULES[@]}")"
  tests_flag=""
  if ((SKIP_TESTS)); then
    tests_flag="-DskipTests"
  fi
  mounts=(-v "${M2_VOLUME}:/root/.m2" -v "${PLATFORM}:/src:ro" -v "${IMAGE_CONTEXT}:/out")
  ca_property=""
  if ((HAS_BD_CLI)); then
    # bd-cli's built-in trust (LLD 10): the platform CA certificate, created here if it is still missing.
    if [[ ! -f "$CA_FILE" ]]; then
      "$PYTHON_CMD" "$SCRIPT_DIR/init-certs-and-secrets.py"
    fi
    mounts+=(-v "${CA_FILE}:/ca/ca.crt:ro")
    ca_property="-Dbdcli.ca.file=/ca/ca.crt"
  fi
  copy_cmds=()
  for mod in "${MODULES[@]}"; do
    copy_cmds+=("mkdir -p /out/${mod}/target && cp ${mod}/target/${mod}-1.0.0-SNAPSHOT.jar /out/${mod}/target/")
  done
  modules_csv="$(join_by ',' "${MODULES[@]}")"
  copy_cmd="$(join_by ' && ' "${copy_cmds[@]}")"
  mvn_script="${SOURCE_COPY}; mvn -B -T 1 -pl ${modules_csv} -am package ${tests_flag} ${ca_property}; ${copy_cmd}; chown -R ${HOST_UID}:${HOST_GID} /out"
  docker run --rm "${mounts[@]}" "$BUILDER" sh -c "$mvn_script" sh --exclude=./trino-gateway .
fi

if ((HAS_GATEWAY)); then
  write_step "Maven 构建网关（uqp-authorization + gateway-ha + uqp-gateway-plugin）"
  # Only the platform's own tests: the plugin's and the fork's extension-point contract tests (upstream's
  # need Docker for Testcontainers).
  if ((SKIP_TESTS)); then
    gw_tests="-DskipTests"
  else
    gw_tests="-Dtest='io/uqp/authorization/**,io/trino/gateway/uqp/**,io/trino/gateway/proxyserver/extension/**' -Dsurefire.failIfNoSpecifiedTests=false"
  fi
  gw_copy='mkdir -p /out/gateway-ha/target /out/uqp-gateway-plugin/target && cp gateway-ha/target/gateway-ha-23-SNAPSHOT-jar-with-dependencies.jar /out/gateway-ha/target/ && cp -r uqp-gateway-plugin/target/uqp-gateway-plugin-23-SNAPSHOT.jar uqp-gateway-plugin/target/plugin-libs /out/uqp-gateway-plugin/target/'
  # skip.installnodepnpm / skip.pnpm: the upstream web UI is switched off (HLD 3.3), so Node.js is not needed.
  # air.check.skip-all: Airbase's style and convention checks are upstream CI gates; uqp-gateway-plugin does not
  # follow them (pom order, JUnit extensions). The dependency plugin stays on (warnings only): the plugin's
  # plugin-libs copy runs through it.
  airbase='-Dair.check.skip-all=true -Dair.check.skip-dependency=false -Dair.check.fail-dependency=false'
  # The source export has no .git directory after the move to the monorepo.
  gw_script="${SOURCE_COPY}; cd trino-gateway; mvn -B -T 1 -pl uqp-gateway-plugin -am package -Dmaven.gitcommitid.skip=true -Dskip.installnodepnpm -Dskip.pnpm ${airbase} ${gw_tests}; test -s uqp-gateway-plugin/target/plugin-libs/uqp-authorization-1.0.0-SNAPSHOT.jar; ${gw_copy}; chown -R ${HOST_UID}:${HOST_GID} /out"
  docker run --rm -v "${M2_VOLUME}:/root/.m2" -v "${PLATFORM}:/src:ro" -v "${IMAGE_CONTEXT}:/out" "$BUILDER" sh -c "$gw_script" sh pom.xml uqp-authorization trino-gateway
  cp "$DOCKER_DIR/gateway-jmx-exporter.yaml" "$IMAGE_CONTEXT/"
fi

BUILT_IMAGES=()
for name in "${ONLY[@]}"; do
  if [[ "$name" == "jupyter" ]]; then
    ref="localhost:30500/uqp-jupyter:4.0.5"
    write_step "构建镜像 $ref"
    docker build -q -t "$ref" -f "$DOCKER_DIR/Dockerfile.jupyter" "$DOCKER_DIR"
    continue
  fi
  if [[ "$name" == "airflow" ]]; then
    write_step "构建 $AIRFLOW_LOCAL_IMAGE（Airflow 3.4.1 slim + PostgreSQL 驱动）"
    build_airflow_image
    continue
  fi
  image="$(component_image "$name")"
  dockerfile="$(component_dockerfile "$name")"
  ref="${image}:${TAG}"
  write_step "构建镜像 $ref"
  docker build -q -t "$ref" -f "$DOCKER_DIR/$dockerfile" "$IMAGE_CONTEXT"
  BUILT_IMAGES+=("$image")
done

if ((${#BUILT_IMAGES[@]} > 0)); then
  mkdir -p "$(dirname "$TAG_FILE")"
  "$PYTHON_CMD" - "$TAG_FILE" "$TAG" "${BUILT_IMAGES[@]}" <<'PY'
import json
import sys
from pathlib import Path

tag_file = Path(sys.argv[1])
tag = sys.argv[2]
images = sys.argv[3:]

tags = {}
if tag_file.exists():
    raw = tag_file.read_text(encoding="utf-8")
    if raw.strip():
        tags = json.loads(raw)

for img in images:
    tags[img] = tag

tag_file.write_text(json.dumps(tags, indent=2) + "\n", encoding="utf-8")
PY
fi

write_step "镜像准备完成，下一步运行 ./deploy.sh"
