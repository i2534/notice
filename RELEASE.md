# RELEASE.md — Notice 发布手册(本机自建产物)

> 本仓是 `i2534/notice` 的**硬分叉**,发布链路与上游**完全脱钩**:
> 文件(server/CLI 二进制 + APK)发到**内源 GitLab** 的 Release(通用包注册表托管文件);
> 容器镜像发到 `ghcr.io/i2534/simple-notice`。tag 序列**从 v1.0.0 另起**。

## 1. 为什么没有平台 CI

| 事实 | 证据 |
|---|---|
| 内源 GitLab 该项目**从未有 Runner 领取过作业** | 31 条流水线 / 137 个作业,有 runner 的作业数 = 0;34 个失败作业全部 `stuck_or_timeout_failure`;`#26364` 的 `web-build` `started_at=null`、`runner=null`、trace 0 字节 |
| 作业卡死后下游被跳过 | `build` 阶段 2 个作业失败 → `check` 阶段 4 个作业 `skipped`(表现为"全部失败") |
| 不是本仓独有 | 同实例 `inner-source/individual/qt/qtbase` 等项目的作业同样 `stuck_or_timeout_failure(runner=none)` |
| 账号权限不够自行配置 | 项目 `group_access=30(Developer)`;`/-/settings/ci_cd` 404、`/api/v4/projects/20518/runners` 403;`/api/v4/runners` = `[]` |
| 公网 CI 也建不了核心产物 | `core/Cargo.toml:16` 把 `ntp-ffi-protocol` 钉在内网 git;`client/android/ktgen/Cargo.toml:14` 是本机绝对路径依赖;`build-all.sh` 要求宿主 `~/.ssh` 能访问内网 git |

**已处置(2026-09-23)**:`.gitlab-ci.yml` 顶部加了 `workflow: rules: - when: never` 停用流水线
(6 个 job 定义保留;将来有 Runner 时删掉该段即可恢复)。结论:发布走**本机构建 + 半自动发布**。

## 2. 产物矩阵

| 产物 | 文件名 | 平台 | 构建方式 |
|---|---|---|---|
| server | `notice-server-<ver>-<goos>-<goarch>[.exe]` | linux/darwin × amd64/arm64、windows-amd64 | 本机 `go build`(CGO_ENABLED=0,纯 Go) |
| cli | `notice-cli-<ver>-<os>-<arch>[.exe]` | linux-amd64、linux-arm64、windows-amd64 | 本机 cargo / cross-rs 容器(arm64)/ LLVM-mingw(Windows),见 §3.1 |
| android | `notice-android-<ver>.apk` | arm64-v8a(已签名) | `client/android/build-all.sh`(容器交叉编译 + gradle + apksigner 校验) |
| image | `ghcr.io/i2534/simple-notice:<ver>` 与 `:latest` | linux/amd64 | `server/scripts/release-image.sh`(含起容器冒烟) |
| 校验 | `SHA256SUMS` | — | 脚本自动生成,并随包上传 |

### 2.1 体积优化(2026-09-23,B 方案,实测)

动机:`dist/` 下发产物 123.5MB,其中 APK 内部 17.5/17.9MB 是 Stored(0% 压缩)、CLI 未 strip(带 .symtab)。

| 产物 | v1.0.0 | v1.0.1 | 变化 | 手段 |
|---|---|---|---|---|
| server linux-amd64 | 16.08MB | 4.65MB | -71% | UPX |
| server linux-arm64 | 15.07MB | 3.87MB | -74% | UPX |
| server windows-amd64 | 16.44MB | 4.48MB | -72% | UPX |
| server darwin-amd64 / arm64 | 16.41 / 15.46MB | 不变 | 0% | **不压**(见下) |
| cli linux-amd64 / arm64 / windows | 8.67 / 8.41 / 8.21MB | 3.28 / 2.88 / 2.91MB | -62~-66% | `[profile.release]` |
| android APK | 18.79MB | 4.06MB | -78% | R8 + dex/.so 压缩 |
| **合计** | **123.5MB** | **58.0MB** | **-53%** | |

**server → UPX**(`scripts/release.sh` 内置,`--no-upx` / `UPX_ENABLE=0` 关闭):`upx --best --lzma` + `upx -t` 校验。
平台白名单**只压 linux-amd64 / linux-arm64 / windows-amd64**,darwin 跳过,原因(实测):
- UPX 4.2.4 直接拒绝 Mach-O:`CantPackException: macOS is currently not supported`;
- 即便 `--force-macos`:darwin-arm64 带 Go 写入的 ad-hoc 代码签名(`LC_CODE_SIGNATURE`,119954 字节),重写文件必然破坏签名 → Apple Silicon 上无法启动。
UPX 后必须真跑:linux-amd64 本机执行 `--version` + 起服务打 `/health`、`/webhook`;windows-amd64 在 win10 VM 上执行 `--version`;
linux-arm64 已在 **Raspberry Pi 4(aarch64,Debian,kernel 6.12)上真机跑通**:
`ssh pi` 拷过去后 `notice-server-v1.0.1-linux-arm64 --version` 正常、起服务 `/health`=200、`/webhook`=200 `{"success":true}`,RSS 18.9MB;`notice-cli-v1.0.1-linux-arm64 --version` → `notice-cli v1.0.1`。
注意:`wine 6.0.3` 跑不了现代 Go 产物(连**未 UPX** 的同版二进制也报 `bcryptprimitives.dll not found`),所以本机 wine 不能作为 windows 产物的验证手段。

**cli → `[profile.release]`**(`client/cli/Cargo.toml`):`strip="symbols"` + `lto=true` + `codegen-units=1` + `opt-level="z"` + `panic="abort"`。
CLI 无 `catch_unwind`(已 grep 确认),`panic="abort"` 只影响展开表;`opt-level="z"` 以少量运行速度换体积。
Windows 产物额外走 `scripts/win-linker-wrapper.sh`(静态链接 libunwind,2.91 → 2.95MB,+1.3%),否则会依赖没随包发布的 `libunwind.dll` —— 原因与修法见 §8.2。

**APK → R8 + 压缩**(`client/android/app/build.gradle.kts` + `proguard-rules.pro`):
- `isMinifyEnabled = true` / `isShrinkResources = true`:dex 从 11.15MB 降到 2.13MB(单一 `classes.dex`);
- `packaging { dex { useLegacyPackaging = true } jniLibs { useLegacyPackaging = true } }`:AGP 默认 dex 不压缩、且 `extractNativeLibs=false` 让 .so 也不能压缩(这就是"看起来没压缩"的原因);
  开了之后 AGP 自动把 `android:extractNativeLibs` 改成 `true`(构建后用 `aapt2 dump xmltree` 复核),`.so` 与 dex 走 deflate;
- 代价:安装时解压 .so 到 `/data`(+5.3MB 内部存储)、启动时解压 dex(首启略慢);
- R8 keep 规则覆盖 JNA / uniffi 回调 / native 方法名 / Room;改动后**必须真机 E2E**(见 `client/AGENTS.md` §11)。

## 3. 前置条件

- **本机**:docker 守护进程可用;`go`、`cargo`、`rustup`、`curl`;`docker login ghcr.io`(推镜像用)。
- **内源 token**:`GITLAB_TOKEN_FILE` 指向的文件,默认依次找 `~/.config/simple-notice/gitlab-token`、`~/workspace/rust/ntp/token`;scope 需 `api`。
  解析规则:**忽略注释行、剥掉行内 `#` 注释与首尾空白,取最后一个非空行** —— 所以文件可以写成"注释行 + token 行",token 后面也能跟说明文字。
- **Android**:`client/android/release.keystore` + `client/android/key`(均 gitignore,本机存在);本机 `ntp-ffi` 检出(默认 `/home/lan/workspace/rust/ntp-ffi`,可用 `NTP_FFI_DIR` 覆盖);镜像 `notice-android-rust-builder:latest`。
  签名证书:«BT»CN=Simple Notice, O=zhengleilei«BT» / SHA-256 «BT»4386ad28…4389«BT»(详见 §8.3);构建脚本会校验指纹,
  不一致直接失败(期望值可用 «BT»NOTICE_APK_CERT_SHA256«BT» 覆盖)。
- **CLI 交叉**:脚本自动执行 `rustup target add aarch64-unknown-linux-gnu x86_64-pc-windows-gnullvm`;首次会拉 `ghcr.io/cross-rs/aarch64-unknown-linux-gnu:latest`(约 1.3GB)并下载 LLVM-mingw(约 80MB xz),之后走 `dist/.cache/` 复用。
- **工作区干净**:脚本默认拒绝在有未提交改动时发布(`--allow-dirty` 可跳过)。

### 3.1 CLI 交叉编译机制(实测,含踩过的坑)

**linux-arm64** — cross-rs 工具链镜像 + 挂载宿主 rust 工具链(该镜像**只有交叉工具链、没有 rust**):

```bash
docker run --rm \
  -v <repo>:/repo -w /repo/client/cli \          # 整仓挂载:CLI 的 path 依赖在 ../../core/*,只挂 crate 目录会找不到
  -v dist/.cache/cargo:/cache/cargo \            # CARGO_HOME(容器内 static.crates.io 不通,脚本预置 rsproxy 镜像配置)
  -v dist/.cache/target:/cache/target \
  -v ~/.cargo/bin:/cargo-bin:ro -v ~/.rustup:/usr/local/rustup:ro \
  -e PATH=/cargo-bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  -e CARGO_HOME=/cache/cargo -e RUSTUP_HOME=/usr/local/rustup \
  -e NOTICE_CLI_VERSION=<ver> \
  ghcr.io/cross-rs/aarch64-unknown-linux-gnu:latest \
  cargo build --release --locked --target aarch64-unknown-linux-gnu
```

**windows-amd64** — 宿主直接编译,LLVM-mingw 提供 clang/sysroot/dlltool,target 用 `x86_64-pc-windows-gnullvm`:

```bash
LLVM=dist/.cache/toolchain/llvm-mingw-20260922-msvcrt-ubuntu-22.04-x86_64
PATH="$LLVM/bin:$PATH" \                                        # rustc 会调 x86_64-w64-mingw32-dlltool
CARGO_TARGET_X86_64_PC_WINDOWS_GNNULLVM_LINKER="$LLVM/bin/x86_64-w64-mingw32-clang" \
CC_x86_64_pc_windows_gnullvm="$LLVM/bin/x86_64-w64-mingw32-clang" \
AR_x86_64_pc_windows_gnullvm="$LLVM/bin/llvm-ar" \
RANLIB_x86_64_pc_windows_gnullvm="$LLVM/bin/llvm-ranlib" \
cargo build --release --locked --target x86_64-pc-windows-gnullvm
```

试过但**不可行**的做法(别再走一遍):

| 做法 | 结果 |
|---|---|
| `cross`(cargo 子命令) | 只挂 **crate 目录**,CLI 的 `../../core/notice-mqtt` 在挂载外 → `failed to find a workspace root` |
| `rust:1.98` 容器 + `apt-get install gcc-aarch64-linux-gnu` | 本网络 `deb.debian.org` **不通**(curl 000) |
| 直接 `docker run ghcr.io/cross-rs/<target> cargo ...` | 该镜像不含 rust(PATH 无 cargo)→ `exec: "cargo": executable file not found` |
| Windows 用 cross-rs 镜像(mingw-w64 **GCC 7.3**) | `libws2_32.a` 缺 `GetHostNameW` → `undefined reference` |
| Windows 用宿主 mingw + `x86_64-pc-windows-gnu` | `dlltool` 不在 PATH;补上后 LLVM-mingw 仍缺 GCC 运行时(`-lgcc`/`-lgcc_eh`) |
| 最终:LLVM-mingw + `x86_64-pc-windows-gnullvm` | ✅ `PE32+ x86-64`(compiler-rt,不需要 libgcc) |

两个环境坑:本机 docker 是 **rootless**(容器内 root = 宿主 lan,不能加 `--user`);容器内 crate 下载需 rsproxy 镜像配置(脚本自动生成)。

## 4. 用法

```bash
# dry-run:只构建到 dist/<ver>/,不推送、不写远端
scripts/release.sh --version v1.0.1

# 只出一部分产物
scripts/release.sh --version v1.0.1 --only server,cli
scripts/release.sh --version v1.0.1 --only image

# 正式发布:推 GHCR 镜像 + 上传内源包注册表 + 建/更新 GitLab Release
scripts/release.sh --version v1.0.1 --push

# 产物已构建好、只想重发(不重建)
scripts/release.sh --version v1.0.1 --publish-only --push

# tag 指向别的分支(默认 master)
scripts/release.sh --version v1.0.1 --push --ref main
```

产物落在 `dist/<ver>/`,构建缓存落在 `dist/.cache/`(都被 `.gitignore` 忽略)。

## 5. 发布到内源 GitLab 做什么

```text
PUT  /api/v4/projects/20518/packages/generic/simple-notice/<ver>/<file>   # 逐个上传(含 SHA256SUMS)
GET  /api/v4/projects/20518/repository/tags/<ver>                        # 不存在则
POST /api/v4/projects/20518/repository/tags?tag_name=<ver>&ref=master    # 建 tag
POST /api/v4/projects/20518/releases                                      # 建 Release,assets.links 指向上面各文件
PUT  /api/v4/projects/20518/releases/<ver>                                # Release 已存在(409)时改走这个更新描述
```

- Release 页面:`https://ksogitlab.kso.net/inner-source/individual/simple-notice/-/releases/<ver>`
- 包页面:`…/-/packages`;文件也在包注册表里,Release 只是索引。
- **下载**:浏览器(已登录内网 GitLab)直接点;命令行加 `-H "PRIVATE-TOKEN: <token>"`。
- ⚠️ 脚本对 HTTP ≥ 400 **会直接失败**(早期版本用 `curl` 的退出码判断,遇到静默 401 会"假成功"——已修)。
- **重复运行 `--push` 的行为(实测)**:通用包注册表**不支持覆盖**,同名文件再传一次就多一行 → 包页面显示重复行;
  **下载 URL 始终给最新那份**(v1.0.0 覆盖 APK、v1.0.1 二次上传都做过回下载 sha256 比对)。清理重复行需要 **Maintainer 及以上**权限(`DELETE /packages/:id/package_files/:fid` 对 Developer 是 403)。
  所以:产物备齐后**只跑一次 `--push`**;`--publish-only` 也会重传全部文件,不能当"只补一个文件"用。
- ⚠️ **`--publish-only` 不推镜像(2026-09-24 实测,v1.0.2 首次踩到)**:镜像推送只发生在 `build_image()` 里(`--push` 时才给 `release-image.sh` 追加 `--push`),
  而 `--publish-only` 会跳过**全部**构建函数 ⇒ 只发 GitLab 文件/tag/Release,**GHCR 镜像停留在旧版本且不报错**。
  补推镜像的正确做法:`scripts/release.sh --version <ver> --only image --push` —— 但注意它的 `--push` 会**再次调用 `publish_gitlab` 重传全部文件**
  (v1.0.2 因此出现"每文件 2 条"的重复行);若只想推镜像、不碰注册表:
  `cd server && IMAGE=ghcr.io/i2534/simple-notice bash scripts/release-image.sh --tag <ver> --push`。
- **Release 已存在时**:`POST /releases` 返回 409,脚本会自动改走 `PUT /releases/<ver>` 更新描述与资产链接。
  (2026-09-23 修:此前 `gitlab_curl_fail` 遇错即 `die` 退出,`if ! …; then PUT …` 的兜底是死代码 → 重复发布时会以 `ERROR: POST /releases 失败(HTTP 409)` 结束,描述也刷不新。)

## 6. 校验

```bash
cd dist/v1.0.1 && sha256sum -c SHA256SUMS              # 本地完整性
./notice-cli-v1.0.1-linux-amd64 --version              # CLI 版本注入
docker run --rm ghcr.io/i2534/simple-notice:v1.0.1 --version

# 内源回下载比对(端到端)
TOK=$(grep -v '^\s*#' ~/workspace/rust/ntp/token | grep -v '^\s*$' | tail -1)
curl -s -H "PRIVATE-TOKEN: $TOK" -o /tmp/x \
  "https://ksogitlab.kso.net/api/v4/projects/20518/packages/generic/simple-notice/v1.0.1/notice-android-v1.0.1.apk"
sha256sum /tmp/x dist/v1.0.1/notice-android-v1.0.1.apk   # 两者应一致
```

APK 签名:构建脚本内部已用 `apksigner` 校验指纹(本机证书 SHA-256 `4386ad28…4389`,与 `client/AGENTS.md` §11 一致)。

体积优化后的额外校验(2026-09-23 B 方案):

```bash
file dist/v1.0.1/notice-server-v1.0.1-linux-amd64      # UPX 后仍是可执行;size 应从 16.1MB 降到 ~4.6MB
upx -t dist/v1.0.1/notice-server-v1.0.1-linux-arm64    # arm64 本机跑不了,至少校验完整性
dist/v1.0.1/notice-server-v1.0.1-linux-amd64 --version # linux 本机必须真跑
AUTH_TOKEN=t HTTP_PORT=19090 dist/v1.0.1/notice-server-v1.0.1-linux-amd64 &   # 起服务打 /health 更稳
file dist/v1.0.1/notice-cli-v1.0.1-linux-amd64         # 应显示 "stripped"
BT=~/Android/Sdk/build-tools/35.0.0
$BT/aapt2 dump xmltree --file AndroidManifest.xml dist/v1.0.1/notice-android-v1.0.1.apk | grep extractNativeLibs
#   ↑ 必须是 true(压缩 .so 的前提);unzip -v 里 classes.dex / lib/*.so 应从 Stored 变 Defl:N
$BT/apksigner verify --print-certs dist/v1.0.1/notice-android-v1.0.1.apk
```

**windows 产物的运行验证必须在 win10 VM 上做**(本机 wine 6.0 跑不了现代 Go 产物):

```bash
scp -P 2222 -i ~/.ssh/id_ed25519 dist/v1.0.1/notice-server-v1.0.1-windows-amd64.exe lan@127.0.0.1:C:/Users/lan/
ssh -p 2222 -i ~/.ssh/id_ed25519 lan@127.0.0.1 'cmd /c "C:\Users\lan\notice-server-v1.0.1-windows-amd64.exe --version"'
```

## 7. 回滚

- 镜像:重新 `scripts/release.sh --version <上一个可用版本> --only image --push`(脚本打 `<ver>` 与 `:latest` 两个 tag)。
- 文件/Release:`DELETE /api/v4/projects/20518/releases/<ver>` 删 Release;包在包注册表页面单独删。
- 部署侧只认镜像 tag,回滚 = 把容器指回上一个 tag。

## 8. 已知限制

1. **CLI 没有 macOS 产物**:本机无 Apple SDK / osxcross(server 的 darwin 二进制走 Go 交叉,不受影响)。
2. **Windows CLI 曾经在真 Windows 上跑不起来 —— 已修(2026-09-23,v1.0.1 起)**
   - 现象:`notice-cli-*-windows-amd64.exe` 的 PE 导入表里有 `libunwind.dll`(LLVM-mingw 运行时,没随包发布),干净 win10 上启动即 `0xC0000135 STATUS_DLL_NOT_FOUND`(win10 VM 实测 `exit=-1073741515`)。v1.0.0 与 v1.0.1 初版都一样 → **不是体积优化引入的**。
   - 原因:rustc 给 gnullvm 的晚链接参数带 `-lunwind`,而 LLVM-mingw 的 `lib/` 里同时有 `libunwind.dll.a`(导入库)与 `libunwind.a`(真静态库),ld 优先命中前者。
   - 修法:`scripts/win-linker-wrapper.sh` 把参数里的 `-lunwind` 换成静态 `libunwind.a`,再用 `cargo --config 'target.x86_64-pc-windows-gnullvm.linker="…"'` 挂上。
     **注意**:`CARGO_TARGET_X86_64_PC_WINDOWS_GNNULLVM_LINKER` 环境变量实测**不生效**(`cargo build -v` 里没有 `-C linker=`,包装脚本调用次数=0),必须用 `--config`;旧脚本能构建成功只是因为 PATH 里也有 clang 兜底。
   - 效果:导入表只剩系统 DLL(ADVAPI32/api-ms-win-core-synch-l1-2-0/bcrypt/bcryptprimitives/KERNEL32/msvcrt/ntdll/ws2_32),体积 2,912,256 → 2,949,120 字节(+1.3%),仍是单文件。
   - 验证:win10 VM 上 `notice-cli-v1.0.1-windows-amd64.exe --version` → `notice-cli v1.0.1`;`send --server https://9e6.myds.me:7777 …` 实际推送成功(服务端 `/messages` 查到该条)。
   - 备选方案(未采用):① 把 `libunwind.dll` 与 exe 一起发(变成两个文件,已验证可行);③ 换 `x86_64-pc-windows-gnu` + GCC mingw-w64(LLVM-mingw 当 gnu 链接器会 `unable to find -lgcc/-lgcc_eh`;宿主也只装了 i686 版 mingw-w64,需要 sudo 安装)。
   - **server 的 Windows 产物不受影响**:纯 Go,导入表只有系统 DLL,已在同一台 VM 上跑通 `--version`。
3. **APK 签名已换成内源自签"正式"证书**(2026-09-23 起,替换了上游"本地测试"证书):
   `CN=Simple Notice, OU=个人项目, O=zhengleilei, L=Beijing, ST=Beijing, C=CN`,
   SHA-256 `4386ad2867d5f0c8a562d8ee857a0db8ffbeb4fa371c67e066d88c17b4d44389`(apksigner 实测),
   有效期至 2054-02-08(10000 天,满足 Android "≥2033-10-22" 的硬性要求)。
   私钥两份:`~/.keys/notice-release.jks`(长期保存)+ `client/android/release.keystore`(构建读取,gitignore);
   口令在 `client/android/key`(600)。**必须离线备份这两份 + 口令**——丢了就无法给已安装用户升级。
   旧证书已备份到 `~/.keys/legacy-notice-local-test-*`(sha256 与原文件一致)。
4. **镜像只出 linux/amd64**(与 `release-image.sh` 的 `PLATFORM` 默认一致)。
5. **UPX 只压 linux-amd64 / linux-arm64 / windows-amd64**(darwin 为何跳过见 §2.1)。三者都做了**真机运行验证**:linux-amd64 本机、**linux-arm64 在 Raspberry Pi 4 上**(`ssh pi`,见 §2.1)、windows-amd64 在 win10 VM 上,均为 `--version` + 起服务打 `/health` 与 `/webhook`。
6. **本机 wine 6.0.3 不能用来验证 windows 产物**:它连**未 UPX** 的 Go 1.26 windows 二进制也跑不起来(`fatal error: bcryptprimitives.dll not found`)——要验证 windows 产物请用 §6 里的 win10 VM 步骤。
8. 内源通用包注册表**不支持覆盖同名文件**:重复 `--push` 会在包页面留下重复行(下载始终取最新,见 §5);删重复行需要 Maintainer 及以上权限。
7. 本链路**不含任何自动化触发**:不推 tag、不挂 webhook——每次发布都是人在本机敲命令(这也是没有 Runner 的现实选择)。
9. **刘海屏 / edge-to-edge 下顶栏「看得见、点不到」—— 已修(2026-09-23,v1.0.1 的 APK 已就地替换)**
   - 现象:Redmi K90(HyperOS 3 / Android 16)上顶栏第一行(⚙ 设置 / 连接徽标 / 未读角标)与状态栏重叠、点击无效(触摸被状态栏窗口吞掉)。
   - 原因:`targetSdk=35` ⇒ Android 15 起系统**强制 edge-to-edge**(Android 16 起 `windowOptOutEdgeToEdgeEnforcement` 亦停用),而应用原先**零 insets 处理**。
   - 修法:`ui/WindowInsetPadding.padRoot()` 给页面根容器补「系统栏 ∪ 刘海」padding,底部与 IME 取较大者;非 edge-to-edge 机型 inset 已被 DecorView 消费 ⇒ 回调收到 0 ⇒ **严格 no-op**。
   - 验证:Android 10 真机(人为强制 edge-to-edge 做 A/B)+ **API 36 模拟器(Android 16 原生强制 + 48dp 刘海 A/B)** + 全量 JVM 298 例;证据见 `docs/superpowers/notes/2026-09-23-android-edge-to-edge-insets.md`。
   - **APK 替换**:仅覆盖上传 `notice-android-v1.0.1.apk`(`sha256 f07fb994…c335 → 6e5f3de6…1960`,同一正式证书签名),其余 9 个产物与镜像未动;资产链接 URL 不变,下载始终取最新一份。
10. **应用名/版本号从 spike 命名改为正式命名(2026-09-23,同批 APK 替换)**:
    桌面与应用信息里的名字 `Notice Spike` → **`Simple Notice`**(`values/strings.xml` 的 `app_name`),`versionName` `0.1.0-spike` → **`1.0.1`**(`versionCode` 仍 1)。
    命名理由:与证书 DN `CN=Simple Notice`、GitLab 包 `simple-notice`、镜像 `ghcr.io/i2534/simple-notice` 统一,并避开手机上**已装上游应用 `Notice`**(`com.github.i2534.notice`)的重名;
    不选「消息」是因为系统短信应用即 `Messages/信息`,且本 App 是服务端推送接收端而非 IM。
    **内部标识未动**(不影响用户可见):主题仍是 `Theme.NoticeSpike`/`Theme.NoticeSpike.Base`,顶栏文案仍是 `Notice`。
11. **消息详情页漏了 insets 适配 —— 已修(2026-09-23,同批 APK 替换 ③)**:
    该页由 `MainActivity.openMessage()` 经 `.add(android.R.id.content, MessageDetailFragment…)` 挂载,而 `android.R.id.content` 是**已加 padding 的 `R.id.root` 的父级**
    ⇒ 详情页是 root 的**兄弟**、不继承安全区:edge-to-edge 下返回条压进状态栏/刘海(**点不动**)、回复栏顶到导航栏/键盘。
    修法:`MessageDetailFragment.onViewCreated` 调 `WindowInsetPadding.padRoot(view)`(与日志页同款,不动挂载结构/z-order)。
    验证:Android 10 真机(人为强制 edge-to-edge)A/B(`detailMimeBack.t=36` 压进 0–90 且点不动 → `t=126` 可点且能关闭)
    + **API 36 模拟器(Android 16 + 48dp 刘海)A/B**(`t=32` 压进 128px 刘海带、回复栏底 2368 顶导航栏 → `t=160`、回复栏底 2305)
    + JVM **300 例**(新增详情页布局与接线守卫 2 例)。证据见 `docs/superpowers/notes/2026-09-23-android-edge-to-edge-insets.md` §6。

12. **内核依赖升级 + 版本位 1.0.2(2026-09-24)**
    - **依赖升级**(审计见 `docs/superpowers/notes/2026-09-24-core-dependency-updates.md`):
      `base64 0.22.1→0.23.1`(试编译 0 错误;⚠️ 0.23 默认开 `simd-unsafe` ⇒ x86_64 AVX2 / aarch64 NEON,已补 wasm32 与 Android arm64 交叉编译冒烟)、
      `tokio-tungstenite 0.24.0→0.30.0`(tungstenite 0.25+ 帧载荷 `Vec<u8>`→`Bytes`,`ws_native.rs` 两处适配)
      + 18 个 patch 包(`rustls 0.23.45` / `tokio-rustls 0.26.5` / `thiserror 2.0.21` / `syn 3.0.6` …)。
    - **刻意保留**:`wasm-bindgen` 家族仍钉 0.2.118(与本机/CI 的 CLI 版本一致)、`uniffi = "=0.31.0"`(与 ntp-ffi 成对,不可单独升)、
      `rust-mqtt 0.5.1`(**暂缓** 0.6.0:7 处编译错误 + 会话状态机等行为级变更,建议另开专项)。
    - **版本位**:`versionName 1.0.1→1.0.2`、`versionCode 1→2`;APK 重建后携带新 `libnotice_ffi.so`(仓库 `jniLibs` 同步,sha256 `7ebf1d3b…`)。
    - **顺带修复**:CI `rust-kernel` job 里 `backend-rumqtt` 的两个 transport 用例恒红(该后端按 `core/README.md` 约定**忽略** `MqttConfig.transport`),
      已加 `#[cfg(feature = "backend-rustmqtt")]` 门禁;修后该跑 0 failed。
    - **验证**:core 全套 24 个 `test result: ok` / 0 failed(含 WSS/MQTTS 世界线两用例真跑)+ Android arm64-v8a 交叉编译冒烟
      + APK 签名(`4386ad28…4389`)/`extractNativeLibs=true`/dex 与 .so 已 deflate/versionCode 2 复核
      + server `--version` 与 `/health`=200、`/webhook` 200(带 token)/401(无 token)+ CLI `--version` = `notice-cli v1.0.2`。
    - **真机验证(2026-09-24,发布前)**:
      - **linux-amd64**(宿主):`--version`、起服务 `/health`=200、`/webhook` 200/401、`notice-cli send` 实投递并在 `/messages` 查到。
      - **linux-arm64**(Raspberry Pi 4 / aarch64 / Debian 12):`notice-server v1.0.2`、`notice-cli v1.0.2`、`/health`=200、`send` 实投递成功。
      - **windows-amd64**(win10 VM):server 与 cli `--version` 均为 v1.0.2;UPX 后的 server 起服务 `/health`=**200**;
        `notice-cli send` 从 VM(**10.0.2.2** → 宿主 19090)跨机投递成功,宿主 `/messages` 查到;
        PE 导入表仅系统 DLL(无 `libunwind.dll`)⇒ §8.2 的静态链接修复在 v1.0.2 保持。
      - **Android(release APK,Honor 10 COL-AL10 / Android 10)**:`adb install -r` 原地升级成功(`versionCode 1→2`、`versionName=1.0.2`);
        启动无崩溃/无 R8 反射缺失;按设备自身配置连上 `wss://9e6.myds.me:7777` 显示「已连接」;
        前台收消息 **UI 命中**(uiautomator，含 `package=com.notice.android` 阳性对照)、后台**通知命中**(标题落在包内 NotificationRecord);
        **App 内发送**已被服务端 `/messages` 记录;**消息详情页 Markwon 渲染正常**(`detailMime*` 节点齐全)。
        截图:`/tmp/android-v102/main-screen.png`(主界面,`已连接`)、`/tmp/android-v102/detail-screen.png`(详情页)。
        顺带侧证 insets:输入框聚焦键盘弹起后发送键上移到 y≈1279(未被键盘遮挡)。
      - 注:release 包的 `notice_e2e_*` 注入按设计被 `BuildConfig.DEBUG` 守卫忽略(`MainActivity.kt:175`),
        因此 Android 段走**设备自身配置 + 公网部署**验证,**未改写真机配置**。
    - **产物**:`dist/v1.0.2/` 10 个产物,`sha256sum -c SHA256SUMS` 全 OK;体积与 v1.0.1 同档(server 4.64/3.87/4.48MB,CLI 3.28/2.89/2.95MB,APK 4.05MB)。

13. **发布顺序约束:必须先部署 server、再发 APK** —— 客户端补洞入库的历史消息要显示「来源 `<client>`」,依赖服务端 `/messages` 响应带上 `client` 字段,服务端不先发布则公网补洞仍显示「来源 -」(补洞客户端半边已于 2026-09-25 入库;⚠ **服务端当前尚未发布**,线上仍是旧版本,该公网路径**未验证**)。

## 9. 发布记录

| 版本 | 日期 | 内容 | 位置 |
|---|---|---|---|
| `v1.0.0` | 2026-09-23 | 首次内源发布:server 5 平台二进制 + CLI 3 平台 + 签名 APK + SHA256SUMS;镜像 `ghcr.io/i2534/simple-notice:v1.0.0` / `:latest` | `…/-/releases/v1.0.0`(tag 指向 `b18deee`);包 id 332 |
| `v1.0.1` | 2026-09-23 | 体积优化(B 方案,dist 123.5MB → 58.0MB:server 加 UPX、CLI 激进 release profile、APK 开 R8 + dex/.so 压缩)+ 修复 Windows CLI 因缺 `libunwind.dll` 在真机 `0xC0000135` 起不来(静态链接 libunwind)。三平台真机验证:Android 设备(COL-AL10)/ win10 VM / Raspberry Pi 4 | `…/-/releases/v1.0.1`(tag 指向本次发布提交(见 Release 页));包 `simple-notice:v1.0.1` |
| `v1.0.1`(APK 替换) | 2026-09-23 | **只替换 Android 产物**:edge-to-edge / 刘海 insets 适配(修复刘海屏顶栏点不到);APK `sha256 f07fb994…c335` → `6e5f3de6…1960`,其余 9 个产物与镜像未动 | 同 `…/-/releases/v1.0.1`(资产链接/URL 不变,下载取最新) |
| `v1.0.1`(APK 替换 ②) | 2026-09-23 | **只替换 Android 产物**:应用名 `Notice Spike` → **`Simple Notice`**、`versionName 0.1.0-spike` → **`1.0.1`**;APK `sha256 6e5f3de6…1960` → `ada86ff9…d617`,其余 9 个产物与镜像未动 | 同 `…/-/releases/v1.0.1`(URL 不变,下载取最新) |
| `v1.0.1`(APK 替换 ③) | 2026-09-23 | **只替换 Android 产物**:消息详情页 insets 适配(该页挂在 `android.R.id.content`,不继承 `R.id.root` 的安全区);APK `sha256 ada86ff9…d617` → `c3217a0c…9433`,其余 9 个产物与镜像未动 | 同 `…/-/releases/v1.0.1`(URL 不变,下载取最新) |
| `v1.0.2` | 2026-09-24 | 内核依赖升级(`base64 0.23.1` / `tokio-tungstenite 0.30.0` + 18 个 patch 包)+ 版本位 1.0.2(`versionCode 2`);APK 重建携带新 `libnotice_ffi.so`;顺带修掉 CI 里 rumqtt 后端两个恒红用例。产物 10 个、`sha256sum -c` 全 OK,APK `sha256 0e8b5acd…f71e` | `…/-/releases/v1.0.2`(tag 指向 `7a1bcb9`);包 `simple-notice:v1.0.2`(package id 336;**每文件 2 条重复行**,原因见 §5);镜像 `ghcr.io/i2534/simple-notice:v1.0.2` / `:latest`(digest `sha256:c643e335…`) |
| `v1.1.0` | 2026-09-25 | **Android UI 体验轮**(U1–U7:知了品牌图标/设置页去重/连接说明/返回键统一到覆盖层栈+消息详情改覆盖层 View/工具图标矢量化/发送栏收起为圆钮/关于页+构建期依赖清单)**+ K90 真机实测三项跟进**(发送栏收起箭头、会话详情连接状态与首页同构且随状态更新、关于页素材声明指向修正);全量单测 **343 例 0 失败**;APK `versionName 1.1.0` / `versionCode 3`。产物 10 个、`sha256sum -c` 9/9 OK,APK 4,086,935 B `sha256 859349f0…3c8f` | `…/-/releases/v1.1.0`(tag 指向 `c4bf08c`);镜像 `ghcr.io/i2534/simple-notice:v1.1.0` / `:latest`(digest `sha256:bc689608…`) |
| `v1.1.1` | 2026-09-25 | **渲染细节与后台补洞来源轮**(分支 `feat/android-render-detail-source`,`0ed58dd`→`88e2e95`,SDD 执行 + 每任务独立评审):**R10a** 详情页「来源 · 时间」上移到正文之前(修用户报「详情中来源一直缺失」——原位置在正文之后,长消息把它顶出首屏);**R10b** `client` 跨端贯通(服务端 `store.Message.Client` `omitempty` + `Save` 加参 + broker 两落库点 → `/messages` 出键;客户端补洞解析归一 `null` 并入库);**R6** 正文行距钉死设计稿 `line-height:1.5` = **1.5 × 字号**(原 `setLineSpacing(0f,1.5f)` 乘的是字体自然行高、真机 95px;改为按**实际排版**自然行距反推,`lines==2` 用**基线差**统一公式 ⇒ 真机 **95 → 72px**,目标 72.45px);**R2** 折叠改**行盒边界**截断(**仅单一文本段**走 `TextView.maxLines`;含资源 URL 的多段**未修**,仍走夹高度)。全量单测 **358 例 0 失败**(51 suite);Go `go vet` 零输出 + `go test -race -count=1` 全 ok。APK `versionName 1.1.1` / `versionCode 4`,4,087,239 B `sha256 2766e361…8ada`,签名指纹 `4386ad28…4389`(与 v1.1.0 同证书 ⇒ 可覆盖安装)。产物 10 个、`sha256sum -c` 9/9 OK,内源回下载比对 APK/server/SHA256SUMS 三者 **sha256 一致**;镜像冒烟 `--version` = v1.1.1 | `…/-/releases/v1.1.1`(tag 指向 `88e2e95`);包 `simple-notice:v1.1.1`;镜像 `ghcr.io/i2534/simple-notice:v1.1.1` / `:latest`(digest `sha256:1301432b…`) |
| ⚠ `v1.1.1` 未验证项 | 2026-09-25 | ① **服务端未部署** ⇒ R10b 的**公网**补洞路径 **NOT verified**(线上仍是旧服务端,真机走公网补洞仍显示「来源 -」;本轮只做了**本地同构**验证:本地 `notice-server` + `adb reverse`);② **存量补洞行不会被回填**(去重按 `topic\|content` 指纹跳过已存在行,只对新消息生效);③ **R2 多段路径未修、未验证**;④ K90 未接 adb ⇒ 未在第二台设备复验 R6/R2;⑤ Windows 产物未在 win10 VM 复验(本轮 Go 侧仅改 `store`/`broker`/`handlers`,未改平台相关代码);⑥ 既有 flake `TestMessagesHandlerArchivedUptoAfterArchive`(HEAD 与 base 各 6 次 `-race` 失败 2 次)与 `NoticeRepositoryConnectTest.tearDown` `db.close()` 死锁,**非本轮引入** | 见 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` §1.3/§1.5/§1.10 与 `client/AGENTS.md` §11 |
| `v1.1.2` | 2026-10-09 | **Android 后台冻结恢复 D1–D7 + 判重时间窗/会话名称序 + Web 移动端/已读边界 + server·cli webhook 长度校验**(分支 `feat/android-background-freeze-recovery`,`4497acb`→`3aa1aad`,合并提交 `909531a`;v1.1.1 之后 master 上累积的 web/server/cli 改动一并发出):**G1** 挂起判定(两个时钟做粗标,`kind` 只是提示)+ A 触发/B 5 分钟兜底两分量 + **11 个唤醒入口全覆盖**(含 10s 心跳、`BACKFILL_ONLY`、FGS 被拒时的进程级 `ON_START`)+ 单飞与「同一分钟一次」限流(`[RECOVER] throttled=true`);**G2** 补洞加**可注入取页接缝**(JVM 可测)+ 原子化 + 取消 24h 硬边界改为**按服务端 id 水位线往回补到接上**(上限 **20 页 & 7 天**;`before_id` 是排除式故水位线只作终止边界、不当起点;带**断点续传**与**批次豁免一轮 trim**);**G3** 设置页「后台运行状态 / 系统白名单自检」+ 实测口径文案 + MIUI 跳转 + 回前台提示分流(挂起/离线两种文案、同日一次、**抑制提示时仍消费积压**);**D4** 冷启动也计数(`wasAway` 第三来源 = 持久化 `lastSeenAtMs`,4 参签名未变);**D7①** 徽标改**行级未读计数**(前台补回也计入)、**D7②** 后台一次补回 **N>1 发一条汇总通知**(固定 id 1002,发射点互斥)、**D7③** 回前台不再全量置读、改**按会话置读**;同轮发出:**判重加 5s 时间窗**(跨天同文不再被整页跳过)+ **会话列表按 topic 名称序**;**Web** 移动端视口/安全区与软键盘适配、已读边界按服务端时间戳语义、列表预览保留换行;**server/cli** webhook 长度校验统一为字符口径(超长 400,两端预校验)。全量 JVM 单测 **508 例 / 66 suite / 0 失败**(v1.1.1 为 358/51),6 条 mutation 证据留档。APK `versionName 1.1.2` / `versionCode 5`,4,110,667 B `sha256 a92f8f02…cdb9`,签名指纹 `4386ad28…4389`(同证书 ⇒ 可覆盖安装);**该 APK sha 与真机验收所用构建逐字节相同**。产物 10 个、`sha256sum -c` **9/9 OK**;镜像 `ghcr.io/i2534/simple-notice:v1.1.2` / `:latest`(digest `sha256:456436236b918961a2ed8d428d208b62354c7bff381441a239993049d3c12b33`);**真机**:K90 `install -r` 后设备侧拉回 `base.apk` 与发布包 sha 一致,FGS `foregroundId=1001 types=0x00000200`、0.3 秒内 `state=CONNECTED` | `…/-/releases/v1.1.2`(tag 指向 `909531a`);包 `simple-notice:v1.1.2` |
| ⚠ `v1.1.2` 未验证项 | 2026-10-09 | ① **真实 MIUI 冻结无法复现** ⇒「被冻后能否及时唤醒并补收」的**端到端 NOT verified**:自 2026-10-08 12:34 `reboot,shell` 后 `dumpsys greezer` 对本包恒 `frozenTime=0/count=0`,四条制造路径全失败(`am freeze` 抛 NPE,根因 `cached_apps_freezer=disabled`;`kill -STOP` 无权限;`am set-standby-bucket` 对不上 MIUI 刻度;自然未出现);**已实测通过**的是唤醒/重连链路(判定与两分量行频、1 分钟限流 `throttled=true`、进程死 12 分钟的跨进程判定 `gapElapsedMs=720107 / gapUptimeMs=null`、断连 6 分 40 秒的退避重连且恢复网络后 **7 秒内 CONNECTED**、无 ANR)。② **出本轮范围(用户 2026-10-09 裁定收窄为「唤醒/重连」)**:消息重复与补洞正确性(D6 隔周期同文 / >24h 空档 / 断点续传 20 页·7 天)、可见性(D7 角标 / 汇总通知 / 按会话置读、D4 提示)**未做设备侧验收**。③ **打点预算与 D1 冲突**:实测 `[SUSPEND]` 1 + `[RECOVER]` 12 ≈ **13 行/小时**,而计划验收项写「≤5 行/小时」(T=5 分钟所致),**口径待裁定**;512KB×3 环形日志保留期须按此速率重估。④ **线上服务端版本未核实**(`https://9e6.myds.me:7777/health` = 200 `{"status":"ok"}`,无版本接口)⇒ `client` 字段的公网补洞路径仍按未验证处理;服务端 6h 预算/Doze 等真机项沿用 v1.1.1 缺口 | 见 `docs/superpowers/specs/2026-10-08-android-background-freeze-recovery-design.md` §6《真机验收实录》与 `client/AGENTS.md` §11 |
| `v1.1.3` | 2026-10-19 | **Android 重要消息未读再提醒(声音) + 消息详情页复制**(分支 `feat/android-important-reminder` → 合并 `24ff670`、`feat/android-detail-copy` → 合并 `9667808`;各自独立终审 + 真机验收):新增 `extra.priority` 档位契约(常规/重要/加急)+ **DB v3**(`priority/firstUnreadAtMs/remindCount/lastRemindAtMs`,老行 `priority=NULL` 不追溯升级)+ 检查器(**进程内单例**:单飞 + 60s 限流 + **alarm 到点免限流**)/一次性 alarm(`onAlarmFired` 复位、过去时刻钳到 now+60s)+ `notice_reminder` channel + 固定 id **1003** + 设置页 6 项(开关/门槛/首延迟/重复间隔/次数/免打扰);详情页正文**可长按选择** + 头部「复制」两口径(**渲染纯文本** / **Markdown 原文**;选中态补回 `LinkMovementMethod`,否则链接点不动)。全量 JVM 单测 **601 例 / 77 suite / 0 失败**;APK `versionCode 6` / `versionName 1.1.3`,**4,129,991 B** `sha256 a5ec0bcd…4e57c`,签名指纹 `4386ad28…4389`(同证书 ⇒ 可覆盖安装);**本次只发 APK**(server/CLI/镜像未重建;v1.1.2 之后 master 上的 web 改动未随本次发镜像) | `…/-/releases/v1.1.3`(tag 指向 `8bafd68`);包 `simple-notice:v1.1.3`(仅 APK + SHA256SUMS) |
| `v1.1.4` | 2026-10-22 | **Android 消息删除(墓碑)+ 长文三处截断 + 补洞水位线修正**(分支 `feat/android-message-delete`,`002d767`→`a3b66cd`,合并 `a35cd31`;SDD 11 任务 + 逐任务独立评审 + 整支分支终审 + 一次 fix wave):**DB v4** 墓碑表 `deleted_msgs(key_kind,key_value,fp,deleted_at)`(复合主键、双维键 `id`/`fp`、id 复用自校验、fp 7 天窗、上限 20000 按 `deleted_at DESC, rowid DESC` 淘汰)+ **删除入口**(详情页单条 / 多选批量 500 一批 / 清空该会话 / 清空全部,全走 DAO `@Transaction` 并写墓碑;`clearAll` 语义改为**不可逆**;`trimToSize` 容量淘汰**不**写墓碑)+ **实时与补洞共用拦截**(`handleIncoming` 两处 upsert 的共同上游 + `runPagePhase`;`sendReplyTo` 不拦)+ **补洞水位线**改「已见过的最大 id」(只升不降 + 锁、**落库后**逐行推进、**证据驱动**接上即停、"已知行之后仍有未知行则作废边界"、id 空间重置检测 + 清 `resumeCursor`)+ **三处列表多选**(单列表 / 会话列表 / 会话详情;`SelectionState` 普通类、长按经 `MessageBodyView` 子 View 转发且仅 `!textSelectable` 时安装、勾选态 `isActivated` + `foreground` 半透明、返回键经 `OverlayStack.beforeHide` 且只看 `mode`)+ **长文三处截断**(`PreviewText.markdown` = `normalize(truncate(2000))` 顺序不可反、`plain` 500;接线 = 两个列表气泡 + 会话摘要 + 通知正文 200 且**不复用** `bodyPreview`)。全量 JVM 单测 **94 suite / 731 例 / 0 失败 / 0 跳过**(`--rerun` 一次跑通,XML 聚合);APK `versionCode 7` / `versionName 1.1.4`,**4,150,071 B** `sha256 95f08358…97b8`,签名指纹 `4386ad28…4389`(同证书 ⇒ 可覆盖安装);**本次只发 APK**(server/CLI/镜像未重建)。**真机(COL-AL10 / API 29)实测**:①`v3→v4` 在真实数据上迁移通过(未读 57 与 8 个会话逐项一致、`[SYNC] history sync done`、0 FATAL);②含 240K 消息的单列表滚动 **209 帧 / 掉帧 1(0.48%)**,p50 11ms / p90 12ms / p99 14ms;③三处列表长按多选 + 勾选高亮 + 批量删除(徽标 57→56)+ 详情页删除;④**墓碑端到端**:删两条后 `force-stop` 重启触发补洞 ⇒ `[TOMBSTONE] backfill skip=id:176` / `skip=id:143`,`[SYNC] history sync done`,两条均**未复活**;⑤回归:详情页长按选段(蓝色选中 + 手柄 + 复制/全选/分享浮条)与链接可点均正常。回下载比对 APK `sha256` 与发布包**逐字节一致**;Release note 已写明「清空全部消息不可逆(删除后不会再从服务端补回)」 | `…/-/releases/v1.1.4`(tag → `ce7cf31`);包 `simple-notice:v1.1.4`(仅 APK + SHA256SUMS) |
| ⚠ `v1.1.4` 未验证项 | 2026-10-22 | ①**「清空该会话 / 清空全部」的确认流程未在真机执行**(只验证了菜单/入口存在与单条/批量删除),清空路径的墓碑写入由单测覆盖;②**删除后 1003 提醒通知的完整退场未验**(测试时无 pending 的 1003;仅观察到删除未读消息后 `[REMIND] alarm cancelled`);③**A/B 对照无法做**:老包是 DB v3、库已升 v4 ⇒ 老包打不开库(Room 降级),要对照只能清数据,代价过大未做;长文改善只给了绝对帧数;④`clearAll`/`clearTopic` 与**在途补洞**的窄窗口(本页新发现、当时不在本地库的行会被插回)未加护栏,已知并登记;⑤fp 维墓碑 7 天窗的"同内容新消息被静默丢弃"副作用未在真机复现验证;⑥多选态下点**链接**会打开链接而非切换勾选(已知,登记未改);⑦`androidTest` 仍不执行(只编译 + 源码整句守卫);⑧两个 Room `close()` 死锁 flake 类未修(`NoticeRepositoryConnectTest`、`SuspendWatchdogDispatchTest`) | 见 `client/AGENTS.md` §11 末尾同名条目 |
