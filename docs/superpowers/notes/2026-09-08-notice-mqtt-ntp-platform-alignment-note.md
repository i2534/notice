# notice-mqtt 与 NTP workspace platform 对齐调查笔记

> 调查时间: 2026-09-08。记录「notice-mqtt 后端抽象能否配合 NTP 平台要求」的发现进程。
> 结论先行: 当前 MQTT 抽象**不能直接**配合 ntp workspace 的 platform 要求 —— 因为两者体系不同，
> 且有多条 NTP 全局硬约束冲突。若 simple-notice 独立自洽使用则已达标(验证全绿)。

## 1. 问题背景

- 用户问: 「当前完成的工作(notice-mqtt 后端抽象: rumqttc / rust-mqtt / WASM 可切换)能配合 workspace 下 platform 要求吗」
- 需要判断: simple-notice 的 MQTT 抽象是否符合 NTP polyrepo workspace 的构建 / 规范要求。

## 2. 决定性事实: 两者不在同一体系

- **simple-notice 链路**: 走 **ntp-ffi-protocol**(git 依赖,钉 tag `v0.0.5`, `ssh://ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`),由 `notice-ffi` / `notice-web` 用 UniFFI 0.31 手动导出。
- **ntp workspace 链路**: 走 **platform/ntp-sdk**(构建壳)+ **foundation/ntp-infra**(async-kit/network/cache/ffi/frame 等)+ **domain 仓库**(crates/facade+service+entity+foreign-trait, Service Scaffold / OpenSpec schema)。
- 证据:
  - `grep async-kit|ntp-infra|notice-mqtt` 在 ntp/workspace 零命中。
  - simple-notice 根目录无 `.ntp-*` 配置、无 ntp-sdk/ntp-infra 依赖。
  - 两者当前零关联。(注: ntp-infra 本地只签出 `crates/prelude` 聚合层, 真正 async-kit/network/ffi 源码在远程 `arch-platform/ntp/foundation/ntp-infra.git` branch develop)

## 3. 仓库与依赖路线图

```
simple-notice(独立 git)                             ntp workspace(polyrepo)
├─ core/notice-mqtt ── ntp-ffi-protocol(git, v0.0.5)  ├─ platform/ntp-sdk ── ntp-infra(git, develop)
│    └─ rumqttc-v5-next / rust-mqtt / tokio           │     └─ ffi/frame/network/gateway/logger/transmitter/cache
├─ core/notice-ffi ── UniFFI 0.31                     ├─ foundation/ntp-infra(本地仅 prelude 聚合)
└─ core/notice-web ── UniFFI 0.31                     └─ domain/<name>(未引入)

两者共享同一内源组织 ksogit.kingsoft.net/arch-platform/ntp/ (同级的 ntp-ffi 与 ntp-infra 两个 foundation),
但属于不同代际: ntp-ffi(旧 FFI 协议层) vs ntp-infra(新 async-kit/frame/ffi 生态)。
```

## 4. NTP 硬约束 vs 当前工作(冲突清单)

| NTP 约束 | 当前 notice-mqtt | 判定 |
|---|---|---|
| tokio-dependency: 仅 async-kit 可直接依赖 tokio, 其余禁 tokio:: | rumqtt 后端直接用 tokio(rt-multi-thread/net/time)+ crate::runtime().handle().block_on | 冲突 |
| third-party-dep-control: 非必要不引入三方库 | 新引入 rumqttc-v5-next / rust-mqtt / embedded-io-async / embedded-io-adapters / futures / web-sys 等 | 需 dep-governance; ntp network 已封装 WebSocket |
| wasm-compat: 走 wasm32-unknown-unknown, 优先复用跨平台抽象 | wasm 用 wasm32-unknown-unknown + web_sys WebSocket 直跑 rust-mqtt | 路线不同(ntp-sdk 走 UniFFI 生成绑定; rust-toolchain targets 仅 android/ios) |
| 架构分层/OpenSpec: domain 走 facade/service/entity + schema | simple-notice 扁平 core/* + 手动 uniffi 导出 | 不适配 |
| data-types/naming/ffi-conventions: 禁 u64/Arc<dyn Trait> 导出、FFI 前缀 | 当前未遵循 | 不适配 |
| workspace-immutable-layers: SDK 壳/骨架只读 | 与 ntp-sdk 无关 | 不涉及 |

## 5. 方向 2(作为 NTP 组件接入)的改造工作项

### 5.0 先定归属(岔路口)

| 归属 | 规范 | OpenSpec schema | 适用性 |
|---|---|---|---|
| A. foundation 基础库(进 ntp-infra) | ffi-conventions.mdc | infra-impl | MQTT 客户端是通用协议库, 被多端复用 → 更贴切 |
| B. 业务 domain(进 domain/*) | Service Scaffold: facade/service/entity/foreign-trait | arch-design | 推送规则/通知语义才在此层 |

> 倾向: notice-mqtt 本体 → foundation(A); 「推送业务」再作为 domain 建在其上。

### 5.1 依赖扭转(工作量最大)

- 删直接 tokio + 自建 RUNTIME/runtime()/专用线程 block_on → 换 async-kit 的 runtime/queue/channel/time/lock。
- native MQTT 走 async-kit / network crate, 不再裸 rumqttc + tokio。
- wasm WebSocket 从裸 web_sys 移入 network 的 wasm 适配层。
- 三方库管控: rust-mqtt/embedded-io-async/embedded-io-adapters/futures 走 dep-governance 评审或换等价实现。

### 5.2 WASM 路线改向(战略决策)

- 现状: wasm32-unknown-unknown 内直跑 rust-mqtt + web_sys。
- NTP: wasm 靠 UniFFI 生成 JS 绑定(bindings/src/index.web.ts), 逻辑在 Rust side。
- 大概率改成「Rust 侧跑 MQTT + UniFFI 桥给 wasm」, 而非浏览器直跑 → 行为/架构最大变化点。

### 5.3 架构组织 + FFI 规范

- foundation: 独立 crates/<mqtt> + #[final_export] facade; domain: facade/service/entity/foreign-trait。
- ffi-conventions: pub async fn、真实失败返 Result<T, Error>、值类型 record、禁 Arc<dyn Trait> 穿 FFI、枚举禁显式 discriminant。
- data-types: 禁 u64/u128/i128; MqttError → #[final_export(error)]; 连接状态事件 → #[final_export(with_foreign)]。
- naming-convention: ffi_setup!(prefix=...)、EventListener 名全局唯一。

### 5.4 OpenSpec 流程(硬门禁, 会推翻现有实现节奏)

- cd 目标仓 → openspec new change --schemas <infra-impl|arch-design> → 逐产物 openspec instructions 推进。
- MUST NOT 在 proposal/design 正式生成前写业务代码 → 已完成的抽象代码在意图层产物落地前不能直接进 NTP 仓, 需按 schema 重走。

### 5.5 测试与门禁

- unit-test-convention: /// 含「操作/预期」、// ============ Tests ============ 分隔、命名风格。
- wasm cargo check、ntp lint -- --changed / cargo xtask check、defender。

## 6. simple-notice 还能使用它吗?

**能, 但有一个前提 + 一处取舍。**

- 前提: 保留抽象与编译期 feature 切换(MqttBackend trait、SelectedBackend cfg、feature backend-rumqtt/backend-rustmqtt、门面 MqttClient API 不变)。让同一份源码同时服务 NTP 组件与 simple-notice。NTP 化应只换 runtime/网络/FFI 通路, 不推翻抽象。simple-notice 用 git 依赖引用改造后的 notice-mqtt, feature 各自选择。
- 取舍: runtime 语义。NTP 化后 runtime 归 async-kit, simple-notice 的自建 runtime()/专用线程 block_on 要移除。对外仍 async fn(门面不变), cli/server 调用方基本无感; 但 simple-notice 依赖树须能解析 async-kit(经 ntp-infra git 依赖)。

### 风险提醒

1. 若 NTP 化删除 rumqttc/tokio 后端(只留 async-kit + rust-mqtt), simple-notice native 后端换成 rust-mqtt, 需回归验证。
2. 若 wasm 走 UniFFI 桥, simple-notice 目前「浏览器内直连 MQTT」能力会变(改成经绑定向 FFI/连接), 需确认是否可取。
3. 两套 foundation 并存: simple-notice 现钉旧 ntp-ffi(v0.0.5), NTP 要求走新 ntp-infra。接入后 simple-notice 会同时挂两个不同代际的 NTP foundation, 需决定整体迁移到 ntp-infra 或双轨。

## 7. 待拍板 4 点

1. 归属: foundation(infra-impl) 还是 domain(arch-design)?
2. native 后端: 保留 rumqttc/tokio, 还是改成 async-kit + rust-mqtt?
3. wasm 预期: 浏览器直跑, 还是 UniFFI 桥接?
4. foundation 策略: simple-notice 是否整体从 ntp-ffi 迁到 ntp-infra?

---

> 该笔记为方向性调查记录, 未执行任何 NTP 侧改动。后续若推进方向 2, 需先就上述 4 点拍板, 再走对应 OpenSpec schema 流程。