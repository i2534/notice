# core 依赖更新审计与升级(2026-09-24)

> 范围:`core/` workspace 的依赖。触发:用户「core 中看看上游的依赖有没有更新」→ 审计 → 按确认的
> 方案执行「组① 纯 patch 升级」与「组③ 逐个评估」(2026-09-24)。

## 0. 结论速览

| 对象 | 结论 |
|---|---|
| 内源上游 `ntp-ffi`(`core/Cargo.toml` pin `tag=v0.0.5`) | **无更新**:pin 的 commit `ab75e811` **就是上游 `develop` 当前 tip**;上游最高 tag 仍是 `v0.0.5`;仅 `master` 多一个 `Merge branch 'develop' into 'master'`(`git rev-list --count v0.0.5..master` = 1,`master..v0.0.5` = 0) |
| 开源上游 `i2534/notice` | **无新提交**(`upstream/main` = `d492379`,2026-08-26,本次 `git fetch upstream` 后不变);且上游**没有 `core/`**(唯一 Rust 清单是 `client/gui/tauri/Cargo.{toml,lock}`)⇒ 与本仓 core 不存在依赖同步关系 |
| crates.io 直接依赖 | 22 个中 13 个已最新;**已升**:`base64 0.22.1→0.23.1`、`tokio-tungstenite 0.24.0→0.30.0` + 18 个 patch 包;`rust-mqtt 0.6.0` **暂缓**;`wasm-bindgen` 家族 7 包**保持锁定**;`uniffi = "=0.31.0"` 不可单独升 |

两个附带事实(可用于修订旧文档):

1. 设计规格 §11 记的「上游 `ssh://git@ksogit.kingsoft.net/.../ntp-ffi.git` 对开发/CI 无读权限」**已过期** ——
   本次 `git ls-remote --tags/--heads` 实测 **rc=0 可读**(tags 与内源镜像同 commit)。
   即:以后核对真上游不再需要镜像中转。
2. `ntp-ffi` 自身 `Cargo.lock` 用 `uniffi 0.31.0` ⇒ core 的 `uniffi = "=0.31.0"` 是**成对约束**,单方面升级会与 facade 侧 ABI 不一致。

## 1. 组①:core patch 级升级(仅 `core/Cargo.lock`)

```bash
cd core
cargo update -p bitflags@2.13.1 -p camino@1.2.5 -p cc@1.4.4 -p cfg-if@1.0.4 -p crc32fast@1.5.1 \
  -p find-msvc-tools@0.1.11 -p indexmap@2.14.1 -p rustix@1.1.4 -p rustls@0.23.43 -p syn@3.0.4 \
  -p textwrap@0.16.2 -p thiserror@2.0.20 -p thiserror-impl@2.0.20 -p tokio-rustls@0.26.4 \
  -p unicode-ident@1.0.24 -p zerocopy@0.8.56 -p zerocopy-derive@0.8.56 -p zlib-rs@0.6.7
```

- 结果:18 包升级 + 新增传递包 `unicode-width 0.2.2`;`cargo update --dry-run` 残余**只剩 wasm-bindgen 家族 7 包**。
- **为何排除 wasm-bindgen 家族**(`js-sys`/`web-sys`/`wasm-bindgen`/`wasm-bindgen-futures`/`-macro`/`-macro-support`/`-shared`):
  `core/notice-mqtt/Cargo.toml` 注释的硬约束 —— 版本由 `core/Cargo.lock` 钉死以匹配本机/CI 的 `wasm-bindgen` CLI 0.2.118(见 CI `web-wasm-gen` 的 `cargo install wasm-bindgen-cli --version 0.2.118`);而 `client/cli` 的 lock 里已经是 0.2.127。
- 证据:`core/Cargo.lock` sha256 `a28380aa…` → `c16de641…`(56+/49−)。
- 组③ 之后的**最终** `core/Cargo.lock` sha256 = `a018cca2…`:由 manifest 驱动的最小重解析得到;
  以 `/tmp` 包清单快照逐行比对,**包名+版本集合与首轮验证版完全一致**(216 行,`diff` 为空),
  且提交前已在此状态**重跑整套验证**(24 个 ok 块 / 0 failed)。
- 降级审计:逐名比较 HEAD↔工作区,无真实降级(多版本 crate 如 `getrandom 0.2/0.3/0.4`、`syn 2/3`、`webpki-roots 0.26/1.0` 属集合内共存)。

## 2. 组③-1 `base64 0.22.1 → 0.23.1`(已升)

- 使用面极小:`core/notice-protocol/src/model.rs` 只有 `base64::engine::general_purpose::STANDARD.encode/decode` 两处 + `use base64::Engine`,
  且错误分支是 `Err(_)` ⇒ 不受 `DecodeError` 变体载荷变化影响。
- 探测:`cargo check -p notice-protocol --all-targets` → **EXIT=0,0 错误**(0.23 以增补为主:`STANDARD`/`Engine` 未变,加更多预设常量、更清晰的 `InvalidLastSymbol`、自定义填充)。
- ⚠️ 0.23 起 `default = ["std", "simd-unsafe"]`:`Simd` 引擎在 x86_64 用 AVX2、aarch64 用 NEON(unsafe),wasm 走标量回退。MSRV 1.71。
  因此本次必须补 **Android(aarch64)与 wasm32** 两个 target 的构建冒烟(见 §6)。
- 缓解选项(未采用):若不想引入默认 unsafe SIMD,可写 `base64 = { version = "0.23", default-features = false, features = ["std"] }`。

## 3. 组③-2 `tokio-tungstenite 0.24.0 → 0.30.0`(已升)

- 探测:`cargo check -p notice-mqtt --all-targets` → **2 个 E0308**,全在 `core/notice-mqtt/src/backend/ws_native.rs`:
  - `:74` 入站 `Message::Binary(Bytes)` 送进 `mpsc<Vec<u8>>` → 改为 `bytes.to_vec()`
  - `:108` 出站 `mpsc<Vec<u8>>` 送进 `Message::Binary(Bytes)` → 改为 `bytes.into()`
  (tungstenite 0.25 起把 `Message::{Text,Binary,Ping,Pong}` 载荷换成 `Utf8Bytes`/`Bytes`;其余我们用到的
  `connect_async_tls_with_config(request, None, false, Connector)`、`Connector::Rustls`、`accept_hdr_async`、feature 名 `rustls-tls-webpki-roots` 均未变;`Message::Text` 我们不用。)
- 依赖树变化(实测):新增 `rand 0.10.3`/`rand_core 0.10.1`/`sha1 0.11`/`digest 0.11`/`chacha20`/`const-oid`/`hybrid-array`/`block-buffer 0.12`/`crypto-common 0.2`;
  **移除 `thiserror 1.0.69`(及 impl)与 `utf-8 0.7.6`**。tungstenite 0.30 MSRV 1.85(本机 1.98)。
  另:0.25 起 `WebSocketConfig::read_buffer_size` 默认 128KiB(单连接内存增加;我们传 `None` 用默认)。
- 关键回归(`tests/tls_worldline.sh` + `--features test-tls-root`,容器 socat/caddy 终止 TLS):
  `mqtts_connects_and_receives` **ok**、`wss_connects_and_receives` **ok**(均**真跑**,日志有「注入 1 个测试信任根」);
  默认后端明文 ws 用例 `ws_transport_connects_and_receives` **ok**。

## 4. 组③-3 `rust-mqtt 0.5.1 → 0.6.0`:暂缓

探测(`cargo check -p notice-mqtt --all-targets`)→ **7 个编译错误**,全在 `core/notice-mqtt/src/backend/rustmqtt.rs`:

| 位置 | 错误 |
|---|---|
| `:242`/`:747` | `Client` 生命周期 1→2(新增 `'a`);泛型 6→9(新增 `MAX_USER_PROPERTIES`/`MAX_INCOMING_TOPIC_ALIASES`/`MAX_OUTGOING_TOPIC_ALIASES`,`MAX_SUBSCRIBES`→`SUBSCRIBE_MAXIMUM`) |
| `:403` | `Event` 枚举泛型 1→2(`MAX_USER_PROPERTIES`) |
| `:551` | `SessionExpiryInterval::Seconds` 由 `u32` 变 `NonZero<u32>` |
| `:406` | `TopicReference` 不再有 `as_ref`(改用 `NonZero<u16>` topic alias) |

编译错误只是表象,0.6.0 changelog(2026-09-22 发布)还有**行为级破坏**:`subscribe` 改收 `&SubscriptionOptions`、
`ConnectInfo`→`crate::client::event::Connected`、`Event::Duplicate` 内含 `Publish`、新增 `Event::PublishAborted`、
各 Ack 事件新增 `AckMode`、会话语义状态机重写、`Client::abort` 语义收紧、新增 user-property 协议校验。
本仓 actor 有 ~1500 行(native/wasm 两份重复),需逐条重审 ⇒ **等上游稳定一个版本,另开专项**。

## 5. 顺带修复:`backend-rumqtt` 下两个 transport 用例恒红(既有问题)

- 现象:CI `rust-kernel` job 的 `--no-default-features --features backend-rumqtt` 一跑就 `FAILED 7 passed; 2 failed`:
  `tls_transport_against_plaintext_broker_fails`、`ws_transport_connects_and_receives`。
- 根因(文档依据 `core/README.md`「客户端 MQTT 库统一约定」):**`backend-rumqtt` 忽略 `MqttConfig.transport`**,
  故 TLS 用例退化成明文 TCP 连接成功、WS 用例退化成明文拨 WS 端口报 `Connect` —— 这两个用例的语义对 rumqtt 后端不成立。
- A/B 归因(证明与依赖升级无关):新 lock 连跑两次与新 lock 切换回 `HEAD` 原 lock,结果**逐项相同**(均 7 passed/2 failed)。
- 修法:`core/notice-mqtt/tests/mqtt_integration.rs` 给这两个用例加 `#[cfg(feature = "backend-rustmqtt")]` + 注释。
  修后 rumqtt 一跑 `27 passed / 8 tests → 7 passed, 1 ignored, 0 failed` **EXIT=0**。

## 6. 验证矩阵(本次实际执行,全部通过)

```bash
cd core
cargo test  -p notice-protocol -p notice-mqtt --locked -- --test-threads=1          # EXIT=0
cargo test  -p notice-mqtt --no-default-features --features backend-rumqtt --locked -- --test-threads=1   # EXIT=0
cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings           # EXIT=0
cargo tree  -p notice-mqtt --no-default-features --features backend-rumqtt -i tokio-tungstenite  # 101=不含(rumqtt 路径干净)
cargo tree  -i aws-lc-rs                                                              # 101=不含
cargo build -p notice-protocol --target wasm32-unknown-unknown                        # EXIT=0
cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown       # EXIT=0
cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown  # EXIT=0
cargo test  -p notice-web --features ffi_uniffi --locked                              # EXIT=0
cargo test  -p notice-ffi --features ffi_uniffi --locked --lib --test ffi_connect_repro --test ffi_integration  # EXIT=0(需 broker)
bash tests/tls_worldline.sh up && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration \
  -- --test-threads=1 --nocapture && bash tests/tls_worldline.sh down                 # EXIT=0(mqtts+wss 真跑)
cargo test  -p notice-ffi --features ffi_uniffi --locked --test ffi_no_default_credential_dial   # EXIT=0(需 9091 空闲)
cd ../client/cli && cargo test --locked && cargo build --release --locked              # EXIT=0
```

汇总:24 个 `test result: ok` 块,**0 failed**。
本地 broker 用仓库内 `server`(mochi):`cd server && go build -o /tmp/notice-broker . && /tmp/notice-broker`(9090 HTTP / 9091 TCP / 9092 WS)。

### 6.1 `client/cli` 的 lock:必须最小重解析,禁止 `--precise` 硬推

```bash
cd client/cli && cargo metadata --format-version 1 >/dev/null   # 仅按 manifest 变化增量解析
cargo update -p rustls@0.23.43 -p tokio-rustls@0.26.4           # 再补 patch
```

反面教材(本次踩到并已回滚):在 cli 里跑 `cargo update -p base64 --precise 0.23.1` 会因某传递依赖需要 `base64 ^0.22`
触发**回退式重解析** —— `reqwest 0.12.28 → 0.12.2`、`hyper-rustls 0.27.9 → 0.26.0`、`rustls-webpki 0.103 → 0.102`、
`windows-sys 0.52 → 0.48`(205+/329−)。改用最小重解析后:reqwest 保持 0.12.28,`base64 0.22.1` 保留并**新增 0.23.1**(供 notice-protocol),
`tokio-tungstenite/tungstenite → 0.30`,仅 `rand 0.8`/`thiserror 1`/`utf-8` 等被清出。

## 7. 未验证 / 待办

- **Android release 产物未重建**:本次只做了 arm64-v8a 交叉编译冒烟,**未**跑 `client/android/build-all.sh`(APK 重新签名打包)与真机 E2E ⇒ 若要发布,需重跑 `BUILD_TYPE=release bash client/android/build-all.sh` 并按 RELEASE.md 流程替换产物。
- **CLI 交叉产物未重建**:只验证了 host `cargo build --release --locked`;linux-arm64/windows 产物需在发布时重建。
- `spike/` 不依赖 `core`,`client/android/ktgen` 是独立小 workspace ⇒ 两者的 lock 本次**未动**(无交集)。
- 文档里写死的旧版本号(如 `docs/superpowers/specs/2026-09-22-notice-client-tls-wss-transport-design.md` 与
  `docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md` 的 `tokio-tungstenite 0.24.0`)**按"dated 快照不改写"原则保留**,
  以本文为准(可复现命令见 §6)。
