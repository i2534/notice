# 后台常驻与通知恢复（R12）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让「后台常驻收消息 + 消息通知」在 Android 15/16（含 HyperOS）上重新成立：换掉会被系统掐死的 FGS 类型、把"任何 FGS 启动失败"都变成不崩溃的降级、加固唤醒链与自愈、并让"离线积压"在回到前台时给出汇总提示。

**Architecture:** 三条独立改动叠加：(1) **服务类型契约**——`NoticeService` 由 `dataSync` 改为 `remoteMessaging`（官方未列入 6h 预算与 BOOT_COMPLETED 限制），并实现 `onTimeout` + 统一"启动失败不崩"的 `FgsStartGuard` 包装；(2) **唤醒链**——`KeepAliveScheduler` 增加"RECONNECTING 超时兜底"与 JobScheduler 第二唤醒路径（不引入新依赖），并显式检测精确闹钟权限；(3) **可见性自愈与提示**——回前台立即探活重连，并把"离线期间积压、回前台才补回"的消息汇总成一条提示。全部行为由纯函数 + JVM 单测守卫，真机/模拟器只做端到端验收。

**Tech Stack:** Kotlin + 原生 View、AGP 8.7.3 / Gradle 8.9、compileSdk 35 / targetSdk 35 / minSdk 29、Robolectric 4.10.3（`@Config(sdk=[33])`）、JUnit4；**不新增任何依赖**（第二唤醒路径用框架 `JobScheduler`，不用 WorkManager）。

**Spec:** `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` 的 **§1.12 R12**（用户报告与代码事实）、**§2.1 B1**、**§2.2 B2**、**§2.3 B3**、**§4**（未验证项）。

---

## 已实证事实（本计划的事实基础；执行者不得把它当假设重新论证）

| # | 事实 | 证据（2026-09-27 实测） |
|---|---|---|
| F1 | 无限制时，5min 保活 alarm 是**精确**的 | COL-AL10：`09:22:10.733 → 09:27:10` = **300.0s**，`force=false`；同窗口后台真实消息成功弹通知（`[MSG] recv` + `[NOTIFY] id=1229802526`） |
| F2 | 深 Doze 下 5min 请求被推迟到 **≈9min** | COL-AL10 `force-idle`（`mState=IDLE`）12 分钟窗口仅 **1 次**实际触发：请求 `09:32:10` → 实际 `09:36:10`（**晚 240s，直接观测**）；结束时请求 `09:41:10` 的 alarm 仍挂着（`expectedWhenElapsed=+52s`，**推算**出第二个 ≈9min 周期，未观测到第二次触发） |
| F3 | `dataSync` 预算耗尽 ⇒ **崩溃循环**，只有"用户把 App 切到前台"能恢复 | API 36 模拟器（预算缩短到 30s）：`ForegroundServiceDidNotStopInTimeException: A foreground service of type dataSync did not stop within its timeout` → alarm 重拉 → `ForegroundServiceStartNotAllowedException: Time limit already exhausted for foreground service type dataSync`；`exit-info reason=4 (APP CRASH(EXCEPTION))` |
| F4 | Android 15+ **禁止**从 `BOOT_COMPLETED` 起 `dataSync` FGS ⇒ 每次开机崩两次 | **API 36 模拟器**（`api36x`）真·重启（**非真机**：COL-AL10 是 API 29，无法验证该路径）：`ForegroundServiceStartNotAllowedException: FGS type dataSync not allowed to start from BOOT_COMPLETED!` @ `NoticeService.kt:66`；`ActivityManager: Showing crash dialog …`，AM 重试后**再崩一次** |
| F5 | **进程崩溃后会自行重启**（**来源未区分**：AM 重启崩溃服务 / `START_STICKY`；E1c 日志里未见 alarm 触发行，下一次 5min alarm 应在 ≈`09:35:23`，而重启发生在崩溃后 1.2s ⇒ 不能归因给 alarm） | 同 F3：`09:31:09` 崩溃 → `09:31:10.281` `[SVC] onCreate`（新 pid 4814）。**"alarm 能拉回进程"这一条在本轮实验里没有直接证据**；alarm 有效的直接证据是 F1 的 300.0s 精确触发与 F2 的 `*walarm*:…KEEP_ALIVE` + `09:36:10` 触发 |
| F6 | K90 上**活跃期最长 ≈30min、夜间 1h25m~8h30m** 的保活空档 **不能只由 Doze 解释**（F2 只把它压到 ≈9min） | 用户导出日志转述（**未入库、不可从磁盘核对**）：`[KEEPALIVE]` 相邻间隔 7min~8h30m ⇒ **"真因"仍是未验证项**（需 K90 的 `dumpsys alarm` / `exit-info`）；本计划不假设已定位 |
| F7 | `shouldForce(RECONNECTING)=false` ⇒ 卡在"重连中"时宿主完全不介入 | `KeepAliveScheduler.kt:73-77`；用户日志里 `state=RECONNECTING alive=false force=false` 是最高频行（探活确实跑了，但决策不动作） |
| F8 | 回前台瞬间补回的离线消息**必然静默** | `NoticeRepository.kt:97-98`（`!isForeground && NOTIFY`）+ `NoticeService.kt:49-53`（ON_START 先 `setForeground(true)` 并 `clearMessage()`）；用户导出日志（约 3.7 天）仅 2 条 `[NOTIFY]` |

**用户裁定（2026-09-27）**：离线积压**要**"汇总提示"（不接受"回前台就完全不提示"）。

---

## Global Constraints

- **构建（宿主快路径）**：`bash client/android/rebuild-ui.sh <gradle task>`。前置（均 gitignored、只在本机）：`client/android/local.properties`、`client/android/release.keystore` + `client/android/key`、`client/android/app/src/main/jniLibs/arm64-v8a/*.so`。
- **回归基线**：全量 JVM 单测 **369 例 / 52 suite / 0 失败**；命令 `bash client/android/rebuild-ui.sh :app:testDebugUnitTest`，计数以 `client/android/app/build/test-results/testDebugUnitTest/*.xml` 聚合为准（**最后一条测试命令必须是全量**，否则 XML 只留聚焦结果）。
- **禁止**用"删用例 / 放宽断言 / 改成恒真"换绿灯；既有用例变红只允许"改前提或换成等价的更严断言"，并在报告里逐条给 before/after。
- **FGS 契约**：`AndroidManifest.xml` 的 `NoticeService` 必须 `android:foregroundServiceType="remoteMessaging"`，权限用 `FOREGROUND_SERVICE_REMOTE_MESSAGING`；`FOREGROUND_SERVICE_DATA_SYNC` 必须**删除**（不再声明不用的类型）。`startForeground` 的 type 常量必须与之匹配。
- **不得崩溃**：任何 `startForegroundService` / `startForeground` 的**同步抛出**都不得逃逸（Android 12+ 后台启动限制、Android 15+ 预算耗尽、BOOT_COMPLETED 限制都会抛）。**注意边界**：异步的 `RemoteServiceException$ForegroundServiceDidNotStartInTime/DidNotStopInTime` **catch 不到**，它靠"及时 `startForeground` / `onTimeout` 里 `stopSelf()`"兜底 —— 别把这条约束写成"catch 住了就不会崩"。
- **不新增依赖**（Gradle 依赖树不变；第二唤醒路径用框架 `JobScheduler`）。
- **提交**：一次中文 commit / 任务；只 `git add` 本任务文件；**不 `git add -A`、不 push、不 amend**。
- **验收设备**：真机 COL-AL10（Android 10）＋ 模拟器 `api36x`（Android 16 / API 36，见 `docs/superpowers/notes/2026-09-23-android-edge-to-edge-insets.md` §5 的 x86_64 配方；x86_64 `.so` 用 docker 构建镜像 `notice-android-rust-builder:latest` + **临时** `abiFilters` 加 `x86_64`，**测完必须还原**）。
- **设备状态必须还原**：Doze（`deviceidle unforce`）、电池（`dumpsys battery reset`）、屏幕、`stay_on_while_plugged_in`、VirtualBox `win10`（如为腾 KVM 而 savestate，用完 `VBoxManage startvm win10` 恢复）。
- **诚实性**：只有**跑过**的结论才能写"已实测"；K90 的 8.5h 真因在本计划里始终是"未验证"（F6）。

---

## Review Focus

1. **换类型后是否真的不再被系统掐死**（用户最可能第一时间遇到）：`remoteMessaging` 在 Android 16 上既无 6h 预算、也不受 BOOT_COMPLETED 限制——**必须用 F3/F4 的同一实验重跑证明**，不得只靠文档推断。
2. **任何 FGS 启动失败都不得崩**：预算耗尽/后台限制/开机限制三条路径都要被 `FgsStartGuard` 覆盖；漏一个调用点（`MainActivity`、`BootReceiver`、`KeepAliveScheduler.onAlarm`）就等于把崩溃留着。
3. **回前台"立即探活"不得造成连接风暴**：新触发源必须复用现有 `probing` 互斥与 `handleKeepAlive` 单入口，避免与 NetworkCallback/alarm 并发拨号。
4. **汇总提示不得误报**：用户一直在线、连续看列表时**不该**弹"离线期间收到 N 条"；只有"非 CONNECTED → CONNECTED 后短时间内入库"的消息才计入。
5. **精确闹钟权限缺失/被收回时的降级要可诊断**：降级为 `setAndAllowWhileIdle` 时必须留日志（否则 F6 这类"真因"永远查不出来），且不得让保活退化成"永不唤醒"。

---

## File Structure

**创建**
- `client/android/app/src/main/java/com/notice/android/service/FgsStartGuard.kt` — FGS 启动/`startForeground` 的安全包装（唯一入口，异常不逃逸）。
- `client/android/app/src/main/java/com/notice/android/service/KeepAliveJobService.kt` — JobScheduler 第二唤醒路径（15min 周期、`setPersisted(true)`）。
- `client/android/app/src/main/java/com/notice/android/data/BacklogSummary.kt` — "离线积压"判据与文案（纯函数）。
- 测试：`service/FgsTypeContractTest.kt`、`service/FgsStartGuardTest.kt`（同时覆盖 `FgsTypes.forSdk`）、`service/KeepAliveJobTest.kt`、`data/BacklogSummaryTest.kt`、`data/NoticeRepositoryBacklogTest.kt`（+ 改写/追加到既有 `service/KeepAliveSchedulerTest.kt`）。

**修改**
- `client/android/app/src/main/AndroidManifest.xml` — 换 FGS 类型/权限、注册 `KeepAliveJobService`。
- `client/android/app/src/main/java/com/notice/android/service/NoticeService.kt` — `startForeground` 走包装 + `onTimeout` + 启动失败降级。
- `client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt` — RECONNECTING 兜底、精确闹钟检测与日志、JobScheduler 注册、回前台探活入口。
- `client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt`、`client/android/app/src/main/java/com/notice/android/MainActivity.kt` — 改走 `FgsStartGuard`。
- `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt` — 连接状态变化打点 + 离线积压计数。
- `client/android/app/src/main/java/com/notice/android/MainActivity.kt` — 汇总提示接线。
- 文档：`docs/superpowers/notes/2026-09-25-…-open-issues.md`、`client/AGENTS.md`（§11）、必要处渲染/通知 spec。

---

### Task 1: FGS 类型契约（`dataSync` → `remoteMessaging`）+ 永不因 FGS 限制崩溃

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/service/FgsStartGuard.kt`
- Modify: `client/android/app/src/main/AndroidManifest.xml`
- Modify: `client/android/app/src/main/java/com/notice/android/service/NoticeService.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt`、`client/android/app/src/main/java/com/notice/android/MainActivity.kt`、`client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt`（只改 `onAlarm` 的启动调用）
- Test: `client/android/app/src/test/java/com/notice/android/service/FgsTypeContractTest.kt`、`client/android/app/src/test/java/com/notice/android/service/FgsStartGuardTest.kt`

**Interfaces:**
- Produces:
  - `FgsTypes.forSdk(sdkInt: Int): Int` —— **纯函数**：`sdkInt >= 34` 返回 `ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING`，否则返回 `0`（`FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING` 与 `FOREGROUND_SERVICE_REMOTE_MESSAGING` **都是 API 34 才引入**，本 App `minSdk=29` ⇒ 老平台一律传 0，避免传平台不认识的位）。
  - `FgsStartGuard.start(context: Context, serviceClass: Class<*>): Boolean`、`FgsStartGuard.startForegroundSafely(service: Service, id: Int, notification: Notification, type: Int): Boolean`，二者各有 `@VisibleForTesting internal var` 可注入的底层动作（见 Step 7），使"被系统拒绝"这条路径可被 JVM 单测确定性地覆盖。
  - `NoticeService.onTimeout(startId: Int, fgsType: Int)`。
- Consumes: 既有 `NotificationHelper.NOTIFICATION_ID_SERVICE` / `serviceNotification(context)`、既有 `NoticeLog`。

- [ ] **Step 1: 写失败测试（类型契约）**

```kotlin
package com.notice.android.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 服务类型契约:必须 remoteMessaging(AOSP:`remoteMessaging` 既无 6h 预算,也不受 BOOT_COMPLETED 限制)、
 * 且不再声明 dataSync。用 DOM 解析**结构化**断言属性挂在正确的 <service> 上(String.contains 分不清注释/声明)。
 */
class FgsTypeContractTest {

    private val doc = DocumentBuilderFactory.newInstance()
        .apply { isNamespaceAware = true }
        .newDocumentBuilder()
        .parse(File("src/main/AndroidManifest.xml"))

    private fun services(): List<Element> {
        val nodes = doc.getElementsByTagName("service")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.attr(name: String): String? =
        getAttributeNS("http://schemas.android.com/apk/res/android", name)

    @Test
    fun noticeServiceDeclaresRemoteMessagingOnly() {
        val svc = services().firstOrNull { it.attr("name") == ".service.NoticeService" }
        assertNotNull("必须声明 NoticeService", svc)
        assertEquals("remoteMessaging", svc!!.attr("foregroundServiceType"))
        assertFalse(
            "不得再声明 dataSync",
            services().any { (it.attr("foregroundServiceType") ?: "").contains("dataSync") },
        )
    }

    @Test
    fun manifestRequestsRemoteMessagingPermissionNotDataSync() {
        val text = File("src/main/AndroidManifest.xml").readText()
        assertTrue(text.contains("android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING"))
        assertFalse(text.contains("android.permission.FOREGROUND_SERVICE_DATA_SYNC"))
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*FgsTypeContractTest*'`
Expected: FAIL（当前 manifest 是 `dataSync`）

- [ ] **Step 3: 改 manifest**

`AndroidManifest.xml:` 把 `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />` 换成
`<uses-permission android:name="android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING" />`；
把 `NoticeService` 的 `android:foregroundServiceType="dataSync"` 换成 `android:foregroundServiceType="remoteMessaging"`。

- [ ] **Step 4: 运行确认通过**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*FgsTypeContractTest*'`
Expected: PASS（2 例）

- [ ] **Step 5: 写失败测试（类型选择 + 启动兜底）**

```kotlin
package com.notice.android.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FgsStartGuardTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @After
    fun restore() {
        FgsStartGuard.starter = FgsStartGuard.defaultStarter
        FgsStartGuard.foregroundStarter = FgsStartGuard.defaultForegroundStarter
    }

    @Test
    fun forSdkUsesRemoteMessagingOnlyFrom34() {
        assertEquals("API29 不得传平台不认识的类型位", 0, FgsTypes.forSdk(29))
        assertEquals(0, FgsTypes.forSdk(33))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            FgsTypes.forSdk(34),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            FgsTypes.forSdk(36),
        )
    }

    @Test
    fun startReturnsFalseWhenSystemRejectsInsteadOfThrowing() {
        FgsStartGuard.starter = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") }
        assertFalse(FgsStartGuard.start(ctx, NoticeService::class.java))
    }

    @Test
    fun startForegroundSafelyReturnsFalseWhenSystemRejectsInsteadOfThrowing() {
        // Service.onBind 是抽象方法,必须实现(否则编译不过)
        val service = object : Service() {
            override fun onBind(intent: Intent): IBinder? = null
        }
        FgsStartGuard.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("did not stop within its timeout") }
        assertFalse(
            FgsStartGuard.startForegroundSafely(
                service, 1, Notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            ),
        )
    }
}
```

- [ ] **Step 6: 运行确认失败**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*FgsStartGuardTest*'`
Expected: 编译失败（`FgsTypes` / `FgsStartGuard` 不存在）

- [ ] **Step 7: 实现 `FgsStartGuard`（含可注入的底层动作）**

```kotlin
package com.notice.android.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.annotation.VisibleForTesting
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.notice.android.util.NoticeLog

/**
 * 前台服务类型选择(R12 F3/F4):REMOTE_MESSAGING 类型与 FOREGROUND_SERVICE_REMOTE_MESSAGING 权限
 * 都是 **API 34** 才引入,而本 App minSdk=29 ⇒ 34 以下一律传 0(不传平台不认识的类型位)。
 */
object FgsTypes {
    fun forSdk(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
}

/**
 * 前台服务启动兜底(R12 F3/F4):任何"系统不允许启动 FGS"的情况都不得让 App 崩溃 ——
 * 覆盖 Android 12+ 后台启动限制、Android 15+ dataSync 预算耗尽、BOOT_COMPLETED 限制。
 * 全部 FGS 启动点必须经此入口(NoticeService/MainActivity/BootReceiver/KeepAliveScheduler.onAlarm)。
 */
object FgsStartGuard {

    private const val TAG = "FGS"

    /** 默认启动动作(生产);测试可替换成抛异常的实现来覆盖"被拒"路径。 */
    internal val defaultStarter: (Context, Class<*>) -> Unit = { c, k ->
        ContextCompat.startForegroundService(c, Intent(c, k))
    }
    internal val defaultForegroundStarter: (Service, Int, Notification, Int) -> Unit = { s, id, n, t ->
        ServiceCompat.startForeground(s, id, n, t)
    }

    @VisibleForTesting internal var starter: (Context, Class<*>) -> Unit = defaultStarter
    @VisibleForTesting internal var foregroundStarter: (Service, Int, Notification, Int) -> Unit = defaultForegroundStarter

    /** 发出启动请求;返回是否发出(不代表服务已起来)。被拒时记日志并返回 false。 */
    fun start(context: Context, serviceClass: Class<*>): Boolean = try {
        starter(context, serviceClass)
        NoticeLog.i(TAG, "startForegroundService ok: " + serviceClass.simpleName)
        true
    } catch (e: RuntimeException) {
        NoticeLog.w(TAG, "startForegroundService 被拒: " + e.javaClass.simpleName + ": " + e.message)
        false
    }

    /** 安全 startForeground;被拒时返回 false(调用方须降级,不得继续假装自己是前台服务)。 */
    fun startForegroundSafely(service: Service, id: Int, notification: Notification, type: Int): Boolean = try {
        foregroundStarter(service, id, notification, type)
        NoticeLog.i(TAG, "startForeground ok type=" + type)
        true
    } catch (e: RuntimeException) {
        NoticeLog.w(TAG, "startForeground 被拒: " + e.javaClass.simpleName + ": " + e.message)
        false
    }
}
```

- [ ] **Step 8: 运行确认通过**（3 例）

- [ ] **Step 9: 接线 `NoticeService`（按 SDK 选类型 + 失败降级 + `onTimeout`）**

⚠️ `NoticeService.kt` 现有 imports **不含 `android.os.Build`**，本步必须先加 `import android.os.Build`；Step 10 之后 `ServiceInfo` / `ContextCompat` 可能变成未使用（仅 warning，可顺手清理）。

新增字段与 `onCreate`：

```kotlin
    /** 前台服务是否可用(false = 本次启动被系统拒绝,服务须立即退出,不得继续跑半个服务)。 */
    @Volatile private var fgsAvailable = false

    override fun onCreate() {
        super.onCreate()
        NoticeLog.i("SVC", "onCreate")
        repository = (application as NoticeApp).repository
        val started = FgsStartGuard.startForegroundSafely(
            this,
            NotificationHelper.NOTIFICATION_ID_SERVICE,
            NotificationHelper.serviceNotification(this),
            FgsTypes.forSdk(Build.VERSION.SDK_INT),
        )
        if (!started) {
            // 降级:不继续跑(否则系统会在 ~10s 后按"未调用 startForeground"处理),交给 alarm/JobScheduler 下次重试。
            NoticeLog.w("SVC", "前台服务启动失败,本次不启动并退出 (稍后由保活重试)")
            stopSelf()
            return
        }
        fgsAvailable = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundObserver)
    }
```

`onStartCommand` 开头加守卫（`onCreate` 已 `stopSelf` 时仍可能被投递一次）：

```kotlin
        if (!fgsAvailable) {
            NoticeLog.w("SVC", "onStartCommand 但前台服务不可用,直接退出")
            stopSelf()
            return START_NOT_STICKY
        }
```

并新增：

```kotlin
    /** Android 15+ 的 FGS 超时回调(R12 F3):系统只给几秒。**必须 `stopSelf()`(无参)** ——
     * `stopSelf(startId)` 只在"最近一次 startId 恰好等于传入值"时才停,而本服务每 5min 就被 alarm
     * `startForegroundService` 刷一次 startId,极易停不掉 → 系统照抛内部异常杀进程。
     * 诚实说明:**换成 remoteMessaging 后,系统不会因 6h 再调用本回调**(该超时只作用于
     * dataSync / mediaProcessing / shortService)。保留它是保险,不要把它写成"本次修复的兜底"。 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        NoticeLog.w("SVC", "onTimeout startId=" + startId + " fgsType=" + fgsType)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
```

**并修 `onDestroy` 的连接解耦**（否则"本次启动被拒 → stopSelf → onDestroy 无条件 `repository.disconnect()`"会把 `MainActivity` 保存设置时建立的连接一起拆掉）：

```kotlin
        // 只有本次实例确实接管过前台服务/连接时才断开;被拒而降级的实例不得拆别人的连接。
        if (fgsAvailable) {
            (application as NoticeApp).appScope.launch { runCatching { repository.disconnect() } }
        } else {
            NoticeLog.i("SVC", "本次实例未接管连接,onDestroy 不断开")
        }
```

- [ ] **Step 10: 其余启动点改走 `FgsStartGuard`**

- `BootReceiver.kt`：`ContextCompat.startForegroundService(...)` → `FgsStartGuard.start(context, NoticeService::class.java)`
- `MainActivity.kt`（`:273-274` 那处）：同上
- `KeepAliveScheduler.onAlarm()`：`runCatching { ContextCompat.startForegroundService(app, Intent(app, NoticeService::class.java)) }` → `FgsStartGuard.start(app, NoticeService::class.java)`

**并新增源码契约测试** `FgsStartGuardWiringTest`（与 `FgsTypeContractTest` 同风格，读源码文本）：

```kotlin
package com.notice.android.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** RF2:所有 FGS 启动点必须经 FgsStartGuard,漏一个就把崩溃留着。 */
class FgsStartGuardWiringTest {

    private val files = listOf(
        "src/main/java/com/notice/android/MainActivity.kt",
        "src/main/java/com/notice/android/receiver/BootReceiver.kt",
        "src/main/java/com/notice/android/service/KeepAliveScheduler.kt",
    )

    @Test
    fun everyStartSiteGoesThroughTheGuard() {
        for (f in files) {
            val src = File(f).readText()
            assertFalse("$f 不得再直接调用 startForegroundService", src.contains("ContextCompat.startForegroundService"))
            assertTrue("$f 必须经 FgsStartGuard.start", src.contains("FgsStartGuard.start"))
        }
    }
}
```

- [ ] **Step 11: 全量回归 + 编译两个变体**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` → 期望 **375 例 / 0 失败**（369 + 本任务 6 例：`FgsTypeContractTest` 2 + `FgsStartGuardTest` 3 + `FgsStartGuardWiringTest` 1）
Run: `bash client/android/rebuild-ui.sh :app:assembleDebug :app:compileDebugAndroidTestKotlin` → 期望 `BUILD SUCCESSFUL`

- [ ] **Step 12: 真机验收（API 29！这是"老平台传 type"的唯一实测面；必须先过这关）**

```bash
S=9YE0218516009203
bash client/android/rebuild-ui.sh :app:assembleRelease
adb -s $S install -r client/android/app/build/outputs/apk/release/app-release.apk
adb -s $S logcat -c
adb -s $S shell am force-stop com.notice.android
adb -s $S shell am start -n com.notice.android/.MainActivity >/dev/null
sleep 8
adb -s $S shell "dumpsys activity services com.notice.android | grep -E 'ServiceRecord|isForeground|types='"
adb -s $S shell "logcat -d -b crash" | grep -i "notice\|Exception" || echo "✅ 无崩溃"
```
Expected：`isForeground=true`；`logcat -b crash` 无 `IllegalArgumentException`/`MissingForegroundServiceTypeException`/其它异常；`logcat -s Notice | grep '[FGS]'` **没有**"被拒"行（被 catch 的异常不会进 crash buffer，必须看这行）。
⚠️ **不要**断言 `types=`：AOSP 的 `ServiceRecord.dump` 直到 **API 34** 才输出 `types=`，API 29 真机上该字段根本不存在（已实测）。API 29 这一关只能证明"能起、不崩"；**声明类型用 APK 侧证明**：
```bash
$ANDROID_HOME/build-tools/35.0.0/aapt2 dump xmltree --file AndroidManifest.xml \
  client/android/app/build/outputs/apk/release/app-release.apk | grep -A2 NoticeService
```
Expected：`android:foregroundServiceType=(type 0x...)0x00000200`（=1<<9 remoteMessaging）。
⚠️ **若这里失败**（老平台拒绝 manifest 里的未知 type 或 3 参 `startForeground`），按顺序降级并**在报告里记录实测结果**：
① 先确认不是自己的 bug（`FgsTypes.forSdk(29)==0`、`startForegroundSafely` 传的就是 0）⇒ ② `SDK_INT < 34` 分支直接调平台两参 `service.startForeground(id, notification)`（`androidx.core:core:1.13.0` 的 `ServiceCompat` **只有 4 参重载**，没有 2 参重载，别写不存在的 API）⇒ ③ 仍失败才考虑回退 manifest 为 `dataSync|remoteMessaging` 双声明 —— 但**这条会与 Global Constraints（必须删 dataSync）和 `FgsTypeContractTest` 冲突**，因此必须先停手、把契约与用例一起改写并**重新走一次评审**，不得在本任务内私自放宽。**不得**用"大概能行"结案。

- [ ] **Step 13: 模拟器验收（复跑 F3/F4 同一实验；不通过不得提交）**

```bash
# 前置:按 real-machine-testing / notes §5 起 api36x,并临时把 x86_64 加进 abiFilters 出 debug 包装上(测完还原)
E=emulator-5554
# BEFORE(必留对照):同一实验在旧 build(dataSync)上会崩 —— 用本计划改动前的 release/debug 包先跑一遍留证据
adb -s $E shell device_config set_sync_disabled_for_tests persistent
adb -s $E shell device_config put activity_manager data_sync_fgs_timeout_duration 30000
adb -s $E logcat -c; adb -s $E logcat -b crash -c
adb -s $E shell am force-stop com.notice.android
adb -s $E shell am start -n com.notice.android/.MainActivity >/dev/null
sleep 6; adb -s $E shell input keyevent KEYCODE_HOME     # 后台化
sleep 120
adb -s $E shell "logcat -d -b crash" | grep -i "notice\|Exception" || echo "✅ 无崩溃"
# AFTER(关键新增):换类型后必须证明"运行时类型确实变了",否则这是空实验
adb -s $E shell "dumpsys activity services com.notice.android | grep -o 'types=[0-9A-F]*'"
adb -s $E shell "logcat -d -s Notice | grep '\[FGS\]'" || true
adb -s $E shell "dumpsys activity exit-info com.notice.android" | grep -A3 "ApplicationExitInfo #0"
# 还原模拟器状态(Global Constraints 要求)
adb -s $E shell device_config delete activity_manager data_sync_fgs_timeout_duration
adb -s $E shell device_config set_sync_disabled_for_tests none
```
Expected：
- **`types=` 必须是 `0x00000200`（remoteMessaging）** —— 这是"类型真的生效"的唯一证据（`data_sync_fgs_timeout_duration` 只对 dataSync 有意义，换类型后这个开关**不再触发任何超时**，所以"没崩"本身不构成证据）；
- `[FGS]` 里没有"被拒"行；`exit-info` 无新的 `APP CRASH`；
- BEFORE 那一步要留下**改动前**的崩溃原文作对照（否则无法排除"实验根本没跑起来"）。

- [ ] **Step 14: 提交**

```bash
git add client/android/app/src/main/AndroidManifest.xml \
  client/android/app/src/main/java/com/notice/android/service/FgsStartGuard.kt \
  client/android/app/src/main/java/com/notice/android/service/NoticeService.kt \
  client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt \
  client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt \
  client/android/app/src/main/java/com/notice/android/MainActivity.kt \
  client/android/app/src/test/java/com/notice/android/service/FgsTypeContractTest.kt \
  client/android/app/src/test/java/com/notice/android/service/FgsStartGuardTest.kt
git commit -m "fix(android): 前台服务改用 remoteMessaging 并兜底启动失败,修 Android 15+ 预算耗尽与开机崩溃(R12)"
```

---

### Task 2: 唤醒链加固（RECONNECTING 兜底 + 精确闹钟检测 + JobScheduler 第二路径）

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt`
- Create: `client/android/app/src/main/java/com/notice/android/service/KeepAliveJobService.kt`
- Modify: `client/android/app/src/main/AndroidManifest.xml`（注册 `KeepAliveJobService`）
- Test: `client/android/app/src/test/java/com/notice/android/service/KeepAliveSchedulerTest.kt`、`client/android/app/src/test/java/com/notice/android/service/KeepAliveJobTest.kt`

**Interfaces:**
- Produces: `KeepAliveScheduler.shouldForce(st: NtConnectionState, alive: Boolean, reconnectingMs: Long): Boolean`、`KeepAliveScheduler.RECONNECTING_FORCE_MS`、`KeepAliveScheduler.scheduleJob(context: Context)`、`KeepAliveScheduler.canScheduleExact(sdkInt: Int, canExact: () -> Boolean): Boolean`（**inline 纯函数 + lambda 短路**：API<31 时**绝不调用** lambda，避免在 minSdk=29 上调用 API31+ 的 `AlarmManager.canScheduleExactAlarms()` 触发 `NoSuchMethodError`）、`KeepAliveScheduler.JOB_ID_KEEP_ALIVE`（`internal const`，测试要读）、`KeepAliveJobService`。
- Consumes: Task 1 的 `FgsStartGuard.start`。

- [ ] **Step 1: 改测试（RECONNECTING 兜底）——注意这是**语义变更**，必须按"改写而非删除"处理**

`KeepAliveSchedulerTest.kt` 现状：5 个用例（`:20-47`）全部调用两参 `shouldForce(st, alive)`，其中 `reconnectingShouldNotForce`（`:43-47`）断言"RECONNECTING 永不强制"——**本任务会改变该语义**。要求：

1. 把 5 个既有**用例**中的 **8 处** `shouldForce` 调用（`:22`、`:27`、`:32`、`:34`、`:39`、`:40`、`:45`、`:46`）全部改成三参 `shouldForce(st, alive, reconnectingMs = 0)`；
2. 把 `reconnectingShouldNotForce`（`:43-47`）**改写**为 `reconnectingForcesOnlyAfterThreshold`（同一用例位，报告里给出 before/after 断言，禁止"删例换绿灯"）；
3. 同步改 KDoc：测试类里那句在 `KeepAliveSchedulerTest.kt:14`（不是 `:11-16`）；**生产 KDoc 也要改** —— `KeepAliveScheduler.kt:34` 与 `:70-72` 都写着"CONNECTING / RECONNECTING → false"，留着就会与行为漂移。

```kotlin
    @Test
    fun reconnectingForcesOnlyAfterThreshold() {
        assertFalse(
            "阈值前不介入",
            KeepAliveScheduler.shouldForce(NtConnectionState.RECONNECTING, alive = false, reconnectingMs = 0),
        )
        assertFalse(
            KeepAliveScheduler.shouldForce(
                NtConnectionState.RECONNECTING, alive = false,
                reconnectingMs = KeepAliveScheduler.RECONNECTING_FORCE_MS - 1,
            ),
        )
        assertTrue(
            "卡在重连中超过阈值必须强断重连(R12 F7)",
            KeepAliveScheduler.shouldForce(
                NtConnectionState.RECONNECTING, alive = false,
                reconnectingMs = KeepAliveScheduler.RECONNECTING_FORCE_MS,
            ),
        )
    }

    @Test
    fun canScheduleExactShortCircuitsBelowS() {
        // API29 上 must not 调用 canScheduleExactAlarms()(API31+ 才有,直接调会 NoSuchMethodError)
        assertTrue(KeepAliveScheduler.canScheduleExact(29) { error("API29 不得调用 canScheduleExactAlarms()") })
        assertTrue(KeepAliveScheduler.canScheduleExact(31) { true })
        assertFalse("API31+ 未授权即降级", KeepAliveScheduler.canScheduleExact(33) { false })
    }
```

（`connectingShouldNotForce` 既有用例改三参后即覆盖 CONNECTING，不要新增重复用例。）

- [ ] **Step 2: 运行确认失败** → `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*KeepAliveSchedulerTest*'`（编译失败：参数不匹配）

- [ ] **Step 3: 实现 RECONNECTING 兜底**

`KeepAliveScheduler`：

```kotlin
    /** RECONNECTING 持续超过该时长 ⇒ 无条件 forceReconnect(避免卡死在"重连中",见 R12 F7)。 */
    const val RECONNECTING_FORCE_MS = 3 * 60 * 1000L

    /** 最近一次进入 RECONNECTING 的时刻(0 = 当前不在该态)。 */
    @Volatile private var reconnectingSince = 0L

    fun shouldForce(st: NtConnectionState, alive: Boolean, reconnectingMs: Long): Boolean = when (st) {
        NtConnectionState.CONNECTED -> !alive
        NtConnectionState.DISCONNECTED -> true
        NtConnectionState.RECONNECTING -> reconnectingMs >= RECONNECTING_FORCE_MS
        else -> false
    }
```

`register()` 里既有的 `repo.connection.collect` 观察者扩成:

```kotlin
        val stateObserver = scope.launch {
            repo.connection.collect { st ->
                if (st == NtConnectionState.CONNECTED) lastConnectedAt = System.currentTimeMillis()
                reconnectingSince = if (st == NtConnectionState.RECONNECTING) {
                    reconnectingSince.takeIf { it != 0L } ?: System.currentTimeMillis()
                } else 0L
            }
        }
```

`handleKeepAlive` 的决策处:

```kotlin
                        val reconnectingMs = reconnectingSince.let { s ->
                            if (s == 0L) 0L else System.currentTimeMillis() - s
                        }
                        val force = shouldForce(st, alive, reconnectingMs)
```

**同时改两处既有实现（评审要求）**：
1. `probing` 由 `@Volatile Boolean` 的 check-then-set 改成原子：`private val probing = AtomicBoolean(false)`，`handleKeepAlive` 开头 `if (!probing.compareAndSet(false, true)) return`，`finally { probing.set(false) }` —— 否则 NetworkCallback/Doze/alarm/ON_START 多源并发仍可能双发（新增的 ON_START 触发源会放大它）。
2. 在 `reconnectingSince` 的 KDoc 里**如实写明它的局限**：它只是 `KeepAliveScheduler` 的对象态，**进程重建后归 0** ⇒ 新进程里本兜底要等到该进程内第一次观察到 `RECONNECTING` 才生效（跨进程持久化不在本任务范围）。

- [ ] **Step 4: 运行确认通过** → 同上命令，期望 PASS

- [ ] **Step 5: 写失败测试（精确闹钟检测 + JobScheduler 注册）**

```kotlin
package com.notice.android.service

import android.app.job.JobScheduler
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KeepAliveJobTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun jobServiceIsBoundOnlyToTheSystem() {
        // 本任务新建的 service 必须在 manifest 注册,且只允许系统绑定(BIND_JOB_SERVICE)
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(java.io.File("src/main/AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("service")
        val svc = (0 until nodes.length).map { nodes.item(it) as org.w3c.dom.Element }
            .firstOrNull {
                it.getAttributeNS("http://schemas.android.com/apk/res/android", "name") == ".service.KeepAliveJobService"
            }
        assertNotNull("必须在 manifest 声明 KeepAliveJobService", svc)
        assertEquals("false", svc!!.getAttributeNS("http://schemas.android.com/apk/res/android", "exported"))
        assertEquals(
            "android.permission.BIND_JOB_SERVICE",
            svc.getAttributeNS("http://schemas.android.com/apk/res/android", "permission"),
        )
    }

    @Test
    fun jobActionFallsBackToBackfillWhenFgsStartIsRejected() {
        assertEquals(KeepAliveScheduler.JobAction.KEEPALIVE, KeepAliveScheduler.jobActionFor(fgsStarted = true))
        assertEquals(KeepAliveScheduler.JobAction.BACKFILL_ONLY, KeepAliveScheduler.jobActionFor(fgsStarted = false))
    }

    @Test
    fun registersPersistedPeriodicJob() {
        KeepAliveScheduler.scheduleJob(ctx)
        val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        // 注意:Robolectric 4.10.3 的 `allPendingJobs` 是 protected ⇒ 用 public 的 getPendingJob(id)
        val job = shadowOf(js).getPendingJob(KeepAliveScheduler.JOB_ID_KEEP_ALIVE)
        assertNotNull("必须有 1 个保活 job", job)
        assertTrue("job 必须持久化(重启后仍在)", job.isPersisted)
        assertEquals(15 * 60 * 1000, job.intervalMillis)
        assertNotNull(job.service)
    }
}
```

- [ ] **Step 6: 运行确认失败**（`scheduleJob` 不存在）

- [ ] **Step 7: 实现 `KeepAliveJobService` + `scheduleJob` + 精确闹钟检测**

`service/KeepAliveJobService.kt`（**如实反映 AOSP 限制**：Android 12+ 的"后台起 FGS"豁免清单**不含**"正在跑 JobService"，所以 job 醒来后起 FGS 很可能被拒；此时退化为**不依赖 FGS 的 HTTP 补洞 +（后台）通知** —— 这才是这条路径的真实价值）：

```kotlin
package com.notice.android.service

import android.app.job.JobParameters
import android.app.job.JobService
import com.notice.android.NoticeApp
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.launch

/**
 * 第二唤醒路径(R12 F2/F6):与 5min alarm 互补的唤醒尝试 —— 15min 周期、持久化(重启后仍生效)。
 * **不保证能拉起前台服务**:Android 12+ 后台从 JobService 起 FGS 不在豁免清单里,常被拒;
 * 被拒时改为"只做一次 HTTP 补洞 + 通知"(`historySync` 不需要 FGS,也不依赖 MQTT 连接)。
 */
class KeepAliveJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext as NoticeApp
        NoticeLog.i("KEEPALIVE", "job tick id=" + params?.jobId)
        val started = FgsStartGuard.start(applicationContext, NoticeService::class.java)
        // 复用进程级 scope(不新建、不泄漏)
        app.appScope.launch {
            try {
                when (jobActionFor(started)) {
                    JobAction.KEEPALIVE -> KeepAliveScheduler.handleKeepAlive(app.repository, app.appScope)
                    JobAction.BACKFILL_ONLY -> {
                        NoticeLog.i("KEEPALIVE", "job 未能起 FGS,退化为仅补洞")
                        // ⚠️ historySync 内部是**阻塞 HttpURLConnection 且不切线程**,而 appScope 是 Dispatchers.Main
                        // ⇒ 必须自己 withContext(IO);否则 NetworkOnMainThreadException 会被 fetchPage 内部的
                        //   `catch (e: Exception) { null }` 吞成**静默 no-op**(补洞不执行、且无任何日志)。
                        val r = withContext(Dispatchers.IO) { runCatching { app.repository.historySync() } }
                        r.onFailure { NoticeLog.w("KEEPALIVE", "job 补洞失败: " + it.javaClass.simpleName) }
                        NoticeLog.i("KEEPALIVE", "job 补洞结束")
                    }
                }
            } finally {
                jobFinished(params, false)   // 必须回调,否则系统认为本次 job 未结束
            }
        }
        return true   // 仍有异步工作在进行
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
```

`KeepAliveScheduler` 里加一个**纯函数**决定分支（便于 JVM 单测）：

```kotlin
    enum class JobAction { KEEPALIVE, BACKFILL_ONLY }

    /** job 醒来后的动作:能起 FGS 就走常规保活,否则只补洞(不依赖 FGS)。 */
    fun jobActionFor(fgsStarted: Boolean): JobAction =
        if (fgsStarted) JobAction.KEEPALIVE else JobAction.BACKFILL_ONLY
```

`KeepAliveScheduler` 追加：

```kotlin
    /** 第二唤醒路径的 job id(与 Alarm 的 requestCode 区分);`internal` 以便单测读取。 */
    internal const val JOB_ID_KEEP_ALIVE = 0x4B42 // "KB"

    /**
     * 精确闹钟可用性(API31+ 需 SCHEDULE_EXACT_ALARM 授权,Android 14+ 默认不授予)。
     * **inline + lambda 是刻意的**:`AlarmManager.canScheduleExactAlarms()` since=31,
     * minSdk=29 上"先求值再传参"会 NoSuchMethodError ⇒ 必须靠 `||` 短路,API<31 一律不调用 lambda。
     */
    inline fun canScheduleExact(sdkInt: Int, canExact: () -> Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.S || canExact()

    /** 注册 15min 周期、持久化的保活 job(幂等);异常与返回值都要留日志,否则第二路径会静默缺席。 */
    fun scheduleJob(context: Context) {
        val app = context.applicationContext
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as android.app.job.JobScheduler
        val job = android.app.job.JobInfo.Builder(
            JOB_ID_KEEP_ALIVE,
            android.content.ComponentName(app, KeepAliveJobService::class.java),
        )
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .setRequiredNetworkType(android.app.job.JobInfo.NETWORK_TYPE_NONE)
            .build()
        val result = runCatching { js.schedule(job) }
            .onFailure { NoticeLog.w("KEEPALIVE", "job 注册异常: " + it.javaClass.simpleName) }
            .getOrDefault(android.app.job.JobScheduler.RESULT_FAILURE)
        // schedule() 失败**不抛异常**只返回 RESULT_FAILURE ⇒ 必须显式判返回值
        if (result == android.app.job.JobScheduler.RESULT_SUCCESS) {
            NoticeLog.i("KEEPALIVE", "job 注册成功 id=" + JOB_ID_KEEP_ALIVE)
        } else {
            NoticeLog.w("KEEPALIVE", "job 注册失败 result=" + result)
        }
    }
```

`register()` 里 `scheduleAlarm(...)` 之后加 `scheduleJob(app)`；`scheduleAlarm` 的降级分支加日志：

```kotlin
        val canExact = canScheduleExact(Build.VERSION.SDK_INT) { am.canScheduleExactAlarms() }
        if (!canExact) NoticeLog.w("KEEPALIVE", "无精确闹钟权限,降级 setAndAllowWhileIdle(Doze 下会被推迟)")
```

**精确闹钟缺失时的用户引导（本计划只做最轻一档，且**只提示一次**）**：`!canExact` 时除日志外，在 `MainActivity` 提示并提供跳转 `Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM`（API31+，用 `runCatching` 包住 —— 部分 ROM 没有该页）。
- **必须持久化"已提示过"**（`NoticeConfigStore` 新增一个布尔键）：Android 14+ 默认不授予，若每次 `onCreate` 都跳系统设置页，用户每次打开（含**旋转重建**，`MainActivity` 未声明 `configChanges`）都被踢出 App —— 属 UX 缺陷。日志每次照记（便于诊断），但**只提示一次**。
- **不要**暗示"授权后就能恢复 5min 节奏"：F2 **实测深 Doze 下单次推迟 +240s**（"≈9min"是**按挂起 alarm 的 `expectedWhenElapsed` 推算**，未观测到第二次触发），这与授权无关；授权只解决"未授权 → 直接降级为非精确闹钟"这一层。
- 「设置页加一行可跳转的引导」需要扩 `ui/SettingsRows.kt` 的行模型，属独立改动，**本计划不做**（避免范围蔓延）。

- [ ] **Step 8: 注册 job service（manifest）**

```xml
        <service
            android:name=".service.KeepAliveJobService"
            android:exported="false"
            android:permission="android.permission.BIND_JOB_SERVICE" />
```

- [ ] **Step 9: 全量回归 + 变体编译**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` → 期望 **379 例 / 0 失败**（375 + 本任务 4 例：`canScheduleExact` 1 + `jobActionFor` 1 + `KeepAliveJobTest` 2；`reconnectingShouldNotForce` 是**改写**，不增计数）
Run: `bash client/android/rebuild-ui.sh :app:assembleDebug :app:compileDebugAndroidTestKotlin` → `BUILD SUCCESSFUL`

- [ ] **Step 10: 真机验收（"被杀 → 唤醒"必须真的杀到进程；否则本步作废）**

  ⚠️ **本判据已作废（Ruling 21 / Ruling 22，2026-09-27 终审）**：原判据"杀进程后 5min 内出现 `[SVC] onCreate`"**实际测的是 AM 重启 sticky 服务，不是 alarm** —— `am crash` 后 AM 会在秒级重启崩溃的 sticky 服务（E1c 的 `Rescheduling restart of crashed service …`；`/tmp/r12-emu-sweep/B-kill-wake.log`），而 `am force-stop` 会**连 alarm/job 一起清掉** ⇒ 用"杀进程"根本无法隔离 alarm 路径。**"进程被杀后只剩 manifest 注册的 alarm 能唤醒"这一前提不成立**：进程被杀后 **AM 通常会重启 sticky 服务**；只在"系统/ROM 停了服务且未重启"（OEM 强杀/系统停服）时 alarm/job 才是主要唤醒手段，**该情形未实测**。alarm 路径的隔离验证见 ledger Ruling 21 —— 即台账 §1.12.1 记录的 **B2 隔离实验**（`am stopservice`（保留 alarm/job）→ `am kill` → 等一个 alarm 周期；两种结局都是有效结论）。**本轮 B2 未隔离成功**（`am stopservice` 报 `Error stopping service`、`am kill` 后 pid 仍在），故 alarm 从"无进程"唤醒**仍未有直接证据**。

```bash
S=9YE0218516009203
adb -s $S logcat -c
# 首选 am crash(API30+;模拟器上可用),备选 kill -9(部分 ROM 允许 shell 杀)
adb -s $S shell am crash com.notice.android 2>/dev/null || adb -s $S shell kill -9 $(adb -s $S shell pidof -s com.notice.android)
sleep 20; echo "进程是否已死: $(adb -s $S shell pidof com.notice.android)  (空=死了)"
sleep 900   # 覆盖 ≥1 个 alarm 周期(5min)与 1 个 job 周期(15min)
adb -s $S shell "logcat -d -s Notice" | grep -E "job tick|SVC|KEEPALIVE|MQTT|SYNC"
adb -s $S shell "dumpsys activity services com.notice.android | grep -E 'ServiceRecord|isForeground'"
```
Expected（**两种结局都算通过，但必须在报告里写明是哪一种**）：
- ① FGS 起得来：出现 `[SVC] onCreate` + `isForeground=true`；
- ② FGS 被拒：出现 `job 未能起 FGS,退化为仅补洞` + `[SYNC] history sync done`（这时本路径的价值是"把漏掉的消息补回来"，不是"拉起服务"）。
⚠️ 禁止把"只看到 `[KEEPALIVE] job tick`"当成通过 —— 那只证明系统调度了 job，没证明任何恢复动作。
⚠️ 前置说明：若希望 ① 更可能成立，需要电池优化豁免（HyperOS 上的"无限制"）；`am force-stop` **不能**用于本实验（它会连 job/alarm 一起清掉）。

- [ ] **Step 11: 提交**（`git add` 本任务 4 个文件 + 2 个测试，中文 message：`fix(android): 保活增加 RECONNECTING 兜底与 JobScheduler 第二唤醒路径(R12)`）

---

### Task 3: 回前台自愈 + 离线积压汇总提示（用户裁定）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/BacklogSummary.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/service/NoticeService.kt`（ON_START 探活）
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（提示接线）
- Test: `client/android/app/src/test/java/com/notice/android/data/BacklogSummaryTest.kt`、追加 `client/android/app/src/test/java/com/notice/android/data/NoticeRepositoryBacklogTest.kt`

**Interfaces:**
- Produces: `countsAsOfflineBacklog(isForeground: Boolean, msSinceConnected: Long, windowMs: Long): Boolean`、`backlogText(count: Int): String?`、`NoticeRepository.backlog: StateFlow<Int>`、`NoticeRepository.consumeBacklog()`。
- Consumes: Task 2 的 `KeepAliveScheduler.handleKeepAlive`。

- [ ] **Step 1: 写失败测试（纯函数）**

```kotlin
package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BacklogSummaryTest {

    @Test
    fun countsOnlyWhenWeWereAwayAndInsideRecoveryWindow() {
        assertTrue(countsAsOfflineBacklog(true, msSinceConnected = 1, windowMs = 120_000, wasAway = true))
        assertTrue(countsAsOfflineBacklog(true, msSinceConnected = 120_000, windowMs = 120_000, wasAway = true))
        assertFalse("窗口外不计", countsAsOfflineBacklog(true, 120_001, 120_000, wasAway = true))
        assertFalse("后台时由实时通知负责,不计积压", countsAsOfflineBacklog(false, 5, 120_000, wasAway = true))
        assertFalse("还没连上过不计", countsAsOfflineBacklog(true, 0, 120_000, wasAway = true))
        assertFalse("一直在前台(只是网络抖动重连)不得误报(RF4)", countsAsOfflineBacklog(true, 5, 120_000, wasAway = false))
    }

    @Test
    fun textIsNullWhenNothingToReport() {
        assertNull(backlogText(0))
        assertNull(backlogText(-1))
        assertEquals("离线期间收到 3 条消息", backlogText(3))
    }
}
```

- [ ] **Step 2: 运行确认失败** → `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*BacklogSummaryTest*'`

- [ ] **Step 3: 实现 `BacklogSummary.kt`**

```kotlin
package com.notice.android.data

/** "回前台才补回"的离线积压统计窗口:进入 CONNECTED 后这段时间内入库的消息视为积压补偿。 */
const val RECOVERY_WINDOW_MS = 120_000L

/**
 * 是否计入离线积压(R12 F8 + 用户裁定):必须同时满足
 * ① 前台可见(此时实时通知被门控掉,消息只能靠"补回");② **确实离开过前台**(`wasAway`)——
 * 否则"用户一直在看、只是网络抖动重连"也会误报(RF4);③ 距最近一次 CONNECTED 在窗口内。
 */
fun countsAsOfflineBacklog(
    isForeground: Boolean,
    msSinceConnected: Long,
    windowMs: Long,
    wasAway: Boolean,
): Boolean = isForeground && wasAway && msSinceConnected in 1..windowMs

/** 汇总文案:count<=0 返回 null(不提示)。 */
fun backlogText(count: Int): String? = if (count <= 0) null else "离线期间收到 $count 条消息"
```

- [ ] **Step 4: 运行确认通过**

- [ ] **Step 5: 写失败测试（仓库计数，用**真实**接缝）**

既有接缝（已验证存在）：`NoticeRepository.injectIncomingForTest(topic, title, content, id, timestampMs, client)`（`NoticeRepository.kt:411-421`，走与生产 `onMessage` 完全相同路径）、`NoticeRepository.setForeground(Boolean)`（`:297`）、`NoticeApp.overrideRepositoryForTest/resetRepositoryForTest`（`NoticeApp.kt:57-66`）。**"刚进入 CONNECTED"没有现成接缝** ⇒ 本任务新增一个测试专用 seam：

```kotlin
    /** 测试注入:标记"刚刚进入 CONNECTED"(生产由 [listener] 的 onConnectionState 调用同款赋值)。 */
    @VisibleForTesting
    internal fun noteConnectedForTest(nowMs: Long = System.currentTimeMillis()) {
        lastConnectedAtMs = nowMs
    }
```

`NoticeRepositoryBacklogTest.kt`（Robolectric + 内存 Room，写法照 `NoticeRepositoryIncomingTest`）:

```kotlin
    @Test
    fun countsMessagesStoredWhileVisibleRightAfterReconnect() = runBlocking {
        repo.setForeground(false)                            // 先离开前台(否则按 RF4 不计)
        repo.setForeground(true)
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)  // 刚恢复连接(减 1ms 避开 0 边界:0 = 从未连过)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "1")
        assertEquals(1, repo.backlog.value)
        repo.consumeBacklog()
        assertEquals(0, repo.backlog.value)
    }

    @Test
    fun doesNotCountWhenConnectedLongAgo() = runBlocking {
        repo.setForeground(false)
        repo.setForeground(true)
        repo.noteConnectedForTest(nowMs = System.currentTimeMillis() - RECOVERY_WINDOW_MS - 1_000)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "2")
        assertEquals("窗口外不计", 0, repo.backlog.value)
    }

    @Test
    fun doesNotCountWhenAlwaysInForeground() = runBlocking {
        repo.setForeground(true)                             // 从未进过后台
        repo.noteConnectedForTest(System.currentTimeMillis() - 1)
        repo.injectIncomingForTest("notice", "标题", "正文", id = "3")
        assertEquals("一直在线时不得误报(RF4)", 0, repo.backlog.value)
    }
```

（用 `runBlocking`，**不要**用 `runTest` —— `kotlinx-coroutines-test` 不在依赖里，而 Global Constraints 禁止新增依赖；写法照 `NoticeRepositoryIncomingTest`。）

- [ ] **Step 6: 实现仓库计数**（`NoticeRepository`，锚点均为真实行号）

1) 字段（放在 `:234-235` 的 `lastHistorySyncAt` 附近）：

```kotlin
    private val _backlog = MutableStateFlow(0)
    /** 离线积压条数(回前台后由 UI 消费,见 BacklogSummary.kt)。 */
    val backlog: StateFlow<Int> = _backlog.asStateFlow()   // import kotlinx.coroutines.flow.asStateFlow
    @Volatile private var lastConnectedAtMs = 0L   // 进入 CONNECTED 的时刻(0=未连过)
    /** 自上次消费汇总以来是否离开过前台(setForeground(false) 置 true;consumeBacklog() 清 false)。 */
    @Volatile private var awaySinceLastConsume = false

    fun consumeBacklog() {
        _backlog.value = 0
        awaySinceLastConsume = false
    }
```

`setForeground`（`:297`）里补 `if (!f) awaySinceLastConsume = true`（**只在进后台时置位**，回前台不清 —— 否则"回前台瞬间补回"的那批消息会因为已经 `setForeground(true)` 而不计数）。

**并且必须给标记加"有效期"（否则会误报）**：进后台→回前台但**零积压**时不会触发 `consumeBacklog()`，标记会残留；之后任意一次网络抖动/Doze 退出的重连都会刷新 `lastConnectedAtMs`，120s 内前台收到一条**实时**消息就会被计成"离线期间收到"（违背 Review Focus 4）。修法是最小的：在 `if (f)` 分支记 `foregroundSinceMs = System.currentTimeMillis()`，两处计数点把 `wasAway = awaySinceLastConsume` 换成

```kotlin
    private fun outOfForegroundRecovery(): Boolean =
        awaySinceLastConsume && foregroundSinceMs != 0L &&
            System.currentTimeMillis() - foregroundSinceMs <= RECOVERY_WINDOW_MS
```

即"**离开过的标记只在回前台后的 120s 窗口内有效**"（与 `RECOVERY_WINDOW_MS` 同义，无需定时器/协程）。必须补两个用例：① 进后台→回前台但零积压 → `noteConnectedForTest(now-1)` → 注入消息 ⇒ `backlog == 0`（回归防误报）；② `consumeBacklog()` 之后同窗口内再来一条 ⇒ 不再计（证明它清了 `away`）。

2) `onConnectionState`（`:243-249`）——记录"刚进入 CONNECTED"的时刻（**状态变化打点属 Task 4 Step 1，此处不重复加日志**）：

```kotlin
        override fun onConnectionState(state: NtConnectionState) {
            _connection.value = state
            if (state == NtConnectionState.CONNECTED) {
                lastConnectedAtMs = System.currentTimeMillis()
                // 进入 Connected(含恢复会话)即触发历史补洞;内部有 60s 节流。
                scope.launch(Dispatchers.IO) { runCatching { historySync() } }
            }
        }
```

3) `handleIncoming` 尾部（`:394-399`，仅"确实入库"的分支内）——每条计 1：

```kotlin
                if (countsAsOfflineBacklog(foreground, msSinceConnected(), RECOVERY_WINDOW_MS, wasAway = awaySinceLastConsume)) {
                    _backlog.update { it + 1 }   // update 而非 += :historySync 走 IO、本路径走 Main,并发时 += 会丢计数
                }
                if (shouldEmitNewMessage(foreground, action)) _newMessages.tryEmit(entity)
```

（`private fun msSinceConnected(): Long = if (lastConnectedAtMs == 0L) 0L else System.currentTimeMillis() - lastConnectedAtMs`）

4) `historySync` 的入库块（`:465-469`）——按**本页实际入库条数**计一次（补洞是批量入库，不能按"最新一条"计）：

```kotlin
        if (inserted.isNotEmpty()) {
            if (countsAsOfflineBacklog(foreground, msSinceConnected(), RECOVERY_WINDOW_MS, wasAway = awaySinceLastConsume)) {
                _backlog.update { it + inserted.size }   // 同上:批量入库按实际条数累加,且用 update 保证原子
            }
            dao.upsertAll(inserted)
            ...
        }
```

- [ ] **Step 7: 回前台立即探活（`NoticeService`）**

`foregroundObserver` 的 `ON_START` 分支：

```kotlin
                Lifecycle.Event.ON_START -> {
                    repository.setForeground(true)
                    NotificationHelper.clearMessage(this@NoticeService)
                    // 回前台立即自愈(R12 F7/F8):不再等 5min alarm —— 状态由 handleKeepAlive 探活决定。
                    KeepAliveScheduler.handleKeepAlive(repository, lifecycleScope)
                }
```

- [ ] **Step 8: 提示接线（`MainActivity`，复用既有成员）**

`MainActivity` 已有 `private val repository by lazy { (application as NoticeApp).repository }`（`:105`）与 `scope`（**定义在 `:103`**；`:951` 只是 `saveConnection()` 里的用法，不是发送路径）；**直接复用**，不要再写 `(application as NoticeApp).repository`。另需新增 `import com.notice.android.data.backlogText`（该文件现有 imports 只覆盖 `data.BrokerEndpoint/HttpEndpoint/NoticeConfig/NoticeConfigStore`）。在 `onCreate` 里 `observeViewModel()` 之后追加：

```kotlin
        scope.launch {
            repository.backlog.collect { n ->
                val text = backlogText(n) ?: return@collect
                Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                repository.consumeBacklog()
            }
        }
```

- [ ] **Step 9: 全量回归** → `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` → 期望 **384 例 / 0 失败**（379 + 本任务 5 例：`BacklogSummaryTest` 2 + `NoticeRepositoryBacklogTest` 3）

- [ ] **Step 10: 真机验收（前台自愈 + 不误报）**

```bash
S=9YE0218516009203
# ① 不误报:App 一直在线、反复前后台切换,观察是否弹提示(不应弹)
# ② 自愈:force-idle 后回前台,logcat 应立即出现一次 [KEEPALIVE](而不是等 5min)
adb -s $S shell dumpsys battery unplug; adb -s $S shell input keyevent KEYCODE_SLEEP
adb -s $S shell dumpsys deviceidle force-idle; adb -s $S logcat -c
adb -s $S shell input keyevent KEYCODE_WAKEUP; adb -s $S shell am start -n com.notice.android/.MainActivity
sleep 10; adb -s $S shell "logcat -d -s Notice" | grep -E "KEEPALIVE|MQTT"
# 还原
adb -s $S shell dumpsys deviceidle unforce; adb -s $S shell dumpsys battery reset
```
Expected：回前台 10s 内出现 `[KEEPALIVE]`（自愈生效）；且①②都不产生"离线期间收到 N 条消息"的误报。

- [ ] **Step 11: 提交**（中文 message：`feat(android): 回前台立即探活自愈,并对离线积压给出汇总提示(R12)`）

---

### Task 4: 打点补强 + 文档回写 + 双设备验收矩阵

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`（连接状态变化日志）
- Modify: `client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt`（心跳与 alarm 打点）
- Modify: `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md`、`client/AGENTS.md`
- Test: 追加 `service/KeepAliveLoggingTest.kt`（若打点为纯函数）或复用既有测试确保不破坏

**Interfaces:**
- Produces：日志标签约定 `[MQTT] state=<state>`（每次连接状态变化一行）、`[KEEPALIVE] tick state=… alive=…`（5min 一次）、`[KEEPALIVE] alarm scheduled at=… exact=<bool>`、`[FGS] …`（Task 1 已有）。

- [ ] **Step 1: 连接状态变化打点**

落点是 `NoticeRepository` 的 **`onConnectionState(state)` 回调**（`NoticeRepository.kt:243-249`；该文件里**没有** `repo.connection.collect`，那是 `KeepAliveScheduler.register()` 里的写法）：

```kotlin
        override fun onConnectionState(state: NtConnectionState) {
            _connection.value = state
            NoticeLog.i("MQTT", "state=" + state)
            ...
        }
```

- [ ] **Step 2: 心跳与 alarm 打点**

`KeepAliveScheduler` 需**新增字段** `@Volatile private var lastTickLogAt = 0L`，再在 10s 心跳里每 5min 打一行：

```kotlin
                    if (System.currentTimeMillis() - lastTickLogAt >= 5 * 60 * 1000L) {
                        lastTickLogAt = System.currentTimeMillis()
                        NoticeLog.i("KEEPALIVE", "tick state=" + st)
                    }
```

`scheduleAlarm` 末尾：

```kotlin
        NoticeLog.i("KEEPALIVE", "alarm scheduled at=" + triggerAt + " exact=" + canExact)
```

- [ ] **Step 3: 全量回归 + 变体编译**（命令同 Task 1；期望仍 **384 例 / 0 失败**）

- [ ] **Step 4: 文档回写（照 §Global Constraints 的诚实性口径）**

- 台账 §1.12 R12：追加"修法已落地 + 新基线 + 仍未验证项（K90 的 8.5h 真因、换类型后 HyperOS 上仍可能被杀）"；
- 台账 §2.1/§2.2：把"已实测复现/已实证"更新为"已修 + 已复验（模拟器同一实验无崩溃、重启后 FGS 起得来）"；
- 台账 §4：逐条更新（含新增：`remoteMessaging` 是否真的规避 6h 预算——**以实验为准**）；
- `client/AGENTS.md` §11 追加本轮到结论（含"5min alarm 在深 Doze 下**实测单次推迟 +240s**、'周期 ≈9min'为**按挂起 alarm 推算**"这一量化口径，替换此前注释里未验证的"约 15min"假设）。

- [ ] **Step 5: 双设备验收矩阵（逐条贴原始输出）**

| 项 | 命令 | 通过判据 |
|---|---|---|
| 6h 预算不再命中 | 模拟器：`device_config put … 30000` + 后台 2min | `logcat -b crash` 无异常；`isForeground=true` 持续 |
| 开机自启生效 | 模拟器：`autoConnect=true` + `reboot` | 重启后 `dumpsys activity services` 有 FGS；无崩溃框 |
| 唤醒链有效（alarm） | 真机：`dumpsys alarm` 里 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE` 的触发时刻与日志里 `[SVC] onStartCommand`/`[KEEPALIVE]` 行**对齐（±1s）**；连续 ≥2 个 5min 周期都对齐 | 不允许用"崩溃后 1.2s 出现的新进程"当证据 —— 那是 AM 重启崩溃服务（F5 已订正） |
| 前台自愈 | 真机：`force-idle` → 回前台 | 10s 内 `[KEEPALIVE]` |
| 不连接风暴（RF3） | 真机：连续 5 次切前后台 | 每次最多 1 行 `[KEEPALIVE]`；**不出现**新的 `[MQTT] connect`（连接没断就不该重拨） |
| 通知不静默 | 真机：后台期间注入/收真实消息 | `[NOTIFY]` 出现（沿用既有注入或真实消息） |
| 可诊断（RF5） | 真机：看日志 | 出现 `[KEEPALIVE] alarm scheduled at=… exact=…` 与 `[MQTT] state=…`；无精确闹钟权限时出现降级 warning |
| 不误报 | 真机：连续前后台切换 | 无"离线期间收到 N 条" |
| 回归 | `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` | 384 例 / 57 suite / 0 失败 |

- [ ] **Step 6: 提交**（中文 message：`docs(android): 回写 R12 保活/通知修复结论与双设备验收证据,并补连接状态打点`）

---

## Self-Review

**1. Spec 覆盖（对照台账 §1.12 的 ①②③④）**
- ① 进程被终止的三条已知机制：`dataSync` 预算（F3）→ Task 1；`BOOT_COMPLETED` 限制（F4）→ Task 1；**K90 上"活跃最长 ≈30min / 夜间 1h25m~8h30m 空档"的真因（F6，未验证）** → Task 2（JobScheduler 第二路径 + RECONNECTING 兜底 + Task 4 打点）。**不把 F6 说成"HyperOS 强杀"**（那是未验证假设之一）。
- ② alarm 被推迟（F2）→ Task 2（JobScheduler 第二路径 + 精确闹钟检测与日志）；**未把"JobScheduler 一定不被推迟"写成结论**（Doze 下 job 同样可能被推迟，故只作为"第二条独立路径"）。
- ③ 假死只能靠触发源发现（F7）→ Task 2（RECONNECTING 兜底）+ Task 3（回前台立即探活）。
- ④ 离线积压静默（F8）→ Task 3（用户裁定的汇总提示）。
- **未覆盖项（有意）**：K90 的 8.5h 真因仍是未验证项（F6），本计划只加可诊断性与兜底，不假设已定位；`dataSync` 6h 预算在 K90 上是否用满同样未验证。

**2. Placeholder 扫描**：无 TBD/TODO；每个代码步骤都给了可执行代码或精确到函数/行的改动；测试步骤给了断言与命令。

**3. 类型/命名一致性**：`shouldForce(st, alive, reconnectingMs)`（Task 2 起三参，Task 2 Step 1 明确要求把既有两参调用一起改）；`FgsStartGuard.start/startForegroundSafely`（Task 1 定义，Task 2/3 复用）；`countsAsOfflineBacklog/backlogText/RECOVERY_WINDOW_MS`（Task 3 定义，Task 3 内部一致）。

**4. Review Focus 对应测试/判据**：
- **RF1**（换类型后真的不再被掐）→ **Task 1 Step 13**（API 36 复跑 F3/F4 同一实验）+ Task 1 Step 12（API 29 兼容）；
- **RF2**（任何 FGS 启动失败都不得崩）→ Task 1 Step 5/7（`FgsStartGuardTest` 覆盖失败路径）+ **Task 1 Step 10 的源码契约测试**（断言 `MainActivity`/`BootReceiver`/`KeepAliveScheduler` 三处都不再直接 `ContextCompat.startForegroundService`、且都出现 `FgsStartGuard.start`）；
- **RF3**（回前台探活不得造成连接风暴）→ Task 3 Step 10 的"连续 5 次切前后台"判据（见 Task 4 验收矩阵）；
- **RF4**（汇总提示不得误报）→ Task 3 Step 1（纯函数边界）+ Step 5（"一直在线"用例）+ Step 10；
- **RF5**（降级可诊断）→ Task 2 Step 7（降级日志 + job 注册返回值日志）+ Task 4 Step 1/2 + Task 4 验收矩阵的"可诊断"行。
