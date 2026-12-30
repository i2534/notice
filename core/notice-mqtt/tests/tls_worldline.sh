#!/usr/bin/env bash
# 本地 mqtts + wss 证书世界线。
# 用法: bash core/notice-mqtt/tests/tls_worldline.sh up|down
# 前置: 本地 mochi broker 已在跑(server 目录 go run .):HTTP 9090 / TCP 9091 / WS 9092。
#
#   mqtts: 容器 alpine/socat 终止 TLS(@8883)→ 明文 TCP 127.0.0.1:9091
#   wss:   容器 caddy 终止 TLS(@8443,同一世界线 CA 证书)→ 按路径分流回源:
#             @api(path /api/* /messages* /metrics /webhook /api/clients) → HTTP 9090
#             其余(含 WS 升级 wss://localhost:8443/)                       → WS 9092
set -eo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DIR="$SCRIPT_DIR/.worldline"
ACTION="$1"
HTTP_PORT=9091   # 本地 mochi 明文 TCP 端口(如需改,直接改这里)
WS_PORT=9092     # 本地 mochi WebSocket 端口(Caddy 回源目标;如需改,同时改 Caddyfile)
API_PORT=9090    # 本地 mochi HTTP API 端口(Caddy 回源目标;如需改,同时改 Caddyfile)
TLS_PORT=8883    # mqtts 对外端口(如需改,直接改这里)
WSS_PORT=8443    # wss 对外端口(如需改,直接改这里)
mkdir -p "$DIR"

gen_certs() {
  # 三个产物缺一即重新生成:只查 ca.pem 会在 server.pem/server.key 缺失时把
  # 「证书不完整」误判为「就绪」,导致容器启动失败却报成功。
  if [ -f "$DIR/ca.pem" ] && [ -f "$DIR/server.pem" ] && [ -f "$DIR/server.key" ]; then return 0; fi
  openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -keyout "$DIR/ca.key" -out "$DIR/ca.pem" -subj "/CN=notice-worldline-ca" -addext "basicConstraints=critical,CA:TRUE"
  openssl req -newkey rsa:2048 -nodes -keyout "$DIR/server.key" -out "$DIR/server.csr" -subj "/CN=localhost"
  printf "subjectAltName=DNS:localhost,IP:127.0.0.1\n" > "$DIR/san.cnf"
  openssl x509 -req -in "$DIR/server.csr" -CA "$DIR/ca.pem" -CAkey "$DIR/ca.key" -CAcreateserial -out "$DIR/server.pem" -days 3650 -extfile "$DIR/san.cnf"
}

# 单端口 TCP 探活(connect 失败即返回非 0)。
port_listening() {
  (exec 3<>"/dev/tcp/127.0.0.1/$1") 2>/dev/null
}

# 轮询等待端口 LISTEN(最多 ~15s)。
wait_port() {
  local port="$1"
  for _ in $(seq 1 60); do
    if port_listening "$port"; then return 0; fi
    sleep 0.25
  done
  return 1
}

case "$ACTION" in
  up)
    gen_certs
    # 重建前先清旧容器(名字固定,避免 docker run 因重名失败)
    docker rm -f notice-worldline-wss >/dev/null 2>&1 || true
    docker rm -f notice-worldline-mqtts >/dev/null 2>&1 || true

    # ── mqtts:容器 socat 终止 TLS → mochi 明文 9091 ──
    # 宿主无 socat(实测 command -v socat = MISSING,只有 alpine/socat 镜像)→ 用容器跑
    docker run -d --name notice-worldline-mqtts --network host -v "$DIR":/certs:ro alpine/socat \
      OPENSSL-LISTEN:"$TLS_PORT",reuseaddr,fork,cert=/certs/server.pem,key=/certs/server.key,verify=0 TCP:127.0.0.1:"$HTTP_PORT" >/dev/null

    # ── wss:Caddy 终止 TLS(同一世界线证书),按路径分流回源 9090/9092 ──
    # 引号 heredoc('EOF'):内容原样落盘,证书用容器内路径 /certs/...;不展开宿主变量。
    cat > "$DIR/Caddyfile" <<'EOF'
{
    # 关闭自动 HTTPS:否则 :8443 站点会额外起一个 :80 的 HTTP->HTTPS 重定向监听,
    # 非 root 容器无权限绑定 :80,Caddy 直接启动失败(实测 Exited(1))。证书由下方 tls 显式指定。
    auto_https off
}
:8443 {
    tls /certs/server.pem /certs/server.key
    @api path /api/* /messages* /metrics /webhook /api/clients
    reverse_proxy @api 127.0.0.1:9090
    reverse_proxy 127.0.0.1:9092
}
EOF
    docker run -d --name notice-worldline-wss --network host \
      -v "$DIR":/certs:ro -v "$DIR/Caddyfile":/etc/caddy/Caddyfile:ro caddy:latest >/dev/null

    # ── 自检:两个容器都在跑(精确名匹配)**且** 8883/8443 都真在 LISTEN ──
    ok=1
    for name in notice-worldline-mqtts notice-worldline-wss; do
      docker ps --filter name="^${name}$" --format '{{.Names}}' | grep -qx "$name" \
        || { echo "FAIL: 容器 $name 未在运行" >&2; ok=0; }
    done
    wait_port "$TLS_PORT" || { echo "FAIL: mqtts $TLS_PORT 未 LISTEN" >&2; ok=0; }
    wait_port "$WSS_PORT" || { echo "FAIL: wss $WSS_PORT 未 LISTEN" >&2; ok=0; }
    if [ "$ok" -ne 1 ]; then
      { echo "===== docker ps -a ====="; docker ps -a; } >&2
      { echo "===== docker logs notice-worldline-mqtts ====="; docker logs notice-worldline-mqtts 2>&1 || true; } >&2
      { echo "===== docker logs notice-worldline-wss ====="; docker logs notice-worldline-wss 2>&1 || true; } >&2
      exit 1
    fi
    echo "mqtts 就绪: tls://127.0.0.1:$TLS_PORT   CA: $DIR/ca.pem"
    echo "wss   就绪: wss://localhost:$WSS_PORT/   CA: $DIR/ca.pem"
    ;;
  down)
    docker rm -f notice-worldline-wss >/dev/null 2>&1 || true
    docker rm -f notice-worldline-mqtts >/dev/null 2>&1 || true
    # 真停端口:容器移除后 8883/8443 不应再 LISTEN(brief 遗留的 socat.pid 分支已删)
    ok=1
    for p in "$TLS_PORT" "$WSS_PORT"; do
      for _ in $(seq 1 20); do port_listening "$p" || break; sleep 0.25; done
      if port_listening "$p"; then echo "FAIL: 端口 $p 仍被占用" >&2; ok=0; fi
    done
    [ "$ok" -eq 1 ] || exit 1
    echo "世界线已停(mqtts:$TLS_PORT / wss:$WSS_PORT 均已关闭)"
    ;;
  *)
    echo "用法: $0 up|down" >&2
    exit 2
    ;;
esac
