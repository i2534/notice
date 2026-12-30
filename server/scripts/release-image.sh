#!/usr/bin/env bash
# 构建(可选推送)notice-server 镜像。
#
# 用法:
#   ./scripts/release-image.sh                     # 仅本机构建 + 冒烟
#   ./scripts/release-image.sh --tag v1.0.0        # 指定版本(默认 git describe)
#   ./scripts/release-image.sh --push              # 构建 + 冒烟 + 推送 :<tag> 与 :latest
#   ./scripts/release-image.sh --rebuild-web       # 顺带重建前端 web/dist
#   ./scripts/release-image.sh --skip-smoke        # 跳过容器冒烟
#   ./scripts/release-image.sh --help
#
# 环境变量:
#   IMAGE       默认 ghcr.io/i2534/notice
#   PLATFORM    默认 linux/amd64
#   APK_MIRROR  默认 mirrors.aliyun.com(海外网络可设 dl-cdn.alpinelinux.org)
#   GOPROXY     默认 https://goproxy.cn,direct
#
# 说明:server/web/dist 是 main.go //go:embed 的输入,Docker 构建不会自动生成它;
# 缺失时本脚本会先跑 npm ci && npm run build。
set -euo pipefail

IMAGE="${IMAGE:-ghcr.io/i2534/notice}"
PLATFORM="${PLATFORM:-linux/amd64}"
APK_MIRROR="${APK_MIRROR:-mirrors.aliyun.com}"
GOPROXY="${GOPROXY:-https://goproxy.cn,direct}"

TAG=""
PUSH=0
REBUILD_WEB=0
SKIP_SMOKE=0

usage() { sed -n '2,20p' "$0"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --push)        PUSH=1 ;;
    --tag)         TAG="${2:?--tag 需要参数}"; shift ;;
    --rebuild-web) REBUILD_WEB=1 ;;
    --skip-smoke)  SKIP_SMOKE=1 ;;
    -h|--help)     usage; exit 0 ;;
    *) echo "未知参数: $1(用 --help 查看用法)" >&2; exit 2 ;;
  esac
  shift
done

cd "$(cd "$(dirname "$0")/.." && pwd)"   # -> server/

if [ -z "$TAG" ]; then
  TAG="$(git -C .. describe --tags --always --dirty 2>/dev/null || true)"
  [ -n "$TAG" ] || TAG="dev-$(date -u +%Y%m%d%H%M%S)"
fi
echo "==> 镜像: $IMAGE:$TAG (platform=$PLATFORM)"

# 1) 前端产物
if [ "$REBUILD_WEB" = 1 ] || [ ! -f web/dist/index.html ]; then
  echo "==> 构建前端 web/dist"
  ( cd web && npm ci && npm run build )
else
  echo "==> 复用已有 web/dist(强制重建用 --rebuild-web)"
fi

# 2) 构建镜像
echo "==> docker build"
docker build \
  --platform "$PLATFORM" \
  --build-arg "VERSION=$TAG" \
  --build-arg "BUILD_TIME=$(date -u +%Y-%m-%dT%H:%M:%SZ)" \
  --build-arg "APK_MIRROR=$APK_MIRROR" \
  --build-arg "GOPROXY=$GOPROXY" \
  -t "$IMAGE:$TAG" \
  -t "$IMAGE:latest" \
  .

# 3) 冒烟:起容器验证 /health 与 webhook 鉴权(仅靠环境变量,不挂 config.yaml)
if [ "$SKIP_SMOKE" = 1 ]; then
  echo "==> 跳过冒烟(--skip-smoke)"
else
  echo "==> 冒烟测试"
  CID="$(docker run -d -e AUTH_TOKEN=smoke-token-0001 -p 127.0.0.1::9090 "$IMAGE:$TAG")"
  cleanup() { docker rm -f "$CID" >/dev/null 2>&1 || true; }
  trap cleanup EXIT
  PORT="$(docker port "$CID" 9090/tcp | head -1 | sed 's/.*://')"
  code=""
  for _ in $(seq 1 30); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$PORT/health" || true)"
    [ "$code" = "200" ] && break
    sleep 1
  done
  if [ "$code" != "200" ]; then
    echo "❌ /health 未就绪(最后状态码=$code)"; docker logs "$CID" 2>&1 | tail -20; exit 1
  fi
  wh="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 -X POST "http://127.0.0.1:$PORT/webhook" \
        -H 'Content-Type: application/json' -H 'Authorization: Bearer smoke-token-0001' \
        -d '{"title":"冒烟","content":"release-image.sh"}')"
  if [ "$wh" != "200" ]; then
    echo "❌ /webhook(带 token)期望 200,实得 $wh"; docker logs "$CID" 2>&1 | tail -20; exit 1
  fi
  unauth="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 -X POST "http://127.0.0.1:$PORT/webhook" \
        -H 'Content-Type: application/json' -d '{"title":"x","content":"y"}')"
  if [ "$unauth" != "401" ]; then
    echo "❌ /webhook(无 token)期望 401,实得 $unauth"; exit 1
  fi
  echo "✅ 冒烟通过:/health=200, /webhook(带token)=200, /webhook(无token)=401"
fi

# 4) 推送
if [ "$PUSH" = 1 ]; then
  echo "==> 推送 $IMAGE:$TAG 与 $IMAGE:latest"
  docker push "$IMAGE:$TAG"
  docker push "$IMAGE:latest"
  echo "==> 推送完成;拉取:docker pull $IMAGE:$TAG"
else
  echo "==> 仅本机构建完成(推送到仓库请加 --push)"
fi
