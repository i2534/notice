> **历史记录（Phase 3 更新）**：本文记录解耦前的旧构建链；旧私有 FFI 依赖、ktgen 与双包生成已于 Phase 3 移除，当前由 `notice-ffi` 内置 `uniffi-bindgen` 单次生成 Kotlin bindings，详见 `client/android/build-all.sh`。

# Notice Android spike(PoC)报告 — inner-source

- 日期:2026-09-04
- 目标:验证「Rust 内核(notice-ffi)经 旧私有 FFI Kotlin bindings 在 Android 上跑通」的最小链路,并产出可安装的最小验证 APK。
- 结果:**完全通过**。已在真机(HUAWEI COL_AL10, Android 10 / API 29, arm64-v8a)上验证连接 + 订阅 + 收包 + 解码。
- 关联设计:`docs/superpowers/specs/2026-09-01-notice-旧私有 FFI-internal-design.md` §5(Android)/§10(M5)。

> **更新注(2026-09-10)**:本报告记录的是 spike 时点(2026-09-04)的构建链,当时内核默认后端为
> `rumqttc-v5-next`(故正文出现 `rumqttc → rustls → aws-lc-sys`)。此后默认后端已切至 **`rust-mqtt 0.5.1`**,
> 该依赖链**已不在默认构建中**(仅显式开可选后端 `backend-rumqtt` 才会拉回,见 §10 末条)。
> 各端 MQTT 库的**单一权威定义**见 `core/README.md` 的「客户端 MQTT 库统一约定」。

## 1. 验证了什么

| 验证点 | 结果 | 说明 |
|---|---|---|
| 旧私有 FFI 为 `notice-ffi`(prefix=Nt)生成 Kotlin bindings | ✅ | 复用本机 旧私有 FFI `旧私有 ffi_android_bridge::generate_kotlin_bindings`,两次生成(core+facade);存在跨包重复文件需清理(见 §4)。 |
| 原生库交叉编译 | ✅ | `cargo ndk` 编 `notice-ffi`(含 notice-mqtt→rumqttc-v5-next→rustls→**aws-lc-sys**)到 aarch64-linux-android,产 `libnotice_ffi.so`(6.2MB, ELF aarch64)。 |
| async FFI + 外籍回调线程模型 | ✅ | `on_connection_state`/`on_message` 从 Rust worker 线程触发;宿主需 `Handler(mapOST)/runOnUiThread` 切回主线程。 |
| MQTT 连接/订阅/接收 | ✅ | 连 mochi-mqtt(notice-server, 9091),订阅 `notice/#`,收 webhook 注入的消息。 |
| 协议解码 | ✅ | JSON 信封 + timestamp 毫秒 + id(数字→字符串)+ client 透传 + 中文/emoji 正确显示。 |
| 最小 APK 可装可跑 | ✅ | `app-debug.apk`(12.4MB, 含 libnotice_ffi.so),adb install + 启动正常。 |

**设备实测消息(webhook → server → broker → 内核解码 → on_message → UI)**:
```
[notice/spike-test] spike-收到消息
Hello from Android spike ✨ 这是一条测试通知
ts=1788509572664 client=spike id=173
```

## 2. 构建产物与目录(均在 client/android)

| 项 | 路径 |
|---|---|
| Kotlin bindings(生成) | `client/android/app/src/main/java/com/notice/android/{ffi,ntp}/` |
| 生成器(Rust bin) | `client/android/ktgen/` |
| uniffi 配置 | `client/android/uniffi.toml`(facade)、`uniffi-core.toml`(core) |
| Gradle 工程 | `client/android/{settings,build,gradle.properties}.kts`、`gradle/wrapper/`(gradle 8.9) |
| app 模块 | `client/android/app/`(AGP 8.7.3, Kotlin 1.9.24, compileSdk=35, minSdk=29, targetSdk=35) |
| Docker 镜像 | `client/android/docker/Dockerfile` → `notice-android-rust-builder` |
| 容器构建脚本 | `client/android/docker/build-apk.sh`(交叉编译 .so + gradle assemble) |
| 编排脚本 | `client/android/docker/run-build.sh`(docker run 挂载/卷) |

## 3. 接入使用的 Kotlin API(由 facade 导出)

```kotlin
val client = NoticeClient()                       // 无参构造(加载 libnotice_ffi.so)
client.registerNoticeListener(listener)              // 返回 DisposeBag(强引用,须 dispose)
client.connect(host, port.toUShort(), token, subscribeTopic)  // suspend;port 为 UShort
client.publish(topic, content)                       // suspend;content 可按内核阈值 gzip+base64
client.disconnect()
client.state(): ConnectionState                    // DISCONNECTED/CONNECTING/CONNECTED/RECONNECTING

interface NoticeEventListener {
    fun onMessage(topic: String, message: NoticeMessage)   // title/content/extra(Map)/timestampMs(Long)/client?/id?
    fun onConnectionState(state: ConnectionState)
}
```

## 4. 已知坑与边界(spike 踩过的)

1. **Kotlin bindings 生成的跨包重复**:两次 `generate_kotlin_bindings`(core + facade)都会把两个组件生成到两个包。需保留 `ntp/旧私有 ffi_core.kt` 与 `ffi/notice_ffi.kt`,删除 `ntp/notice_ffi.kt` 与 `ffi/旧私有 ffi_core.kt`。最佳做法:生成到临时目录后按包名过滤/移动。
2. **cargo-ndk 的 `-o` 会自动追加 ABI 目录**:`-o <jniLibs>` → 生成 `<jniLibs>/arm64-v8a/libnotice_ffi.so`。不要写 `-o <jniLibs>/arm64-v8a`(会得出 `arm64-v8a/arm64-v8a/` 嵌套,最终不进 APK)。
3. **签名不稳定**:每次容器构建生成新 debug keystore,导致重装报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。正式接入需固定 keystore(或用开源版的 `release.keystore` + 环境变量密码)。
4. **rustup/static.rust-lang.org 在容器内 SSL 不稳定**:镜像改用 `rsproxy.cn` 作为 `RUSTUP_DIST_SERVER`/`RUSTUP_UPDATE_ROOT`;cargo 用 rsproxy 镜像。
5. **内网 旧私有 FFI git 依赖需 SSH**:容器内需 `openssh-client`;挂载的主机 key 属主/权限在容器(root)下会报错,须复制为 root 属主 + `-i` 指定。正式接入可考虑 vendor 依赖或改用 CI deploy key。
6. **aws-lc-sys 交叉编译**:通过,但镜像需 `cmake/ninja/libclang/clang/build-essential`(bindgen 用)。若不希望引入,可评估切 `ring` provider。
7. **`port` 为 `UShort`**:Kotlin 侧需 `.toUShort()`;正式 SDK 可封装为 Int。
8. **回调在 Rust worker 线程**:宿主必须切主线程(Handler/runOnUiThread/协程 Main dispatcher);注意监听器强引用与 DisposeBag 释放。

## 5. 对 Android 设计规格的建议

- 沿用「**宿主层留在 Kotlin**,内核负责协议 + MQTT」:存储(Room)、媒体缓存、通知、保活(前台服务/AlarmManager/NetworkCallback/BootReceiver/`$notice/ping` 探活)、主题转换、历史补洞等都在 Kotlin;内核 `notice-ffi` 只提供 `NoticeClient` + 协议解码。
- 接入颗粒度:先协议层(编解码/模型/归一化,经内核 `notice-protocol`,靠 `FfiConverter`/DTO),再 MQTT 全量(本 spike 已同时验证到 MQTT + 回调,故可一步到位接入 `NoticeClient`)。
- **上下行分工确认**:接收 = MQTT `on_message`(内核归一)→ UI;**发送** = 经 `client.publish(topic, content)`(MQTT,内核按阈值压缩)+ 语音等图片/媒体上传走 HTTP `POST /api/res`(服务端返回签名 URL 列表;宿主侧,与开源版一致)。
- 构建链:建议把「ktgen 生成 bindings + cargo-ndk 交叉编译 + gradle assemble」整合为一个入口(如 `Makefile`/脚本),纳入本地 + CI。
- 保活/后台限制(Huawei EMUI 严格):Android 10 上,通知/后台为真实 App 需要前台服务 + 自启/省电引导 + 网络回调(`on_network_changed`→`force_reconnect`)。spike 未涉及,正式版必须。
- 协议契约(与开源一致,须保持):`gzip+base64` content_encoding、`title/content/client/timestamp/id`、server 注入 id 去重、`hist-{id}` 历史兼容、`__auth_check__` 忽略、`$notice/ping` 探活、`notice/# → notice/reply` 主题转换。
