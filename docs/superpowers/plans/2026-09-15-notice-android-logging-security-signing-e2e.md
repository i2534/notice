# Android 遗留项收口实施计划（附件入口隐藏 / 运行日志 / 配置加密 / 签名证书 / 真机 E2E）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 收口 Android 端四项遗留并补一条真机 E2E：① 隐藏附件入口（媒体能力延后到独立里程碑）；② 加运行日志（统一封装 + logcat + 环形文件 + 设置页查看/分享/清空）；③ 配置文件加密（AndroidKeyStore AES-256-GCM，仅 token 字段，旧明文自动迁移）；④ 复用开源版 `release.keystore` 打通签名 release 构建；⑤ 可重复执行的真机端到端冒烟脚本（broker → 装包 → 注入配置 → 收发 → 通知/UI 断言）。

**Architecture:** 五项互不耦合，按“先止血（附件入口）→ 可观测（日志）→ 安全（配置加密）→ 可发布（签名）→ 可验证（E2E）”排序。日志与加密都做成**接口/纯逻辑 + 宿主实现**两段：`LogFileSink` 是纯 JVM 文件轮转、`ConfigCipher` 是接口（真实实现走 Keystore，单测注入 fake），从而绕开 Robolectric 无 AndroidKeyStore 的限制。E2E 采用“调试构建专属启动参数”注入连接配置（配置仍经正常加密链路落盘），脚本用 `adb reverse` 让真机访问宿主 broker，断言面为 UI dump（前台）与 `dumpsys notification`（后台）。

**Tech Stack:** Kotlin / AGP 8.7.3 / Gradle 8.9 / compileSdk 35 / targetSdk 35 / minSdk 29 / JVM 17 / KSP / Room 2.6.1 / Robolectric 4.10.3 / AndroidKeyStore(AES/GCM) / adb + 本机 Go broker(`server/notice-server`)。

**Spec:**
- `client/AGENTS.md`（已拍板约束；§1 禁复制开源 App 代码、§11 宿主层约束）
- `docs/superpowers/specs/2026-09-04-notice-android-design.md`（宿主骨架/收发/通知/保活/构建链）
- `docs/superpowers/specs/2026-09-07-notice-android-ui-design.md`（UI 与设置页；附件托盘灰态占位）
- 本计划顶部的「决策记录」= 2026-09-15 与用户对齐的规格增量（日志/加密/签名/E2E 四项此前无 spec）

## 决策记录（2026-09-15 用户已确认）

| 决策项 | 结论 | 影响面 |
|---|---|---|
| E2E 形态 | **A. 真机脚本冒烟 E2E**（已连设备 `9YE0218516009203`），**不进 CI**（runner 无设备） | Task 5 |
| 日志范围 | **B.** logcat + 环形文件（上限 512KB × 3）+ 设置页「运行日志」查看/分享/清空 | Task 2 |
| 配置加密 | **A.** 自研 Keystore AES-256-GCM，**仅加密 token**；旧明文自动迁移；单测注入 fake cipher | Task 3 |
| Release 构建 | **A.** 先只加签名，**不开 R8 / shrinkResources** | Task 4 |
| 附件入口 | ＋ 按钮隐藏；`AttachTrayView` 代码保留；恢复条件 = 媒体里程碑 | Task 1 |

## Global Constraints

- **禁止复制开源 App 代码**（`client/AGENTS.md` §1）：`/home/lan/workspace/go/notice/client/android/**` 仅作行为参考，不得 import/复制其类与封装（例如 `AppLogger.kt`/`LogsActivity.kt` 只能借鉴行为，必须自研）。**唯一例外**：Task 4 复制 **keystore 二进制资产及其口令文件**（用户 2026-09-15 明确要求“把开源库的那个复制过来用”）。
- 构建与单测**都只在容器内**进行：镜像 `notice-android-rust-builder:latest`（内含 SDK/NDK 27.1/cargo-ndk/rust）。宿主只有 `adb`、`go`、JDK17，**没有**完整 SDK/NDK，宿主跑不了 gradle。
- 版本钉死：Gradle 8.9 / AGP 8.7.3 / Kotlin 1.9.24 / KSP 1.9.24-1.0.20 / compileSdk 35 / targetSdk 35 / minSdk 29 / JVM 17 / ABI `arm64-v8a`。
- 单测是**容器内**的桌面 JVM 测试（JUnit4 + Robolectric 4.10.3，`unitTests.isIncludeAndroidResources = true`、`unitTests.isReturnDefaultValues = true`）；Room 用内存库。`isReturnDefaultValues` 是纯 JVM 测试调用 `android.util.Log` 的前提，**不要删**。
- **私钥严禁入库**：`.gitignore` 已覆盖 `client/android/release.keystore`、`client/android/*.keystore`、`client/android/key*`。每个 Task 提交前必须 `git status --porcelain` 复核，确认没有 `.keystore`/`key` 文件被跟踪。
- 提交信息用简体中文；**不 push**（push 需用户单独同意）。
- 每个 Task 结束都要能独立验证（单测或真机构建/装机），并在 Task 内完成文档回写。
- 复用的两条命令（下文简写）：
  ```  
  # TEST_CMD — 容器内跑 JVM 单测（把 <测试类> 换成实际类名）
  # 在仓库根执行($PWD=仓库根);挂命名卷复用 gradle/Robolectric 依赖缓存(run-build.sh 已建同名卷)
  docker run --rm -v "$PWD:/src" -v notice-android-gradle:/root/.gradle \
    -w /src/client/android notice-android-rust-builder:latest \
    bash -lc 'export ANDROID_HOME=/opt/android-sdk; ./gradlew --no-daemon :app:testDebugUnitTest --tests "<测试类>"'

  # BUILD_CMD — 宿主一键构建 debug APK（ktgen → 容器 cargo-ndk → gradle assembleDebug）
  bash client/android/build-all.sh
  ```
- 真机命令统一带 `-s "$SERIAL"`，`SERIAL` 取值 `adb devices | awk 'NR>1 && $2=="device"{print $1; exit}'`。

## File Structure

| 文件 | 动作 | 职责 |
|---|---|---|
| `client/android/app/src/main/res/layout/activity_main.xml` | 改 | Task 1：`addBtn` 置 `gone` |
| `client/android/app/src/main/java/com/notice/android/MainActivity.kt` | 改 | Task 1/2/5：去 ＋ 监听、设置页加「运行日志」行、E2E 启动参数入口（三个 Task 串行改同一文件） |
| `client/AGENTS.md` | 改 | Task 1/2/3/4：回写附件入口隐藏、日志口径、token 加密、签名口径 |
| `client/android/app/src/main/java/com/notice/android/util/LogFileSink.kt` | 建 | Task 2：纯 JVM 环形文件写入/读取/清空 |
| `client/android/app/src/main/java/com/notice/android/util/NoticeLog.kt` | 建 | Task 2：统一日志门面（级别过滤 + logcat + 文件 + 脱敏） |
| `client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt` | 建 | Task 2：日志查看/分享/清空页 |
| `client/android/app/src/main/AndroidManifest.xml` | 改 | Task 2：注册 `LogsActivity`（`exported=false`） |
| `client/android/app/src/main/java/com/notice/android/NoticeApp.kt` | 改 | Task 2：`NoticeLog.init` |
| `data/NoticeRepository.kt` / `service/NoticeService.kt` / `service/KeepAliveScheduler.kt` / `notify/NotificationHelper.kt` | 改 | Task 2：关键路径埋点 |
| `client/android/app/src/main/java/com/notice/android/data/ConfigCipher.kt` | 建 | Task 3：加解密接口 |
| `client/android/app/src/main/java/com/notice/android/data/KeystoreConfigCipher.kt` | 建 | Task 3：Keystore AES-256-GCM 实现 |
| `client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt` | 改 | Task 3：token 密文读写 + 明文迁移 |
| `client/android/release.keystore` / `client/android/key` | 复制（**不入库**） | Task 4：开源版签名资产 |
| `client/android/app/build.gradle.kts` | 改 | Task 4/5：signingConfig + `buildConfig = true` |
| `client/android/docker/build-apk.sh` / `docker/run-build.sh` / `client/android/build-all.sh` | 改 | Task 4：支持 `BUILD_TYPE=release` 与口令透传 + apksigner 校验 |
| `client/android/app/src/main/java/com/notice/android/util/E2eLaunchConfig.kt` | 建 | Task 5：解析 E2E 启动参数（纯逻辑） |
| `client/android/e2e/run-e2e.sh` / `e2e/README.md` | 建 | Task 5：真机端到端脚本与说明 |

---

### Task 1: 隐藏附件入口（＋），保留托盘代码

**Files:**
- Modify: `client/android/app/src/main/res/layout/activity_main.xml:300-310`（`addBtn`）
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt:334-337`（`wireControls` 里的 ＋ 监听;那句注释在 :334）
- Modify: `client/AGENTS.md`（§11 末尾追加一条）
- Test: 真机 UI dump 断言（负向断言）

**Interfaces:**
- Consumes: 无
- Produces: `attachTray` 恒为 `GONE`、`addBtn` 恒为 `GONE`；后续媒体里程碑只需把两处改回并恢复监听（本 Task 在代码里留注释指明）

- [ ] **Step 1: XML 隐藏 ＋ 按钮**

`activity_main.xml` 中 `addBtn` 增加 `android:visibility="gone"`，并**新增**注释（XML 里原本没有这句"＋ 展开/收起附件托盘"，它只在 `MainActivity.kt:334`）：

```xml
        <!-- 附件入口暂隐藏(2026-09-15 决策):媒体/语音能力延后到 M5,见 client/AGENTS.md §11。
             恢复方式:删除本行 android:visibility,并在 MainActivity.wireControls 恢复 addBtn 点击监听。 -->
        <Button android:id="@+id/addBtn"
            android:layout_width="40dp"
            android:layout_height="40dp"
            android:visibility="gone"
```

- [ ] **Step 2: 去掉 ＋ 的点击监听，托盘保持收起**

`MainActivity.kt` 的 `wireControls()` 中删除下面这段（约 335-337 行）：

```kotlin
        // ＋ 展开/收起附件托盘。
        addBtn.setOnClickListener {
            attachTray.visibility = if (attachTray.visibility == View.GONE) View.VISIBLE else View.GONE
        }
```

替换为：

```kotlin
        // 附件入口已隐藏(2026-09-15):＋ 不可见,托盘恒收起;恢复见 activity_main.xml 注释与 client/AGENTS.md §11。
        attachTray.visibility = View.GONE
```

`bindViews()` 里 `attachTray.addView(AttachTrayView(this), ...)` 与 `addBtn` 字段**保留**（托盘内容照旧填充，仅不可见），不要删除 `AttachTrayView.kt`。

- [ ] **Step 3: 回写约束文档**

`client/AGENTS.md` §11 末尾追加：

```markdown
- **附件入口隐藏（2026-09-15）**：媒体/语音能力延后到独立里程碑，主界面 ＋ 按钮置 gone、托盘恒收起；
  AttachTrayView（文件/录音/图片灰态占位）代码保留，恢复时删除 addBtn 的 visibility="gone" 并恢复 wireControls 监听即可。
```

- [ ] **Step 4: 构建验证**

Run: `bash client/android/build-all.sh`
Expected: 末尾打印 `client/android/app/build/outputs/apk/debug/app-debug.apk`，退出码 0。

- [ ] **Step 5: 真机冒烟（负向断言）**

```bash
adb -s "$SERIAL" install -r client/android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" shell pm clear com.notice.android >/dev/null
adb -s "$SERIAL" shell am start -n com.notice.android/.MainActivity
sleep 3
adb -s "$SERIAL" shell uiautomator dump /sdcard/t1.xml >/dev/null
DUMP=$(adb -s "$SERIAL" shell cat /sdcard/t1.xml)
echo "$DUMP" | grep -q 'id/addBtn'     && { echo "FAIL: ＋ 仍在 UI 树中"; exit 1; }
echo "$DUMP" | grep -q 'id/attachTray' && { echo "FAIL: 托盘仍在 UI 树中"; exit 1; }
echo "$DUMP" | grep -qE '录音'          && { echo "FAIL: 托盘文案仍在 UI 树中"; exit 1; }
echo "PASS: 附件入口不可见"
```
Expected: 打印 `PASS: 附件入口不可见`。`GONE` 视图不会进入 uiautomator dump，故用 resource-id 精确断言。注意：`attachTray` 与「录音」两条**改动前就已通过**（托盘原本就是 `gone`），它们是回归护栏；**真正验证本次改动的只有 `id/addBtn`**。

- [ ] **Step 6: 提交**

```bash
git add client/android/app/src/main/res/layout/activity_main.xml \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/AGENTS.md
git commit -m "feat(android): 隐藏附件入口(媒体能力延后),托盘代码保留"
```

---

### Task 2: 运行日志（统一门面 + 环形文件 + 设置页查看/分享/清空）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/util/LogFileSink.kt`
- Create: `client/android/app/src/main/java/com/notice/android/util/NoticeLog.kt`
- Create: `client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt`
- Create: `client/android/app/src/test/java/com/notice/android/util/LogFileSinkTest.kt`
- Create: `client/android/app/src/test/java/com/notice/android/util/NoticeLogTest.kt`
- Modify: `client/android/app/src/main/AndroidManifest.xml`（注册 Activity）
- Modify: `client/android/app/src/main/java/com/notice/android/NoticeApp.kt`（init）
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（设置页行 + openLogs）
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`、`…/service/NoticeService.kt`、`…/service/KeepAliveScheduler.kt`、`…/notify/NotificationHelper.kt`（埋点）
- Modify: `client/AGENTS.md`（§11 追加日志口径，见 Step 10）

**Interfaces:**
- Consumes: Task 1 已改过的 `MainActivity.kt`（串行）
- Produces:
  - `NoticeLog.d/i/w/e(tag: String, msg: String)`、`NoticeLog.e(tag, msg, t: Throwable?)`
  - `NoticeLog.init(context: Context, debug: Boolean)`、`NoticeLog.readAll(maxChars: Int = 100_000): String`、`NoticeLog.clear()`
  - 导出/分享上限 **100k 字符**（UTF-16 约 200KB；Binder 事务上限约 1MB，塞 200k+ 字符会 `TransactionTooLargeException`）；文件按 byte 计量、截断按 char,两个口径不同
  - `LogFileSink(dir: File, maxBytes: Long = 512 * 1024, maxFiles: Int = 3)`，方法 `write(line: String)` / `readAll(maxChars)` / `clear()`

- [ ] **Step 1: 写失败的纯 JVM 单测（`LogFileSinkTest.kt`）**

```kotlin
package com.notice.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** LogFileSink 纯 JVM 单测(不依赖 Android/Robolectric):轮转、读取上限、清空。 */
class LogFileSinkTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun sink(maxBytes: Long = 100, maxFiles: Int = 3) =
        LogFileSink(tmp.root, maxBytes = maxBytes, maxFiles = maxFiles)

    @Test fun writesLineWithNewline() {
        val s = sink()
        s.write("hello")
        assertTrue(File(tmp.root, "app.log").readText().contains("hello"))
    }

    @Test fun rotatesWhenExceedingMaxBytes() {
        val s = sink(maxBytes = 20)
        repeat(5) { s.write("0123456789") }
        assertTrue("应产生 app.log.1", File(tmp.root, "app.log.1").exists())
        assertTrue(File(tmp.root, "app.log").length() <= 20)
    }

    @Test fun keepsAtMostMaxFilesAndDropsOldest() {
        val s = sink(maxBytes = 12, maxFiles = 3)
        repeat(10) { s.write("line-x") }
        val files = tmp.root.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf("app.log", "app.log.1", "app.log.2"), files)
    }

    @Test fun readAllKeepsNewestLinesWhenTruncated() {
        val s = sink(maxBytes = 24)                       // 每行 17B(含换行),隔次写入即轮转
        repeat(6) { i -> s.write("MSG-" + i + "-xxxxxxxxxx") }
        val text = s.readAll(maxChars = 40)
        assertTrue("截断后必须保留最新日志", text.contains("MSG-5"))
        assertFalse("不应保留最旧日志", text.contains("MSG-0"))
        assertTrue(text.length <= 40)
    }

    @Test fun clearRemovesEverything() {
        val s = sink()
        s.write("x")
        s.clear()
        assertFalse(File(tmp.root, "app.log").exists())
        assertEquals("", s.readAll())
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `TEST_CMD`（`<测试类>=com.notice.android.util.LogFileSinkTest`）
Expected: 编译失败（`Unresolved reference: LogFileSink`）。

- [ ] **Step 3: 实现 `LogFileSink.kt`**

```kotlin
package com.notice.android.util

import java.io.File

/**
 * 环形文件日志落地(纯 JVM,无 Android 依赖 → 可在宿主 JVM 单测)。
 *
 * 轮转:写前若 app.log 超 [maxBytes] → 从大到小先搬(app.log.1→app.log.2…),再 app.log→app.log.1;
 * 最多保留 [maxFiles] 个文件(含 app.log),更旧的被覆盖删除。
 * 时间戳由 [NoticeLog] 在行首拼装,本类只负责字节与轮转。
 */
class LogFileSink(
    private val dir: File,
    private val maxBytes: Long = 512 * 1024,
    private val maxFiles: Int = 3,
) {
    private val current: File get() = File(dir, "app.log")

    @Synchronized
    fun write(line: String) {
        if (!dir.exists()) dir.mkdirs()
        val bytes = (line + "\n").toByteArray()
        if (current.exists() && current.length() + bytes.size > maxBytes) rotate()
        current.appendBytes(bytes)
    }

    @Synchronized
    fun readAll(maxChars: Int = 100_000): String {
        // 轮转文件里 app.log 最新、app.log.N 最旧;按名称**降序**拼成"旧→新",
        // 于是 takeLast(maxChars) 保留的才是最新日志(顺序写反会保留最旧日志)。
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("app.log") }
            ?.sortedByDescending { it.name } ?: emptyList()
        val text = files.joinToString("") { runCatching { it.readText() }.getOrDefault("") }
        return if (text.length > maxChars) text.takeLast(maxChars) else text
    }

    @Synchronized
    fun clear() {
        // 只删自己的轮转文件,不误删目录内其它文件
        dir.listFiles { f -> f.isFile && f.name.startsWith("app.log") }?.forEach { it.delete() }
    }

    private fun rotate() {
        for (i in maxFiles - 1 downTo 1) {
            val src = if (i == 1) current else File(dir, "app.log." + (i - 1))
            if (!src.exists()) continue
            val dst = File(dir, "app.log." + i)
            if (dst.exists()) dst.delete()
            // rename 失败(文件被占用/跨卷)时只记 logcat,不抛异常打断写入路径
            if (!src.renameTo(dst)) android.util.Log.w("Notice", "log rotate rename failed: " + src.name)
        }
    }
}
```

> 注意 `readAll` 里 `joinToString("")` 不额外插分隔符：每个写入行自带换行，轮转是整文件切割。

- [ ] **Step 4: 跑测试确认通过**

Run: `TEST_CMD`（`com.notice.android.util.LogFileSinkTest`）
Expected: `BUILD SUCCESSFUL`，5 个用例全绿。

- [ ] **Step 5: 写 `NoticeLog` 的失败测试（`NoticeLogTest.kt`）**

```kotlin
package com.notice.android.util

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** NoticeLog 门面(Robolectric):级别过滤、文件落盘、脱敏、清空。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeLogTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = true)
        NoticeLog.clear()
    }

    @Test fun writesInfoToFile() {
        NoticeLog.i("TAG", "connected")
        assertTrue(NoticeLog.readAll().contains("I [TAG] connected"))
    }

    @Test fun filtersBelowMinLevel() {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = false)
        NoticeLog.d("TAG", "noisy")
        assertEquals("", NoticeLog.readAll())
    }

    @Test fun redactsTokenAndPassword() {
        NoticeLog.i("AUTH", "token=notice123 password: s3cr3t authorization=Bearer.abcdef")
        val text = NoticeLog.readAll()
        assertTrue(text.contains("***"))
        assertTrue("不得出现明文 token", !text.contains("notice123"))
        assertTrue(!text.contains("s3cr3t"))
        assertTrue(!text.contains("Bearer.abcdef"))
    }

    @Test fun clearEmptiesFile() {
        NoticeLog.i("TAG", "x")
        NoticeLog.clear()
        assertEquals("", NoticeLog.readAll())
    }
}
```

- [ ] **Step 6: 跑测试确认失败**

Run: `TEST_CMD`（`com.notice.android.util.NoticeLogTest`）
Expected: 编译失败（`Unresolved reference: NoticeLog`）。

- [ ] **Step 6b: 实现 `NoticeLog.kt` 并跑测试确认通过**

Run: `TEST_CMD`（`com.notice.android.util.NoticeLogTest`）
Expected: 4 个用例全绿。

```kotlin
package com.notice.android.util

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** 日志级别;落盘/过滤按 ordinal 比较。 */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/**
 * 统一日志门面(自研,不复制开源 App 的 AppLogger/LogsActivity 实现):
 * - 出口一:logcat(TAG 固定 Notice,行内含业务 tag);
 * - 出口二:环形文件 filesDir/logs/app.log(debug 默认 DEBUG 起,release 默认 INFO 起);
 * - 脱敏:token / password / authorization / secret 的值一律写成 ***;
 * - [init] 由 NoticeApp.onCreate 调用;未 init 时只走 logcat。
 */
object NoticeLog {

    private const val LOGCAT_TAG = "Notice"
    private const val MAX_EXPORT_CHARS = 100_000   // 分享走 EXTRA_TEXT,受 Binder 1MB 事务上限约束

    // DateTimeFormatter 线程安全(SimpleDateFormat 不是;日志点跨 Main/IO/原生回调线程)
    private val FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS")
    private val REDACT = Regex("(?i)(token|password|authorization|secret)\\s*[=:]\\s*\\S+")

    @Volatile private var minLevel = LogLevel.INFO
    @Volatile private var sink: LogFileSink? = null

    fun init(context: Context, debug: Boolean) {
        minLevel = if (debug) LogLevel.DEBUG else LogLevel.INFO
        sink = LogFileSink(File(context.filesDir, "logs"))
    }

    fun d(tag: String, msg: String) = log(LogLevel.DEBUG, tag, msg)
    fun i(tag: String, msg: String) = log(LogLevel.INFO, tag, msg)
    fun w(tag: String, msg: String) = log(LogLevel.WARN, tag, msg)
    fun e(tag: String, msg: String, t: Throwable? = null) =
        log(LogLevel.ERROR, tag, if (t == null) msg else msg + " : " + t.javaClass.simpleName + ": " + t.message)

    fun readAll(maxChars: Int = MAX_EXPORT_CHARS): String = sink?.readAll(maxChars) ?: ""
    fun clear() { sink?.clear() }

    internal fun resetForTest() { minLevel = LogLevel.INFO; sink = null }

    private fun log(level: LogLevel, tag: String, msg: String) {
        if (level.ordinal < minLevel.ordinal) return
        val line = redact("[" + tag + "] " + msg)   // 两个出口都脱敏:logcat 同样不许出现 token 明文
        when (level) {
            LogLevel.DEBUG -> Log.d(LOGCAT_TAG, line)
            LogLevel.INFO -> Log.i(LOGCAT_TAG, line)
            LogLevel.WARN -> Log.w(LOGCAT_TAG, line)
            LogLevel.ERROR -> Log.e(LOGCAT_TAG, line)
        }
        // 日志不得反过来影响业务:I/O 失败只降级,不抛异常(调用点未包 try)
        runCatching { sink?.write(LocalDateTime.now().format(FMT) + " " + level.name.first() + " " + line) }
    }

    /** 脱敏:保留字段名与分隔符,值替换为 ***。 */
    internal fun redact(msg: String): String = REDACT.replace(msg, "$1=***")
}
```

- [ ] **Step 7: 日志页 `LogsActivity` + 入口接线**

`client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt`（程序化 UI，与既有设置页风格一致；分享用文本 Intent，避免 FileProvider 配置）：

```kotlin
package com.notice.android.ui

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.notice.android.util.NoticeLog

/**
 * 运行日志页:查看最近日志 / 分享导出(纯文本,最多 100k 字符;超出仅保留尾部) / 清空 / 返回。
 * 只读展示,不解析内容;页面自身不落日志以免自激。
 * 独立实现:与开源 App 的 LogsActivity 仅功能定位相同,无任何代码/结构复制(client/AGENTS.md §1)。
 * 同步读:读取上限 100k 字符(约 200KB),主线程读可接受;若日后抬高上限,请改到 IO 线程。
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var body: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(btn("‹ 返回") { finish() })
        bar.addView(btn("分享") { share() })
        bar.addView(btn("清空") { confirmClear() })
        root.addView(bar)
        body = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
        }
        root.addView(
            ScrollView(this).apply { addView(body) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        setContentView(root)
        render()
    }

    private fun render() {
        val text = NoticeLog.readAll()
        body.text = text.ifEmpty { "(暂无日志:日志在首次写入后可见)" }
    }

    private fun share() {
        val text = NoticeLog.readAll()
        if (text.isEmpty()) { Toast.makeText(this, "暂无日志", Toast.LENGTH_SHORT).show(); return }
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                "分享运行日志",
            )
        )
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空运行日志")
            .setMessage("将删除本地日志文件,确定?")
            .setPositiveButton("清空") { _, _ -> NoticeLog.clear(); render() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
```

`AndroidManifest.xml` 在 `MainActivity` 的 `</activity>` 之后插入：

```xml
        <!-- Task 2:运行日志查看/分享页(仅应用内入口,不导出)。 -->
        <activity
            android:name=".ui.LogsActivity"
            android:exported="false"
            android:label="运行日志" />
```

`NoticeApp.onCreate()` 末尾加（文件顶部补 `import android.content.pm.ApplicationInfo` 与 `import com.notice.android.util.NoticeLog`）：

```kotlin
        NoticeLog.init(this, debug = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
```

`MainActivity.kt` 的 `refreshSettingsRows()` 中 `deviceAdapter.submit(...)` 列表里，在「清空全部消息」之后追加一行：

```kotlin
                SettingsRow.Action(
                    "运行日志",
                    "查看/分享最近日志(已脱敏,不含 token 明文)",
                    ::openLogs,
                ),
```

并在类内加：

```kotlin
    private fun openLogs() {
        startActivity(Intent(this, com.notice.android.ui.LogsActivity::class.java))
    }
```

- [ ] **Step 8: 关键路径埋点**

按下列位置各加 1 行（不重构逻辑、不改行为）：

| 文件 | 位置 | 语句 |
|---|---|---|
| `data/NoticeRepository.kt` | `connect()` / `disconnect()` 入口 | `NoticeLog.i("MQTT", "connect " + c.host + ":" + c.port + " topic=" + c.subscribeTopic)` / `NoticeLog.i("MQTT", "disconnect")` |
| `data/NoticeRepository.kt` | `handleIncoming()` 去重后 | `NoticeLog.i("MSG", "recv topic=" + topic + " id=" + (m.id ?: "-"))` |
| `data/NoticeRepository.kt` | `sendReplyTo()` 的 try 块内、`Result.success(Unit)`（:252）之前 | `NoticeLog.i("MSG", "sent topic=" + topic)` |
| `data/NoticeRepository.kt` | `historySync()` 结束 | `NoticeLog.i("SYNC", "history sync done")` |
| `service/NoticeService.kt` | `onCreate/onStartCommand/onDestroy` | `NoticeLog.i("SVC", "onCreate")` 等 |
| `service/KeepAliveScheduler.kt` | `handleKeepAlive` 的 `runCatching{…}`（:150-152）内,先把内联调用拆成变量 | `val st = repo.state()` / `val alive = repo.probeAlive()` / `val force = shouldForce(st, alive)` / `NoticeLog.i("KEEPALIVE", "state=" + st + " alive=" + alive + " force=" + force)` / `if (force) repo.forceReconnect()` |
| `notify/NotificationHelper.kt` | `messageNotification()` 开头、`activeMessageIds += …` 之后 | `NoticeLog.i("NOTIFY", "notify id=" + messageIdFor(entity))` |

**约束**：任何日志都不得写入 token 明文（`NoticeLog` 已对 `token=xxx` 形式脱敏，但禁止 `NoticeLog.i("CFG", cfg.token)` 这种裸传值）。

- [ ] **Step 9: 构建 + 真机冒烟**

```bash
bash client/android/build-all.sh
adb -s "$SERIAL" install -r client/android/app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" shell am start -n com.notice.android/.MainActivity
# 打开设置页 → 运行日志,确认有 MQTT/SVC 行;再点「分享」确认系统分享面板出现
adb -s "$SERIAL" exec-out screencap -p > /tmp/android-logs-page.png
```
Expected: 日志页有内容且不含 `notice123`；「清空」后页面显示「(暂无日志…)」。

- [ ] **Step 10: 回写 §11 并提交**

`client/AGENTS.md` §11 追加：

```markdown
- **运行日志（2026-09-15）**：NoticeLog 统一门面（logcat + filesDir/logs 环形文件 512KB×3,两个出口均脱敏），
  设置页「运行日志」可查看/分享/清空；纯 JVM 测试依赖 unitTests.isReturnDefaultValues = true（勿删）。
```

```bash
git add client/android/app/src/main/java/com/notice/android/util/LogFileSink.kt \
        client/android/app/src/main/java/com/notice/android/util/NoticeLog.kt \
        client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt \
        client/android/app/src/main/AndroidManifest.xml \
        client/android/app/src/main/java/com/notice/android/NoticeApp.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt \
        client/android/app/src/main/java/com/notice/android/service/NoticeService.kt \
        client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt \
        client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt \
        client/android/app/src/test/java/com/notice/android/util/LogFileSinkTest.kt \
        client/android/app/src/test/java/com/notice/android/util/NoticeLogTest.kt \
        client/AGENTS.md
git commit -m "feat(android): 运行日志(统一门面+环形文件+设置页查看/分享/清空;回写 AGENTS §11)"
```

---

### Task 3: 配置加密（Keystore AES-256-GCM，token 字段）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/ConfigCipher.kt`
- Create: `client/android/app/src/main/java/com/notice/android/data/KeystoreConfigCipher.kt`
- Create: `client/android/app/src/test/java/com/notice/android/data/FakeConfigCipher.kt`
- Create: `client/android/app/src/test/java/com/notice/android/data/NoticeConfigStoreTest.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（`saveConnection` 容错，见 Step 6）
- Modify: `client/AGENTS.md`（加密口径）

**Interfaces:**
- Consumes: Task 2 的 `NoticeLog.w`（解密失败告警）
- Produces: `ConfigCipher` 接口 `{ encrypt(plain: String): String; decrypt(blob: String): String }`；`NoticeConfigStore(context: Context, cipher: ConfigCipher = KeystoreConfigCipher())`（默认形参保证既有调用点 `NoticeConfigStore(this)` 不变）
  - prefs key 变化：`token`（旧明文）→ `token_enc`（密文）；`load()` 首次读到旧明文时**写出密文并删除明文**

- [ ] **Step 1: 写失败的 Robolectric 单测**

`client/android/app/src/test/java/com/notice/android/data/FakeConfigCipher.kt`：

```kotlin
package com.notice.android.data

/** 测试替身:可逆但不透明(Robolectric 无 AndroidKeyStore,真实实现只在真机/模拟器验证)。 */
class FakeConfigCipher : ConfigCipher {
    override fun encrypt(plain: String): String = "enc:" + plain.reversed()
    override fun decrypt(blob: String): String =
        if (blob.startsWith("enc:")) blob.removePrefix("enc:").reversed()
        else throw IllegalArgumentException("not a blob")
}
```

`client/android/app/src/test/java/com/notice/android/data/NoticeConfigStoreTest.kt`：

```kotlin
package com.notice.android.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** NoticeConfigStore token 加密/迁移/容错(Robolectric + FakeConfigCipher)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeConfigStoreTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val prefs get() = ctx.getSharedPreferences("notice_cfg", Context.MODE_PRIVATE)

    @Test fun saveStoresCiphertextAndLoadRoundTrips() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.save(NoticeConfig("10.0.0.1", 9091, 9090, "tok-123", "notice/#", false))

        val stored = prefs.getString("token_enc", null)
        assertTrue("密文应写入 token_enc", stored != null && stored.startsWith("enc:"))
        assertFalse("不得出现明文", stored!!.contains("tok-123"))
        assertFalse("旧明文 key 应被移除", prefs.contains("token"))
        assertEquals("tok-123", store.load().token)
    }

    @Test fun migratesLegacyPlaintextOnLoad() {
        prefs.edit().putString("token", "legacy-tok").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())

        assertEquals("legacy-tok", store.load().token)
        assertTrue("应写出密文", prefs.getString("token_enc", null)!!.startsWith("enc:"))
        assertFalse("应删除明文", prefs.contains("token"))
    }

    @Test fun corruptedCiphertextFallsBackToDefaultWithoutCrash() {
        prefs.edit().putString("token_enc", "not-a-blob").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertEquals(NoticeConfigStore.DEFAULT_TOKEN, store.load().token)
    }

    @Test fun emptyStoreUsesDefaultToken() {
        assertEquals(NoticeConfigStore.DEFAULT_TOKEN, NoticeConfigStore(ctx, FakeConfigCipher()).load().token)
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `TEST_CMD`（`com.notice.android.data.NoticeConfigStoreTest`）
Expected: 编译失败（`ConfigCipher` 不存在 / 构造器无 cipher 形参）。

- [ ] **Step 3: 实现接口与 store 改造**

`ConfigCipher.kt`：

```kotlin
package com.notice.android.data

/** 配置字段加解密抽象:真实实现走 AndroidKeyStore,单测注入 FakeConfigCipher(test 源集)。 */
interface ConfigCipher {
    fun encrypt(plain: String): String
    fun decrypt(blob: String): String
}
```

`NoticeConfigStore.kt` 改为（`loadOrganize/saveOrganize/loadTheme/saveTheme` 四个方法原样保留不动）：

```kotlin
class NoticeConfigStore(
    context: Context,
    private val cipher: ConfigCipher = KeystoreConfigCipher(),
) {
    private val prefs = context.getSharedPreferences("notice_cfg", Context.MODE_PRIVATE)

    fun load(): NoticeConfig = NoticeConfig(
        host = prefs.getString("host", "127.0.0.1")!!,
        port = prefs.getInt("port", 9091),
        httpPort = prefs.getInt("httpPort", 9090),
        token = loadToken(),
        subscribeTopic = prefs.getString("subscribeTopic", "notice/#")!!,
        autoConnect = prefs.getBoolean("autoConnect", false),
    )

    fun save(c: NoticeConfig) {
        prefs.edit()
            .putString("host", c.host)
            .putInt("port", c.port)
            .putInt("httpPort", c.httpPort)
            .putString("token_enc", cipher.encrypt(c.token))
            .remove("token")                      // 明文 key 彻底退场
            .putString("subscribeTopic", c.subscribeTopic)
            .putBoolean("autoConnect", c.autoConnect)
            .apply()
    }

    /** 密文优先;读到旧明文则**迁移**为密文并删除明文;密文损坏/Keystore 异常 → 回落默认值并告警。 */
    private fun loadToken(): String {
        prefs.getString("token_enc", null)?.let { blob ->
            runCatching { return cipher.decrypt(blob) }
                .onFailure { NoticeLog.w("CFG", "token 解密失败,回落默认值: " + it.javaClass.simpleName) }
            return DEFAULT_TOKEN
        }
        val legacy = prefs.getString("token", null)
        if (legacy != null) {
            val encrypted = runCatching { cipher.encrypt(legacy) }.getOrNull()
            if (encrypted != null) {
                prefs.edit().putString("token_enc", encrypted).remove("token").apply()
            }
            return legacy
        }
        return DEFAULT_TOKEN
    }

    // ---- UI 偏好(原有方法,保持不变):组织方式 / 主题 ----
    fun loadOrganize(): String = prefs.getString("organize", "conv")!!
    fun saveOrganize(v: String) { prefs.edit().putString("organize", v).apply() }
    fun loadTheme(): String = prefs.getString("theme", "system")!!
    fun saveTheme(v: String) { prefs.edit().putString("theme", v).apply() }

    companion object { const val DEFAULT_TOKEN = "notice123" }
}
```

（文件顶部补 `import com.notice.android.util.NoticeLog`。`NoticeConfig` data class 不变。）

**失败策略（明确）**：`save()` 加密失败**直接抛异常，绝不降级写明文**；因此 Step 6 要把 UI 侧调用点包一层 `runCatching`。

**调用点审计（Robolectric 无 AndroidKeyStore，别让测试打到真实 Keystore）**：
- `NoticeRepositorySendTest.kt:59` 构造了真实 `NoticeConfigStore(ctx)`，但只走 `sendReplyTo`（不碰 `cfg.load()`/`save()`）→ 安全；
- `NoticeRepository.historySync()` 会 `cfg.load()`：空 prefs 时 `loadToken()` 直接返回默认值，**不触发解密** → 安全；
- `BootReceiver`/`NoticeService` 只 `load()` → 安全；
- **规则**：今后任何测试若走到 `save()` 或“已有 `token_enc` 的 `load()`”，必须注入 `FakeConfigCipher`，否则 Robolectric 会因 Keystore 不可用而失败。

- [ ] **Step 4: 跑测试确认通过**

Run: `TEST_CMD`（`com.notice.android.data.NoticeConfigStoreTest`）
Expected: 4 个用例全绿（Corrupted 用例走告警分支回落 `notice123`）。

- [ ] **Step 5: 实现 `KeystoreConfigCipher.kt`**

```kotlin
package com.notice.android.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * AndroidKeyStore AES-256-GCM 实现(minSdk 29 起可用)。
 * 密文格式:Base64(iv[12] || ciphertext||tag[16]),每次加密新 IV。
 * 密钥别名 [alias] 常驻 Keystore,首次使用时生成,密钥不可导出。
 */
class KeystoreConfigCipher(
    private val alias: String = "notice_cfg_v1",
) : ConfigCipher {

    override fun encrypt(plain: String): String {
        // ⚠️ AndroidKeyStore 的 KeyGenParameterSpec 默认 randomizedEncryptionRequired=true,
        // 传自生成 IV 会在 cipher.init 抛 InvalidAlgorithmParameterException("Caller-provided IV not permitted")。
        // 因此这里**让 Keystore 生成 IV**(GCM 下恒 12 字节),再拼到密文头部;不要改成传 GCMParameterSpec。
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        return Base64.encodeToString(iv + cipher.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    override fun decrypt(blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        require(raw.size > IV_LEN) { "blob too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_LEN)))
        return String(cipher.doFinal(raw, IV_LEN, raw.size - IV_LEN))
    }

    @Synchronized   // 并发首次调用可能各自 generateKey 覆盖同一 alias,导致先前密文解不开
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val TAG_BITS = 128
    }
}
```

- [ ] **Step 6: `saveConnection` 容错 + 全量单测 + 构建 + 真机验证**

`MainActivity.saveConnection()` 里把落盘改成容错（Keystore 异常时提示而非崩溃）：

```kotlin
        val saved = runCatching { configStore.save(NoticeConfig(host, port, old.httpPort, token, topic, old.autoConnect)) }
        if (saved.isFailure) {
            NoticeLog.e("CFG", "配置保存失败", saved.exceptionOrNull())
            Toast.makeText(this, "配置保存失败,请重试", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch { runCatching { repository.connect(configStore.load()) } }
        Toast.makeText(this, "已保存,正在重连…", Toast.LENGTH_SHORT).show()
```

```bash
# 全量 JVM 单测(容器)
docker run --rm -v "$PWD:/src" -w /src/client/android notice-android-rust-builder:latest \
  bash -lc 'export ANDROID_HOME=/opt/android-sdk; ./gradlew --no-daemon :app:testDebugUnitTest'
# 构建 + 装机
bash client/android/build-all.sh
adb -s "$SERIAL" install -r client/android/app/build/outputs/apk/debug/app-debug.apk
```
真机步骤：设置页保存一次 token → `adb shell am force-stop com.notice.android` → 重新打开 → 仍能连上 broker（日志页有 MQTT connect 行）；再执行下面两条（**必须先正后负**，否则文件不存在时负断言会"空转通过"）：

```bash
# 正断言:密文确实落盘(这条失败说明加密链路没跑通,后面那条 0 是假通过)
adb -s "$SERIAL" shell run-as com.notice.android cat shared_prefs/notice_cfg.xml | grep -q 'token_enc' \
  || { echo "FAIL: token_enc 未落盘"; exit 1; }
# 负断言:明文不得出现
adb -s "$SERIAL" shell run-as com.notice.android cat shared_prefs/notice_cfg.xml | grep -q 'notice123' \
  && { echo "FAIL: token 明文落盘"; exit 1; } || echo "PASS: token 已密文落盘且无明文"
```
Expected: 打印 `PASS: token 已密文落盘且无明文`。

- [ ] **Step 7: 回写 `client/AGENTS.md`**

§11 追加：

```markdown
- **配置加密（2026-09-15）**：NoticeConfigStore 的 token 以 AndroidKeyStore AES-256-GCM 密文存于 token_enc
  （旧 token 明文在首次 load 时迁移并删除）；ConfigCipher 接口便于单测注入 fake；损坏密文回落默认值并告警。
```

- [ ] **Step 8: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/data/ConfigCipher.kt \
        client/android/app/src/main/java/com/notice/android/data/KeystoreConfigCipher.kt \
        client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt \
        client/android/app/src/test/java/com/notice/android/data/FakeConfigCipher.kt \
        client/android/app/src/test/java/com/notice/android/data/NoticeConfigStoreTest.kt \
        client/AGENTS.md
git commit -m "feat(android): token 配置改用 Keystore AES-256-GCM 加密并迁移旧明文"
```

---

### Task 4: 复用开源版签名证书，打通 signed release 构建

**Files:**
- Copy（**不入库**）: `/home/lan/workspace/go/notice/client/android/release.keystore` → `client/android/release.keystore`
- Copy（**不入库**）: `/home/lan/workspace/go/notice/client/android/key` → `client/android/key`
- Modify: `client/android/app/build.gradle.kts`（signingConfigs + buildTypes.release）
- Modify: `client/android/docker/build-apk.sh` / `docker/run-build.sh` / `client/android/build-all.sh`（`BUILD_TYPE` 与口令透传 + apksigner 校验）
- Modify: `client/AGENTS.md`（签名口径）
- Test: release 构建产物指纹 == 开源证书指纹

**Interfaces:**
- Consumes: 无（与 Task 2/3 独立，但改 `build.gradle.kts` 与 Task 5 串行）
- Produces: `bash client/android/build-all.sh`（默认 debug）与 `BUILD_TYPE=release bash client/android/build-all.sh`（产出 `app/build/outputs/apk/release/app-release.apk` 且已签名）；环境变量契约 `KEYSTORE_PASSWORD`/`KEY_PASSWORD`/`KEY_ALIAS`（默认 alias `notice`）

- [ ] **Step 1: 复制证书与口令文件（保持不出现在 git 索引）**

```bash
cp /home/lan/workspace/go/notice/client/android/release.keystore client/android/release.keystore
cp /home/lan/workspace/go/notice/client/android/key client/android/key
chmod 600 client/android/release.keystore client/android/key
if git status --porcelain | grep -qE "release.keystore|android/key"; then
  echo "FAIL: 密钥会被提交,检查 .gitignore"; exit 1
else
  echo "PASS: 密钥已被忽略"
fi
keytool -list -keystore client/android/release.keystore -storepass "$(cat client/android/key)" | head -5
```
Expected: `PASS: 密钥已被忽略` 与证书条目 `notice, PrivateKeyEntry`。

- [ ] **Step 2: 记录基线指纹（后续校验用）**

```bash
keytool -list -v -keystore client/android/release.keystore -storepass "$(cat client/android/key)" | grep -i "SHA256:"
```
Expected: `SHA256: BA:A7:90:CD:39:90:3A:99:6D:4D:04:14:5F:43:B0:17:CC:11:A6:49:7F:33:C5:29:B9:97:24:01:80:19:17:37`

- [ ] **Step 3: gradle 接入签名**

`client/android/app/build.gradle.kts` 在 `android { }` 内、`defaultConfig` 之前插入：

```kotlin
    // Task 4:复用内源开源版 release.keystore(文件与口令均已 .gitignore,严禁入库)。
    // 口令优先级:环境变量 KEYSTORE_PASSWORD > client/android/key 文件(与上游同款约定)。
    signingConfigs {
        create("release") {
            storeFile = rootProject.file("release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
                ?: rootProject.file("key").takeIf { it.exists() }?.readText()?.trim().orEmpty()
            keyAlias = System.getenv("KEY_ALIAS") ?: "notice"
            keyPassword = System.getenv("KEY_PASSWORD") ?: storePassword
        }
    }
```

把 `buildTypes` 改为（决策 A：不开 R8）：

```kotlin
    buildTypes {
        release {
            isMinifyEnabled = false        // 决策 A:先只加签名;R8/keep 规则另立任务
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
```

- [ ] **Step 4: 构建脚本支持 release**

`client/android/docker/build-apk.sh`：

1）顶部（`set -euo pipefail` 之后）加：

```bash
BUILD_TYPE="${BUILD_TYPE:-debug}"
if [ "$BUILD_TYPE" = "release" ] && [ -z "${KEYSTORE_PASSWORD:-}" ]; then
  echo "ERROR: release 构建需要 KEYSTORE_PASSWORD(或 client/android/key)" >&2
  exit 1
fi
```

2）把 `./gradlew --no-daemon :app:assembleDebug` 换成：

```bash
if [ "$BUILD_TYPE" = "release" ]; then
  ./gradlew --no-daemon :app:assembleRelease
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/release"
else
  ./gradlew --no-daemon :app:assembleDebug
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/debug"
fi
```

3）把找 APK 的两行改成用 `OUT_DIR`，并追加签名校验：

```bash
APK=$(ls -1 "$OUT_DIR"/*.apk 2>/dev/null | head -1 || true)
if [[ -z "$APK" ]]; then echo "ERROR: no APK produced in $OUT_DIR" >&2; exit 1; fi
echo "APK: $APK"; ls -la "$APK"

if [ "$BUILD_TYPE" = "release" ]; then
  APKSIGNER="$ANDROID_HOME/build-tools/35.0.0/apksigner"
  "$APKSIGNER" verify --print-certs "$APK" | grep -i "SHA-256 digest"
  "$APKSIGNER" verify --print-certs "$APK" | grep -qi "baa790cd39903a996d4d04145f43b017cc11a6497f33c529b997240180191737" \
    || { echo "ERROR: 签名指纹与开源证书不一致" >&2; exit 1; }
fi
```

`client/android/docker/run-build.sh` 的 `docker run` 参数加 4 个 `-e`（`BUILD_TYPE` 与三件套口令），口令缺省从本机 `client/android/key` 读：

```bash
# 不把口令塞进命令行(-e 会出现在宿主 ps / docker inspect 里):
# 仓库已挂载到容器 /src,gradle 直接读 client/android/key(600、已被 .gitignore 排除);
# 仅当调用方显式导出 KEYSTORE_PASSWORD/KEY_PASSWORD 时才透传,可见性由调用方自担。
docker run --rm \
  -e BUILD_TYPE="${BUILD_TYPE:-debug}" \
  ${KEYSTORE_PASSWORD:+-e KEYSTORE_PASSWORD="${KEYSTORE_PASSWORD}"} \
  ${KEY_PASSWORD:+-e KEY_PASSWORD="${KEY_PASSWORD}"} \
  -e KEY_ALIAS="${KEY_ALIAS:-notice}" \
  -v "$REPO:/src" \
  -v "$HOME/.ssh:/root/.ssh:ro" \
  -e CARGO_HOME=/build/cargo \
  -e CARGO_TARGET_DIR=/build/cargo-target \
  -v notice-android-cargo:/build/cargo \
  -v notice-android-cargo-target:/build/cargo-target \
  -v notice-android-gradle:/root/.gradle \
  -w /src \
  "$IMAGE" \
  bash /src/client/android/docker/build-apk.sh
```

`client/android/build-all.sh` 在 `ROOT=` 赋值后加 `export BUILD_TYPE="${BUILD_TYPE:-debug}"`，并把结尾取 APK 的两处（现硬编码 `app/build/outputs/apk/debug/`，见 `build-all.sh:44-48`）改成：

```bash
if [[ "$BUILD_TYPE" == "release" ]]; then
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/release"
else
  OUT_DIR="$ROOT/client/android/app/build/outputs/apk/debug"
fi
APK=$(ls -1 "$OUT_DIR"/*.apk 2>/dev/null | head -1 || true)
if [[ -z "$APK" ]]; then echo "ERROR: 未产出 APK($OUT_DIR)" >&2; exit 1; fi
ls -la "$APK"
```

> 另外在 `build-apk.sh` 里、gradle 之前加 `rm -rf "$OUT_DIR"`：否则 release 校验可能 `ls` 到上一轮的旧包，指纹校验形同虚设。release 构建**同样**要跑 build-all.sh 的三步（host cargo → ktgen → 容器 cargo-ndk + gradle），不要为图快跳过前两步,否则 jniLibs/bindings 是旧的。

- [ ] **Step 5: 构建 signed release 并校验指纹**

Run: `BUILD_TYPE=release bash client/android/build-all.sh`
Expected: 打印 `app/build/outputs/apk/release/app-release.apk`，apksigner 输出含
`Signer #1 certificate SHA-256 digest: baa790cd39903a996d4d04145f43b017cc11a6497f33c529b997240180191737`（与 Step 2 基线一致）。

- [ ] **Step 6: debug 回归 + 真机安装 release**

```bash
bash client/android/build-all.sh                        # debug 路径不被破坏
adb -s "$SERIAL" uninstall com.notice.android || true
adb -s "$SERIAL" install client/android/app/build/outputs/apk/release/app-release.apk
adb -s "$SERIAL" shell am start -n com.notice.android/.MainActivity
```
Expected: 安装成功、可启动、设置页可保存配置（release 构建无 E2E 启动参数，属预期）。

再验一条**新克隆可用性**（别人的机器上没有 keystore 时，debug 不能被签名配置拖死）：

```bash
mv client/android/release.keystore /tmp/release.keystore.bak
bash client/android/build-all.sh          # 期望仍成功:storeFile 只在 release 变体构建时才需要
mv /tmp/release.keystore.bak client/android/release.keystore
```
Expected: debug 构建成功（Gradle 配置期不校验 storeFile 是否存在）。

- [ ] **Step 7: 回写 `client/AGENTS.md`**

§11 追加：

```markdown
- **签名（2026-09-15）**：release 复用内源开源版 release.keystore(alias notice,SHA-256 baa790cd...3737)，
  文件与 key 口令均由 .gitignore 排除、不入库；口令也可用 KEYSTORE_PASSWORD/KEY_PASSWORD/KEY_ALIAS 覆盖。
  构建：BUILD_TYPE=release bash client/android/build-all.sh（容器内 apksigner 自动校验指纹）。R8/shrinkResources 暂不开（决策 A）。
  该证书是上游"本地测试"证书（CN=Notice Local Test，2016 起有效期至 2053），**仅用于内部测试分发**；对外发布须换正式 keystore。
  口令格式硬约束：PKCS12 不支持 store 与 key 口令不同，若显式传了不一致的 KEY_PASSWORD，keytool/apksigner 会忽略 keypass 或报错 —— 保持两者一致（或都不传，由 client/android/key 提供 store 口令、keypass 默认同值）。
```

- [ ] **Step 8: 提交（注意不要 add 密钥文件）**

```bash
git status --porcelain          # 复核:不得出现 release.keystore / key
git add client/android/app/build.gradle.kts client/android/docker/build-apk.sh \
        client/android/docker/run-build.sh client/android/build-all.sh client/AGENTS.md
git commit -m "build(android): 复用开源版证书打通 signed release 构建并校验指纹"
```

---

### Task 5: 真机 E2E 冒烟脚本（broker → 装包 → 注入配置 → 收发断言）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/util/E2eLaunchConfig.kt`
- Create: `client/android/app/src/test/java/com/notice/android/util/E2eLaunchConfigTest.kt`
- Create: `client/android/e2e/run-e2e.sh`
- Create: `client/android/e2e/README.md`
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（debug-only 启动参数接线）
- Modify: `client/android/app/build.gradle.kts`（`buildFeatures { buildConfig = true }`）

**Interfaces:**
- Consumes: Task 3 加密 store（`configStore.save(...)` 走密文落盘）、Task 4 的 `BUILD_TYPE` 构建入口、Task 2 的 `NoticeLog`
- Produces: `E2eLaunchConfig.from(intent: Intent?): E2eLaunchConfig?`；启动参数协议 `notice_e2e_enable` / `notice_e2e_host` / `notice_e2e_port` / `notice_e2e_http_port` / `notice_e2e_token` / `notice_e2e_topic`；脚本入口 `bash client/android/e2e/run-e2e.sh`（成功打印 `E2E PASS` 且退出码 0）

- [ ] **Step 1: 写失败的纯逻辑单测**

`client/android/app/src/test/java/com/notice/android/util/E2eLaunchConfigTest.kt`：

```kotlin
package com.notice.android.util

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** E2E 启动参数解析(Robolectric,无副作用)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class E2eLaunchConfigTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Test fun parsesAllFields() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_host", "127.0.0.1")
            .putExtra("notice_e2e_port", 9091)
            .putExtra("notice_e2e_http_port", 9090)
            .putExtra("notice_e2e_token", "notice123")
            .putExtra("notice_e2e_topic", "notice/#")
        assertEquals(
            E2eLaunchConfig("127.0.0.1", 9091, 9090, "notice123", "notice/#"),
            E2eLaunchConfig.from(i),
        )
    }

    @Test fun defaultsPortAndTopic() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_host", "10.0.0.2")
            .putExtra("notice_e2e_token", "t")
        assertEquals(E2eLaunchConfig("10.0.0.2", 9091, 9090, "t", "notice/#"), E2eLaunchConfig.from(i))
    }

    @Test fun returnsNullWhenDisabledOrMissing() {
        assertNull(E2eLaunchConfig.from(null))
        assertNull(E2eLaunchConfig.from(Intent(ctx, Any::class.java)))
        assertNull(E2eLaunchConfig.from(Intent(ctx, Any::class.java).putExtra("notice_e2e_enable", true)))
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `TEST_CMD`（`com.notice.android.util.E2eLaunchConfigTest`）
Expected: 编译失败（`Unresolved reference: E2eLaunchConfig`）。

- [ ] **Step 3: 实现 `E2eLaunchConfig.kt`**

```kotlin
package com.notice.android.util

import android.content.Intent

/**
 * E2E 专用启动参数（仅 debug 构建消费，见 MainActivity.onCreate 里的 BuildConfig.DEBUG 守卫）。
 *
 * 例：
 *   adb shell am start -n com.notice.android/.MainActivity --ez notice_e2e_enable true
 *       --es notice_e2e_host 127.0.0.1 --ei notice_e2e_port 9091 --es notice_e2e_token notice123
 *
 * 只读解析、不落盘；写入仍由 NoticeConfigStore（加密）完成，因此不绕过 Task 3 的安全链路。
 */
data class E2eLaunchConfig(
    val host: String,
    val port: Int,
    val httpPort: Int,
    val token: String,
    val topic: String,
) {
    companion object {
        const val PREFIX = "notice_e2e_"

        fun from(intent: Intent?): E2eLaunchConfig? {
            val i = intent ?: return null
            if (!i.getBooleanExtra(PREFIX + "enable", false)) return null
            val host = i.getStringExtra(PREFIX + "host") ?: return null
            val token = i.getStringExtra(PREFIX + "token") ?: return null
            return E2eLaunchConfig(
                host = host,
                port = i.getIntExtra(PREFIX + "port", 9091),
                httpPort = i.getIntExtra(PREFIX + "http_port", 9090),
                token = token,
                topic = i.getStringExtra(PREFIX + "topic") ?: "notice/#",
            )
        }
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

Run: `TEST_CMD`（`com.notice.android.util.E2eLaunchConfigTest`）
Expected: 3 个用例全绿。

- [ ] **Step 5: 打开 BuildConfig 并在 MainActivity 接线（仅 debug）**

`build.gradle.kts` 的 `android { }` 内加：

```kotlin
    buildFeatures {
        buildConfig = true   // Task 5:E2E 用 BuildConfig.DEBUG 守卫注入入口
    }
```

`MainActivity.onCreate` 中，在 `setContentView(R.layout.activity_main)` **之后**、`viewModel` 创建与 `ContextCompat.startForegroundService(...)` **之前**插入（保证配置先落盘，且 ViewModel/NoticeService 读到的是注入后的值）：

```kotlin
        // E2E(仅 debug):adb 注入连接参数 → 走正常加密 store 落盘,随后 NoticeService 按新配置连接。
        if (BuildConfig.DEBUG) {
            E2eLaunchConfig.from(intent)?.let { e2e ->
                val old = configStore.load()
                // 必须容错:save() 加密失败会抛异常(策略是不降级写明文),不能让它崩掉 onCreate。
                val saved = runCatching {
                    configStore.save(
                        NoticeConfig(e2e.host, e2e.port, e2e.httpPort, e2e.token, e2e.topic, old.autoConnect)
                    )
                }
                if (saved.isFailure) {
                    NoticeLog.e("E2E", "配置注入失败,后续断言必然失败", saved.exceptionOrNull())
                } else {
                    NoticeLog.i("E2E", "config injected host=" + e2e.host + " port=" + e2e.port + " topic=" + e2e.topic)
                }
            }
        }
```

（补 `import com.notice.android.util.E2eLaunchConfig`、`import com.notice.android.util.NoticeLog`。）

- [ ] **Step 6: 写 E2E 脚本 `client/android/e2e/run-e2e.sh`**

```bash
#!/usr/bin/env bash
# 真机端到端冒烟:本机 broker + adb reverse + debug APK + 收发/通知/token 断言。
# 前置:1 台已连接真机(adb devices 可见)、go 可用、容器镜像 notice-android-rust-builder:latest 就绪、
#       宿主 9090/9091 未被占用。
# 用法:SERIAL=xxx SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ADB="${ADB:-adb}"
PKG=com.notice.android
SERIAL="${SERIAL:-$("$ADB" devices | awk 'NR>1 && $2=="device"{print $1; exit}')}"
ART="$ROOT/client/android/e2e/artifacts"
mkdir -p "$ART"
[[ -n "$SERIAL" ]] || { echo "FAIL: 未发现已连接设备"; exit 1; }

TITLE="E2E-$RANDOM"
BODY="e2e-body-$TITLE"
TITLE2="$TITLE-bg"
BROKER_PID=""
cleanup() { [[ -n "$BROKER_PID" ]] && kill "$BROKER_PID" 2>/dev/null || true; }
trap cleanup EXIT

echo "== 1/8 启动本机 broker(9090/9091) =="
for p in 9090 9091; do            # 端口前置检查:被占用就失败,别把别人的 broker 误认为本次就绪
  if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
    echo "FAIL: 端口 $p 已被占用(先停掉已有 broker)"; exit 1
  fi
done
if [[ ! -x "$ROOT/server/notice-server" ]]; then
  (cd "$ROOT/server" && go build -o notice-server .)
fi
(cd "$ROOT/server" && exec ./notice-server >"$ART/broker.log" 2>&1) &
BROKER_PID=$!                     # exec 保证 $! 是 server 本体,cleanup 杀得干净
for _ in $(seq 1 30); do curl -sf http://127.0.0.1:9090/health >/dev/null && break; sleep 1; done
curl -sf http://127.0.0.1:9090/health >/dev/null || { echo "FAIL: broker 未就绪(见 artifacts/broker.log)"; exit 1; }
echo "PASS: broker 就绪"

echo "== 2/8 设备反向端口映射 =="
"$ADB" -s "$SERIAL" reverse "tcp:9090" "tcp:9090"
"$ADB" -s "$SERIAL" reverse "tcp:9091" "tcp:9091"

echo "== 3/8 构建 + 安装 debug APK =="
APK="$ROOT/client/android/app/build/outputs/apk/debug/app-debug.apk"
[[ "${SKIP_BUILD:-0}" == "1" ]] || bash "$ROOT/client/android/build-all.sh"
"$ADB" -s "$SERIAL" install -r "$APK" >/dev/null

echo "== 4/8 清数据 + 授予通知权限 + 注入 E2E 配置启动 =="
"$ADB" -s "$SERIAL" shell pm clear "$PKG" >/dev/null
# Android 13+ 需显式授予通知权限(API<33 自动具有);必须在 am start 之前授予,
# 否则首启的运行时权限对话框会盖住列表,导致后续 uiautomator dump 断言失败。
SDK="$("$ADB" -s "$SERIAL" shell getprop ro.build.version.sdk | tr -d '\r')"
if [[ "$SDK" -ge 33 ]]; then
  "$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
fi
"$ADB" -s "$SERIAL" shell am start -n "$PKG/.MainActivity" \
  --ez notice_e2e_enable true --es notice_e2e_host 127.0.0.1 \
  --ei notice_e2e_port 9091 --ei notice_e2e_http_port 9090 \
  --es notice_e2e_token notice123 --es notice_e2e_topic 'notice/#' >/dev/null

# 发布 + 轮询断言:启动瞬间 MQTT 可能尚未订阅完(消息非 retain,发早了会丢),
# 故每轮重发同一条(内容指纹去重,不会重复入库),最多 6 轮 × 5s。
push_and_wait() {   # $1=title $2=body $3=ui|notification
  local title="$1" body="$2" channel="$3"
  local i body_i
  for i in $(seq 1 6); do
    # 每轮用**唯一** body:仓储按 topic|content 指纹去重,重复同一条会被 SKIP;
    # 而后台通知只在"非前台收到新消息"时发射 —— 若首轮落在切后台生效前,重复同一条会永远不弹通知。
    body_i="$body-$i"
    curl -sf -X POST http://127.0.0.1:9090/webhook \
      -H 'Authorization: Bearer notice123' -H 'Content-Type: application/json' \
      -d "{\"title\":\"$title\",\"content\":\"$body_i\"}" >/dev/null
    sleep 5
    if [[ "$channel" == "ui" ]]; then
      "$ADB" -s "$SERIAL" shell uiautomator dump /sdcard/e2e.xml >/dev/null 2>&1 || true
      "$ADB" -s "$SERIAL" shell cat /sdcard/e2e.xml | grep -q -- "$body" && return 0
    else
      "$ADB" -s "$SERIAL" shell dumpsys notification --noredact | grep -q -- "$title" && return 0
    fi
  done
  # 失败留证:通知全量 + 最近日志,便于定位(前台/后台判定、权限、连接状态)
  "$ADB" -s "$SERIAL" shell dumpsys notification --noredact > "$ART/notif-fail-$i.txt" 2>/dev/null || true
  "$ADB" -s "$SERIAL" logcat -d -t 500 > "$ART/logcat-fail-$i.txt" 2>/dev/null || true
  return 1
}

echo "== 5/8 前台收消息(UI 断言) =="
push_and_wait "$TITLE" "$BODY" ui || { echo "FAIL: 前台未收到消息($BODY)"; exit 1; }
echo "PASS: 前台收到消息"

echo "== 6/8 后台收消息(通知断言) =="
"$ADB" -s "$SERIAL" shell input keyevent 3   # HOME
sleep 3
push_and_wait "$TITLE2" "$BODY-bg" notification || { echo "FAIL: 后台未弹通知($TITLE2)"; exit 1; }
echo "PASS: 后台弹出通知"

echo "== 7/8 token 密文落盘(先正后负) =="
"$ADB" -s "$SERIAL" shell run-as "$PKG" cat "shared_prefs/notice_cfg.xml" | grep -q "token_enc" \
  || { echo "FAIL: token_enc 未落盘(加密链路未跑通)"; exit 1; }
if "$ADB" -s "$SERIAL" shell run-as "$PKG" cat "shared_prefs/notice_cfg.xml" | grep -q "notice123"; then
  echo "FAIL: token 明文落盘"; exit 1
fi
echo "PASS: token 已密文落盘且无明文"

echo "== 8/8 截图存档 =="
"$ADB" -s "$SERIAL" exec-out screencap -p > "$ART/e2e-$(date +%Y%m%d-%H%M%S).png"
echo "E2E PASS  (artifacts: $ART)"
```

```bash
chmod +x client/android/e2e/run-e2e.sh
```

- [ ] **Step 7: 跑 E2E（一次全量，一次复用产物验证可重复）**

```bash
bash client/android/e2e/run-e2e.sh
SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh
```
Expected: 两次都以 `E2E PASS` 结束、退出码 0；`artifacts/` 下生成 `broker.log` 与截图。

- [ ] **Step 8: 写 `client/android/e2e/README.md`**

内容必须包含：
- 前置：1 台真机（`adb devices` 可见）、`go`、容器镜像、宿主 9090/9091 未被占用；
- 用法：默认 / `SKIP_BUILD=1` / `SERIAL=<序列号>`；
- 断言口径：前台用 `uiautomator dump` 查正文、后台用 `dumpsys notification` 查标题、`shared_prefs` 不得出现明文 token；
- 产物：`client/android/e2e/artifacts/`（`broker.log`、截图）；
- 故障排查：`adb reverse` 失效需重插 USB/`adb kill-server`；`uiautomator dump` 内容为空说明 App 不在前台；通知未弹先确认 `pm grant` 与系统通知开关；broker 起不来先看 `artifacts/broker.log`；
- 断言原理：UI 断言依赖 uiautomator 读 `TextView.getText()`（**完整文本**），会话列表 `maxLines=1 ellipsize=end` 不影响 `grep`；
  通知断言依赖 `dumpsys notification --noredact` 中的 `android.title`（厂商 ROM 输出形态可能不同，失败时看 `artifacts/notif-fail-*.txt`）；
- 链路依据：webhook 空 topic 回落到 broker 默认 topic `notice`（`server/config.yaml:30`、`server/handlers/webhook.go:237-239`），
  客户端订阅 `notice/#`，MQTT 规范 4.7.1.2 允许 `a/#` 命中 `a`，端到端可达；
- 设备假设：脚本按 `ro.build.version.sdk >= 33` 决定是否 `pm grant` 通知权限；本次验证设备为 API 29（该分支未实测，API 33+ 需另跑）；
- 已知限制：不覆盖媒体/语音（入口已隐藏）、不校验未读计数与历史补洞；CI 无设备，脚本仅本地跑。

- [ ] **Step 9: 全量单测回归 + 提交**

```bash
docker run --rm -v "$PWD:/src" -w /src/client/android notice-android-rust-builder:latest \
  bash -lc 'export ANDROID_HOME=/opt/android-sdk; ./gradlew --no-daemon :app:testDebugUnitTest'
git add client/android/app/src/main/java/com/notice/android/util/E2eLaunchConfig.kt \
        client/android/app/src/test/java/com/notice/android/util/E2eLaunchConfigTest.kt \
        client/android/e2e/run-e2e.sh client/android/e2e/README.md \
        client/android/.gitignore \
        client/android/app/build.gradle.kts \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt
git commit -m "test(android): 真机端到端冒烟脚本(配置注入/收发/通知/token 明文断言)"
```

> **必须**：在 `client/android/.gitignore`（不存在则新建一行）加 `e2e/artifacts/` 并随本 Task 提交 —— 截图是 PNG，根 `.gitignore` 的 `*.log` 盖不住它。

---

## 验收（全部 Task 完成后）

- [ ] 容器内 `./gradlew :app:testDebugUnitTest` 全绿：新增 `LogFileSinkTest`(5)、`NoticeLogTest`(4)、`NoticeConfigStoreTest`(4)、`E2eLaunchConfigTest`(3)，原有 5 个测试文件不回归。
- [ ] `BUILD_TYPE=release bash client/android/build-all.sh` 产出 `app-release.apk`，apksigner 指纹 = `baa790cd39903a996d4d04145f43b017cc11a6497f33c529b997240180191737`。
- [ ] `bash client/android/e2e/run-e2e.sh` 与 `SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh` 均 `E2E PASS`。
- [ ] 主界面无 ＋/附件托盘；设置页有「运行日志」且可查看/分享/清空。
- [ ] `adb shell run-as com.notice.android cat shared_prefs/notice_cfg.xml` 无 token 明文。
- [ ] `git status --porcelain` 不出现 `release.keystore` / `key`；`git log` 每个 Task 一个中文提交（共 5 个）。
- [ ] `client/AGENTS.md` §11 已回写附件入口、日志、加密、签名四项口径。

## 范围外（本次不做，明确登记）

- 媒体/语音能力本体（附件入口仅隐藏；恢复见 Task 1 注释）——独立里程碑：媒体上传 `POST /api/res`（返回签名 URL）、下载缓存、语音录制播放。
- R8 / `shrinkResources` 与自定义 proguard keep 规则（决策 A 明确延后）。
- Android 15(API35) `dataSync` 前台服务 6h 上限的 `specialUse`/退化方案（仍需 API35 真机验证）。
- 按 topic 精确未读细分、厂商角标、Compose 迁移、x86_64/armeabi ABI。
- Android job 进 `.gitlab-ci.yml`（runner 无设备；E2E 仅本地跑）。

## 执行注意

- 按 `client/AGENTS.md` §2，**动手改文件前先向用户列出本轮具体改动并取得确认**；本计划已获批，但每个 Task 开始前仍需一次简短确认。
- Task 1→2→3→5 都改 `MainActivity.kt`，Task 4→5 都改 `build.gradle.kts`：**必须按 Task 序号串行执行**，不要并行。
- 任何 `.keystore` / `key` / `local.properties` 都不得出现在提交里；提交前固定执行 `git status --porcelain` 复核。
- 不 push（需用户单独同意）。
