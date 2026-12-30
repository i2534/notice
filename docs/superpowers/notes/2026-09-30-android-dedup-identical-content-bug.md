# Android：正文完全相同的重复消息被指纹去重静默丢弃

- 日期：2026-09-30
- 状态：**已修(A 案,2026-09-30)** —— 判重改「`topic|content` 指纹 + **5s 时间窗**」(`NoticeRepository.kt` `DEDUPE_WINDOW_MS = 5000`,同 id 同指纹另行短路)；回归实测 **2026-10-01** 全量 JVM 单测 **403 例 / 59 suite / 0 失败 / 0 错误 / 0 跳过**(由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合),跨天同文不再被丢由 `NoticeRepositoryIncomingTest#identicalContentDaysApartIsNotDropped` 守卫(修前为断言级 RED)。
- 真机实证（2026-10-01，COL-AL10/API 29，`1.1.2`/vc5 release `adb install -r` 覆盖安装）：同主题同正文间隔 8.4s 的两条**都入库**；间隔 1.85s / 0.215s 的重复各被 5s 窗**去重一条**；后台同文两条弹 **2 条通知**；会话列表＝topic 名称序、单列表/会话详情仍「最新在下」。
- 影响端：**仅 Android 客户端**（Web 端不受影响，见「对照」）
- 发现路径：上游 cron 任务（`~/workspace/scripts/crons`，quark 签到）连续 4 天通知未到手机
- 相关护栏：`client/AGENTS.md` §11「发送回环」「历史补洞」（本 bug 是该护栏的副作用）

## 1. 现象

`notice/quark` 主题的通知，服务端**确认接收并入库**（webhook 返 `{"success":true,"message":"消息推送成功"}`），
但 Android App 里该会话**连续 4 天没有新消息**：

```
服务端 /messages?topic=notice/quark 实测（2026-09-30 抓取）：
2026-09-27T00:11:07Z  '✅ 签到成功！  '   md5(topic|content)=e7746d6fcf32
2026-09-28T00:11:02Z  '✅ 签到成功！  '   md5=e7746d6fcf32   ← 与上一条逐字节相同
2026-09-29T00:11:05Z  '✅ 签到成功！  '   md5=e7746d6fcf32
2026-09-30T00:11:55Z  '✅ 签到成功！  '   md5=e7746d6fcf32
```

同一天其它任务的通知（`notice/golden`、`notice/llama`、`notice/opencode`）每天都能收到
—— 它们的正文都带日期/版本号，**每天指纹唯一**。
09-26 那条失败告警正文是长报告（内容唯一），用户当时**确实据此来排查** ——
佐证「指纹唯一即可达」，而不是投递通道问题。

## 2. 根因（**修复前实现**）

> 本节展示**修复前**的代码片段与行号，按原样保留；当前判重实现以 H1 / 状态行 / §5 为准（对齐 §6 的 banner 风格）。

客户端判重键是 `topic|content`，且**没有时间窗**，指纹命中即丢弃（不落库、不通知）：

```kotlin
// client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt:52
fun fingerprint(topic: String, content: String): String = "$topic|$content"

// 同文件 :58-60 —— 去重决策
fun dedupAction(existsFp: Boolean, isEcho: Boolean): DedupAction = when {
    isEcho -> DedupAction.STORE_ONLY
    existsFp -> DedupAction.SKIP          // ← 指纹已存在：静默跳过，既不落库也不通知
    else -> DedupAction.NOTIFY
}

// 同文件 :523-525 —— 历史补洞路径同样按指纹跳过
val fp = fingerprint(m.topic, m.content)
if (dao.existsByFingerprint(fp)) continue
```

指纹定义见 `data/NoticeMessageEntity.kt:30`（`fingerprintOf = "$topic|$content"`）、
DAO 见 `data/MessageDao.kt:29-31`（`existsByFingerprint`）。

**因果链**：某主题的正文只要**逐字节恒定**，第一条入库后，之后每一条都在
`existsFp -> SKIP` 处被丢掉 —— 无论当时是否有客户端在线、也无论补洞是否覆盖到。

`client/AGENTS.md` §11（第 110-111 行）记录该护栏是为**发送回环抑制**而设：
publish 到 `topic_for_publish` 后会回环给自己订阅，须按「`id` **或** `topic|content` 指纹」抑制，
否则重复入库 + 自己弹通知。护栏本身合理，但**判重维度过宽**：把「同一次发送的实时份 + 历史份」
（秒级时间差）与「不同日期、语义相同但确实是新消息」混为一谈。

## 3. 对照：Web 端实现是正确的

```js
// server/web/src/lib/dedupe.js:14
export const DEDUPE_WINDOW_MS = 5000
// :20-36 sameMessage()：服务端数字 id 权威；其余走 topic|title|content 指纹 **+ 5 秒时间窗**
return Math.abs(ta - tb) <= windowMs
```

Web 端既满足回环抑制（实时份与历史份时间差在秒级，落在 5s 窗内），
又不会误杀「几天后正文偶然相同」的新消息。Android 端缺少这一层时间窗。

## 4. 影响面（不止 quark）

任何**正文可恒定**的发送方都会中招，例如：

- 每日「一切正常」类心跳（正文若无日期/计数，第二天起全部静默消失）
- 固定文案的成功确认（本次 quark：`✅ 签到成功！`）
- 重试/补发同一内容的消息

排查口径：`curl -H "Authorization: Bearer $TOKEN" \
'https://9e6.myds.me:7777/messages?topic=<topic>&page_size=20'`
—— 服务端有、App 里没有 ⇒ 命中本 bug。

## 5. 存量影响（条件表述）

按 `AGENTS.md` §11 的历史结论：**过去存量补洞行不会被回填**；但 A 案修复后补洞判重同样改走 5s 时间窗，故**修复后首次 `historySync`** 会把**仍落在 24h 窗内**的被丢消息判为新消息并**补回**（24h 窗常量 `HISTORY_WINDOW_MS` 定义在 `NoticeRepository.kt:41`、应用在 `:143`；补洞判重接线在 `:567-571`），窗外的不会。
本次 4 条 `notice/quark|✅ 签到成功！` 的准确口径：**若**修复包在 09-30 00:11 之后 **24h 内**首次 `historySync`，则该条会被判为新消息**补回**（**尚未验证**：修复包未上机、补洞接线无自动化守卫）；**09-27 / 09-28 / 09-29 三条已在窗外 ⇒ 不会自愈**，只能靠后续新消息体现。
（原句「4 条 quark 仍缺、只对新消息生效」是**绝对结论、不成立**；按计划 Task 7.4 风险 8 改为条件表述。）

## 6. 历史决策记录（2026-09-30 采纳方向 1 的 A 案实现）

> 本节各条为**修复前**记录的决策依据，按原样保留；实际落地结果以 H1 / 状态行 / §5 为准。

1. **指纹带时间维度**：`fingerprint = topic|content|timestamp(对齐到分钟/小时)`，
   或直接改判重为「服务端 id 权威 + 非权威时 `topic|title|content` + 时间窗」，
   与 Web 端 `dedupe.js` 对齐（推荐，两端行为一致）。
2. **保留回环抑制**：时间窗取秒级（Web 端用 5s）即可同时满足回环抑制与「跨天重复不误杀」，
   不要在改动中丢掉 §11 的回环需求。
3. 需同步的守卫：`NoticeHistoryParseTest`、`dedupe` 相关单测（Web 端已有 `dedupe.test.ts` 可平移用例）。

## 7. 关联

- 上游规避（已完成，`crons` 仓库 `aa99de0`）：让 quark 的通知正文带连续签到天数
  （`✅ 签到成功！连续签到 3 天`），使每天指纹唯一 —— 这是**绕过**而非修复本 bug。
  规避后 2026-09-30 23:12 实发一条，服务端入库正文为 `'✅ 签到成功！连续签到 3 天  '`，
  与旧 4 条的 `'✅ 签到成功！  '` 指纹不同，具备投递条件。
- 上游任务的正文若恒为同一条字符串，任何时刻都可能再次触发本 bug。
