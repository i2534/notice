package com.notice.android.data

/**
 * 挂起/睡眠的**粗标**结果 —— 只作提示,**不是判据**。
 *
 * 两钟同步推进只能证明「设备没睡」,不能证明「进程被冻」(被限额/调度饿死同样成立);
 * 且冻结与深睡**可同时发生** ⇒ 判据一律以日志里的两个原始数字为准
 * (`gapElapsedMs`/`gapUptimeMs`,见 `service/SuspendWatchdog.suspendKind`)。
 *
 * ⚠️ 放在 **data 包**是刻意的:`FreezeStats.markSuspend(…, kind)` 在 data 侧,
 * 若把它放进 service 包,会让既有 service→data 的依赖方向反向成环
 * (plan「文件结构」表的 ⚠️)。
 */
enum class SuspendKind { NONE, FREEZE_HINT, SLEEP_HINT, MIXED }
