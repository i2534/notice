# 客户端 TLS/WSS 传输 — spike 复跑留证与本地证书世界线

- 关联计划: `docs/superpowers/plans/2026-09-22-notice-client-tls-wss-transport.md` (Task 1)
- 关联 spec: `docs/superpowers/specs/2026-09-22-notice-client-tls-wss-transport-design.md` §5
- 记录日期: 2026-09-22
- 分支/worktree: `feat/tls-wss-transport` @ `.worktrees/tls-wss`,BASE = `5810ccc1b213bad01427c0182e1d8b1d50d5c96b`

本 note 由 Task 1 建立:① 落 Task 1 的编译门禁原始输出;② 固化 spec §5 的 spike 结论(仓库内原本无留证);③ 为 Task 6/8 预留本地证书世界线命令段(由 Task 6/8 填充实测输出)。

---

## 1. Task 1 编译门禁:命令与原始输出

运行环境(本机):`rustc 1.98.1 (48a229cea 2026-09-01)` / `cargo 1.98.1 (797e8a9bc 2026-08-05)`。
所有命令工作目录为 `core/`。cargo 通过 `~/.cargo/config` 的 `rsproxy.cn` 镜像解析 registry(所有命令均会打印 `/home/lan/.cargo/config is deprecated` 警告,与本次改动无关)。

依赖接线后 `core/Cargo.lock` 实际解析到:rustls **0.23.43**、tokio-rustls **0.26.4**、tokio-tungstenite **0.24.0** / tungstenite **0.24.0**、webpki-roots **0.26.11**、ring **0.17.14**(均为 brief 指定 semver 区间内的现成锁定版本;宿主 registry 无 0.23.45 等 spike 精确版本,按控制器裁决不改版本号绕过)。

### CMD1 — `cargo tree -i aws-lc-rs`(期望:未引入)

```console
$ cargo tree -i aws-lc-rs
warning: `/home/lan/.cargo/config` is deprecated in favor of `config.toml`
  |
  = help: if you need to support cargo 1.38 or earlier, you can symlink `config` to `config.toml`
error: package ID specification `aws-lc-rs` did not match any packages
### EXIT1=101
```

判定:**PASS** —— 默认图(notice-mqtt / backend-rustmqtt)不含 aws-lc-rs,rustls 走 ring。
补充(`cargo tree -p notice-mqtt -i aws-lc-rs`)同样报 `did not match any packages`。
注:workspace 的 `core/Cargo.lock` 内仍存在 aws-lc-rs 1.18.1(来自 `backend-rumqtt` 路径的既有 `rumqttc-v5-next → rustls` 默认特性),非本次接线引入。

### CMD2 — `cargo build -p notice-mqtt --no-default-features --features backend-rumqtt --locked`(期望:成功)

```console
$ cargo build -p notice-mqtt --no-default-features --features backend-rumqtt --locked
warning: `/home/lan/.cargo/config` is deprecated in favor of `config.toml`
  |
  = help: if you need to support cargo 1.38 or earlier, you can symlink `config` to `config.toml`
   Compiling jobserver v0.1.35
   Compiling dunce v1.0.5
   Compiling fs_extra v1.3.0
   Compiling pkg-config v0.3.34
   Compiling aws-lc-rs v1.18.1
   Compiling rustls v0.23.43
   Compiling futures-sink v0.3.34
   Compiling scopeguard v1.2.0
   Compiling futures-core v0.3.34
   Compiling openssl-probe v0.2.1
   Compiling memchr v2.8.3
   Compiling fixedbitset v0.5.7
   Compiling mqttbytes-core-next v0.34.0
   Compiling lock_api v0.4.14
   Compiling futures-util v0.3.34
   Compiling tokio-util v0.7.19
   Compiling rustls-native-certs v0.8.4
   Compiling cc v1.4.4
   Compiling spin v0.9.9
   Compiling flume v0.12.0
   Compiling serde_json v1.0.151
   Compiling cmake v1.0.58
   Compiling aws-lc-sys v0.45.0
   Compiling notice-protocol v0.1.0 (/home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-protocol)
   Compiling rustls-webpki v0.103.15
   Compiling tokio-rustls v0.26.4
   Compiling rumqttc-core-next v0.34.0
   Compiling rumqttc-v5-next v0.34.0
   Compiling notice-mqtt v0.1.0 (/home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-mqtt)
    Finished `dev` profile [unoptimized + debuginfo] target(s) in 13.45s
### EXIT2=0
```

判定:**PASS**。补充证据:`cargo tree -p notice-mqtt --no-default-features --features backend-rumqtt -i tokio-tungstenite` → `did not match any packages`(exit 101),说明本次新增的 4 个原生依赖未进入 rumqtt 路径。输出中的 `aws-lc-rs`/`cmake` 来自 `rumqttc-v5-next` 既有依赖,非新接线。

### CMD3 — `rustup target add wasm32-unknown-unknown`

```console
$ rustup target add wasm32-unknown-unknown
info: component rust-std for target wasm32-unknown-unknown is up to date
### EXIT3=0
```

判定:**PASS**(该 target 本机已安装)。

### CMD4 — `cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown`(期望:成功)

```console
$ cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown
warning: `/home/lan/.cargo/config` is deprecated in favor of `config.toml`
  |
  = help: if you need to support cargo 1.38 or earlier, you can symlink `config` to `config.toml`
   Compiling proc-macro2 v1.0.106
   Compiling unicode-ident v1.0.24
   Compiling quote v1.0.45
   Compiling wasm-bindgen-shared v0.2.118
   Compiling rustversion v1.0.23
   Compiling pin-project-lite v0.2.17
   Compiling futures-core v0.3.34
   Compiling memchr v2.8.3
   Compiling futures-sink v0.3.34
   Compiling cfg-if v1.0.4
   Compiling futures-io v0.3.34
   Compiling slab v0.4.12
   Compiling futures-task v0.3.34
   Compiling bumpalo v3.20.3
   Compiling once_cell v1.21.4
   Compiling serde_core v1.0.229
   Compiling autocfg v1.5.1
   Compiling serde v1.0.229
   Compiling zmij v1.0.23
   Compiling crc32fast v1.5.1
   Compiling thiserror v2.0.20
   Compiling adler2 v2.0.1
   Compiling embedded-io v0.7.1
   Compiling simd-adler32 v0.3.10
   Compiling serde_json v1.0.151
   Compiling const_fn v0.4.12
   Compiling heapless v0.9.3
   Compiling byteorder v1.5.0
   Compiling bytes v1.12.1
   Compiling itoa v1.0.18
   Compiling stable_deref_trait v1.2.1
   Compiling base64 v0.22.1
   Compiling futures-channel v0.3.34
   Compiling miniz_oxide v0.9.1
   Compiling hash32 v0.3.1
   Compiling embedded-io-async v0.7.0
   Compiling num-traits v0.2.19
   Compiling flate2 v1.1.10
   Compiling tokio v1.53.1
   Compiling wasm-bindgen v0.2.118
   Compiling syn v3.0.4
   Compiling syn v2.0.117
   Compiling rust-mqtt v0.5.1
   Compiling embedded-io-adapters v0.7.0
   Compiling futures-macro v0.3.34
   Compiling serde_derive v1.0.229
   Compiling thiserror-impl v2.0.20
   Compiling wasm-bindgen-macro-support v0.2.118
   Compiling futures-util v0.3.34
   Compiling wasm-bindgen-macro v0.2.118
   Compiling futures-executor v0.3.34
   Compiling futures v0.3.34
   Compiling js-sys v0.3.95
   Compiling chrono v0.4.45
   Compiling wasm-bindgen-futures v0.4.68
   Compiling web-sys v0.3.95
   Compiling notice-protocol v0.1.0 (/home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-protocol)
   Compiling notice-mqtt v0.1.0 (/home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-mqtt)
    Finished `dev` profile [unoptimized + debuginfo] target(s) in 13.88s
### EXIT4=0
```

判定:**PASS** —— 编译产物中未出现 rustls / tokio-rustls / tokio-tungstenite / webpki-roots,原生依赖未进 wasm。

### 附:Task 1 单测

```console
$ cargo test -p notice-mqtt --lib -- ring_provider_is_available
running 1 test
test backend::tls::tests::ring_provider_is_available ... ok
test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 10 filtered out; finished 0.00s
```

---

## 2. spec §5 spike 结论(原样固化,便于离线复核)

来源:spec §5「可行性依据(实测)」,spike 为一次性 crate `/tmp/ndk-spike`(版本/产物体积/符号数已由独立审核者复核)。

```text
rustc 1.98.0 / cargo-ndk 4.1.2 / NDK 27.1.12297006
rustls 0.23.45(default-features=false, ring) / tokio-rustls 0.26.5 / tokio-tungstenite 0.24.0
webpki-roots 0.26.11(+ 1.0.9,上游 semver-trick)
cargo ndk -t arm64-v8a build --release
产物 libndk_spike.so = 1,882,208 B;ELF64 aarch64;readelf -sW | grep -ci ring = 601
cargo tree -i aws-lc-rs → 不存在
```

要点:
- 版本:rustls 0.23.45 / tokio-rustls 0.26.5 / tokio-tungstenite 0.24.0 / webpki-roots 0.26.11(+ 1.0.9 上游 semver-trick,非冲突);无 aws-lc-rs。
- 产物:`libndk_spike.so` = 1,882,208 B;ELF64 aarch64;ring 符号计数 601。
- 工具链:rustc 1.98.0 / cargo-ndk 4.1.2 / NDK 27.1.12297006;`cargo ndk -t arm64-v8a build --release`。
- 可离线复核:体积/类型/符号数/Cargo.lock 可从 `/tmp/ndk-spike` 复现;11.40s 耗时不可离线复现。
- Task 1 本机复跑的编译门禁见 §1(宿主解析版本与 spike 容器缓存不同,已在 §1 标注差值)。

---

## 3. 本地证书世界线命令(Task 6/8 填充)

> 状态:**mqtts + wss 均已落地并实测通过**(Task 6 mqtts / Task 8 wss)。`core/notice-mqtt/tests/tls_worldline.sh` 现同时起 mqtts(8883,socat)与 wss(8443,Caddy 终止 TLS);`tests/tls_ws_integration.rs` 含 `mqtts_connects_and_receives` 与 `wss_connects_and_receives` 两条用例,另有 `tests/mqtt_integration.rs::ws_transport_connects_and_receives` 覆盖明文 ws(`ws://127.0.0.1:9092`)。

约定产物与端点(计划 Task 6/8):
- 脚本: `core/notice-mqtt/tests/tls_worldline.sh`(用法 `up|down`)
- CA 路径: `core/notice-mqtt/tests/.worldline/ca.pem`
- 端点: mqtts `tls://127.0.0.1:8883`(Task 6);wss `wss://localhost:8443/`(Task 8,Caddy 终止 TLS → 9092)

世界线注意(本机实测,2026-09-22):
- 宿主 **无 socat**(`command -v socat` = MISSING),`up` 用容器 `alpine/socat` + `--network host` 跑 `OPENSSL-LISTEN:8883,…,verify=0 TCP:127.0.0.1:9091`;脚本起服务后校验容器在跑,校验失败即 `exit 1`。
- `down` 显式 `docker rm -f notice-worldline-mqtts`(容器世界线没有 `socat.pid`)。
- 集成测试受 `#![cfg(feature = "test-tls-root")]` 门禁;就绪判定 = `ca.pem` 存在 **且** 8883 TCP 探活可达(`connect_timeout` 300ms);**探活 8883 不可达时**打印 SKIP 而非失败(与 `mqtt_integration.rs::broker_up()` 同口径)。不能只看 `ca.pem`:`down` 按设计不删证书(复用),只看文件会把「已停」误判为「就绪」而 FAIL。
- `NOTICE_TEST_TLS_ROOT_PEM` 指向世界线的 `ca.pem`(不是 `server.pem`);两条用例共用进程级 env,命令务必带 `-- --test-threads=1`。
- `server` 本地 broker 的 token = `notice123`,明文端口 9091。
- **wss(Task 8)**:Caddy 容器用同一世界线证书在 8443 终止 TLS,并按**路径分流**回源:
  `@api path /api/* /messages* /metrics /webhook /api/clients` → HTTP API `127.0.0.1:9090`;其余(含 WS 升级 `wss://localhost:8443/`)→ MQTT WS `127.0.0.1:9092`。Caddyfile 用**引号 heredoc** `<<'EOF'`(证书写容器内路径 `/certs/server.pem`/`/certs/server.key`,`-v "$DIR":/certs:ro`)。
- **Caddy 必须 `auto_https off`**:站点 `:8443` 会触发 Caddy 额外起一个 `:80` 的 HTTP→HTTPS 重定向监听;非 root 容器无权限绑定 `:80`,Caddy 直接 `Exited (1)`(首次实测的原始报错:`listening on :80: listen tcp :80: bind: permission denied`)。加全局 `{ auto_https off }` + 显式 `tls` 后正常。
- **wss 就绪判定**:`ca.pem` 存在 **且** 8443 TCP 探活可达(300ms,`wss_worldline_ca()` 自带,不依赖 mqtts 的 8883 探活);8883/8443 任一不足即 SKIP。
- `up` 自检:两个容器都在跑(**精确名匹配** `--filter name=^notice-worldline-\{mqtts,wss\}$`)**且** 8883/8443 都真在 LISTEN;失败即 dump `docker ps -a` + 两容器 `docker logs` 并 `exit 1`。`gen_certs` 校验 `ca.pem`/`server.pem`/`server.key` 三者齐全。`down` 移除两容器并校验两端口不再 LISTEN(brief 遗留的 `socat.pid` 分支已删)。

复跑命令(工作目录 `.worktrees/tls-wss`):

```bash
(cd server && go run . >/tmp/broker-t8.log 2>&1 &)   # 本地 mochi:HTTP 9090 / TCP 9091 / WS 9092
bash core/notice-mqtt/tests/tls_worldline.sh up
(cd core && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture)
bash core/notice-mqtt/tests/tls_worldline.sh down
```

### Task 6 实测输出(mqtts)

环境:分支 `feat/tls-wss-transport` @ `.worktrees/tls-wss`,HEAD `6779b57`;`rustc 1.98.1`。

#### ① 先 SKIP(世界线未起,`.worldline/ca.pem` 不存在)

```console
$ cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture
running 1 test
test mqtts_connects_and_receives ... SKIP: 世界线未就绪(先跑 tests/tls_worldline.sh up)
ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
### EXIT=0
```

#### ② 起世界线 + broker,然后 PASS

```console
$ bash core/notice-mqtt/tests/tls_worldline.sh up
...(openssl 生成密钥的自检输出略)...
Certificate request self-signature ok
subject=CN = localhost
mqtts 就绪: tls://127.0.0.1:8883   CA: /home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-mqtt/tests/.worldline/ca.pem
### UP_EXIT=0

$ docker ps --filter name=notice-worldline-mqtts --format "table {{.Names}}\t{{.Image}}\t{{.Status}}\t{{.Ports}}"
NAMES                    IMAGE          STATUS        PORTS
notice-worldline-mqtts   alpine/socat   Up 1 second

$ (exec 3<>/dev/tcp/127.0.0.1/8883) && echo "8883 OPEN"
8883 OPEN

$ cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture
running 1 test
test mqtts_connects_and_receives ... INFO: 已从 /home/lan/workspace/rust/simple-notice/.worktrees/tls-wss/core/notice-mqtt/tests/.worldline/ca.pem 注入 1 个测试信任根
ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.29s
### EXIT=0
```

#### ③ down 收尾(容器移除、8883 关闭)

```console
$ bash core/notice-mqtt/tests/tls_worldline.sh down
世界线已停
### DOWN_EXIT=0

$ docker ps -a --filter name=notice-worldline-mqtts --format "table {{.Names}}\t{{.Status}}"
NAMES     STATUS

$ (exec 3<>/dev/tcp/127.0.0.1/8883) || echo "8883 closed"
8883 closed
```

#### ④ 回归(mqtt_integration / clippy)

```console
$ cargo test -p notice-mqtt --test mqtt_integration -- --test-threads=1
test result: ok. 8 passed; 0 failed; 1 ignored; 0 measured; 0 filtered out; finished in 3.94s
### MQTT_EXIT=0

$ cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings
    Finished `dev` profile [unoptimized + debuginfo] target(s)
### CLIPPY_EXIT=0
$ cargo clippy -p notice-mqtt --features test-tls-root --all-targets -- -D warnings
    Finished `dev` profile [unoptimized + debuginfo] target(s)
### CLIPPY_TLS_EXIT=0
```

### Task 8 实测输出(wss)

环境:分支 `feat/tls-wss-transport` @ `.worktrees/tls-wss`;本地 broker `server`(`go run .`)HTTP 9090 / TCP 9091 / WS 9092;token `notice123`。

#### ① up(mqtts + wss 同时起,自检双端口)

```console
$ bash core/notice-mqtt/tests/tls_worldline.sh up
mqtts 就绪: tls://127.0.0.1:8883   CA: .../tests/.worldline/ca.pem
wss   就绪: wss://localhost:8443/   CA: .../tests/.worldline/ca.pem
### UP_EXIT=0

$ docker ps --filter name='^notice-worldline-mqtts$' --format 'table {{.Names}}\t{{.Image}}\t{{.Status}}'
NAMES                    IMAGE          STATUS
notice-worldline-mqtts   alpine/socat   Up 3 seconds
$ docker ps --filter name='^notice-worldline-wss$' --format 'table {{.Names}}\t{{.Image}}\t{{.Status}}'
NAMES                  IMAGE          STATUS
notice-worldline-wss   caddy:latest   Up 3 seconds

$ ss -ltnp | grep -E ':(8883|8443)\b'
LISTEN 0      5            0.0.0.0:8883       0.0.0.0:*    users:(("socat",pid=1967038,fd=6))
LISTEN 0      4096               *:8443             *:*    users:(("caddy",pid=1967107,fd=6))
```

#### ② Caddy 路径分流实证(8443,HTTPS)

```console
$ curl -s -o /dev/null -w 'HTTP %{http_code}\n' --cacert .../ca.pem https://localhost:8443/metrics
HTTP 401
认证失败                  # 命中 9090 HTTP API(token 鉴权),非 WS

$ curl ... https://localhost:8443/api/clients
HTTP 401
{"message":"认证失败","success":false}   # 命中 9090 HTTP API

$ curl ... https://localhost:8443/
HTTP 400
Bad Request               # 命中 9092 WS(非升级请求)
```

#### ③ 两条用例 PASS(含 WSS 首连时延)

```console
$ (cd core && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture)
running 2 tests
test mqtts_connects_and_receives ... INFO: 已从 .../ca.pem 注入 1 个测试信任根
ok
test wss_connects_and_receives ... INFO: 已从 .../ca.pem 注入 1 个测试信任根
WSS 首连时延: connect() 返回 135.0ms / 进入 Connected 135.0ms (wss://localhost:8443/)
ok

test result: ok. 2 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.52s
### EXIT=0
```

WSS **首连时延**(spec §6.2;从 `connect()` 调用到进入 `Connected` 状态):**135.0 ms**(首次实测);复跑一次为 **161.2 ms**。含 TCP + TLS(Caddy)+ WS 升级 + MQTT CONNECT/SUBACK 全程,本地回环。

#### ④ 明文 ws 用例(O4,9092)

```console
$ (cd core && cargo test -p notice-mqtt --test mqtt_integration -- --test-threads=1)
...
test ws_transport_connects_and_receives ... ok
test result: ok. 9 passed; 0 failed; 1 ignored; 0 measured; 0 filtered out; finished in 4.12s
### EXIT=0
```

#### ⑤ down(容器与双端口真停)

```console
$ bash core/notice-mqtt/tests/tls_worldline.sh down
世界线已停(mqtts:8883 / wss:8443 均已关闭)
### DOWN_EXIT=0

$ docker ps -a --filter name='^notice-worldline-mqtts$' --format 'table {{.Names}}\t{{.Status}}'
NAMES     STATUS
$ docker ps -a --filter name='^notice-worldline-wss$' --format 'table {{.Names}}\t{{.Status}}'
NAMES     STATUS

$ ss -ltnp | grep -E ':(8883|8443)\b' || echo '均无监听'
均无监听
```

#### ⑥ 内核门禁(Task 8 回收 dead_code allow 后)

```console
$ grep -rn 'Task 8 接线后回收' core/notice-mqtt/src   # 预期 6 处 → 0 处
(无输出)
$ cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings
Finished `dev` profile [unoptimized + debuginfo] target(s)
### CLIPPY_EXIT=0
$ cargo build -p notice-mqtt --no-default-features --features backend-rumqtt --locked
### RUMQTT_BUILD_EXIT=0
$ cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown
### WASM_BUILD_EXIT=0
```
