package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Outline
import android.text.method.LinkMovementMethod
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.VisibleForTesting
import coil.ImageLoader
import coil.network.HttpException
import coil.request.ImageRequest
import coil.size.Scale
import com.notice.android.R
import com.notice.android.ui.Markdown
import com.notice.android.ui.NoticeImageLoader
import com.notice.android.util.NoticeLog
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 正文容器(A2-2,spec §15.2):按 [MessageSegment] 把正文拆成**块级子视图**,替代原先的
 * "一个 TextView + Markwon 内联图片 span"。
 *
 * - [MessageSegment.Text]   -> Markwon 渲染的 TextView(主题/引用/链接/代码能力全保留);
 * - [MessageSegment.Image]  -> FrameLayout(渐变占位背景 + 「图片」文字)+ ImageView 真图;
 * - [MessageSegment.Notice] -> 一行可点的音频/文件占位(A2-3 接线时决定点击行为)。
 *
 * ## 折叠(spec §15.3)
 * **唯一一个文本段**时用该 TextView 的 `maxLines`(Android 由 `StaticLayout` 在**行盒边界**截断);
 * 多段(含图片/音频/文件)时 `LinearLayout` 没有可用的语义,退回覆写 [onMeasure] 把测得高度夹到
 * [maxHeightPx](`lines × lineHeightPx()`)。**多段路径的"行中间下刀"缺陷未修**(见 spec §15.3)。
 * 38dp 渐变遮罩仍由列表项叠加(不在本类)。
 *
 * ## F20:调用方**必须**给本容器设置 OnClickListener
 * Markdown 会通过 CorePlugin 给正文 TextView 装上 LinkMovementMethod,使其 clickable;内层可点击的
 * 子 TextView 会**吞掉**落在正文上的点击,卡片自身的点击(进详情页)就收不到了。因此每个文本段都装了
 * `setOnClickListener { this@MessageBodyView.performClick() }` —— 显式限定到**容器**的 performClick
 * (TextView 的 apply 作用域里裸写 performClick() 会解析成 TextView 自己的,造成无限递归;单测
 * MessageBodyViewTest#textSegmentClickForwardsToContainerOnClickListener 会用 StackOverflowError 抓住它),
 * 把点击转发给容器的 OnClickListener。
 * **调用方若不调用 MessageBodyView.setOnClickListener,正文区域的点击就什么也不会发生。**
 *
 * ## 长按转发(2026-10-21,多选;Task 8)
 * 与点击同理:文本段 / 图片块 / 占位行三处子 View 会**吞掉**落在正文上的长按。列表侧要多选,长按必须
 * **先到达容器**(适配器在容器上挂 OnLongClickListener,Task 9)。故三处子 View 在
 * [textSelectable] == false(列表形态)时装
 * `setOnLongClickListener { this@MessageBodyView.performLongClick() }`,返回值取**容器的结果**。
 * ⚠ 详情页形态(textSelectable == true)**不得**装:那会与 Editor 的"长按选段"竞争(2026-10-19 交付能力)。
 * 判据用"容器监听是否被调用",**不要**用 isLongClickable —— setTextIsSelectable(true) 内部会
 * setLongClickable(true),该断言没有判别力。
 */
class MessageBodyView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : LinearLayout(context, attrs) {

    /** 折叠行数上限;0 = 不折叠(详情页)。 */
    private var collapseLines = 0

    /**
     * **多段退路**的折叠上限(px);0 = 不夹取。只由 [applyCollapse] 维护 ——
     * 单一文本段的截断不走这里,而是交给该 TextView 自己的 `maxLines`(见 [applyCollapse])。
     */
    private var maxHeightPx = 0

    /** 测量宽度上限;0 表示不限制(在 AT_MOST/WRAP_CONTENT 下与 [android.widget.TextView.setMaxWidth] 同语义,见 [setMaxWidth])。 */
    private var maxWidthPx = 0

    /** 相对资源 URL 的补全器。**每实例一份** —— per-instance 缓存语义由 A2-4 钉住,不能提成 object。 */
    private val resolver by lazy { ResourceUrlResolver(context) }

    /** 真图 loader;取 [imageLoaderFactory] 的结果(默认为进程级单例 [NoticeImageLoader.get])。 */
    private val imageLoader by lazy { imageLoaderFactory(context) }

    init {
        orientation = VERTICAL
    }

    /**
     * 详情页用(2026-10-19,复制):**文本段**允许长按选择(占位行不参与)。
     *
     * 为什么把开关放在容器上:每次 [bind] 都会重建 TextView,存在容器里才能让重新绑定后仍然生效
     * (详情页 show() 可反复调用)。
     *
     * ⚠ 选中态必须同时补回 [LinkMovementMethod](见 [applyLinkMovement]) —— `setTextIsSelectable(true)`
     * 会装入 ArrowKeyMovementMethod,而 Markwon 只在 movementMethod 为 null 时才装 LinkMovementMethod,
     * 于是"能选"和"能点链接"互斥(2026-10-19 评审阻断项,已用运行时探针证实)。
     *
     * ⚠ 置 true 还会**摘掉所有已有子 View 的长按转发**(Task 8)—— 详情页的长按属于 Editor(选段),
     * 子 View 再转发给容器就会竞争。列表形态下三处子 View 都装了转发(见 [textBlock]/[imageBlock]/
     * [noticeRow]),故必须逐个子 View 摘,不能只摘文本段(LongPressForwardTest#
     * turningSelectionOnStopsForwardingFromEveryChildKindNotJustText 看守)。
     *
     * ⚠ **只摘不装**:置 **false 不会重装**转发 —— 重装必须知道段结构(text/image/notice 各自的
     * `if (!textSelectable)` 才装),setter 不该依赖它。因此在**同一个实例**上 true → false(不重新
     * [bind])之后,已有子 View 的长按会变成死区;要恢复长按必须重新 [bind](新建子 View 才会装转发)。
     */
    var textSelectable: Boolean = false
        set(value) {
            field = value
            // 详情页形态要独占长按(选段):先把**已有**子 View 上的长按转发摘掉 —— 文本段/图片块/占位行
            // 在列表形态下都装了转发(见 [textBlock]/[imageBlock]/[noticeRow]),只摘文本段会留下图片块
            // 这条后门。之后 bind 新建的子 View 由各自的 `if (!textSelectable)` 天然不装。
            if (value) {
                for (i in 0 until childCount) getChildAt(i).setOnLongClickListener(null)
            }
            for (i in 0 until childCount) {
                val tv = getChildAt(i) as? TextView ?: continue
                if (tv.tag != TAG_TEXT) continue   // 音频/文件占位行不是正文:不选中、也不能当纯文本被复制
                tv.setTextIsSelectable(value)
                applyLinkMovement(tv)
            }
        }

    /**
     * 渲染后的**可见纯文本**(仅文本段、按顺序、段间空行;图片/资源占位行**不计**)。详情页「复制纯文本」用它。
     *
     * 按 [TAG_TEXT] 过滤而不是 `is TextView`:占位行([noticeRow])也是 TextView,
     * 不过滤会把「🎙 音频」当正文复制进去(2026-10-19 评审发现)。
     */
    fun renderedText(): String = (0 until childCount)
        .mapNotNull { i ->
            val tv = getChildAt(i) as? TextView ?: return@mapNotNull null
            if (tv.tag != TAG_TEXT) return@mapNotNull null
            tv.text?.toString()?.takeIf { s -> s.isNotBlank() }
        }
        .joinToString("\n\n")

    /**
     * 保证"能点链接":AOSP 的链接点击**只**经 `mMovement.onTouchEvent` 分发,
     * 而本工程 `autoLinkMask == 0`(无兜底) ⇒ 选中态下必须显式装回 [LinkMovementMethod]。
     * 选择能力由 `textIsSelectable` + Editor 提供,两者可以共存。
     */
    private fun applyLinkMovement(tv: TextView) {
        if (tv.movementMethod !is LinkMovementMethod) {
            tv.movementMethod = LinkMovementMethod.getInstance()
        }
    }

    /**
     * 折叠到 [lines] 行;[lines] <= 0 表示不折叠(详情页)。
     *
     * **R2(2026-09-25)**:截断不再统一靠"容器夹高度",而是按正文形态分两路 —— 见 [applyCollapse]。
     */
    fun setCollapseToLines(lines: Int) {
        collapseLines = if (lines <= 0) 0 else lines
        applyCollapse()
        requestLayout()
    }

    /**
     * 折叠的**唯一**落点(R2,2026-09-25)。
     *
     * 旧实现把容器夹到 `lines × 估算行高`,子 View 仍按全高排版 ⇒ 裁剪线落在**行盒中间**
     * (真机实测:硬换行 10 行的消息,第 5 行下半截被整条削掉,台账 §1.3)。
     *
     * 现在:**唯一一个文本段**时,截断交给该 TextView 自己的 `maxLines` ——
     * `StaticLayout` 只排到第 N 行,即在**行盒边界**截断,既不切字形,容器高度也天然贴合
     * (实测:同一 TextView `maxLines=5` 后 `measuredHeight` 从 706 降到 181)。
     *
     * **多段(文本 + 图片/音频/文件)未修**,仍退回旧的夹高度近似 —— "5 行"在多段下本无定义
     * (图片按自身高度计入,spec §15.3 已记该近似语义)。**不要**把这条说成已修。
     *
     * 判"文本段"必须按 [TAG_TEXT] 角色 tag,**不能**用 `is TextView`:占位行([noticeRow])也返回
     * `TextView`,单条音频/文件消息会被误设 `maxLines`。
     */
    private fun applyCollapse() {
        val sole = getChildAt(0)?.takeIf { childCount == 1 && it.tag == TAG_TEXT } as? TextView
        sole?.maxLines = if (collapseLines > 0) collapseLines else Int.MAX_VALUE
        maxHeightPx = if (collapseLines > 0 && sole == null) collapseLines * lineHeightPx() else 0
    }

    /**
     * 测量宽度上限:[px] <= 0 表示不限制。
     *
     * 在 **AT_MOST / WRAP_CONTENT** 下与 [android.widget.TextView.setMaxWidth] 同语义 —— 只夹**测量宽度**,
     * 不改 [layoutParams];内容短时容器仍贴合内容(wrap_content),只有超过 [px] 才被压到上限。设计稿
     * .msg{max-width:88%} 是**上限**不是固定宽,固定 layoutParams.width 会让每条气泡都撑到最大宽,故不能用
     * 那种写法。EXACTLY 分支的行为差异见 [onMeasure]。
     *
     * [android.view.View] 基类没有这个 API(它是 TextView 专有),而本容器([LinearLayout])需要它,所以自行实现。
     */
    fun setMaxWidth(px: Int) {
        maxWidthPx = if (px <= 0) 0 else px
        requestLayout()
    }

    /**
     * 正文行高(px)= 设计稿 `line-height:1.5` 的 **CSS 语义,即 1.5 × 字号**。
     *
     * ⚠ **不能**把这个值喂给 `setLineSpacing` 的 `mult`:官方语义是 *"its height multiplied by mult"*
     * —— `mult` 乘的是**字体自然行高**,不是字号。中文走 CJK 回退字体,自然行高本身≈1.3em
     * ⇒ 再乘 1.5 得到 ≈1.97em。真机实测(COL-AL10 / density 3.0 / font_scale 1.15):
     * 字号 **48.3px**、目标 **72.45px**,而 `mult=1.5, add=0` 得到 **95px**(台账 §1.5)。
     *
     * 与 `add` 的关系(真机实测 + AOSP `StaticLayout.out()` 源码互相印证):
     * `pitch = L + ceil(add + L×(mult−1))`(反向从已存 `lineSpacingExtra` 还原 `add` 时取 `ceil`,
     * 与 [applyLineHeightCorrection] 的 `ceil(tv.lineSpacingExtra)` 同一口径),`mult=1` 时即 `pitch = L + add`;
     * `L` = **实际排版**的自然行高 = 相邻行 `getLineTop` 差(CJK fallback 已计入)= **63**,
     * 而 paint 的 `N = descent − ascent` = **57**。故:
     * - `add = T − N = 15` ⇒ `63 + 15 = **78**`(偏大 7.7%,真机实测);
     * - `add = T − L = 9` ⇒ `63 + 9 = **72** ≈ T` ✓。
     *
     * **官方 API `TextView.setLineHeight(int)`(API 28+,minSdk 29 满足)已真机实测、未采用**:
     * 其源码即 `setLineSpacing(lineHeight − getPaint().getFontMetricsInt(null), 1f)`,
     * 与上面的 `add = T − N` **逐字等价** ⇒ 真机同样是 **78px**,到不了 72.45。故必须按
     * [applyLineHeightCorrection] 用**排版后的 L** 反推 `add`。
     */
    private fun lineHeightPx(): Int = lineHeightPxFor(textSizePx())

    /** 正文字号(px,取 [R.dimen.text_m],不硬编码)。 */
    private fun textSizePx(): Float = resources.getDimension(R.dimen.text_m)

    /**
     * R6 行高**校正**:把 `add` 从"按 paint 的自然行距 N 反推"改成"按**实际排版**的自然行距 L 反推"。
     *
     * 真机实测(COL-AL10 / density 480 / font_scale 1.15 / `text_m`=14sp):
     * 字号 = 14×3.0×1.15 = **48.3px**;目标 T = 1.5×48.3 = **72.45px**;
     * paint 的 `N = descent − ascent` = **57**(主字体);layout 的稳态自然行高 `L` = **63**(CJK fallback 混排)。
     * AOSP `StaticLayout.out()`:`pitch = L + ceil(add + L×(mult−1))`(还原取 `ceil`),`mult=1` 时 `pitch = L + add`。
     * 用 `add = T − N = 15` 得 `63 + 15 = **78**`(系统性多垫 `L − N = 6px`);正解是
     * `add = T − L = 9` ⇒ `63 + 9 = **72** ≈ T`。
     *
     * `L` **只能排版后拿到**,且**随内容变化**(纯拉丁行 `L=N`、含 CJK 行 `L>N`)⇒ 必须逐个文本段校正。
     * 收敛性:首轮 `add=0` 量得 `pitch=L`,算出 `add=T−L`;次轮 `pitch≈T` 反推出的 `L` 不变 ⇒ 至多两轮。
     *
     * ## R6-fix3(2026-09-25):行距一律取**基线差**,不再用 `getLineTop` 差
     *
     * 原 `lines == 2` 分支拿 `lineTop(1) − lineTop(0)` 减 paint 的 `ascent − top` 反推 `L`。真机
     * (COL-AL10)实测:该分支测得 **77px**(`lineCount ≥ 3` 分支是 72px)。根因是 `includeFontPadding`
     * 给**首行**垫的是**实际排版字体的** `top − ascent`(**实测 2px**),而 paint 的 `ascent − top` 是
     * **主字体 Roboto 的 7px** ⇒ `L` 被少算 5 ⇒ `add` 收敛到 14 而非 9 ⇒ `63 + 14 = 77`。
     * 这与 R6 原根因同类:**用 paint 度量代替实际排版几何**。
     *
     * ⚠ 也不能改用**第二行自己的行盒** `getLineBottom(1) − getLineTop(1)`:AOSP `StaticLayout.out()`
     * (`frameworks/base/core/java/android/text/StaticLayout.java`,API 29 源码)只在 `!lastLine` 时加
     * `extra`(`mAddLastLineLineSpacing` 默认 false);两行时第二行**就是末行** ⇒ 行盒 = `L + δ`
     * (**不含** `add`),而 `natural = pitch − add` 会每轮**多减一个 add** ⇒ 迭代发散(实测模型:3 轮后
     * `add=24`、真行距 **87px**),比不改更糟。
     *
     * 正解取**基线差** `getLineBaseline(lines−1) − getLineBaseline(0)`:`Layout.getLineBaseline(line)
     * = getLineTop(line+1) − getLineDescent(line)`,而 `out()` 里首行的 `top` 垫高只进 `lineTop(1)`、
     * 末行的 `bottom` 垫高只进 `getLineDescent(last)`,两者在基线差里**逐项抵消** ⇒
     * `pitch = (descent_i − ascent_{i+1}) + extra_i = L + ceil(add)`(各 `i` 同字体时),两行与多行**同一公式**。
     * 真机复测结果(COL-AL10,band 法)见任务报告 `task-5-report.md` §20。
     *
     * @return 是否还有文本段被改动、需要重新测量
     */
    private fun applyLineHeightCorrection(): Boolean {
        var again = false
        for (i in 0 until childCount) {
            val tv = getChildAt(i) as? TextView ?: continue
            if (tv.tag != TAG_TEXT) continue
            val layout = tv.layout ?: continue
            val lines = layout.lineCount
            if (lines < 2) continue                                    // 单行量不出行距
            val add = ceil(tv.lineSpacingExtra).toInt()                // mult=1 ⇒ pitch = L + ceil(add)
            // R6-fix3:基线差 = 绘制真实使用的行距(L + ceil(add)),与 includeFontPadding 无关(推导见 KDoc)。
            // 统一公式,两行/多行共用;不再分支,也不再读 paint 的 fontMetricsInt。
            val pitch = (layout.getLineBaseline(lines - 1) - layout.getLineBaseline(0)).toFloat() / (lines - 1)
            val natural = (pitch - add).roundToInt()
            val want = lineHeightPx() - natural
            if (abs(want - tv.lineSpacingExtra) >= 1f) {
                tv.setLineSpacing(want.toFloat(), 1f)
                again = true
            }
        }
        return again
    }

    /**
     * 两个上限同时生效:宽度上限([setMaxWidth],在 AT_MOST/WRAP_CONTENT 下与 TextView.setMaxWidth 同语义)+
     * 高度裁剪折叠([setCollapseToLines])。都只改**测量结果**、不改布局参数,最终宽高**一次**
     * [setMeasuredDimension] 提交,避免两次夹取互相覆盖。
     *
     * 宽度上限额外夹**传入的宽度 spec**(仅 [android.view.View.MeasureSpec.AT_MOST]):子文本段是
     * MATCH_PARENT,若只夹自身结果,子文本会量得比容器宽、被 clipChildren 裁掉,而不是按上限换行 ——
     * 那就与 TextView.setMaxWidth(文字宽度上限,文字在上限处换行)不等价。
     *
     * **EXACTLY 分支的差异**(生产不可达):父布局以 EXACTLY 定宽时不预夹宽度 spec,只对最终测量结果取
     * min,故子文本仍按父给的整宽换行,超出 [maxWidthPx] 的部分由父布局的 clipChildren 裁掉,而不是像
     * TextView 那样在上限处重新换行。[setMaxWidth] 的唯一调用点是 ConversationAdapter,其 bubbleBody 在
     * item_bubble.xml 里是 wrap_content ⇒ 父布局只会给 AT_MOST,该分支进不了生产。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val clampedWidthSpec = if (maxWidthPx > 0 && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
            MeasureSpec.makeMeasureSpec(
                minOf(MeasureSpec.getSize(widthMeasureSpec), maxWidthPx),
                MeasureSpec.AT_MOST,
            )
        } else {
            widthMeasureSpec
        }
        super.onMeasure(clampedWidthSpec, heightMeasureSpec)
        // R6:行高必须按**实际排版**得到的自然行距 L 校正(见 [applyLineHeightCorrection]);至多再来两轮,
        // 避免无限递归。校正会 nullLayouts ⇒ 必须重测才能让 pitch 生效。
        var guard = 0
        while (guard++ < 2 && applyLineHeightCorrection()) {
            super.onMeasure(clampedWidthSpec, heightMeasureSpec)
        }
        val finalWidth = if (maxWidthPx > 0) minOf(measuredWidth, maxWidthPx) else measuredWidth
        val finalHeight = if (maxHeightPx > 0) minOf(measuredHeight, maxHeightPx) else measuredHeight
        if (finalWidth != measuredWidth || finalHeight != measuredHeight) {
            setMeasuredDimension(finalWidth, finalHeight)
        }
    }

    /** 按段类型生成子视图;每次先清空(列表复用安全)。 */
    fun bind(segments: List<MessageSegment>, onNoticeClick: (MessageSegment.Notice) -> Unit) {
        removeAllViews()
        for (seg in segments) {
            when (seg) {
                is MessageSegment.Text -> addView(textBlock(seg))
                is MessageSegment.Image -> addView(imageBlock(seg))
                is MessageSegment.Notice -> addView(noticeRow(seg, onNoticeClick))
            }
        }
        // 列表复用:同一实例换消息后必须重放折叠(maxLines/tag 随 removeAllViews 丢失)。
        applyCollapse()
    }

    /** 文本段:仍走 Markwon,保留 F20 的点击转发(见类注释)。 */
    private fun textBlock(seg: MessageSegment.Text): TextView = TextView(context).apply {
        setTextIsSelectable(textSelectable)   // 详情页开;列表气泡默认关(避免长按与卡片点击打架)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        // R2:角色 tag 是 [applyCollapse] 判"这是正文文本段(而不是 noticeRow 占位行)"的唯一依据。
        tag = TAG_TEXT
        // F2:显式钉住正文字号(设计稿 .msgf .md 的 font-size:14px),不能靠主题默认值。
        // 必须与 lineHeightPx() 用同一个 dimen、同一个来源(textSizePx()),行距与折叠预算才同源。
        setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        // R6:行距 = 设计稿 line-height:1.5 = **1.5 × 字号**。mult 乘的是**字体自然行高**不是字号,
        // 传 mult=1.5 会得到≈1.97em(真机实测 95px)。这里只钉 `mult=1 + add=0`;
        // add 的正解 = 目标 − **实际排版**得到的自然行距 L,由 applyLineHeightCorrection() 在测量后回填
        // (paint 的 descent−ascent 不等同 L:CJK fallback 让真机 L=63 而 paint 的 N=57)。
        setLineSpacing(0f, 1f)
        // A2-3-fix2:三处布局里的 android:textColor="@color/onSurface" 随正文 TextView→容器一并删除后,
        // DesignMarkdownTheme 不设基础文字色、Markdown.applyNormalized 也不设色 ⇒ 正文色会回落到框架默认
        // (浅色 ≈87% 黑 / 夜间纯白),丢失设计 token。容器须按当前主题显式设色(与同文件图片 label 的
        // context.getColor(R.color.textSecondary) 同款);夜间由 values-night/colors.xml 覆盖,uiMode 切换时
        // AppCompat 会重建 Activity ⇒ 视图重建,故在 bind 时取色即可覆盖明暗两态。
        setTextColor(context.getColor(R.color.onSurface))
        Markdown.applyNormalized(this, seg.markdown)
        // F1(评审阻断):Markwon 只在 movementMethod==null 时装 LinkMovementMethod;选中态已装
        // ArrowKeyMovementMethod ⇒ 这里补回,否则详情页链接点不动。
        if (textSelectable) applyLinkMovement(this)
        // F20:转发给**容器**的 performClick。接收者必须用 this@MessageBodyView 限定 —— 本 lambda 的
        // 隐式接收者是 TextView(apply 作用域),裸写 performClick() 会解析成 TextView 自己的(无限递归,
        // 单测会栈溢出);lambda 本身定义在 MessageBodyView 的成员函数里,故 @MessageBodyView 标签可用。
        setOnClickListener { this@MessageBodyView.performClick() }
        // 长按转发(2026-10-21,Task 8):列表形态下把长按交给**容器**,适配器在容器上挂多选入口。
        // 与上面点击转发同款限定:裸写 performLongClick() 会解析成 TextView 自己的(无限递归);
        // 返回值必须原样透传容器的结果(不得写死 true/false,LongPressForwardTest 看守)。
        // textSelectable == true(详情页)时**不装** —— 否则与 Editor 的"长按选段"竞争。
        if (!textSelectable) {
            setOnLongClickListener { this@MessageBodyView.performLongClick() }
        }
    }

    /**
     * 图片段:占位固定高 [R.dimen.md_img_h] + 渐变背景 + 居中「图片」;
     * 取图成功后隐藏文字并按宽度等比调高(上限 [R.dimen.md_img_max_h]);
     * 失败/过期/404 保持占位(背景与文字仍在),不抛异常、不显示错误文案。
     *
     * ## A2-7:真图高度曾经**恒等于占位高**(A2-6 真机 D1)的根因与修法
     *
     * 现象:600x200 / 200x1200 / **600x600** 三种真图渲染高度全 = 270px = 90.0dp(占位初值)。
     * 聚焦诊断(Robolectric 跑真 Coil 2.6.0 原语,原始输出见 a2-7-report):
     *
     *     iv=936x270 sizeResolver=coil.size.RealViewSizeResolver resolvedSize=Size(width=936, height=270) resolvedScale=FIT
     *     600x600  decoded=270x270 transformed=936x270 H(before-fix)=270px H(after-fix)=720px
     *     600x200  decoded=810x270 transformed=936x270 H(before-fix)=270px H(after-fix)=312px
     *     200x1200 decoded=45x270  transformed=936x270 H(before-fix)=270px H(after-fix)=720px
     *
     * 链路:.target(ImageView) 让 Coil 用 ViewSizeResolver 把**占位盒**(936x270)当请求尺寸;
     * decoder 按 Scale.FIT 等比缩进它(固有宽高比正确),但 RoundedCornersTransformation.transform 的
     * calculateOutputSize 在两个 Dimension 都是 Pixels 时**直接返回请求尺寸**,再把输入按 Scale.FILL
     * 画进去(Coil 2.6.0 字节码)⇒ SuccessResult.drawable 被拉成 936x270,**宽高比被毁**;于是
     * imageDisplayHeightPx(936, 936, 270, 720) = min(936*270/936, 720) = 270 —— 恰好等于占位高,
     * h > 0 守卫因此不触发,高度看起来"没生效"。三种图都落回同一个 270,与真机实测逐字吻合。
     *
     * 修法:①去掉那个 Transformation,10dp 圆角改由 [ImageView] 的 outline 裁剪(见下文 image)——
     * 不改 drawable 的固有尺寸;②请求解码盒改为**布局预算**(屏幕宽 x [R.dimen.md_img_max_h])而不是
     * 占位盒,这样 decoder 解出的位图既有正确宽高比、分辨率也够(否则 600x600 只解到 270x270,放大到
     * 240dp 发虚);③ onSuccess 的等比计算保持不变(现在拿到的是可信的固有尺寸)。
     *
     * ## 修复轮 A2-7-fix1:超上限(留白)真图的圆角
     *
     * ①把圆角挪到 outline 裁剪后仍漏一处:outline 裁的是 **ImageView 的视图矩形**,而当时 ImageView 是
     * MATCH_PARENT x MATCH_PARENT(**填满 frame**)。超上限的真图在 936x720 的 frame 里按 FIT_CENTER 居中
     * 后比 frame 窄(600x600 -> 720x720、200x1200 -> 120x720),图片自身的角落在 frame 圆角**之内**
     * ⇒ 这两张 A2-6 判据图的圆角**实际丢失**(而"旧实现 RoundedCornersTransformation 圆的是位图本身",
     * 那一版是圆角;A2-7 的圆角看守只断言 clipToOutline 与 radius,结构上发现不了这个缺口)。
     *
     * 修法:onSuccess 里把 ImageView 的尺寸设成 FIT_CENTER 的**实际绘制尺寸**(居中于 frame),于是
     * 视图矩形 == 图片矩形,同一份 outline 就同时圆到图片四角。高度语义不变(仍是 [imageDisplayHeightPx]
     * 的等比 + 上限,frame 高逐字 = h),变的只是 ImageView 的宽(夹到 frame 内等比宽)。
     * MessageBodyViewTest#letterboxedImageDisplayRectEqualsScaledRectNotFrameWidth 用真实 onSuccess +
     * layout 断言 ImageView 的 width/height 等于该绘制尺寸:把几何处置改回"填满 frame"必须变红。
     *
     * ## 修复轮 A2-7-fix2:布局前回调(内存缓存命中)不得让宽幅图被 clipChildren 裁切
     *
     * re-review 发现的 Minor(因触及验收项「图片不被裁切」而升级为必修):onSuccess 原先用
     * `frame.width.takeIf { it > 0 } ?: displayMetrics.widthPixels` 取宽度。Coil 在**内存缓存命中**时
     * 可以在 enqueue 内**同步**回调(KDoc 预期的 bind 期路径),此时 frame 尚未布局、frame.width == 0,
     * 于是宽度回落成**屏幕宽**(真机 1080)而 frame 真实宽只有 936:h = imageDisplayHeightPx(1080, ...)
     * 偏大,displayW = iw * h / ih 对宽高比 > 936/240 ≈ 3.9 的宽幅图会**超过 frame 宽**,ImageView 居中后
     * 左右各溢出约 72px、被 FrameLayout 默认的 clipChildren 裁掉 —— 而旧形态(MATCH_PARENT)在同路径下是
     * **缩放**而不是裁切,故这是 A2-7 引入的新坏路径。
     *
     * 修法:onSuccess 只记录固有尺寸,intrinsic 宽高的**计算与应用**集中到局部函数 `applyImageSize()`,
     * 且只在 frame 宽度已知时生效 —— 已布局则立即应用,未布局则挂 [View.OnLayoutChangeListener],
     * 待布局出宽度后应用**一次**并摘除监听器。高度语义、圆角方案、占位、降级、缓存键均不变。
     * MessageBodyViewTest#successCallbackBeforeLayoutSizesWideImageInnerToFrameNotScreen 用「布局前触发
     * onSuccess + 宽幅图 1000x200」看守:显示宽必须 <= frame 宽且逐字 = frame 宽,frame 高逐字 = 按 frame
     * 宽算出的等比高(复现真机 屏幕宽 1080 > 容器宽 936 的裁切前提)。
     */
    private fun imageBlock(seg: MessageSegment.Image): View {
        val res = resources
        val frame = FrameLayout(context).apply {
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT,
                res.getDimensionPixelSize(R.dimen.md_img_h),
            ).apply {
                // R4:设计稿 .md .img 是 margin-top:6px。块级容器有 layoutParams 通道,直接在图片块上补**上边距**;
                // A3 那套把 6dp 做成 drawable 上下内边距是"内联 drawable 没有 margin 通道"的绕行,不是设计,
                // 故此处只做 topMargin、不做上下对称(A2-6 真机复核实测上下留白)。
                topMargin = res.getDimensionPixelSize(R.dimen.md_img_gap)
            }
            setBackgroundResource(R.drawable.bg_md_image)
            // 长按转发(2026-10-21,Task 8):图片块是**内部子 View**,不装转发的话落在图上的长按会被
            // 它自己吞掉(容器收不到)。限定与返回值口径同 textBlock()。
            if (!textSelectable) {
                setOnLongClickListener { this@MessageBodyView.performLongClick() }
            }
        }
        val image = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            scaleType = ImageView.ScaleType.FIT_CENTER
            // A2-7:10dp 圆角从 Coil 的 RoundedCornersTransformation 挪到这里(见本函数 KDoc 的原始输出)。
            // outline 裁剪只影响**绘制**,不动 drawable 的固有尺寸,所以等比计算不再被它污染。
            // 占位态没有真图,圆角仍由 bg_md_image.xml 的 shape 给出,视觉不变。
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, res.getDimension(R.dimen.md_img_radius))
                }
            }
        }
        val label = TextView(context).apply {
            text = context.getString(R.string.md_image_label)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, res.getDimension(R.dimen.md_img_label))
            setTextColor(context.getColor(R.color.textSecondary))
            layoutParams = FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        frame.addView(image)
        frame.addView(label)

        // A2-7-fix2:成功回调可能在 frame **尚未布局**时触发(Coil 内存缓存命中时可在 enqueue 内同步回调
        // —— 这正是 bind 期的路径),此刻 frame.width == 0。若立刻回落到**屏幕宽**去算 h 与 displayW,
        // 屏幕宽(真机 1080)> 容器宽(真机 936)会让 displayW = iw * h / ih 超过 frame 宽(宽高比 >
        // 936/240 ≈ 3.9 的宽幅图),ImageView 居中后左右溢出、被 FrameLayout 默认的 clipChildren 裁掉。
        // 旧形态(MATCH_PARENT)在同路径下是**缩放**而不是裁切,所以这是 A2-7 引入的新坏路径。
        // 因此:先把固有尺寸记下来,尺寸只在 **frame 宽度已知**时才计算并应用;未布局则挂布局回调,
        // 应用一次后立即摘除(避免多次 layout 反复改尺寸)。高度语义不变(按容器宽等比 + 上限 md_img_max_h)。
        var pendingIntrinsicWidth = 0
        var pendingIntrinsicHeight = 0

        fun applyImageSize(): Boolean {
            val w = frame.width
            val iw = pendingIntrinsicWidth
            val ih = pendingIntrinsicHeight
            if (w <= 0 || iw <= 0 || ih <= 0) return false
            val h = imageDisplayHeightPx(
                frameWidthPx = w,
                intrinsicWidth = iw,
                intrinsicHeight = ih,
                maxHeightPx = res.getDimensionPixelSize(R.dimen.md_img_max_h),
            )
            if (h <= 0) return false
            frame.layoutParams = frame.layoutParams.apply { height = h }
            // A2-7-fix1:把 ImageView 缩到 FIT_CENTER 的实际绘制矩形(视图矩形 == 图片矩形 ⇒ outline
            // 圆到图片四角)。显示宽 = iw * h / ih,上界**逐字 = frame 宽** w —— 这正是"宽幅图不被裁切"
            // 的保证:旧口径的屏幕宽上界会在 屏幕宽 > frame 宽 时让 displayW 溢出并触发 clipChildren。
            val displayW = (iw.toLong() * h / ih).toInt().coerceIn(1, w)
            image.layoutParams = FrameLayout.LayoutParams(displayW, h, Gravity.CENTER)
            // 视图尺寸刚变:立即按新矩形重建 outline,不必等下一帧。
            image.invalidateOutline()
            return true
        }

        // 布局后应用一次即摘除:回收复用/后续 layout 不会反复改尺寸。
        val applyOnLayout = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                if (frame.width > 0 && applyImageSize()) {
                    frame.removeOnLayoutChangeListener(this)
                }
            }
        }
        // 请求尺寸 = **布局预算**(高度取等比上限),不交给 ViewTarget 的 ViewSizeResolver ——
        // 后者取的是占位盒高度(90dp),会把解码分辨率钉死在 90dp(见本函数 KDoc)。
        // A2-7-fix1(F2):宽度这里用**屏幕宽**作上界。imageBlock 在 bind() 期被调用、frame 尚未布局,
        // frame.width 在生产上**恒为 0**,故恒定回落到 displayMetrics.widthPixels;它与 onSuccess 用的
        // **容器宽**不必相等(容器还受气泡 max-width 88% 的上限)。这个差异只影响**解码余量**(可能多解
        // 一点),不影响高度语义 —— 高度由 onSuccess 按容器宽重算并夹到 md_img_max_h。
        val widthBudgetPx = frame.width.takeIf { it > 0 } ?: res.displayMetrics.widthPixels
        val heightBudgetPx = res.getDimensionPixelSize(R.dimen.md_img_max_h)
        imageLoader.enqueue(
            buildImageRequest(seg.url, seg.ref)
                .newBuilder()
                .target(image)
                .size(widthBudgetPx, heightBudgetPx)
                .scale(Scale.FIT)
                .listener(
                    onError = { _, result ->
                        // 降级:保持占位(label 仍可见),只记日志。
                        // 日志必须带**资源 URL + HTTP 状态码**:旧版只记 throwable 的 simpleName,
                        // 真机 logcat 只见「取图失败: HttpException」,分不清 403(过期)/ 404(回收)/
                        // 连接失败(IOException),失败现场无法定位。
                        NoticeLog.w("MessageBodyView", "取图失败: url=" + seg.url + " err=" + imageErrorDetail(result.throwable))
                    },
                    onSuccess = { _, result ->
                        label.visibility = View.GONE
                        val d = result.drawable
                        // A2-7-fix2:先只记固有尺寸(d 的宽高比可信 —— 请求里无 Transformation,decoder 按
                        // Scale.FIT 等比缩放进请求盒,不再被 FILL 拉成请求尺寸);尺寸的**计算与应用**统一走
                        // applyImageSize(),它只在 frame 宽度已知时生效:
                        //  - 已布局(frame.width > 0):立即应用;
                        //  - 未布局(内存缓存命中的 bind 期同步回调):挂布局回调,等宽度可用再应用一次。
                        // h <= 0(固有尺寸退化)时 applyImageSize 返回 false,保持占位高度不调高(与原守卫同款)。
                        pendingIntrinsicWidth = d.intrinsicWidth
                        pendingIntrinsicHeight = d.intrinsicHeight
                        if (frame.width > 0) {
                            applyImageSize()
                        } else {
                            frame.addOnLayoutChangeListener(applyOnLayout)
                        }
                    },
                )
                .build(),
        )
        return frame
    }

    /**
     * 可测性注入口:构造图片段交给 Coil 的请求(data 已补全、缓存键 = 资源 id)。
     * 测试据此断言而不必注入假 loader。缓存键取**内容寻址的**资源 id(spec §6.3):id 不变,
     * 而签名 URL 每次重签都会变。
     *
     * ## 无 ref 时的回落口径(与 A2 之前的 A3 loader 口径 **不同**,该差异经控制方批准,见 A2-2 裁定 R3)
     * A2 之前的 A3 loader 建请求时键是 `ref?.id ?: destination`,其中 `destination`
     * 是**原始(未补全)**的入参 —— 即它的回落值是原始 destination;而其 `data` 另走 URL 补全,
     * 于是形成"原始缓存键 + 补全后 data"的旧口径。本类回落的是**补全后**的 URL:键与 data 同源,
     * 避免同一资源同时存在相对/绝对两套键。
     * 该差异**在生产不可达**:切分器不产出 `ref == null` 的 [MessageSegment.Image](见其 KDoc),
     * 回落分支只在单测/接口演进时生效,不影响线上行为。
     *
     * ## A2-7:这里**故意不带任何 Transformation**
     *
     * 原先的 `.transformations(RoundedCornersTransformation(10dp))` 是真图高度失效的根因
     * (完整链路与原始输出见 [MessageBodyView.imageBlock] 的 KDoc):它的 calculateOutputSize 在请求
     * 尺寸两个分量都是 Pixels 时直接返回**请求尺寸**(ViewTarget 下即占位盒),再把位图 FILL 拉伸进去
     * ⇒ SuccessResult.drawable 的固有宽高比被抹平成 936:270,等比高恒等于占位高。
     * 10dp 圆角因此改由 ImageView 的 outline 裁剪实现,不再经过 Coil 的位图变换。
     * 这条断言由 MessageBodyViewTest#imageRequestCarriesNoBitmapTransformation 看守(防它被加回来)。
     */
    @VisibleForTesting
    internal fun buildImageRequest(url: String, ref: ResourceRef?): ImageRequest {
        val destination = resolver.absolute(url)
        // 无 ref 时回落为**补全后的** destination(键与 data 同源);旧 loader 回落的是原始未补全入参,
        // 差异见本函数 KDoc。生产不可达:切分器不产出 ref == null 的 Image 段。
        val key: String? = ref?.id ?: destination
        return ImageRequest.Builder(context)
            .data(destination)
            .memoryCacheKey(key)
            .diskCacheKey(key)
            .build()
    }

    /** 音频/文件占位行:kind -> 文案,点击把**同一段**回传(由调用方决定行为,A2-3 接线)。 */
    private fun noticeRow(seg: MessageSegment.Notice, onClick: (MessageSegment.Notice) -> Unit): View =
        TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            text = if (seg.kind == ResourceKind.AUDIO) {
                context.getString(R.string.md_audio_label)
            } else {
                context.getString(R.string.md_file_label)
            }
            setPadding(
                resources.getDimensionPixelSize(R.dimen.spacing_s),
                resources.getDimensionPixelSize(R.dimen.spacing_xs),
                resources.getDimensionPixelSize(R.dimen.spacing_s),
                resources.getDimensionPixelSize(R.dimen.spacing_xs),
            )
            setOnClickListener { onClick(seg) }
            // 长按转发(2026-10-21,Task 8):占位行同样是内部子 View(TextView),长按会吞掉。
            // 只转发长按、不改上面的点击语义(onClick 仍把**同一段**回传)。
            if (!textSelectable) {
                setOnLongClickListener { this@MessageBodyView.performLongClick() }
            }
        }

    companion object {
        /** 设计稿 `.md{line-height:1.5}` 的 CSS 语义:**1.5 × 字号**(非字体自然行高,见 [lineHeightPx])。 */
        const val LINE_HEIGHT_RATIO = 1.5f

        /** 文本段子 View 的角色标记(见 [applyCollapse]:noticeRow 也是 TextView,不能靠类型判)。 */
        private const val TAG_TEXT = "mbv:text"

        /** 行高口径的**纯函数**形式(JVM 守卫用,不依赖字体度量/资源)。 */
        internal fun lineHeightPxFor(textSizePx: Float): Int = (LINE_HEIGHT_RATIO * textSizePx).roundToInt()

        /**
         * 可测性注入口(A2-7):真图的 [ImageLoader]。默认取进程级单例 [NoticeImageLoader.get];
         * 测试注入假实现后必须在 @After 还原(MessageBodyViewTest#tearDown)。
         *
         * 存在的理由:A2-6 的 D1 说明"高度赋值是否真的改了视图"在 JVM 侧**测不到** ——
         * [imageDisplayHeightPx] 的三条纯函数用例只钉公式,钉不到 onSuccess 是否被挂上、算出的值是否
         * 真的落进 layoutParams。注入假 loader 就能拿到请求、手动触发 listener.onSuccess,再断言视图。
         * [imageLoader] 是 per-instance 的 by lazy,所以注入只需发生在 bind() 之前。
         */
        @VisibleForTesting
        internal var imageLoaderFactory: (Context) -> ImageLoader = NoticeImageLoader::get
    }
}

/**
 * 真图的显示高度(px,spec §15.2 的「按容器宽等比 + 上限」):该几何决策的唯一权威实现,
 * [MessageBodyView.imageBlock] 的 Coil onSuccess 调它。
 *
 * 抽成**纯函数**是因为:本条语义原先只由已删的 `MessageImageSizeResolverTest` 看守(A2-5 删掉了 A3 的
 * `MessageImageSizeResolver`),若不抽出来,JVM 层就再没有任何测试能触达"等比 / 上限"两个决策
 * —— 而 `MarkdownTokenTest` 只钉 `240dp` 字面值,不钉谁消费它。抽纯函数后由 MessageBodyViewTest 的
 * imageDisplayHeight* 三条用例直接看守。
 *
 * 退化输入返回 0,调用方据此**保持占位高度**、不改 layoutParams:
 *  - [intrinsicWidth] <= 0 或 [intrinsicHeight] <= 0:Drawable 拿不到固有尺寸,无法算比例;
 *  - [frameWidthPx] <= 0:布局尚未完成、拿不到可用宽度(调用方会先回落到屏幕宽)。
 *
 * @return 等比高度,但不超过 [maxHeightPx];退化输入返回 0。
 */
internal fun imageDisplayHeightPx(
    frameWidthPx: Int,
    intrinsicWidth: Int,
    intrinsicHeight: Int,
    maxHeightPx: Int,
): Int {
    if (intrinsicWidth <= 0 || intrinsicHeight <= 0 || frameWidthPx <= 0) return 0
    val ratioHeight = (frameWidthPx.toLong() * intrinsicHeight / intrinsicWidth).toInt()
    return minOf(ratioHeight, maxHeightPx)
}

/**
 * 取图失败的诊断串([MessageBodyView.imageBlock] 的 Coil onError 用它):优先给 HTTP 状态码
 * (coil 的 [HttpException] 带 okhttp Response),否则给异常类名 + 消息。
 *
 * 为什么需要:旧版日志只有 `throwable.javaClass.simpleName`,真机 logcat 只看到
 * `取图失败: HttpException`,无法区分 403(签名过期)/ 404(被回收)与连接失败(IOException)。
 * MessageBodyViewTest#imageErrorLogsResourceUrlAndHttpStatus 用真实 ErrorResult 看守它。
 */
internal fun imageErrorDetail(t: Throwable): String {
    (t as? HttpException)?.response?.code?.let { return "HTTP " + it + " (" + t.javaClass.simpleName + ")" }
    return t.javaClass.simpleName + (t.message?.let { ": " + it } ?: "")
}
