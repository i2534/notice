package com.notice.android.ui.markdown

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import coil.ComponentRegistry
import coil.ImageLoader
import coil.decode.DataSource
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.network.HttpException
import coil.request.DefaultRequestOptions
import coil.request.Disposable
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.size.Dimension
import com.notice.android.R
import com.notice.android.data.NoticeConfig
import com.notice.android.ui.Markdown
import com.notice.android.ui.NoticeImageLoader
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [MessageBodyView] 的契约(A2-2):块级子视图 + 折叠(单文本段靠 `maxLines` 行盒边界截断,多段靠容器夹高度)。
 *
 * 用 Robolectric 而非纯 JUnit,因为本类要**真测量**(折叠靠实测高度断言)并**真解析资源**
 * (bg_md_image 的圆角/渐变、strings.xml 的三个文案)。
 *
 * 每条断言都对应一个具体的、写错就会静默退化的实现点:
 *  a. 文本段必须是 Markwon 渲染过的 Spanned(Markdown.applyNormalized 真的接了);
 *  b. 图片段必须是 View 层级(不再是内联 ReplacementSpan),占位高 = md_img_h;
 *  c. Notice 段的 kind -> 文案映射与点击回调原样回传(ref 必须原样传);
 *  d. 折叠 = **唯一一个文本段**走 `TextView.maxLines`(行盒边界截断),多段走 `onMeasure` 夹高度
 *     (`maxHeight` 对 LinearLayout 无效,这是全局设计约束);noticeRow 也是 TextView ⇒ 靠角色 tag 判"文本段";
 *  d2. R6 行高 = 设计稿 `line-height:1.5` 的 CSS 语义(**1.5 × 字号**),文本段必须用 `mult=1` 表达;
 *  d3. R6 的校正**链路**必须真的被 `onMeasure` 调到(校正后文本段 `lineSpacingExtra` ≠ 0;删调用点/删函数
 *      都必须变红,见 `lineHeightCorrectionIsWiredIntoMeasureForTwoLineBody`);
 *  e. 文本段点击必须转发到容器的 OnClickListener(F20:LinkMovementMethod 会让正文 clickable,
 *     内层可点击 TextView 会吞掉卡片点击)—— 写成自调用会栈溢出,本用例有牙;
 *  f. bg_md_image 的方向必须是 TL_BR(angle 315 = 设计稿 CSS 135deg 的等价物,不是纯竖直的 270);
 *  g. Coil 请求的 data 必须走 ResourceUrlResolver(配置的 httpUrl 基址),缓存键必须是资源 id。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageBodyViewTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val idA = "9kQm2XvT4pR7sLbN3wYd6A"
    private val relPath = "/api/res/" + "9kQm2XvT4pR7sLbN3wYd6A" + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    @Before
    fun setUp() {
        Markdown.resetForTest()
    }

    @After
    fun tearDown() {
        // A2-7:注入口是伴生对象上的 static,必须还原,否则污染后续用例(默认回落进程级单例)。
        MessageBodyView.imageLoaderFactory = NoticeImageLoader::get
        NoticeConfigAccess.installForTest(null)
        NoticeLog.resetForTest()
        Markdown.resetForTest()
    }

    private fun ref(path: String): ResourceRef =
        ResourceUrl.findAll(path).firstOrNull() ?: error("路径不符合资源正则(样本写错): " + path)

    private fun px(id: Int): Int = ctx.resources.getDimensionPixelSize(id)

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    /**
     * 容器在父布局里的测量入口:宽度固定,高度交由其自身 onMeasure 决定。
     * 循环到 isLayoutRequested 为 false —— 直接 measure 时 View 会先 requestLayout 再真正测量,
     * 单次调用可能只消耗掉缓存标志,不循环会让"改了折叠参数后再测"读到旧高度(假绿/假红)。
     */
    private fun measure(view: View): Int {
        val w = MeasureSpec.makeMeasureSpec(dp(360), MeasureSpec.EXACTLY)
        val h = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var guard = 0
        do {
            view.measure(w, h)
        } while (view.isLayoutRequested && ++guard < 8)
        return view.measuredHeight
    }

    /**
     * 与 [measure] 同款循环,但返回**测量宽度**并允许指定宽度 spec
     * (宽度上限用例需要 AT_MOST 模拟气泡里的 wrap_content,EXACTLY 会让父布局直接定宽、测不出上限)。
     */
    private fun measureWidth(view: View, widthSpec: Int): Int {
        val h = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var guard = 0
        do {
            view.measure(widthSpec, h)
        } while (view.isLayoutRequested && ++guard < 8)
        return view.measuredWidth
    }

    /**
     * 真实测量 + 布局(EXACTLY 宽度):图片块 frame.width 只有在 layout 之后才 > 0,
     * A2-7 的高度看守必须走"容器实际宽度"这条路(而不是屏幕宽回落)。
     */
    private fun layout(view: View, width: Int) {
        val h = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        var guard = 0
        do {
            view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), h)
        } while (view.isLayoutRequested && ++guard < 8)
        view.layout(0, 0, width, view.measuredHeight)
    }

    /**
     * A2-7-fix2:模拟 requestLayout 之后框架调度的**下一趟 traversal**。Robolectric 单测里没有
     * ViewRootImpl:子视图在 onLayoutChange 里改 layoutParams 触发的 requestLayout 不会自动带来真测量,
     * 故显式 forceLayout 根视图后再走一次 [layout](真机上这一步由框架的 traversal 完成)。
     */
    private fun relayout(view: View, width: Int) {
        view.forceLayout()
        layout(view, width)
    }

    /**
     * A2-7-fix1:驱动**真实**的成功路径 —— 捕获 bind 交给 loader 的最终请求,用 [bitmapW]x[bitmapH] 的位图
     * 手动触发 listener.onSuccess,再走一次测量/布局,返回 (frame, image)。
     * 只有"真实 onSuccess + 真实 layout"才能暴露"ImageView 的矩形是否等于实际绘制矩形"这个几何事实。
     */
    private fun bindImageAndSucceed(bitmapW: Int, bitmapH: Int, width: Int = dp(360)): Pair<FrameLayout, ImageView> {
        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val image = frame.getChildAt(0) as ImageView
        layout(body, width)
        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val listener = req.listener ?: error("请求必须挂 listener(onSuccess 是几何处置的唯一入口)")
        val drawable = BitmapDrawable(ctx.resources, Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888))
        listener.onSuccess(req, SuccessResult(drawable, req, DataSource.MEMORY_CACHE))
        layout(body, width)
        return frame to image
    }

    /**
     * 构造 [lines] 行的正文段。**必须用硬换行("两个空格 + \n")**:Markwon 会把普通 \n 当作
     * 软换行折成空格(整段变一行);硬换行才是设计稿意义上的换行,折叠预算才有意义。
     */
    private fun longText(lines: Int) = MessageSegment.Text((1..lines).joinToString("  \n") { "第 " + it + " 行正文内容" })

    // ---- a. 文本段 ----------------------------------------------------------

    @Test
    fun textSegmentRendersMarkwonSpanned() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Text("**粗体** 与 [链接](https://example.com/a)")), onNoticeClick = {})
        assertEquals(1, body.childCount)
        val tv = body.getChildAt(0) as TextView
        // F2:字号必须显式钉在 text_m(设计稿 .msgf .md font-size:14px),不能靠主题默认值;
        // 否则折叠预算(按 text_m 算)与实际行高会系统性偏离。
        assertEquals(
            "文本段字号必须显式 = text_m,不能靠主题默认值",
            ctx.resources.getDimension(R.dimen.text_m),
            tv.textSize,
            0.01f,
        )
        assertTrue("文本段必须是非空 Spanned(Markwon 真的生效): " + tv.text, tv.text is android.text.Spanned && tv.text.isNotEmpty())
        val names = (tv.text as android.text.Spanned).getSpans(0, tv.text.length, Any::class.java).map { it.javaClass.simpleName }
        assertTrue("**粗体** 应产出 StrongEmphasisSpan,实际 " + names, names.contains("StrongEmphasisSpan"))
        assertTrue("链接应产出 LinkSpan,实际 " + names, names.contains("LinkSpan"))
    }

    /**
     * A2-3-fix2:三处布局里的 `android:textColor="@color/onSurface"` 随正文 TextView→容器一并删除后,
     * 容器必须自己按当前主题解析设计 token 设色;否则正文色会回落到框架默认色(浅色 ≈87% 黑 / 夜间纯白),
     * 与设计稿 onSurface(#1C1F26 / 夜间 #E6E9EF)不一致。夜间态由 values-night 覆盖 + AppCompat 切 uiMode
     * 重建 Activity ⇒ 视图重建,故"绑定时取色"即可覆盖明暗两态(无需在此用夜间 qualifier 单测)。
     */
    @Test
    fun textSegmentUsesOnSurfaceDesignToken() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Text("正文一段")), onNoticeClick = {})
        val tv = body.getChildAt(0) as TextView
        assertEquals(
            "文本段正文色必须是设计 token onSurface(容器须显式设色,不能靠框架默认)",
            ctx.getColor(R.color.onSurface),
            tv.currentTextColor,
        )
    }

    // ---- b. 图片段 ----------------------------------------------------------

    @Test
    fun imageSegmentRendersFrameWithPlaceholderLabel() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        assertEquals(1, body.childCount)
        val frame = body.getChildAt(0) as FrameLayout
        assertEquals("占位高必须 = md_img_h", px(R.dimen.md_img_h), frame.layoutParams.height)
        // F3(修复轮 A2-5-fix1):被删的 ImagePlaceholderDrawableTest#placeholderIsFullWidthAndDesignHeight
        // 曾同时钉住"占位满宽 + 设计高度";这里把"满宽"一并补回,否则实现改成 wrap_content/固定宽也能过。
        assertEquals(
            "占位必须满宽(MATCH_PARENT),与设计稿一致",
            ViewGroup.LayoutParams.MATCH_PARENT,
            frame.layoutParams.width,
        )
        assertEquals(2, frame.childCount)
        assertTrue("图片段的第 1 个子视图必须是 ImageView", frame.getChildAt(0) is ImageView)
        val label = frame.getChildAt(1) as TextView
        assertEquals(ctx.getString(R.string.md_image_label), label.text.toString())
        assertEquals("占位文字必须居中", Gravity.CENTER, (label.layoutParams as FrameLayout.LayoutParams).gravity)
    }

    /**
     * R4:设计稿 `.md .img` 是 `margin-top:6px`。块级容器有 layoutParams 通道,图片块的**上边距**必须
     * 逐字等于 md_img_gap;不能像 A3 的内联 drawable 那样把它做成上下对称的内边距(那是"内联 drawable
     * 没有 margin 通道"的绕行,不是设计)。这条用例是 md_img_gap 唯一消费者被删(A2-5)后的防退化牙。
     */
    @Test
    fun imageBlockUsesMdImgGapAsTopMarginOnly() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        assertTrue(
            "图片块的 LayoutParams 必须是 LinearLayout.LayoutParams(父容器是线性布局)",
            frame.layoutParams is LinearLayout.LayoutParams,
        )
        val lp = frame.layoutParams as LinearLayout.LayoutParams
        assertEquals(
            "图片块上边距必须 = md_img_gap(设计稿 .md .img 的 margin-top:6px)",
            px(R.dimen.md_img_gap),
            lp.topMargin,
        )
        assertEquals("只做上边距,不做上下对称", 0, lp.bottomMargin)
    }

    // ---- b2. 真图显示高度:按宽等比 + 上限 md_img_max_h(spec §15.2)----------------
    //
    // A2-5 删掉了 A3 的 MessageImageSizeResolver 与其测试(realImageIsFullWidthKeepingRatioCappedAtMax /
    // sizingCovers360dpTierAsWellAs1080);语义移到 onSuccess 后一度失去任何 JVM 看守(spec §15.4 的口径是
    // 相应改写,不是简单删除)。修复轮 A2-5-fix1 把它抽成 imageDisplayHeightPx 纯函数,以下三条把被删测试
    // 的语义补回:等比、上限、退化。

    /** (a) 低于上限时**严格**按宽等比;360dp 第二档同样按宽等比,不被写死为某一档像素。 */
    @Test
    fun imageDisplayHeightBelowMaxKeepsAspectRatio() {
        val max = px(R.dimen.md_img_max_h)
        // 1080 * 100 / 1000 = 108,远低于上限(240dp 的 px 等值),故取等比结果
        assertEquals(
            "等比高必须逐字 = frameWidth * intrinsicHeight / intrinsicWidth",
            108,
            imageDisplayHeightPx(1080, 1000, 100, max),
        )
        val w360 = dp(360)
        assertTrue("360dp 折算后必须不同于 1080px,否则第二档未覆盖", w360 != 1080)
        assertEquals("360dp 档同样按宽等比", w360 * 100 / 1000, imageDisplayHeightPx(w360, 1000, 100, max))
    }

    /** (b) 超过上限时**夹到** md_img_max_h(240dp 的 px 等值),不是取等比高。 */
    @Test
    fun imageDisplayHeightAboveMaxIsClampedToMdImgMaxH() {
        val max = px(R.dimen.md_img_max_h)
        // 200x400 竖图铺满 2000px 宽:等比高 = 4000,必然超过任何密度的 240dp
        val ratio = 2000 * 400 / 200
        assertTrue("哨兵:等比高 " + ratio + " 必须超过上限 " + max + ",否则本用例恒真", ratio > max)
        assertEquals("超上限必须夹到 md_img_max_h", max, imageDisplayHeightPx(2000, 200, 400, max))
    }

    /** (c) 退化输入(intrinsicWidth/Height <= 0,或无可用宽度)返回 0 = 保持占位高度。 */
    @Test
    fun imageDisplayHeightReturnsZeroForDegenerateInput() {
        val max = px(R.dimen.md_img_max_h)
        assertEquals("intrinsicWidth = 0 必须返回 0", 0, imageDisplayHeightPx(500, 0, 100, max))
        assertEquals("intrinsicHeight = 0 必须返回 0", 0, imageDisplayHeightPx(500, 100, 0, max))
        assertEquals("intrinsicWidth < 0 必须返回 0", 0, imageDisplayHeightPx(500, -1, 100, max))
        assertEquals("intrinsicHeight < 0 必须返回 0", 0, imageDisplayHeightPx(500, 100, -1, max))
        assertEquals("frameWidthPx <= 0(布局未完成)必须返回 0", 0, imageDisplayHeightPx(0, 100, 100, max))
    }

    // ---- h. A2-7:绑定后高度看守(纯函数测不到"赋值是否真的改了视图")------------------------

    /**
     * A2-6 的 D1:JVM 侧原先只有 imageDisplayHeight* 三条纯函数用例,只钉公式,钉不到
     * "onSuccess 是否真的挂上、算出的值是否真的落进 layoutParams"。本用例注入假 loader 捕获真实请求,
     * 手动触发 listener.onSuccess,断言图片块的高度**真的**等于按容器宽算出的等比高(而不是停在占位 90dp)。
     * 首轮把赋值注释掉时本用例必须变红(负向对照见 a2-7-report)。
     */
    @Test
    fun imageSuccessListenerAppliesAspectHeightToLayoutParams() {
        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val label = frame.getChildAt(1) as TextView
        assertEquals("绑定时必须先停在占位高", px(R.dimen.md_img_h), frame.layoutParams.height)

        val w = dp(360)
        layout(body, w)
        assertEquals("哨兵:frame 必须已布局出宽度(否则走的是屏幕宽回落路径)", w, frame.width)

        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val listener = req.listener ?: error("请求必须挂 listener(onSuccess 是高度赋值的唯一入口)")
        // 600x200 横图:等比高 = 360 * 200/600 = 120,低于上限(Robolectric 密度 1.0 下 px(md_img_max_h)=240)
        val drawable = BitmapDrawable(ctx.resources, Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888))
        listener.onSuccess(req, SuccessResult(drawable, req, DataSource.MEMORY_CACHE))

        val expected = frame.width * 200 / 600
        assertNotEquals("哨兵:等比高必须不同于占位高,否则本用例恒真", px(R.dimen.md_img_h).toLong(), expected.toLong())
        assertEquals("绑定后图片块 height 必须逐字 = 容器宽 x 200/600", expected, frame.layoutParams.height)
        assertEquals("真图成功后占位文字必须隐藏", View.GONE, label.visibility)
        // 不只是字段被写:再走一次测量/布局,视图**真的**变这么高(这才是"绑定后高度等于计算值")
        layout(body, w)
        assertEquals("绑定后图片块的实际布局高度也必须等于计算值", expected, frame.height)
    }

    /**
     * A2-6 的判据图(600x600 方图)在 A2-7 后必须**夹到 md_img_max_h**:
     * 等比高 = 容器宽(360) 超过上限 240 ⇒ 取上限。与上一条(未夹取的等比)合成"等比 + 上限"两条。
     */
    @Test
    fun imageSuccessListenerClampsTallImageToMdImgMaxH() {
        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val w = dp(360)
        layout(body, w)
        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val listener = req.listener ?: error("请求必须挂 listener")
        val drawable = BitmapDrawable(ctx.resources, Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888))
        listener.onSuccess(req, SuccessResult(drawable, req, DataSource.MEMORY_CACHE))

        val ratio = frame.width * 600 / 600
        val max = px(R.dimen.md_img_max_h)
        assertTrue("哨兵:等比高必须超过上限(否则测不到夹取): ratio=" + ratio + " max=" + max, ratio > max)
        assertEquals("超上限必须夹到 md_img_max_h", max, frame.layoutParams.height)
    }

    /**
     * A2-7 根因看守:RoundedCornersTransformation 会把 drawable 重绘成**请求尺寸**(ViewTarget 下即占位盒
     * 936x270)并 FILL 拉伸,600x600 的方图就变成 936:270,固有宽高比被抹平 ⇒ 等比高恒等于占位高。
     * 请求必须**不带任何 Transformation**;圆角改由 outline 裁剪(见下一条用例)。
     */
    @Test
    fun imageRequestCarriesNoBitmapTransformation() {
        val body = MessageBodyView(ctx)
        val req = body.buildImageRequest(relPath, ref(relPath))
        assertTrue(
            "A2-7:请求不得带任何 Transformation(它会把 drawable 拉成请求尺寸、毁掉固有宽高比);实际 " +
                req.transformations,
            req.transformations.isEmpty(),
        )
    }

    /**
     * 圆角 10dp 必须保留,但实现从"Coil 位图变换"改成"ImageView 的 outline 裁剪":
     * 裁剪只影响绘制,不动固有尺寸,所以不会再污染等比计算。半径逐字 = md_img_radius。
     */
    @Test
    fun imageViewRoundsCornersByOutline() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val image = frame.getChildAt(0) as ImageView
        assertTrue("真图圆角必须由 clipToOutline 生效", image.clipToOutline)
        layout(body, dp(360))
        assertTrue("哨兵:ImageView 必须已布局出尺寸(否则 outline 为空、半径恒 0)", image.width > 0 && image.height > 0)
        val outline = Outline()
        image.outlineProvider.getOutline(image, outline)
        assertEquals(
            "圆角半径必须逐字 = md_img_radius(10dp)",
            px(R.dimen.md_img_radius).toFloat(),
            outline.radius,
            0.01f,
        )
    }

    /**
     * A2-7 根因的第二半:请求解码盒必须是**布局预算**(**屏幕宽** x md_img_max_h),不能交给 ViewTarget 的
     * ViewSizeResolver —— 后者取占位盒高(真机 90dp),会把真图解码分辨率钉死在 90dp(放大到 240dp 发虚)。
     * bind 期 frame.width 恒为 0,bind 期宽度恒定回落 displayMetrics.widthPixels,与 onSuccess 的容器宽
     * 不必相等(容器还受气泡 max-width 88% 上限);该差异只影响解码余量,不影响高度语义。
     */
    @Test
    fun imageRequestSizeIsLayoutBudgetNotPlaceholderBox() {
        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val size = runBlocking { req.sizeResolver.size() }
        val h = (size.height as Dimension.Pixels).px
        assertEquals("解码盒高度必须是 md_img_max_h(等比上限),不是占位高", px(R.dimen.md_img_max_h), h)
        assertNotEquals("占位高不得被当成解码盒高", px(R.dimen.md_img_h).toLong(), h.toLong())
        assertEquals(
            "解码盒宽度用屏幕宽作上界(bind 期 frame.width 恒为 0 ⇒ 恒定回落屏幕宽;与 onSuccess 的容器宽不必相等)",
            ctx.resources.displayMetrics.widthPixels,
            (size.width as Dimension.Pixels).px,
        )
    }

    // ---- h2. A2-7-fix1:超上限(留白)真图的圆角几何看守 --------------------------------------

    /**
     * A2-7-fix1(Important):超上限 / 留白真图的圆角**几何**看守。
     *
     * A2-7 把圆角从 Coil 的位图变换挪到 ImageView 的 outline 裁剪后仍丢角:outline 裁的是**视图矩形**,
     * 而当时 ImageView 是 MATCH_PARENT x MATCH_PARENT(**填满 frame**)。A2-6 的两张判据图
     * (600x600 解出 720x720、200x1200 解出 120x720)在 936x720 的 frame 里按 FIT_CENTER 居中后比 frame
     * 窄,图片自身的角落在 frame 圆角**之内** ⇒ 圆角不生效(而旧实现 RoundedCornersTransformation 圆的是
     * 位图本身,那一版是圆角)。既有的 imageViewRoundsCornersByOutline 只断言 clipToOutline 与 radius,
     * 结构上看不见这个缺口 —— 本用例补上几何这一半。
     *
     * 做法:驱动**真实 onSuccess + layout**,断言 ImageView 的 width/height 等于 FIT_CENTER 的**实际绘制
     * 尺寸**,即 outline 矩形 (0,0,width,height) 与图片显示矩形重合 ⇒ "图片四角落在视图四角上"成为可测
     * 事实。负向对照:把 onSuccess 的几何处置改回"ImageView 填满 frame",本条的前两组断言立即变红
     * (RED 原文见 a2-7-report 的「修复轮 A2-7-fix1」)。
     */
    @Test
    fun letterboxedImageDisplayRectEqualsScaledRectNotFrameWidth() {
        val w = dp(360)

        // (1) 600x600 方图:等比高 360 > 上限 240 ⇒ frame 360x240;FIT_CENTER 缩放 = min(360/600, 240/600)
        //     = 0.4 ⇒ 绘制矩形 240x240(左右各留白 60)。旧形态(填满 frame)会给 360x240:图片四角落在
        //     frame 圆角之外、自身直角,正是 A2-6 命中的缺口。
        val (squareFrame, squareImage) = bindImageAndSucceed(600, 600)
        assertEquals("哨兵:方图必须已夹到 md_img_max_h(否则测不到留白)", px(R.dimen.md_img_max_h), squareFrame.height)
        assertTrue(
            "哨兵:方图必须左右留白(否则旧形态也能过): image=" + squareImage.width + " frame=" + squareFrame.width,
            squareImage.width < squareFrame.width,
        )
        assertEquals("600x600 的显示宽必须 = FIT_CENTER 绘制宽 240", 240, squareImage.width)
        assertEquals("600x600 的显示高必须 = FIT_CENTER 绘制高 240(= frame 高)", 240, squareImage.height)
        assertEquals(
            "显示矩形必须在 frame 内居中(左右留白相等)⇒ 视图矩形 == 图片矩形、四角落在一起",
            (squareFrame.width - squareImage.width) / 2,
            squareImage.left,
        )
        // 圆角确实作用在这个矩形上:裁剪开关打开 + 半径 = md_img_radius。
        assertTrue("图片视图必须 clipToOutline(圆角作用于该显示矩形)", squareImage.clipToOutline)
        val outline = Outline()
        squareImage.outlineProvider.getOutline(squareImage, outline)
        assertEquals(
            "圆角半径必须逐字 = md_img_radius",
            px(R.dimen.md_img_radius).toFloat(),
            outline.radius,
            0.01f,
        )

        // (2) 200x1200 竖图:等比高 2160 > 上限 ⇒ frame 360x240;缩放 = min(360/200, 240/1200) = 0.2
        //     ⇒ 绘制矩形 40x240。旧形态会给 360x240。
        val (tallFrame, tallImage) = bindImageAndSucceed(200, 1200)
        assertEquals("哨兵:竖图必须已夹到 md_img_max_h", px(R.dimen.md_img_max_h), tallFrame.height)
        assertEquals("200x1200 的显示宽必须 = FIT_CENTER 绘制宽 40", 40, tallImage.width)
        assertEquals("200x1200 的显示高必须 = FIT_CENTER 绘制高 240", 240, tallImage.height)
        assertEquals(
            "显示矩形必须保持位图宽高比",
            tallImage.width.toLong() * 1200,
            tallImage.height.toLong() * 200,
        )

        // (3) 600x200 横图:等比高 120 <= 上限 ⇒ frame 360x120;缩放 = min(360/600, 120/200) = 0.6
        //     ⇒ 绘制矩形 360x120(满宽、无留白)。旧形态与新形态在这里同值,故作对照。
        val (wideFrame, wideImage) = bindImageAndSucceed(600, 200)
        assertEquals("600x200 的 frame 高必须 = 360*200/600", w * 200 / 600, wideFrame.height)
        assertEquals("600x200 必须满宽显示", wideFrame.width, wideImage.width)
        assertEquals("600x200 显示高必须 = frame 高", wideFrame.height, wideImage.height)
    }

    // ---- h3. A2-7-fix2:布局前回调(内存缓存命中)不得让宽幅图被 clipChildren 裁切 --------------

    /**
     * A2-7-fix2(re-review Minor,因触及验收项「图片不被裁切」升级为必修):
     *
     * Coil 在**内存缓存命中**时可以在 enqueue 内**同步**回调 listener.onSuccess —— 这正是 bind 期的路径,
     * 此刻 frame 尚未布局(frame.width == 0)。旧实现把它回落成**屏幕宽**来算 h 与 displayW:屏幕宽
     * (真机 1080)> 容器宽(真机 936)时 h 偏大、displayW = iw * h / ih 会**超过 frame 宽**
     * (宽高比 > 936/240 ≈ 3.9 的宽幅图),ImageView 居中后左右溢出、被 FrameLayout 默认的 clipChildren
     * 裁掉。旧形态(MATCH_PARENT)在同路径下是缩放而不是裁切,故这是 A2-7 引入的新坏路径。
     *
     * 本用例严格模拟该形态:先 bind(拿到请求),**在 measure/layout 之前**触发 onSuccess(1000x200 宽幅图,
     * 宽高比 5 > 3.9),之后才 measure + layout。期望:显示宽逐字 = **frame 宽**(360,按容器宽算)、不得
     * 超过 frame 宽(不被裁),frame 高逐字 = 360*200/1000 = 72。
     *
     * 显示限定符把屏幕宽设成 1080px(> 360 容器宽),复现真机「屏幕宽 > 容器宽」这一裁切前提;用例自带
     * 哨兵断言该前提成立,否则本用例对裁切路径没有牙。
     *
     * 负向对照:把 onSuccess 改回「布局前回落屏幕宽并立刻应用」(去掉布局回调),本用例的裁切断言立即变红
     * (RED 原文见 a2-7-report 的「修复轮 A2-7-fix2」)。
     */
    @Test
    @Config(sdk = [33], qualifiers = "w1080dp-h2280dp-mdpi")
    fun successCallbackBeforeLayoutSizesWideImageInnerToFrameNotScreen() {
        val screenW = ctx.resources.displayMetrics.widthPixels
        val w = dp(360)
        assertTrue(
            "哨兵:屏幕宽 " + screenW + " 必须 > 容器宽 " + w + "(否则复现不了裁切前提,本用例无牙)",
            screenW > w,
        )

        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val image = frame.getChildAt(0) as ImageView
        // 关键:触发前 frame 必须尚未布局 —— 这才是"内存缓存命中、Coil 在 enqueue 内同步回调"的形态。
        assertEquals("哨兵:onSuccess 必须在布局前触发(frame.width 必须还是 0)", 0, frame.width)

        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val listener = req.listener ?: error("请求必须挂 listener(onSuccess 是几何处置的唯一入口)")
        val drawable = BitmapDrawable(ctx.resources, Bitmap.createBitmap(1000, 200, Bitmap.Config.ARGB_8888))
        listener.onSuccess(req, SuccessResult(drawable, req, DataSource.MEMORY_CACHE))

        // 现在才 measure + layout:布局回调在**这一趟**里拿到 frame 宽并应用尺寸。
        layout(body, w)
        // 再走一趟「requestLayout 之后框架调度的 traversal」,让新高度落进真实布局(真机上由框架完成,
        // 见 relayout 的 KDoc —— 改动前 frame 高停在旧值,正是少了这一趟)。
        relayout(body, w)
        // (1) 不被裁:显示宽 <= frame 宽。旧口径(布局前回落屏幕宽)在这里给出 1080 > 360,直接红。
        assertTrue(
            "宽幅图的显示宽 " + image.width + " 不得超过 frame 宽 " + frame.width +
                "(超过会被 FrameLayout 默认的 clipChildren 左右裁切)",
            image.width <= frame.width,
        )
        // (2) 显示宽逐字 = 按 **frame 宽**(容器宽)算出的等比宽。
        assertEquals("显示宽必须逐字 = frame 宽(按容器宽等比),而不是屏幕宽", w, image.width)
        // (3) frame 高逐字 = 按 frame 宽算出的等比高(1000x200 ⇒ w * 200 / 1000)。
        assertEquals("frame 高必须逐字 = 容器宽 x 200/1000", w * 200 / 1000, frame.height)
        assertEquals("显示高必须 = frame 高", frame.height, image.height)
    }

    // ---- c. Notice 段 -------------------------------------------------------

    @Test
    fun audioNoticeShowsAudioLabelAndClickPassesTheSameSegmentBack() {
        val body = MessageBodyView(ctx)
        val seg = MessageSegment.Notice(ResourceKind.AUDIO, relPath, ref(relPath))
        var clicked: MessageSegment.Notice? = null
        body.bind(listOf(seg), onNoticeClick = { clicked = it })
        val row = body.getChildAt(0) as TextView
        assertEquals(ctx.getString(R.string.md_audio_label), row.text.toString())
        row.performClick()
        assertEquals("点击必须把同一段原样传回", seg, clicked)
    }

    @Test
    fun otherNoticeShowsFileLabel() {
        val body = MessageBodyView(ctx)
        val seg = MessageSegment.Notice(ResourceKind.OTHER, relPath, ref(relPath))
        body.bind(listOf(seg), onNoticeClick = {})
        val row = body.getChildAt(0) as TextView
        assertEquals(ctx.getString(R.string.md_file_label), row.text.toString())
        assertTrue("文件占位文案应非空", row.text.toString().isNotEmpty())
    }

    // ---- d. 折叠裁剪 --------------------------------------------------------

    /**
     * R2(2026-09-25):折叠必须落在**行盒边界**上。
     *
     * 旧实现把容器高度夹到 `lines × 估算行高`,子 View 仍按全高排版 ⇒ 裁剪线落在**行盒中间**
     * (真机实测:硬换行 10 行的消息,第 5 行下半截整条消失)。现在**唯一一个文本段**交给它自己的
     * `maxLines`,由 `StaticLayout` 只排到第 N 行 ⇒ 天然对齐行盒边界。
     *
     * 只断言 `TextView.maxLines`(**配置值**)与 `measuredHeight`(**测量结果**):Robolectric 的 shadow
     * layout **不实现截断**,`maxLines=5` 后 `layout.lineCount` 仍是 20,断言它会必红(实测探针)。
     */
    @Test
    fun collapseToLinesTruncatesAtLineBoxForSingleTextSegment() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(longText(20)), onNoticeClick = {})
        val full = measure(body)
        assertTrue("20 行必须能测出高度(否则折叠用例恒真): full=" + full, full > 0)

        body.setCollapseToLines(5)
        val tv = body.getChildAt(0) as TextView
        assertEquals("唯一文本段必须靠 maxLines 在**行盒边界**截断", 5, tv.maxLines)
        val collapsed = measure(body)
        assertTrue("折叠后高度必须 > 0,实际 " + collapsed, collapsed > 0)
        assertTrue("折叠后必须明显矮于全文: full=" + full + " collapsed=" + collapsed, collapsed < full)

        body.setCollapseToLines(0)
        assertEquals("不折叠必须显式解除 maxLines", Int.MAX_VALUE, tv.maxLines)
        assertTrue("不折叠必须回到全文高: full=" + full + " uncollapsed=" + measure(body), measure(body) >= full)
    }

    /**
     * 多段(文本 + 图片/音频/文件)时**不得**对单个文本段用 `maxLines`:每段各 5 行总量失控,
     * 且"5 行"在多段下本无定义(图片按自身高度计入)。多段退回另一路(容器夹高度),故文本段的
     * `maxLines` 必须**保持原值** —— 判据是快照对比,不依赖 `getMaxLines()` 的默认值。
     */
    @Test
    fun collapseDoesNotUseMaxLinesWhenMultipleSegments() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(longText(20), MessageSegment.Text("第二段")), onNoticeClick = {})
        val before = (body.getChildAt(0) as TextView).maxLines
        body.setCollapseToLines(5)
        assertEquals(
            "多段时不得对单个文本段用 maxLines(否则每段各 5 行,总量失控);且必须保持原值",
            before,
            (body.getChildAt(0) as TextView).maxLines,
        )
    }

    /**
     * 音频/文件占位行由 `noticeRow()` 产出,**也返回 `TextView`** ⇒ 不能用 `is TextView` 判"文本段"
     * (否则单条音频消息会被误设 `maxLines`)。判据同多段用例:快照对比"未被改动"。
     */
    @Test
    fun collapseDoesNotTreatNoticeRowAsTextSegment() {
        val body = MessageBodyView(ctx)
        // 单条音频占位:childCount == 1 且子 View 是 TextView,但它**不是**正文文本段。
        val seg = MessageSegment.Notice(ResourceKind.AUDIO, relPath, ref(relPath))
        body.bind(listOf(seg), onNoticeClick = {})
        val child = body.getChildAt(0) as TextView

        val before = child.maxLines
        body.setCollapseToLines(5)
        assertEquals("占位行不是正文文本段,不得被设 maxLines", before, child.maxLines)
    }

    /**
     * R6 的**纯函数**口径守卫:行高 = **1.5 × 字号**(设计稿 `.md{line-height:1.5}` 的 CSS 语义),
     * 不是 `1.5 × 字体自然行高`。
     *
     * 抽成纯函数钉死,是因为设备上的 pitch 由 `MessageBodyView` 测量后的
     * `add = 目标 − 实际排版自然行高 L`(见其 `applyLineHeightCorrection()`)保证向这个值收口;
     * 这里守两件事:①比值;②**四舍五入**(`toInt()` 截断会把 38.5 变成 57)。
     * 入参是 **px** 而不是 sp:真机字号 = `text_m`(14sp)× density × 系统 `font_scale`
     * (COL-AL10 实测 font_scale=1.15 ⇒ 48.3px),故设备上的期望行距 = `lineHeightPxFor(48.3f)` ≈ 72px;
     * 这里 42px → 63px 只是 density 3 × 14sp 且 font_scale=1.0 的那组算术。
     */
    @Test
    fun lineHeightFollowsCssOneAndHalfTimesFontSize() {
        assertEquals("设计稿 .md line-height:1.5 是相对**字号**", 1.5f, MessageBodyView.LINE_HEIGHT_RATIO, 0f)
        assertEquals("42px 字号 → 63px 行高(COL-AL10: density3 × 14sp)", 63, MessageBodyView.lineHeightPxFor(42f))
        assertEquals("10px 字号 → 15px 行高", 15, MessageBodyView.lineHeightPxFor(10f))
        assertEquals("38.5px 必须四舍五入成 58(不是截断成 57)", 58, MessageBodyView.lineHeightPxFor(38.5f))
    }

    /**
     * R6(2026-09-25):行高必须用 `mult=1` 表达。
     *
     * `setLineSpacing(extra, mult)` 的 `mult` 乘的是**字体自然行高**(不是字号),中文走 CJK 回退字体时
     * 自然行高本身≈1.3em ⇒ `mult=1.5` 实际得到≈1.97em(真机实测 COL-AL10:单行 95px vs 设计值 72.45px,
     * 偏大 31%)。故 `textBlock()` 只钉 `mult=1 + add=0`,再由测量后的 `applyLineHeightCorrection()`
     * 按**实际排版**的 L 回填 `add = 目标 − L` —— `L` 与 paint 的 `descent − ascent` 不同源
     * (真机 CJK 混排:L=63 而 N=57,用 N 会系统性多垫 6px ⇒ 78px)。
     *
     * JVM 下 `add` 的数值不可信(Robolectric 的 ShadowPaint 把字体度量写死,与字号无关),故**不**断言
     * `add` 的数值:设备上的 pitch 由 `L + add = lineHeightPx()` 恒等式钉死,与 `add` 的正负无关。
     */
    @Test
    fun textBlockPinsLineHeightWithMultiplierOne() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Text("一行")), onNoticeClick = {})
        val tv = body.getChildAt(0) as TextView
        assertEquals(
            "必须用 mult=1 表达 CSS 行高;mult=1.5 会乘字体自然行高(CJK≈1.3em)⇒ 行距偏大 31%",
            1f,
            tv.lineSpacingMultiplier,
            0f,
        )
    }

    /**
     * R6 校正链的**接线**守卫(final review Fix 1,Important):测过之后,≥2 行的文本段必须真的被
     * `applyLineHeightCorrection()` 改过 `lineSpacingExtra`。
     *
     * 为什么「非零的 `lineSpacingExtra`」恰好是正确的信号:Robolectric 的 ShadowPaint 把字体度量写死、
     * 与字号无关 —— 实测 `descent − ascent = 7 − (−28) = **35**`,而目标 `T = lineHeightPxFor(14px) = **21**`
     * ⇒ 校正若真的跑了,`add = T − L = 21 − 35 = **−14**`;而 `textBlock()` 只钉 `setLineSpacing(0f, 1f)`,
     * 所以**删掉 `onMeasure` 里的调用点(或删掉函数本身)会把它留在 0**。0 与 −14 的差别就是
     * 「校正跑了」与「校正没跑」的差别 ⇒ 本断言不是恒真(已做一次性变异验证:注释掉调用点 ⇒ 本用例变红)。
     *
     * 它守的是**接线** + **收敛结果**:设备上的正解由 `L + add = lineHeightPx()` 恒等式钉死
     * (见 `applyLineHeightCorrection` 的 KDoc);JVM 侧的 `add` 具体数值依赖 shadow 度量,故**不**断言 −14,
     * 但断言校正后的**基线差**(绘制真实行距)收敛到 `lineHeightPxFor(tv.textSize)` —— R6-fix3 的两条错误
     * 实现(paint 反推 / 末行行盒)都会让这条变红。
     */
    @Test
    fun lineHeightCorrectionIsWiredIntoMeasureForTwoLineBody() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(longText(2)), onNoticeClick = {})
        measure(body)
        val tv = body.getChildAt(0) as TextView
        assertEquals(
            "哨兵:必须走 ≥2 行、未被 maxLines 截断的文本段,否则 layout 量不出行距、校正直接 continue",
            2,
            tv.layout.lineCount,
        )
        assertNotEquals(
            "R6 校正链必须在 onMeasure 里被调到:≥2 行文本段的 lineSpacingExtra 不得停在 textBlock() 的初值 0" +
                "(Robolectric stub 下自然行高 35、目标 21 ⇒ 校正后应为 −14;0 表示 applyLineHeightCorrection() 从未执行)。" +
                "实际 " + tv.lineSpacingExtra,
            0.0,
            tv.lineSpacingExtra.toDouble(),
            0.01,
        )
        // R6-fix3(2026-09-25):除了"接线",再守**收敛结果** —— 校正后两行**基线差**(= 绘制真实行距)必须落在
        // 目标行高上。两条错误实现都会在这里变红:①旧的 `lines == 2` 分支(paint 的 ascent−top 当首行垫高)
        // 真机多垫 5px(77 vs 72);②改用**末行行盒** `getLineBottom(1)−getLineTop(1)` 会因 AOSP
        // `StaticLayout.out()` 给末行**不加** lineSpacingExtra 而让 `natural = pitch − add` 逐轮发散。
        // 基线差与 includeFontPadding 无关,故这是设备行距的可 JVM 判定代理,不是恒真断言。
        val layout = requireNotNull(tv.layout)
        assertEquals(
            "校正后两行基线差必须收敛到 1.5×字号" +
                "(发散/多垫的实现会偏离;实际 " + (layout.getLineBaseline(1) - layout.getLineBaseline(0)) + ")",
            MessageBodyView.lineHeightPxFor(tv.textSize).toDouble(),
            (layout.getLineBaseline(1) - layout.getLineBaseline(0)).toDouble(),
            1.0,
        )
    }

    // ---- d2. 宽度上限(setMaxWidth)------------------------------------------

    /**
     * [MessageBodyView.setMaxWidth] 必须与 TextView.setMaxWidth **在 AT_MOST/WRAP_CONTENT 下同语义**:
     * 是**上限**不是固定宽(EXACTLY 分支的实现差异见其 onMeasure KDoc,生产不可达)。
     * - 长单段文本:测得宽度被夹到 <= 上限(且严格小于未夹时的固有宽度,证明夹取真的生效);
     * - 短文本:测得宽度必须 **< 上限** —— 固定 layoutParams.width 的实现会在这里红,因为
     *   item_bubble.xml 的 bubbleBody 是 wrap_content,短消息气泡必须贴合内容(设计稿 .msg{max-width:88%});
     * - px <= 0:回到不限制。
     * 上限取 200px(确定值,与任何 dimen 无关);宽度用 AT_MOST 大尺度模拟 wrap_content 的实测入口。
     * 高度折叠的既有用例(collapseToLinesTruncatesAtLineBoxForSingleTextSegment)同时覆盖"两个夹取
     * 不互相覆盖"(单文本段折叠走 maxLines、不改高度夹取路径)。
     */
    @Test
    fun setMaxWidthClampsLongTextButLeavesShortTextNarrow() {
        val limit = 200
        val atMost = MeasureSpec.makeMeasureSpec(dp(10000), MeasureSpec.AT_MOST)

        val longBody = MessageBodyView(ctx)
        longBody.bind(listOf(MessageSegment.Text("很长的单段文本没有换行".repeat(30))), onNoticeClick = {})
        val intrinsic = measureWidth(longBody, atMost)
        assertTrue("长文本固有宽度必须 > 上限(否则用例恒真): intrinsic=" + intrinsic, intrinsic > limit)

        longBody.setMaxWidth(limit)
        val clamped = measureWidth(longBody, atMost)
        assertTrue("长文本测得宽度必须 <= 上限(" + limit + "),实际 " + clamped, clamped <= limit)
        assertTrue("宽度上限必须真的生效: clamped=" + clamped + " < intrinsic=" + intrinsic, clamped < intrinsic)

        val shortBody = MessageBodyView(ctx)
        shortBody.bind(listOf(MessageSegment.Text("短")), onNoticeClick = {})
        shortBody.setMaxWidth(limit)
        val shortWidth = measureWidth(shortBody, atMost)
        assertTrue(
            "短文本测得宽度必须 < 上限(" + limit + "),证明它是上限不是固定宽;实际 " + shortWidth,
            shortWidth < limit,
        )

        longBody.setMaxWidth(0)
        assertTrue(
            "setMaxWidth(0) 必须不限制: 期望回到固有宽度 " + intrinsic + ",实际 " + measureWidth(longBody, atMost),
            measureWidth(longBody, atMost) == intrinsic,
        )
    }

    // ---- e. 点击转发 --------------------------------------------------------

    @Test
    fun textSegmentClickForwardsToContainerOnClickListener() {
        val body = MessageBodyView(ctx)
        var flag = false
        body.setOnClickListener { flag = true }
        body.bind(listOf(MessageSegment.Text("正文一段")), onNoticeClick = {})
        val tv = body.getChildAt(0) as TextView
        tv.performClick()
        assertTrue("文本段点击必须转发到容器的 OnClickListener(F20 卡片进详情)", flag)
    }

    // ---- f. bg_md_image 的角度/圆角/色 ---------------------------------------

    @Test
    fun imageBackgroundIsGradientWith315AngleAndRadius() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val frame = body.getChildAt(0) as FrameLayout
        val bg = frame.background
        assertNotNull("图片段必须有 bg_md_image 背景", bg)
        assertTrue("背景必须是 GradientDrawable,实际 " + bg!!.javaClass.name, bg is GradientDrawable)
        bg as GradientDrawable
        assertEquals(
            "design .img 是 CSS 135deg(左上 到 右下);Android 等价物是 angle=315 => TL_BR",
            GradientDrawable.Orientation.TL_BR,
            bg.orientation,
        )
        assertEquals(px(R.dimen.md_img_radius).toFloat(), bg.cornerRadius, 0.01f)
        val colors = bg.colors
        assertNotNull("shape 必须是 linear gradient", colors)
        assertEquals(ctx.getColor(R.color.md_img_from), colors!![0])
        assertEquals(ctx.getColor(R.color.md_img_to), colors[1])
    }

    // ---- g. Coil 请求(data + 缓存键) -----------------------------------------

    @Test
    fun buildImageRequestUsesResolvedUrlAndResourceIdCacheKeys() {
        NoticeConfigAccess.installForTest {
            NoticeConfig(brokerUrl = "tcp://192.0.2.7:9091", httpUrl = "http://192.0.2.7:9090", token = "t", subscribeTopic = "notice/#")
        }
        val body = MessageBodyView(ctx)
        val r = ref(relPath)
        val req = body.buildImageRequest(relPath, r)
        // data 必须已补全:配置的 httpUrl 基址(此例 http://192.0.2.7:9090),**不是** MQTT 的 9091
        assertEquals("http://192.0.2.7:9090" + relPath, req.data.toString())
        assertTrue("补全不得使用 MQTT 端口", !req.data.toString().contains(":9091"))
        assertEquals("缓存键必须逐字等于资源 id", idA, req.diskCacheKey)
        assertEquals("内存缓存键必须逐字等于资源 id", idA, req.memoryCacheKey?.key)
    }

    @Test
    fun buildImageRequestFallsBackToUrlWhenRefIsNull() {
        NoticeConfigAccess.installForTest {
            NoticeConfig(brokerUrl = "tcp://192.0.2.7:9091", httpUrl = "http://192.0.2.7:9090", token = "t", subscribeTopic = "notice/#")
        }
        val body = MessageBodyView(ctx)
        val req = body.buildImageRequest(relPath, null)
        assertEquals("无 ref 时缓存键回落为补全后的 URL", "http://192.0.2.7:9090" + relPath, req.diskCacheKey)
        // spec §6.3:两个缓存键必须逐字相等(与上一条正例同源)。
        assertEquals(
            "无 ref 时内存缓存键同样回落为补全后的 URL(与 diskCacheKey 逐字相等)",
            "http://192.0.2.7:9090" + relPath,
            req.memoryCacheKey?.key,
        )
    }

    // ---- g2. 缓存键语义(自 A2-5 删除的 CacheKeyTest 迁移,强度不弱化)---------------

    /**
     * spec §6.3:缓存键必须**逐字等于资源 id**(URL 每次重签都会变)。
     * 迁自 CacheKeyTest#diskCacheKeyIsResourceId,并保留原 CacheKeyTest#complementingUrlDoesNotChangeCacheKey
     * 的"补全与否都不影响键"断言(相对路径与绝对 URL 必须同键):键只来自 ref.id,不来自 data,
     * 否则补全派生出的 base 会渗进键里。
     */
    @Test
    fun diskCacheKeyIsResourceId() {
        NoticeConfigAccess.installForTest {
            NoticeConfig("tcp://192.0.2.7:9091", "http://192.0.2.7:9090", "t", "notice/#")
        }
        val body = MessageBodyView(ctx)
        val r = ref(relPath)
        val req = body.buildImageRequest(relPath, r)
        assertEquals("磁盘缓存键必须逐字等于资源 id", idA, req.diskCacheKey)
        // spec §10.1 用例 9:内存缓存键也必须逐字等于资源 id(不只是"非空")
        assertEquals("内存缓存键必须逐字等于资源 id", idA, req.memoryCacheKey?.key)

        val absolute = "http://192.0.2.7:9090" + relPath
        val absReq = body.buildImageRequest(absolute, r)
        assertEquals("绝对 URL 的缓存键同样是资源 id", idA, absReq.diskCacheKey)
        assertEquals("补全与否不得改变缓存键", req.memoryCacheKey?.key, absReq.memoryCacheKey?.key)
    }

    /**
     * 同一资源 id、重新签名(sig 与文件名都变)⇒ 缓存键必须相同;不同 id ⇒ 键必须不同。
     * 迁自 CacheKeyTest#resigningKeepsTheSameCacheKey(逐字保留原断言强度)。
     */
    @Test
    fun resigningKeepsTheSameCacheKey() {
        val body = MessageBodyView(ctx)
        val p1 = relPath
        val p2 = "/api/res/" + idA + "/ZZZZZ9/QQQQQQQQQQQQQQQQQQQQQQ.jpg"
        // memoryCacheKey 是 Coil 的非空 value class:取 .key 字符串比,避免断言重载歧义
        val k1: String? = body.buildImageRequest(p1, ref(p1)).memoryCacheKey?.key
        val k2: String? = body.buildImageRequest(p2, ref(p2)).memoryCacheKey?.key
        assertEquals("同一 id 重签后缓存键必须相同", k1, k2)
        val idB = "Zm9vYmFyYmF6cXV1eDEyMzQ1Ng".take(22)
        val other = "/api/res/" + idB + "/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        assertNotEquals("不同 id 的缓存键必须不同", k1, body.buildImageRequest(other, ref(other)).memoryCacheKey?.key)
    }

    /**
     * 解析不出资源 id 时(非资源 URL、ref == null)缓存键回落为 destination 本身,不抛异常。
     * 迁自 CacheKeyTest#nonResourceDestinationFallsBackToItself。
     */
    @Test
    fun nonResourceDestinationFallsBackToItself() {
        NoticeConfigAccess.installForTest {
            NoticeConfig("tcp://192.0.2.7:9091", "http://192.0.2.7:9090", "t", "notice/#")
        }
        val body = MessageBodyView(ctx)
        val url = "https://example.com/not-a-resource.png"
        val req = body.buildImageRequest(url, null)
        assertEquals("非资源 URL 的磁盘缓存键回落为自身", url, req.diskCacheKey)
        assertEquals("非资源 URL 的内存缓存键同样回落为自身", url, req.memoryCacheKey?.key)
    }

    // ---- h. 取图失败日志(URL + HTTP 状态码)-----------------------------------

    /**
     * 评审 Minor:真机 logcat 只见 `取图失败: HttpException`,分不清 403(过期)/404(回收)/连接失败。
     * onError 的日志必须带**资源 URL** 与 **HTTP 状态码**;这里用真实 [ErrorResult] + 真实
     * listener.onError 驱动,再断言 NoticeLog 落盘文本两条信息都在。
     */
    @Test
    fun imageErrorLogsResourceUrlAndHttpStatus() {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, debug = true)
        NoticeLog.clear()

        val loader = CapturingImageLoader()
        MessageBodyView.imageLoaderFactory = { loader }
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Image(relPath, ref(relPath))), onNoticeClick = {})
        val req = loader.captured ?: error("bind 必须把请求交给 ImageLoader")
        val listener = req.listener ?: error("请求必须挂 listener(onError 是降级日志的唯一入口)")

        val notFound = HttpException(
            okhttp3.Response.Builder()
                .request(okhttp3.Request.Builder().url("http://192.0.2.7:9090" + relPath).build())
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .build(),
        )
        listener.onError(req, ErrorResult(null, req, notFound))

        val text = NoticeLog.readAll()
        assertTrue("失败日志必须含资源 URL: " + text, text.contains(relPath))
        assertTrue("失败日志必须含 HTTP 状态码(区分 403/404): " + text, text.contains("404"))
    }

    // ---- 结构性兜底:bind 必须清空旧子视图 -------------------------------------

    @Test
    fun bindRemovesPreviousChildren() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Text("第一次")), onNoticeClick = {})
        body.bind(listOf(MessageSegment.Text("第二次"), MessageSegment.Text("第三段")), onNoticeClick = {})
        assertEquals("bind 必须先 removeAllViews", 2, body.childCount)
        assertEquals(LinearLayout.VERTICAL, body.orientation)
    }
}

/**
 * A2-7 假 [ImageLoader]:只**捕获** bind 交给它的最终请求(不真的取图、不碰网络)。
 *
 * 用"捕获"而不是"构造请求"是因为:生产路径会把 [MessageBodyView.buildImageRequest] 的结果再走
 * newBuilder() 补 target/size/listener —— 只有 enqueue 收到的那一份才是真正带 listener 的请求。
 * 测试拿它触发 listener.onSuccess,从而覆盖"算出的高度真的落进 layoutParams"这一段(纯函数测不到)。
 */
private class CapturingImageLoader : ImageLoader {
    var captured: ImageRequest? = null

    override val defaults = DefaultRequestOptions()
    override val components = ComponentRegistry()
    override val memoryCache: MemoryCache? = null
    override val diskCache: DiskCache? = null

    override fun enqueue(request: ImageRequest): Disposable {
        captured = request
        return NoopDisposable
    }

    override suspend fun execute(request: ImageRequest): ImageResult =
        error("A2-7 假 loader 不支持 execute(用例只走 listener.onSuccess)")

    override fun shutdown() = Unit

    override fun newBuilder(): ImageLoader.Builder =
        error("A2-7 假 loader 不支持 newBuilder")
}

/** [Disposable] 的最小实现:假 loader 从不真的排请求,所以什么都不用取消。 */
private object NoopDisposable : Disposable {
    override val job = CompletableDeferred<ImageResult>()
    override val isDisposed = false
    override fun dispose() = Unit
}
