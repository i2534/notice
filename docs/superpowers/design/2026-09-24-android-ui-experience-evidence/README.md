# Android UI 体验轮 — 真机截图证据(2026-09-24)

本目录收录 `feat/android-ui-experience`(spec `docs/superpowers/specs/2026-09-24-android-ui-experience-design.md`,U1–U7)
实施与收尾期间在真机上抓取的屏幕截图,**供 spec §9 证据索引引用**。

设备:COL-AL10(HUAWEI P20 Pro 同代)/ Android 10(API 29)/ 1080×2280 / 480dpi / 系统深色。
安装方式:Task 4 起统一 `./gradlew assembleRelease` + `adb install -r`(设备已装包与仓库 `release.keystore` 同证书,Ruling L),
**未执行 `adb uninstall`**(设备数据保留);`connectedDebugAndroidTest` 未在设备执行(签名冲突,见 spec R10)。

## Task 8(收尾回归)新抓

| 文件 | 内容 |
|---|---|
| `t8_01_launch.png` | 安装后启动:顶栏「知了」+ 蝉形 Logo + `已连接`;发送栏默认收起,仅右下圆钮 |
| `t8_02_notif.png` | 下拉通知栏:前台服务通知标题为**「知了」** |
| `t8_03_main_expanded.png` | 主界面点圆钮展开发送栏(抓手 + 发送到行 + 输入行),**键盘未弹出** |
| `t8_05_main_collapsed.png` | 抓手收起后:只剩右下 50dp 圆钮(蓝气泡矢量,22dp 例外) |
| `t8_07_settings_top.png` / `t8_20_settings.png` | 设置页:U2 两个 Segment 行无重复副标题;U3 四行右侧灰字说明(单行省略号);U6 单色矢量图标 |
| `t8_11_single_back_list.png` | 单列表路径:消息详情返回一次 → 回到列表 |
| `t8_14_conv_back_detail.png` | **U5 核心**:会话式路径 消息详情 → 返回一次 → 会话详情(`detailList` 仍在) |
| `t8_15_conv_back_list.png` | 会话式路径再返回一次 → 回到列表 |
| `t8_16_conv_expanded.png` | 会话详情点圆钮展开 `convSendBar`(键盘未弹) |
| `t8_18_send_fail_toast.png` | U7:发送失败(目标 `notice/#`)→ Toast「发送失败: 发布主题非法: notice/#」,**保持展开**、草稿 `T8fail` 保留 |
| `t8_22_settings_about.png` | 设置页底部「关于」卡片(知了 1.0.2(versionCode 2) / 开源许可 / 第三方组件) |
| `t8_24_about_top.png` | 关于页版头:蝉形 + 知了 + **版本 1.0.2 (2)** + MIT 全文 |
| `t8_23_about_license.png` | 关于页「开源许可」小节(MIT 全文可滚) |
| `t8_25_about_tp.png` / `t8_26_about_tp_bottom.png` | 关于页「第三方组件」清单(83 条)与底部「素材声明」 |
| `t8_27_appinfo.png` / `t8_27_icon_zoom.png` | **U1**:应用信息页图标 = 蝉形 + 两侧各 3 条声波弧(共 6 条),圆角方蒙版下未裁;`..._zoom` 为放大裁切 |
| `t8_29_logs.png` | 运行日志页:日期 chip + 复制/分享/清空 均为单色矢量 |
| `t8_30_markdown_detail.png` | 消息详情:`**T8bold**` 按 Markdown 渲染为粗体(星号被解析掉) |

## Task 4(U5-P2 消息详情入栈)真机 9 步

| 文件 | 内容 |
|---|---|
| `t4_02_msgdetail.png` | 单列表 → 点消息 → 消息详情 |
| `t4_03_back_list.png` | 返回一次 → 回列表 |
| `t4_05_convdetail.png` | 会话列表 → 点会话 → 会话详情 |
| `t4_06_convmsgdetail.png` | 点气泡 → 消息详情盖在会话详情上 |
| `t4_07_back_conv.png` | **核心 bug 已修**:返回一次 → 回到会话详情(不是「屏幕不变」) |
| `t4_08_back_list2.png` | 再返回一次 → 回列表 |
| `t4_10_back_from_settings.png` / `t4_11_settings_first.png` | 设置页 → 返回 → 回列表 |
| `t4_12_back_after_settings.png` | 先开过设置页再走「会话 → 消息」,返回一次仍回会话详情(注册顺序边界) |

## Task 6(U7 发送栏)真机验收

| 文件 | 内容 |
|---|---|
| `t6_01_main_default.png` / `t6_08_conv_default.png` | 主界面 / 会话详情默认收起 |
| `t6_02_main_expanded.png` | 主界面展开且不弹键盘 |
| `t6_06_send_fail_toast.png` | 主栏发送失败 Toast + 保持展开 + 草稿保留 |
| `t6_09_conv_fail.png` | 会话详情发送失败保持展开 + 草稿保留 |
| `t6_10_msg_detail.png` | 消息详情发送栏**常驻**(无圆钮、不参与收起) |
| `i2_conv_fail_toast.png` | 评审 I2 修复后:会话详情发送失败 Toast(与主栏同款文案) |

## Task 5(U6 图标体系)与 Task 7(U4 关于页)真机目视

| 文件 | 内容 |
|---|---|
| `notice_main.png` | 顶栏设置入口 = 蓝色单色齿轮(vector) |
| `notice_settings.png` / `notice_settings2.png` | 设置页显示组/连接组/通知/设备行图标全部单色矢量 |
| `notice_logs.png` | 日志页 4 处图标(日期/复制/分享/清空) |
| `about_top.png` | 关于页版头(知了 + 版本) |
| `about_license.png` | MIT 全文 |
| `about_tp.png` | 第三方组件清单 |
| `about_bottom.png` | 清单末尾 + 素材声明 |

> Task 1/2/3 当时设备只装 release 签名包、`install -r` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`,`uninstall` 未获授权,
> 因此**无入库截图**(判为环境限制,非缺陷);其行为在本轮 Task 8 真机复验,证据见上表 `t8_*`。
> 原始实现者报告随流程工作区一并清理(从未入库);入库的是本目录截图与 spec §9 的结论表。

## API 36 x86_64 模拟器复核(2026-09-24,`emu36-*.png`)

上表全部为 **Android 10(API 29)真机**证据。真机上 `WindowInsetPadding.padRoot` 是**严格 no-op**
(系统栏 inset 已被 DecorView 消费,回调收到 0),因此有两类东西从未真正执行过:
(1) 本轮新增整屏页 `ui/AboutActivity` 的 insets 接线;(2) U7 发送栏在 Android 15+/16 **强制 edge-to-edge** 下的表现。
本节 5 张图是在 **API 36(Android 16)x86_64 模拟器 + `tall` 刘海 RRO(48dp ⇒ 实测 128px inset)** 上补测所得;
完整命令 / 原始数值 / 未通过项见 `.superpowers/sdd/2026-09-24-android-ui-experience/emulator-api36-report.md`(⚠ **仅本地、未入库** —— 该目录 `.gitignore` 为 `*`,克隆后无法复核;入库的只有本目录的 `emu36-*.png` 与 spec §9.5 的结论表)。

| 文件 | 内容 |
|---|---|
| `emu36-01-launcher-icon.png` | **U1** 应用抽屉:桌面名「知了」+ 蓝色圆底蝉形图标,**左右各 3 条声波弧(共 6 条)齐全** |
| `emu36-02-about-insets.png` | **AboutActivity insets(接线后)**:`aboutRoot=[0,0][1080,2400]`(edge-to-edge 铺满),版头/首个内容 top=149 = 128(刘海)+ 21(基线 8dp) |
| `emu36-03-about-nopadroot-control.png` | **A/B 反证(故意去掉接线)**:同一页面、同一 AVD,去掉 `padRoot` 后版头 top=21、`aboutScroll` 底边=2400(压进刘海/导航栏) |
| `emu36-04-composer-ime.png` | **U7 edge-to-edge + IME**:键盘 `frame=[0,1517][1080,2400]`,发送栏底边=1517(=键盘上沿);app 窗口仍为 `[0,0][1080,2400]`(`adjustResize` 不缩窗口) |
| `emu36-05-msgdetail-defect.png` | **本轮发现缺陷**:`MessageDetailView` 覆盖层未收到顶部 inset —— 返回条/标题绘制在状态栏(0–128)之下,状态栏图标与标题重叠 |

### 第二台真机复验(v1.1.0 / COL-AL10 / Android 10 / API 29)

- `hw-v110-01-composer-chevron.png`:发送栏展开态 —— 顶部是**向下的收起箭头**(`ic_ms_expand_more`,18dp 居中于 32dp 点按容器,`content-desc=收起发送栏`),不再是"像能拖"的横线。
- `hw-v110-02-convdetail-chip.png`:会话详情返回条的状态芯片与主界面同构(colorChip 圆角底 + 描边 + 7dp 圆点 + 状态文字)。
- `hw-v110-03-about-version.png`:关于页版头「知了 / 版本 1.1.0 (3)」+ MIT 全文(注:该版本号在 `uiautomator` 树里**没有**节点,只此截图可证)。
- 完整数值与结论见 spec §9.6.1;断网/恢复的两处状态同步(`已连接 → 重连中 → 已连接`)为同一次 dump 观测。
