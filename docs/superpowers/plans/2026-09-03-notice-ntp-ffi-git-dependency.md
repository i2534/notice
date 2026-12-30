# ntp-ffi 依赖切换为内网 git tag Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把 `core/` workspace 对 `ntp-ffi-protocol` 的机器绑定 `path` 依赖替换为**内网 git tag**（`v0.0.5`），解锁完整的 workspace 构建与 CI 中 `notice-ffi` 检查，消除「本机绝对路径」这一可移植性隐患。

**Architecture:** 仅改依赖解析方式，不改任何业务代码。`ntp-ffi-protocol` 是 ntp-ffi 虚拟 workspace 的子目录成员（`crates/protocol/facade`），按官方集成方式用 `git = "…", tag = "v0.0.5"` 消费，按包名解析即可（无需 `package` 字段）；`notice-ffi` 现有 `ffi_uniffi` feature 与 v0.0.5 的 facade feature 直接对接，无需改动。

**Tech Stack:** Cargo（git dependency + `Cargo.lock`）、Rust（本地已验证 ≥1.98，ntp-ffi 自身 toolchain 为 1.94.0）、GitLab CI（rust 镜像）。

**Spec:** `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`（总体设计 §5 CLI/§11 依赖与跨实例权限）。本变更的**关键新事实与决策**记录在下方「关键决策与前提（已核实）」章节，因其未另建 spec。

## Global Constraints

- 版本钉死：`ntp-ffi-protocol = { git = "ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git", tag = "v0.0.5" }`（不可变 tag，可复现）。
- 不改 `notice-ffi` 的 feature 定义、`uniffi` 版本（`=0.31.0`，与 ntp-ffi 工作区一致）；不新增依赖。
- 不迁移 `spike/`：其独立 workspace，为 P0 一次性验证产物（已通过），不在发布路径，保持 `path` 依赖不动。
- CI 若启用 `notice-ffi`，rust 镜像定为 `rust:1.98`（= 本地已验证工具链 1.98.0，已编译通 ntp-ffi-protocol；ntp-ffi 自身 toolchain 为 1.94.0，作依赖 crate 时其 `rust-toolchain.toml` 不被 rustup 应用，故以本地验证版本为准）。
- 提交信息使用简体中文。

## 关键决策与前提（已核实，2026-09-03）

| # | 项 | 结论 |
|---|---|---|
| D1 | git URL | 用 **`ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`**（本机该仓库 origin，实测可达；与内源主仓同 host）。不用设计文档原写的 `ssh://git@ksogit.kingsoft.net/arch-platform/ntp/foundation/ntp-ffi.git`（实测该路径返回 "could not be found or no permission"）。 |
| D1b | tag | 用 **`tag = "v0.0.5"`**（已存在；`v0.0.5` 为 annotated tag，peel 后 commit `ab75e811`。设计文档要求「发布构建钉不可变 tag」）。 |
| D1c | feature 对接 | v0.0.5 tag 下 facade `Cargo.toml` 的 `ffi_uniffi` feature（依赖 `ntp-ffi-protocol-macros`/`ntp-ffi-core`/`dep:uniffi`）与 `notice-ffi` 现用法匹配；`notice-ffi` 无需改。uniffi 双方均钉 `=0.31.0`，启用 `ffi_uniffi` 后 feature 合并**仅引入** `wasm-unstable-single-threaded`（只影响 wasm32 target codegen，native 无影响）。 |
| D2 | CI rust 镜像 | `rust-kernel` 工况需启用 `notice-ffi`，镜像由 `rust:1.89` **抬到 `rust:1.98`**（= 本地已验证工具链 1.98.0，已编译通 ntp-ffi-protocol；ntp-ffi 自身 toolchain 为 1.94.0，但作依赖 crate 时其 `rust-toolchain.toml` **不被 rustup 应用**，故以本地验证版本为准）。仅抬升，不改变 `notice-protocol`/`notice-mqtt` 的既有检查逻辑。 |
| P1 | CI 前置（凭据） | CI runner 须能读 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`。该依赖经 **SSH**（`git@host:path` 形式）拉取，需 runner 侧**独立**的 SSH 凭据（deploy key / runner `~/.ssh` key/known_hosts），与主仓 clone 所用的 `CI_JOB_TOKEN`（HTTPS）**相互独立、不能复用**。本机 `git ls-remote` 成功仅证明 URL 与本地凭据有效，不代表 runner 就绪——见 Task 2 Step 3 前置确认。 |

> **风险消解**：设计文档 §11「跨 GitLab 实例依赖权限」风险——因为两个仓库实际**同在 `ksogitlab.kso.net`**，该**跨实例**风险消除（见 D1）；但仍需 runner 对 ntp-ffi 仓具备**独立 SSH 读权限**（见 P1，与主仓 clone 凭据相互独立）。

## 变更范围总览

| 文件 | 变更 |
|---|---|
| `core/Cargo.toml` | `ntp-ffi-protocol` workspace 依赖由 `path` → `git+tag`（D1/D1b）；更新上方注释 |
| `core/Cargo.lock` | 重新解析以反映 git 源（`ntp-ffi-protocol` 及其同仓依赖 `ntp-ffi-core`/`ntp-ffi-protocol-macros` 的来源一并由 path 变更为 `git+ssh://…?tag=v0.0.5#…`） |
| `.gitlab-ci.yml` | 头注释更新（不再是 path 局限；补 SSH 凭据前置）；`rust-kernel` 镜像 → `rust:1.98`（D2，=本地已验证）；检查补充 `notice-ffi`（`--features ffi_uniffi`） |
| `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md` | §1 仓库 URL 补注实际内源位置；§11 跨实例权限风险更新为「已确认同实例」 |

---

### Task 1: core/Cargo.toml 依赖切换 + lock 重解析 + 本地验证

**Files:**
- Modify: `core/Cargo.toml`（workspace.dependencies 的 `ntp-ffi-protocol` 一行及其上方注释）
- Modify: `core/Cargo.lock`（由 cargo 重解析生成）

**Interfaces:**
- Consumes: ntp-ffi 仓库 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git` 的 tag `v0.0.5`（`notice-ffi` 依赖链已在，无需新代码接口）。
- Produces: workspace 依赖 `ntp-ffi-protocol` 解析为 git 源（后续 Task 2/3 依赖 `cargo` 能于无 path 环境下解析）。

- [ ] **Step 1: 修改 `core/Cargo.toml` 依赖行与注释**

现内容（`core/Cargo.toml` 末尾）：

```toml
# 发布前再切换为 git tag 依赖;当前为内源 path 依赖
ntp-ffi-protocol = { path = "/home/lan/workspace/rust/ntp-ffi/crates/protocol/facade" }
uniffi = { version = "=0.31.0" }
```

替换为：

```toml
# ntp-ffi-protocol 钉内网 git tag v0.0.5(不可变,可复现);仓库与内源主仓同 host(ksogitlab.kso.net)。
# 升级跟随内部节奏手动改 tag;联调期如需可临时改 branch;勿回退为机器绑定 path 依赖。
ntp-ffi-protocol = { git = "ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git", tag = "v0.0.5" }
uniffi = { version = "=0.31.0" }
```

- [ ] **Step 2: 重新解析 lockfile**

Run:
```bash
cd core && cargo update -p ntp-ffi-protocol
```
Expected: `ntp-ffi-protocol` 重新解析，来源不再为 `path`。若 `cargo update -p` 未触发切换，改用 `cargo generate-lockfile` 全量重解；再无效则直接跑 Step 4 的 `cargo check -p notice-ffi --features ffi_uniffi` 让 cargo 自动按新 manifest 解析。

- [ ] **Step 3: 验证依赖来源为 git tag**

Run:
```bash
cd core && cargo tree -p notice-ffi -i ntp-ffi-protocol
```
Expected: 输出形如 `ntp-ffi-protocol v0.1.0 (git+ssh://ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git?tag=v0.0.5#…)`，**不含** `path`。注意 `v0.0.5` 是 annotated tag，lock 中 `#` 后记录的是 **peeled commit**（如 `ab75e811…`），以 lock 实际值为准。若显示 `path`，回退到 Step 2 重解并检查 Step 1 改动。

- [ ] **Step 4: 本地编译/测试/clippy 验证 notice-ffi（含 ffi_uniffi，与 CI 完全一致）**

Run:
```bash
cd core && cargo build -p notice-ffi
cd core && cargo check -p notice-ffi --features ffi_uniffi
cd core && cargo test -p notice-ffi --features ffi_uniffi
cd core && cargo clippy -p notice-ffi --all-targets --features ffi_uniffi -- -D warnings
```
Expected: 均通过。`cargo build -p notice-ffi`（不带 feature）先验证 git 依赖可拉取编译，且确认 `ffi_setup!` 等宏无需 `ffi_uniffi` 亦可编译；后三条带 `--features ffi_uniffi` 与 Task 2 的 CI 命令组合**完全一致**（把 CI 首跑风险前置到本地）。其中 `cargo test` 会编译 `tests/ffi_integration.rs`，broker 未运行时该测试**自身 SKIP**（`connect_timeout` 失败即 return，非 `#[ignore]`），故无 broker 也能通过。首次会拉取 ntp-ffi 仓库，依赖网络可达（本机已确认）。

- [ ] **Step 5: 回归验证 workspace 单元测试**

Run:
```bash
cd core && cargo test --workspace
```
Expected: 全部通过；依赖 broker 的契约/集成测试在无 broker 环境自动 `SKIP`（与既有 CI 口径一致）。

- [ ] **Step 6: 提交**

```bash
git add core/Cargo.toml core/Cargo.lock
git commit -m "chore(core): ntp-ffi-protocol 改为内网 git tag v0.0.5——消除机器绑定 path 依赖"
```

---

### Task 2: .gitlab-ci.yml 启用 notice-ffi 检查（含镜像抬升）

**Files:**
- Modify: `.gitlab-ci.yml`

**Interfaces:**
- Consumes: Task 1 产出的 git 源 `ntp-ffi-protocol`（CI 在无 path 环境下可解析）。
- Produces: CI `rust-kernel` 工况可覆盖 `notice-ffi`（受 P1 凭据前置约束）。

- [ ] **Step 1: 更新头注释**

现内容（`.gitlab-ci.yml` 顶部）：

```yaml
# 已知限制:core/notice-ffi 依赖本地 path 的 ntp-ffi-protocol(/home/lan/workspace/rust/ntp-ffi/...),
# CI 环境无该 path —— 内核检查暂覆盖 notice-protocol/notice-mqtt;
# 发布构建前需将 ntp-ffi 依赖切换为内网 git tag(见 core/Cargo.toml 注释)并配置拉取凭据。
```

替换为：

```yaml
# ntp-ffi-protocol 已钉内网 git tag v0.0.5(与内源主仓同 host ksogitlab.kso.net)。
# 前置:CI runner 需对 ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git 有 SSH 读权限
# (deploy key / runner SSH key),与主仓 clone 的 CI_JOB_TOKEN 相互独立,不能复用。
# notice-ffi 需 ffi_uniffi feature 才能全链编译;无 broker 时契约/集成测试自动 SKIP。
```

- [ ] **Step 2: 抬升 `rust-kernel` 镜像并补充 `notice-ffi` 检查**

现内容：

```yaml
rust-kernel:
  stage: check
  image: rust:1.89
  script:
    - cd core
    - cargo test -p notice-protocol -p notice-mqtt --locked
    - cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings
  # 注:契约/集成测试在无 broker 的 CI 环境自动 SKIP(半自动重连测试默认 #[ignore])
```

替换为：

```yaml
rust-kernel:
  stage: check
  image: rust:1.98   # = 本地已验证工具链(1.98.0,已编译通 ntp-ffi-protocol);本次为加 notice-ffi 由 1.89 抬升
  script:
    - cd core
    - cargo test -p notice-protocol -p notice-mqtt --locked
    - cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings
    - cargo test -p notice-ffi --features ffi_uniffi --locked
    - cargo clippy -p notice-ffi --all-targets --features ffi_uniffi -- -D warnings
  # 注:契约/集成测试在无 broker 的 CI 环境自动 SKIP(半自动重连测试默认 #[ignore])
```

- [ ] **Step 3: 确认 CI 对 ntp-ffi 仓库的 SSH 读权限（显式前置检查）**

本机只读校验 repo 可达（证明 URL 与**本地**凭据有效，不代表 runner 就绪）:
```bash
git ls-remote --tags ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git | grep v0.0.5
```
Expected: 输出含 `refs/tags/v0.0.5`（确认 URL 正确）。

**务必确认 runner 侧凭据**：`--locked` 的 git 依赖经 SSH 拉取，需 runner 有独立 SSH 读权限（deploy key / runner `~/.ssh` key / known_hosts），与主仓 clone 的 `CI_JOB_TOKEN` 相互独立。可在 runner 上执行 `git ls-remote --tags ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git` 验证；若失败，先在 GitLab 为 runner 配置 ntp-ffi 仓的读权限（或镜像 ntp-ffi 到内源并改 D1 URL），再跑 CI。

- [ ] **Step 4: 提交**

```bash
git add .gitlab-ci.yml
git commit -m "ci(kernel): 启用 notice-ffi 检查并抬升 rust 镜像至 1.98(本地已验证工具链)"
```

---

### Task 3: 回写设计文档（URL 现实化 + 风险消解）

**Files:**
- Modify: `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`

**Interfaces:**
- Consumes: D1（实际 URL）、P1 消解结论。
- Produces: 设计文档与实现一致，避免后续混淆。

- [ ] **Step 1: §1 仓库 URL 行补注**

现内容（§1）：

```md
- ntp-ffi 仓库:`ssh://git@ksogit.kingsoft.net/arch-platform/ntp/foundation/ntp-ffi.git`(金山内部;当前钉 `v0.0.5`,发布构建钉不可变 tag,联调期可钉 `develop`)
```

替换为（补注实际内源位置）：

```md
- ntp-ffi 仓库:`ssh://git@ksogit.kingsoft.net/arch-platform/ntp/foundation/ntp-ffi.git`(金山内部上游;当前钉 `v0.0.5`,发布构建钉不可变 tag,联调期可钉 `develop`)
  - **实际依赖用内源镜像**:`ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`(与内源主仓同 host,已实测可达;上游路径对开发/CI 无读权限,见 §11)
```

- [ ] **Step 2: §11 跨实例权限风险更新**

现内容（§11 风险表该行风险 + 对策）：

```md
| **跨 GitLab 实例依赖权限**:内源在 `ksogitlab.kso.net`,ntp-ffi 在 `ksogit.kingsoft.net` | M1 验证 CI/开发机对 ntp-ffi 仓库的拉取权限;必要时内源镜像 ntp-ffi 或在 CI 配置凭据 |
```

替换为：

```md
| ntp-ffi 拉取权限 | **已确认(2026-09-03)**:内源实际使用 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`(与内源主仓同 host,可行);上游 `ksogit.kingsoft.net` 路径对开发/CI 无读权限。原「跨实例」风险因此消除;仅需 CI runner 对上述内源 ntp-ffi 仓库有读权限(P1) |
```

- [ ] **Step 3: 提交**

```bash
git add docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md
git commit -m "docs(spec): 回写 ntp-ffi 实际内源 URL 与跨实例权限风险消解结论"
```

---

## Self-Review

**1. Spec coverage**：设计文档 §1「发布构建钉不可变 tag」+ §11「ntp-ffi 拉取权限/凭据」→ Task 1（依赖切 git tag）、Task 2（CI SSH 凭据前置 + 启用 notice-ffi）、Task 3（回写 URL + 消解跨实例风险）。§1 仓库 URL（与实际不符）→ Task 3 回写。无遗漏任务。

**2. Placeholder scan**：无 TBD/TODO；每个代码步骤均给出可执行的精确内容（TOML/YAML 全文、命令、预期输出）。

**3. Type/一致性**：
- D1 URL 与 Task 1 Step 1/2/3、Task 2 Step 1/3、Task 3 Step 1/2 全文一致（`ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`，tag `v0.0.5`）。
- D2 镜像 `rust:1.98` 在 Task 2 Step 2 与 Global Constraints 一致。
- 变更范围总览的表与各 Task 的 Files 一致（`core/Cargo.toml`、`core/Cargo.lock`、`.gitlab-ci.yml`、设计文档）。
- `spike/` 范围外：Global Constraints 与变更范围总览均已注明。

**已知待审项/外部依赖（提前说明，不阻塞）**：
- Task 2 是否新增 `notice-ffi` 检查（`cargo test -p notice-ffi --features ffi_uniffi`）→ 取决于 P1（CI runner 对 ntp-ffi 仓的 SSH 读权限）；若暂不想在 CI 追回测试，可只保留镜像抬升 + 注释更新，把 `notice-ffi` 两条命令注释为后续启用。
- **唯一无法在本仓库内消除的外部依赖**：CI runner 对 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git` 的 **SSH 读权限**（见 P1 / Task 2 Step 3）。本机已确认 URL 与 tag 有效，但 runner 侧凭据需在执行时实测确认。
- D2 已定为 `rust:1.98`（= 本地已验证 1.98.0），消除 1.94 与本地 1.98 的编译能力不确定性。

## Execution Handoff

计划已保存至 `docs/superpowers/plans/2026-09-03-notice-ntp-ffi-git-dependency.md`。确认后二选一执行：

1. **Subagent-Driven（推荐）** —— 每任务一个 fresh subagent，任务间两段审查，快速迭代。
2. **Inline Execution** —— 本会话内按 checkpoints 批量执行。

（当前为待审状态：**未执行任何代码改动**，仅新增本计划文件。）
