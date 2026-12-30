package com.notice.android.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 启动图标几何守卫（2026-09-24 新增，由两阶段审核的 H1 发现触发）。
 *
 * 口径来自 AOSP \`AdaptiveIconDrawable\` 一手源码：
 *  - \`DEFAULT_VIEW_PORT_SCALE = 1/(1+2*EXTRA_INSET_PERCENTAGE) = 2/3\`，\`updateLayerBoundsInternal\`
 *    把子层放到 1.5x drawable bounds ⇒ **可见区恒为中央 72x72，即 [18,90]²**；
 *  - \`updateMaskBoundsInternal\` 用 \`b.width()/MASK_SIZE(=100)\` 缩放蒙版 ⇒ **圆形蒙版半径 = 36**；
 *  - \`SAFEZONE_SCALE = 66f/72f\` ⇒ **安全圆半径 = 33**。
 *
 * 本用例解析前景/monochrome 矢量的 pathData，对圆弧与椭圆按解析几何采样（并把描边半径算进去），断言：
 *  1) 所有绘制点落在 [18,90]² 内；
 *  2) 所有绘制点到画布中心 (54,54) 的距离 ≤ 33。
 *
 * 失败即意味着图标会在真机蒙版下被裁 —— 首版就是因此把最外圈声波弧整条画到了可见区之外。
 */
class IconSafeZoneTest {

    private val cx = 54.0
    private val cy = 54.0
    private val safeRadius = 33.0

    @Test
    fun foregroundFitsSafeZone() = assertFits("ic_launcher_foreground.xml")

    @Test
    fun monochromeFitsSafeZone() = assertFits("ic_launcher_monochrome.xml")

    private fun assertFits(name: String) {
        val xml = locate("src/main/res/drawable/" + name).readText()
        val sampled = sampleAll(xml)
        val points = sampled.first
        val strokeHalf = sampled.second
        assertTrue(name + " 未解析出绘制点", points.isNotEmpty())

        val minX = points.minOf { it.first } - strokeHalf
        val maxX = points.maxOf { it.first } + strokeHalf
        val minY = points.minOf { it.second } - strokeHalf
        val maxY = points.maxOf { it.second } + strokeHalf
        assertTrue(
            name + " 越出可见区 [18,90]²：x=[%.2f,%.2f] y=[%.2f,%.2f]".format(minX, maxX, minY, maxY),
            minX >= 18.0 && maxX <= 90.0 && minY >= 18.0 && maxY <= 90.0,
        )

        val maxR = points.maxOf { hypot(it.first - cx, it.second - cy) } + strokeHalf
        assertTrue(
            name + " 最远绘制点 %.2f > 安全圆 %.0f ⇒ 会被圆形蒙版裁切".format(maxR, safeRadius),
            maxR <= safeRadius,
        )
    }

    /** 返回「采样点集」与「最大描边半宽」（需额外外扩的量）。 */
    private fun sampleAll(xml: String): Pair<List<Pair<Double, Double>>, Double> {
        val out = mutableListOf<Pair<Double, Double>>()
        val groupRe = Regex(
            "<group[^>]*android:rotation=\"(-?[\\d.]+)\"[^>]*android:pivotX=\"([\\d.]+)\"" +
                "[^>]*android:pivotY=\"([\\d.]+)\">\\s*<path[^>]*android:pathData=\"([^\"]+)\"",
        )
        val grouped = groupRe.findAll(xml).toList()
        val groupedData = grouped.map { it.groupValues[4] }.toSet()
        for (m in grouped) {
            val rot = Math.toRadians(m.groupValues[1].toDouble())
            val px = m.groupValues[2].toDouble()
            val py = m.groupValues[3].toDouble()
            for (p in samplePath(m.groupValues[4])) {
                val dx = p.first - px
                val dy = p.second - py
                out += (px + dx * cos(rot) - dy * sin(rot)) to (py + dx * sin(rot) + dy * cos(rot))
            }
        }
        var strokeHalf = 0.0
        val stroked = Regex("<path[^>]*android:strokeWidth=\"([\\d.]+)\"[^>]*android:pathData=\"([^\"]+)\"")
            .findAll(xml).associate { it.groupValues[2] to it.groupValues[1].toDouble() }
        for (m in Regex("<path[^>]*android:pathData=\"([^\"]+)\"").findAll(xml)) {
            val d = m.groupValues[1]
            if (d in groupedData) continue
            strokeHalf = maxOf(strokeHalf, (stroked[d] ?: 0.0) / 2.0)
            out += samplePath(d)
        }
        return out to strokeHalf
    }

    /** 解析本仓库实际用到的两种 pathData：#1 整椭圆（M + 两段 a…）；#2 圆弧（M + A…）。 */
    private fun samplePath(d: String): List<Pair<Double, Double>> {
        val ellipse = Regex("M([\\d.]+),([\\d.]+) a([\\d.]+),([\\d.]+) 0 1,0 [\\d.-]+,0 a([\\d.]+),([\\d.]+) 0 1,0 [\\d.-]+,0 Z")
        ellipse.find(d)?.let { m ->
            val rx = m.groupValues[3].toDouble()
            val ry = m.groupValues[4].toDouble()
            val ecx = m.groupValues[1].toDouble() + rx
            val ecy = m.groupValues[2].toDouble()
            return (0..720).map { i ->
                val t = i * Math.PI / 360.0
                (ecx + rx * cos(t)) to (ecy + ry * sin(t))
            }
        }
        val arc = Regex("M([\\d.]+),([\\d.]+) A([\\d.]+),([\\d.]+) 0 0 ([01]) ([\\d.]+),([\\d.]+)")
        arc.find(d)?.let { m ->
            val x0 = m.groupValues[1].toDouble()
            val y0 = m.groupValues[2].toDouble()
            val r = m.groupValues[3].toDouble()
            val sweep = m.groupValues[5] == "1"
            val x1 = m.groupValues[6].toDouble()
            val y1 = m.groupValues[7].toDouble()
            val mx = (x0 + x1) / 2
            val my = (y0 + y1) / 2
            val half = hypot(x1 - x0, y1 - y0) / 2
            val h = sqrt(maxOf(0.0, r * r - half * half))
            val ux = (x1 - x0) / (2 * half)
            val uy = (y1 - y0) / (2 * half)
            val acx = if (sweep) mx - h * uy else mx + h * uy
            val acy = if (sweep) my + h * ux else my - h * ux
            val a0 = Math.atan2(y0 - acy, x0 - acx)
            var a1 = Math.atan2(y1 - acy, x1 - acx)
            if (sweep && a1 < a0) a1 += 2 * Math.PI
            if (!sweep && a1 > a0) a1 -= 2 * Math.PI
            return (0..360).map { i ->
                val t = a0 + (a1 - a0) * i / 360.0
                (acx + r * cos(t)) to (acy + r * sin(t))
            }
        }
        error("无法解析 pathData: " + d)
    }

    /** 单测 JVM 工作目录是模块目录（client/android/app）；兼顾从工程根跑的情况。 */
    private fun locate(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("向上找不到 " + rel)
    }
}
