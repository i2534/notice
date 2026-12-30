# Android edge-to-edge / 刘海 insets 适配(顶栏「看得见、点不到」)

> 时间:2026-09-23 · 触发:用户报「android 顶部的 header 在刘海屏上无法被点击到」,出问题机型 **Redmi K90**(HyperOS 3 / Android 16)
> 结论:**根因是应用零 insets 处理 + targetSdk=35 在 Android 15+/16 被强制 edge-to-edge**;修复=给页面根容器补系统栏/刘海 padding。
> 状态:代码已改 + JVM 298 例全绿 + Android 10 真机 no-op 回归 + 真机「强制 edge-to-edge」A/B 复现与修复复验;**API 36 模拟器验证进行中**(见 §5)。

## 0. 被测环境

| 项 | 值 |
|---|---|
| 真机(唯一可连) | HONOR COL-AL10 / Android 10(API 29)/ 1080×2280 @ density 3.0 / serial `9YE0218516009203` |
| 该机刘海 | `dumpsys window displays`: `mDisplayCutout=DisplayCutout{insets=Rect(0, 90 - 0, 0) boundingRect={Bounds=[…, Rect(365, 0 - 715, 90), …]}}`;`ro.config.hw_notch_size=312,90,384,54` |
| 报障机型 | Redmi K90 ⇒ 出厂 **HyperOS 3 / Android 16**(公开资料;该机未连 adb) |
| 修复前基线包 | 设备上装的是 release 签名包(v1.0.1,证书 SHA-256 `4386ad28…4389`,与 `client/android/release.keystore` 一致)⇒ 回归测试用**同签名 release 包** `install -r`,保住设备数据 |

## 1. 诊断(机制已确证)

1. `client/android/app/build.gradle.kts:17` `targetSdk = 35`;
   小米《Android 16 应用适配指南》§3.1 原文:"Android 15 设备上为 targetSdk >= 35 的应用**强制开启 Edge-to-edge** 特性……
   现在,对于 targetSdk >= 36 且运行在 Android 16 上的应用,`R.attr#windowOptOutEdgeToEdgeEnforcement` 将处于停用状态"
   (<https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2035>;官方文档 <https://developer.android.com/about/versions/16/behavior-changes-16>)。
   本仓库**从未使用 opt-out 属性**,也**没有任何 insets 处理代码** —— 全仓 grep `OnApplyWindowInsets|WindowInsetsCompat|setDecorFits|displayCutout` = 0 命中。
2. 于是内容从 y=0 绘制到状态栏/刘海之下,而**状态栏是上层窗口、优先消费该区域触摸** ⇒ 顶栏压进状态栏带就点不到。
3. Android 10 的 Honor 10 上系统仍替应用避开状态栏(实测内容起点 y=90),**必然复现不出** —— 这不是"没问题",是条件不满足。

## 2. 修复

| 文件 | 改动 |
|---|---|
| `app/src/main/java/com/notice/android/ui/WindowInsetPadding.kt`(新) | `padRoot(root)`:装 `ViewCompat.setOnApplyWindowInsetsListener`;`applyInsetPadding`:padding = **基线 + 系统栏∪刘海**,底部再与 **IME** 取较大者 |
| `res/layout/activity_main.xml` | 根 FrameLayout 加 `@+id/root`(零视觉改动) |
| `res/layout/activity_logs.xml` | 根 LinearLayout 加 `@+id/logsRoot` |
| `MainActivity.kt` / `ui/LogsActivity.kt` | onCreate 里 `WindowInsetPadding.padRoot(findViewById(R.id.root / R.id.logsRoot))` |
| `app/src/test/.../ui/WindowInsetPaddingTest.kt`(新) | 6 例:padding 落点、**inset=0 严格 no-op**、**重复回调不累加**、IME 优先于导航栏、日志页接线 |

**为什么绑根容器而不是逐控件**:整屏退进安全区 = 视觉与 edge-to-edge 之前逐像素一致(状态栏带由 `windowBackground`=surface 兜底,图标明暗仍归 `applySystemBars()`);
不会出现"列表 + 发送栏各补一次底 inset"的双重留白;设置页/会话详情/消息详情都是根容器的子级,自动跟着安全区。

## 3. 真机 A/B(COL-AL10,真实刘海 + 真实触摸)

实验手法:临时在 MainActivity 加 `WindowCompat.setDecorFitsSystemWindows(window, false)` **人为制造 Android 15+/16 的窗口条件**(设备本身是 Android 10,不会自己进入该状态),
A 组关掉 insets 适配、B 组打开;两组都用 release 包 `install -r` 装机实测,**测完已还原临时改动**(见 §4 复核)。

| 组 | `settingsBtn` 坐标 | `connChip` | `convBtn` | 状态栏带 | 点 ⚙ | 结论 |
|---|---|---|---|---|---|---|
| 基线(修复后,非 edge-to-edge) | `[930,114][1032,216]` | `[690,125][894,205]` | `[54,246][290,326]` | `[0,0][1080,90]` | (981,165) → **设置页打开** | 与历史基线逐字相同 |
| **A: edge-to-edge 且无适配** | `[930,24][1032,126]` | `[690,35][894,115]` | `[54,156][290,236]` | `[0,0][1080,90]` | (981,40) 落在状态栏带内 → **设置页没打开** | **故障复现**:按钮 24–90 被状态栏压住,触摸被吞 |
| **B: edge-to-edge + 适配** | `[930,114][1032,216]` | `[690,125][894,205]` | `[54,246][290,326]` | `[0,0][1080,90]` | (981,165) → **设置页打开** | **修复成立**:布局回落到基线逐字相同 |

> 真机上的 K90 状态栏带比 90px 更高(含挖孔/刘海),被压住的会更多 —— 与用户「整条顶栏点不到」的描述一致。
> 截图(不入库,存 /tmp):`/tmp/honor10-after-fix.png`(基线)、`/tmp/honor10-edge2edge-with-fix.png`(B 组,设置页正常)。

## 4. 兼容性(用户硬要求:别的机型不能受影响)

- `bash rebuild-ui.sh :app:assembleRelease` → 装机后 **`settingsBtn`/`connChip`/`convBtn` 坐标与修复前逐字相同**(上表第一行) ⇒ Android 10 这类非 edge-to-edge 机型是 **no-op**;
  机制上:这些机型上系统栏 inset 已被 DecorView 的 `fitsSystemWindows` 消费,回调收到 0,padding 精确回到 XML 基线。
- 全量 JVM:**`suites=36 tests=298 skipped=0 failures=0 errors=0`**(含新 6 例),命令 `make -C client/android ui GRADLE_ARGS=':app:testDebugUnitTest'`。
- 单元用例显式钉住"反向伤害":`zeroInsetsIsNoOp`、`baselinePaddingIsPreservedAndNeverAccumulates`。
- 临时实验残留复核:`grep -rn 'TEMP-EXP\|setDecorFitsSystemWindows' client/android/app/src` → 无;最终 `git diff` 只有 import + 两行注释 + `padRoot` 调用。
## 5. API 36(Android 16)模拟器验证(B 方案,已完成)

**路线选择(先排除 arm64/Pi)**:新版 emulator 直接拒绝跨架构 guest ——
`FATAL | Avd's CPU Architecture 'arm64' is not supported by the QEMU2 emulator on x86_64 host. System image must match the host architecture.`(emulator 37.1.11)。
官方 SDK 仓库只发 `emulator-linux_x64-*`(实证:`repository2-3.xml` + `sdkmanager --list --include_obsolete`,均无 aarch64 条目),所以**树莓派(aarch64、有 /dev/kvm)也跑不了** —— 缺 launcher,不是性能问题。
⇒ 改走 **x86_64 guest**;因 APK 只带 arm64,需在现成构建镜像里补一份 x86_64 .so(**只写 gitignore 目录**)：

```bash
docker run --rm -e CARGO_HOME=/build/cargo -e CARGO_TARGET_DIR=/build/cargo-target \
  -v "$REPO:/src" -v "$HOME/.ssh:/root/.ssh:ro" \
  -v notice-android-cargo:/build/cargo -v notice-android-cargo-target:/build/cargo-target \
  -w /src notice-android-rust-builder:latest bash -lc 'cd /src/core && cargo ndk -t x86_64 \
    -o /src/client/android/app/src/main/jniLibs build --release -p notice-ffi --features ffi_uniffi'
```
→ `jniLibs/x86_64/{libnotice_ffi.so, libnotice_mqtt.so}`;再把 `abiFilters` **临时**加 x86_64 出 debug 包(测完已还原,`build.gradle.kts` 最终无改动)。

**刘海**:模拟器默认无 cutout,用系统自带 RRO 造:
`adb shell cmd overlay enable-exclusive --category com.android.internal.display.cutout.emulation.tall`
→ `mDisplayCutout insets=Rect(0, 126 - 0, 0)`(48dp;1080×2400 @420dpi)。

**KVM 前置坑**:VirtualBox `win10` 运行时会独占 AMD-V → `ioctl(KVM_CREATE_VM) failed: 16 Device or resource busy`;
`VBoxManage controlvm win10 savestate`(**保留运行态**,可 `startvm win10 --type headless` 恢复)后 KVM 可用,**开机 30 秒**。
纯 TCG(`-no-accel`)虽能起来,但 Android 16 + GMS 下 system_server ANR、`uiautomator dump` 报 `null root node` —— **不可用于取证**。

**A/B(同一 AVD,仅换 APK;app 走 `am force-stop` + 重启)**

| 组 | settingsBtn | connChip | convBtn | 点 ⚙ | 截图(/tmp,不入库) |
|---|---|---|---|---|---|
| A 修复前(`padRoot` 关闭) | `[949,21][1038,110]` | `[750,30][917,100]` | `[47,136][239,206]` | 点中心 (993,65) → **设置页未打开** | `emu-api36-A-prefix.png`(状态栏 9:22/5G/电池 与 logo/标题/⚙ 重叠) |
| B 修复后 | `[949,147][1038,236]` | `[750,156][917,226]` | `[47,262][239,332]` | 点中心 (993,191) → **设置页打开** | `emu-api36-B-fixed.png` |

B 组每个控件相对 A 组下移**正好 126px** = 刘海/状态栏 inset;根容器 `root=[0,0][1080,2400]`(edge-to-edge 下根容器仍铺满,靠 padding 让内容退进安全区)。

**IME 实测(关键结论)**:Android 16 edge-to-edge 下 **`adjustResize` 不再缩窗口** —— 键盘弹出时 app 窗口仍是
`Frames: frame=[0,0][1080,2400]`,而键盘可点区域 `touchable region=SkRegion((0,1517,1080,2400))` 与发送栏底边 `[0,1252][1080,1517]` **恰好重合**
⇒ 输入框是被 `max(系统栏 ∪ 刘海, IME)` 里的 **`ime()`** 顶住的(只处理 systemBars 会被键盘盖住)。
Android 10 那侧 inset 已被 DecorView 消费,该分支不生效 ⇒ 也不会多留空白。

**结论**:两个互相独立的环境给出同一结论 —— 真机(Android 10 + 人为强制 edge-to-edge)A/B 复现并修复;模拟器(**Android 16 原生强制 edge-to-edge** + 48dp 刘海)A/B 复现并修复。

## 6. 追加修复:消息详情页(同日,用户复查发现)

**触发**:用户报「消息详情页没有同样处理头和脚」。
**根因**:`MainActivity.openMessage()` 用 `.add(android.R.id.content, MessageDetailFragment…)` 挂载 —— `android.R.id.content` 是**已加 padding 的 `R.id.root` 的父级**,
详情页因此是 root 的**兄弟**而非子级,完全绕开安全区:edge-to-edge 下返回条压进状态栏/刘海、回复栏压进导航栏/键盘。
**影响面审计**(唯一漏项):会话详情覆盖层、设置页都是 `R.id.root` 子级(自动继承 padding);日志页已单独接线;只有详情页挂在 `android.R.id.content`。
**修法**:`MessageDetailFragment.onViewCreated(view, …)` 加 `WindowInsetPadding.padRoot(view)`(与日志页同款;不动挂载结构,避免改 z-order)。
**验证**:
- 单测 8/8 —— 新增 `messageDetailRootGetsInsets`(布局 padding 落点)与 `messageDetailFragmentWiresPaddingOnItsRoot`(把 fragment 真挂到宿主 Activity 上,断言 onViewCreated 确实调了 padRoot);
- 全量 JVM **300 例 0 失败**;
- Android 10 真机走通「单列表 → 点消息 → 详情页 → ‹ 返回」:返回条 `[48,126][138,216]`、回复栏底边 1994–2060、发送键 `[828,1994][1044,2060]`,均在安全区内且与无 padding 布局一致(**no-op**),‹ 返回成功关闭;
- **API 36 模拟器(Android 16 + 48dp 刘海,cutout overlay `tall` ⇒ `mDisplayCutout insets=Rect(0,128,0,0)`)A/B**(1080×2400 @420dpi;导航栏 inset 63px):

  | 组 | `detailMimeBack` | 回复栏(`detailMimeInput`) | 点 ‹ 返回 | 截图(/tmp,不入库) |
  |---|---|---|---|---|
  | A 详情页未接线 | `[32,111]` ⇒ **压进 128px 刘海带** | `[2263,2368]` ⇒ 顶到导航栏带 | **关不掉 ✗** | `emu-A-detail-before.png` |
  | B 已接线 | `[160,239]` = 128 + 32(原布局) | `[2200,2305]` ⇒ 让开导航栏 | **点得到 ✓** | `emu-B-detail-after.png` |

- 真机(Android 10 + 人为强制 edge-to-edge)A/B 同口径:未接线 `detailMimeBack.t=36`(状态栏 0–90 内)且点不动;接线后 `t=126`(=90+36)且 ‹ 返回 正常关闭(截图 `honor-A-detail-before.png` / `honor-B-detail-after.png`)。
