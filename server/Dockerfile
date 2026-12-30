# notice-server 镜像(多阶段构建)
#
# 构建前置:server/web/dist 必须已存在。
#   main.go 里有 `//go:embed web/dist/*`,缺少前端产物会直接编译失败(CI 里由 web-build 作业提供)。
#   首次构建或前端有改动时,用发布脚本一步到位:
#       ./server/scripts/release-image.sh
#   或手工:
#       cd server/web && npm ci && npm run build && cd .. && docker build -t notice-server:dev .
#
# 常用构建参数:
#   --build-arg VERSION=v1.0.0           注入 main.Version(镜像内 `notice-server --version` 可见)
#   --build-arg BUILD_TIME=...           注入构建时间,默认当前 UTC
#   --build-arg GOPROXY=...              Go 模块代理,默认 https://goproxy.cn,direct
#   --build-arg APK_MIRROR=...           apk 源,默认 mirrors.aliyun.com(官方 CDN 在 CN 实测 19s,阿里云 0.2s)
#
# 配置来源(优先级):命令行 -c/--config > CONFIG_PATH 环境变量 > 工作目录 ./config.yaml(挂载即生效) > 代码内置默认值
# 注意:镜像内**不**内置含密钥的 config.yaml,只放脱敏模板 config.example.yaml。

# ---------------- 构建阶段 ----------------
FROM golang:1.25-alpine AS builder

WORKDIR /src

ARG GOPROXY=https://goproxy.cn,direct
ENV GOPROXY=${GOPROXY}

# 先复制依赖清单,依赖不变时命中缓存
COPY go.mod go.sum ./
RUN go mod download

# 复制源码(.dockerignore 已排除 node_modules/generated/data/logs/config.yaml)
COPY . .

# 前端产物 fail-fast:缺少时给可读的提示,而不是抛出难懂的 embed 错误
RUN test -f web/dist/index.html || { \
      echo "ERROR: 缺少 server/web/dist —— main.go 的 //go:embed web/dist/* 需要前端产物"; \
      echo "       请先执行: cd server/web && npm ci && npm run build"; \
      exit 1; \
    }

ARG VERSION=dev
ARG BUILD_TIME=

# -trimpath + 静态链接:可复现、无 libc 依赖
RUN CGO_ENABLED=0 GOOS=linux go build \
      -trimpath \
      -ldflags="-s -w -X 'main.Version=${VERSION}' -X 'main.BuildTime=${BUILD_TIME:-$(date -u +%Y-%m-%dT%H:%M:%SZ)}'" \
      -o /out/notice-server .

# ---------------- 运行阶段 ----------------
FROM alpine:3.20

# 时区与根证书:CN 网络走阿里云镜像,海外构建可覆盖为 dl-cdn.alpinelinux.org
ARG APK_MIRROR=mirrors.aliyun.com
RUN sed -i "s|dl-cdn.alpinelinux.org|${APK_MIRROR}|g" /etc/apk/repositories \
 && apk add --no-cache ca-certificates tzdata \
 && rm -rf /var/cache/apk/*

# 非 root 运行(uid/gid 1000 与常见宿主用户一致;bind mount 时请保证宿主目录属主为 1000)
RUN addgroup -g 1000 -S notice \
 && adduser -u 1000 -S -G notice -s /sbin/nologin notice \
 && mkdir -p /app/logs /app/data \
 && chown -R notice:notice /app

WORKDIR /app

COPY --from=builder /out/notice-server /app/notice-server
# 仅内置脱敏模板;不要在这里 COPY config.yaml
COPY config.example.yaml /app/config.example.yaml

# 可挂载的数据/日志卷
VOLUME ["/app/data", "/app/logs"]

# 9090=HTTP/Webhook/Web 控制台, 9091=MQTT TCP, 9092=MQTT WebSocket
EXPOSE 9090 9091 9092

ARG VERSION=dev
LABEL org.opencontainers.image.title="notice-server" \
      org.opencontainers.image.description="轻量消息推送服务:MQTT Broker + Webhook + Web 控制台" \
      org.opencontainers.image.authors="i2534 <i2534@163.com>" \
      org.opencontainers.image.source="https://github.com/i2534/notice" \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.version="${VERSION}"

USER notice

# /health 无需鉴权;HTTP_PORT 被覆盖时这里跟着变
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD wget -q -O /dev/null "http://127.0.0.1:${HTTP_PORT:-9090}/health" || exit 1

# 不写死 -c:由 notice-server 自己按优先级探测配置;额外参数可直接追加(docker run <img> -c /etc/notice.yaml)
ENTRYPOINT ["/app/notice-server"]
