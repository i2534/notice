# zhiliao-icon 产物状态（2026-09-24）

## 结论先说：以矢量资源为准

图标最终实现**不是**本目录的 PNG，而是落在 App 资源里的**矢量**：
`client/android/app/src/main/res/drawable/{ic_launcher_foreground,ic_launcher_monochrome,ic_logo_cicada}.xml`。

## 现行有效

| 文件 | 说明 |
|---|---|
| `vector-preview-v2.png` / `vector-preview-v2.html` | **权威验收图**：口径为可见区 [18,90]²（青）、圆蒙版 r=36（红）、安全圆 r=33（绿），取自**资源里的真实 pathData** |
| `topbar-mock.html` / `topbar.png` | 顶栏效果 mock（含新 logo 与「知了」标题） |

## 已作废（2026-09-24 已从工作树删除；保留供追溯，**不要**作为设计依据）

> 整支评审 I1:以下位图已 `git rm`(只删当前树,**未改写 git 历史** —— 旧 blob 仍可从历史取回)。
> 当前树只保留「现行有效」表中的文件 + `topbar-mock.html`。

| 文件(当前树已删除) | 为何作废 |
|---|---|
| `adaptive/*.png`（foreground-432 / background-432 / monochrome-432 / icon-combined-432 / background-2048） | 按**错误几何**（声波弧 r=28/35/42，最大半径 46.92）与**错误口径**（"主体宽 78% 于 108 画布"）生成；该几何在真机圆蒙版下会让最外圈弧整条不可见 |
| `preview-mask-circle/squircle/square.png`、`preview-all.png`、`preview-48.png` | 蒙版圈画在 **r≈54**（画布半宽），而正确的是 **r=36** —— 正是这个错误让裁切在预览里看不出来 |
| `vector-preview.html`、`v.png`、`zhiliao-icon-2048.png` | 同上：错误几何 + 错误口径 |

## 口径依据（一手源码，可复核）

`AdaptiveIconDrawable`（aosp-mirror/platform_frameworks_base master）：
- `updateLayerBoundsInternal`：子层 bounds = `bounds/(DEFAULT_VIEW_PORT_SCALE*2)` 半径外扩 ⇒ 子层按 **1.5×** drawable bounds 绘制 ⇒ **可见区恒为中央 72×72 = [18,90]²**；
- `updateMaskBoundsInternal`：`mMaskMatrix.setScale(b.width()/MASK_SIZE, …)`，`MASK_SIZE=100` ⇒ **圆形蒙版半径 = 0.5×72 = 36**；
- `SAFEZONE_SCALE = 66f/72f` ⇒ **安全圆半径 = 33**。

## 守卫

`client/android/app/src/test/java/com/notice/android/ui/IconSafeZoneTest.kt`：解析前景与 monochrome 的 pathData，
按解析几何采样（含描边外扩），断言所有绘制点 ⊆ [18,90]² 且到 (54,54) 距离 ≤ 33。
（本用例就是 H1 逃逸后的补丁：此前没有任何守卫校验几何落点。）
