package com.silas.omaster.recognition

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/**
 * 实时滤镜取景分析器（POP 即拍"所见即所得"核心）。
 *
 * 把预设色彩矩阵逐帧应用到相机画面：
 * - 色彩矩阵与拍后套色同源（[PresetColorTransform.buildColorMatrix]）→ 取景与成片观感一致；
 * - 暗角按 [PresetPixelEffects.processBandInto] 同参数径向叠加（所见即所得）；
 * - 【v1.8.9 审计修复】Pro XDR 全局影调（阴影提亮 + 高光回收）进取景：
 *   此前 XDR 仅作用于拍后成片，而开关默认开启，导致取景所见与拍后所得
 *   不一致（默认每张成片都"变亮/收高光"而预览毫无变化）。全局项按整像素
 *   亮度查表施加，与拍后全局项逐位一致（[PresetPixelEffects.xdrGlobalLumaAdjust]）；
 *   清晰度（局部对比）需邻域运算，与锐化/降噪同为拍后专属，不在预览内；
 * - 【v1.5.8】Filmic 基础影调（S 曲线）与 XDR 全局合成为单一查找表
 *   （[PresetPixelEffects.buildCombinedToneLut]），影调层预览 = 拍后逐位一致；
 * - ImageAnalysis 目标 1280x720 + KEEP_ONLY_LATEST，逐帧节流约 30fps；
 * - 方向：ImageProxy.toBitmap() 返回的是**传感器方向**像素（CameraX 不自动旋转，
 *   见官方 orientation-rotation 文档与 ImageUtil.createBitmapFromImageProxy 实现），
 *   必须按 [androidx.camera.core.ImageInfo.rotationDegrees] 自行转正，否则竖屏取景横躺 90°。
 *   【POP 修复】转正由"每帧 createBitmap 旋转新图"改为**绘制矩阵直绘进双缓冲**
 *   ——旧行为每秒约 30 次分配 1280x720 位图（~3.5MB/次，>100MB/s 瞬时 GC 压力，
 *   中低端机取景掉帧），现在每帧零额外分配（90/270 度交换缓冲宽高，Matrix 旋转 +
 *   isFilterBitmap 双线性与 createBitmap(filter=true) 质量逐位同源）。
 *
 * 线程模型：分析器运行在单线程 Executor，通过 [enabled] 控制启停
 * （成片展示时暂停分析，重新取景自动恢复）。
 */
class FilteredPreviewAnalyzer(
    colorMatrix: FloatArray,
    private val vignetteStrength: Float,
    /** Pro XDR 全局影调初始强度（0=关闭，1=开启；预览仅全局项，清晰度为拍后专属）。
     *  运行期可由 [setToneStrength] 更新，无需重建实例 */
    xdrStrength: Float,
    /** 【v1.5.8】Filmic 基础影调初始强度（0=关闭，1=开启；与拍后画质档同门控）。
     *  与 XDR 合成单一查找表（[PresetPixelEffects.buildCombinedToneLut]），
     *  预览所见 = 拍后所得（影调层逐位一致） */
    private val filmicStrength: Float,
    private val onFrame: (Bitmap) -> Unit
) : ImageAnalysis.Analyzer {

    /** false 时跳过处理（仅释放帧），用于成片预览时暂停实时分析 */
    @Volatile
    var enabled: Boolean = true

    private val colorPaint = Paint().apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix(colorMatrix))
        // 旋转直绘保持与原 createBitmap(filter=true) 同等的双线性采样质量
        isFilterBitmap = true
    }
    private val vignettePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val canvas = Canvas()
    private var vignetteWidth = 0
    private var vignetteHeight = 0

    /**
     * 合成影调查找表（XDR 全局 + Filmic，与拍后同源，单一事实来源）；两项强度
     * 均 ≤0 时为全零表。
     * 【v1.5.6 P1 修复】改为可运行时更新的 var：XDR 开关切换只重建 LUT，
     * 不重建分析器实例——原实现把 xdrEnabled 放进 analyzer 的 remember key，
     * 切换时生成新实例却从未重新 setAnalyzer（绑定 effect 的 key 不含 analyzer），
     * 导致取景仍用旧强度、成片用新强度，违反"所见即所得"。
     * @Volatile 保证主线程写入、分析线程读取的可见性；整表引用一次性替换，无撕裂。
     */
    @Volatile
    private var toneLut: FloatArray =
        PresetPixelEffects.buildCombinedToneLut(xdrStrength, filmicStrength)
    @Volatile
    private var doTone: Boolean = xdrStrength > 0.01f || filmicStrength > 0.01f
    private var lutScratch: IntArray? = null

    /**
     * 运行时更新影调强度（取景期开关切换）。重建合成 LUT 但不重建实例，
     * 相机绑定引用保持稳定，预览下一帧即反映新强度，与成片一致。
     */
    fun setToneStrength(xdr: Float, filmic: Float) {
        // 先构建完整新表再整体替换，分析线程读到的是旧表或新表，不会读到半成品
        toneLut = PresetPixelEffects.buildCombinedToneLut(xdr, filmic)
        doTone = xdr > 0.01f || filmic > 0.01f
    }

    // 双缓冲输出位图交替写入，避免 Compose 读取时撕裂
    private var buffers = arrayOfNulls<Bitmap>(2)
    private var flip = false
    private var lastEmit = 0L

    /**
     * 尺寸变化时被替换下来的旧缓冲。延后一帧回收：
     * Compose 侧可能仍持有上一帧（同一 Bitmap 实例）尚未重绘，
     * 立即 recycle 会触发 "Canvas: trying to use a recycled bitmap" 崩溃。
     */
    private var retired: Bitmap? = null

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (!enabled || now - lastEmit < FRAME_INTERVAL_MS) {
            image.close()
            return
        }
        // toBitmap() 只转像素格式、不应用旋转（v1.8.0 起）；
        // 【POP 修复】不再每帧 createBitmap 转正——旋转并入下方矩阵直绘，
        // 每帧仅保留 toBitmap 一次必要分配（传感器帧解码，不可避免）
        val rotation = runCatching { image.imageInfo.rotationDegrees }.getOrDefault(0)
        val src = try {
            image.toBitmap()
        } catch (e: Exception) {
            null
        } finally {
            image.close()
        } ?: return
        lastEmit = now

        // 90/270 度转正后宽高互换：双缓冲按转正后尺寸复用
        val swap = rotation == 90 || rotation == 270
        val outW = if (swap) src.height else src.width
        val outH = if (swap) src.width else src.height
        flip = !flip
        val out = obtainBuffer(flip, outW, outH) ?: run {
            src.recycle()
            return
        }
        // 【v1.5.6 审计修复】退出竞态兜底：onDispose 的 release 可能在本帧处理
        // 进行中回收缓冲（setBitmap/drawBitmap 抛 "recycled bitmap"）——预览帧
        // 丢失无害，吞异常不崩溃；image.close 已在上方 finally 保证
        runCatching {
            canvas.setBitmap(out)
            if (rotation == 0) {
                canvas.drawBitmap(src, 0f, 0f, colorPaint)
            } else {
                // 旋转 + 平移直绘进双缓冲：几何与 createBitmap(src, matrix) 完全一致
                // （postRotate 为顺时针，与 rotationDegrees"顺时针转正"语义同源）
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                when (rotation) {
                    90 -> m.postTranslate(src.height.toFloat(), 0f)
                    270 -> m.postTranslate(0f, src.width.toFloat())
                    180 -> m.postTranslate(src.width.toFloat(), src.height.toFloat())
                }
                canvas.drawBitmap(src, m, colorPaint)
            }
            // 合成影调（XDR 全局 + Filmic）先于暗角施加，与拍后条带管线顺序一致
            // （①矩阵 → ⑤XDR → ⑥Filmic → ⑧暗角）
            if (doTone) applyTone(out)
            if (vignetteStrength > 0.02f) drawVignette(out)
            canvas.setBitmap(null)
            src.recycle()
            onFrame(out)
        }.onFailure { src.recycle() } // 异常路径兜底回收（成功路径已在块内回收，recycle 幂等）
    }

    /**
     * 对输出帧原地施加合成影调（XDR 全局 + Filmic，[PresetPixelEffects.applyXdrToneLutInto]）。
     * 逐帧复用一个同尺寸 IntArray 像素缓冲，避免每帧 getPixels/setPixels 分配。
     */
    private fun applyTone(out: Bitmap) {
        val w = out.width
        val h = out.height
        val n = w * h
        var scratch = lutScratch
        if (scratch == null || scratch.size != n) {
            scratch = IntArray(n)
            lutScratch = scratch
        }
        out.getPixels(scratch, 0, w, 0, 0, w, h)
        PresetPixelEffects.applyXdrToneLutInto(scratch, toneLut)
        out.setPixels(scratch, 0, w, 0, 0, w, h)
    }

    /** 复用同尺寸缓冲，尺寸变化（首帧/分辨率切换）时重建，旧缓冲延后回收 */
    private fun obtainBuffer(front: Boolean, w: Int, h: Int): Bitmap? {
        val slot = if (front) 0 else 1
        val existing = buffers[slot]
        // 【v1.5.6 审计修复】延后回收的退役缓冲若被重新启用（同 slot 尺寸变回原值），
        // 必须先取消其回收资格——否则下一次替换时 retired.recycle() 会误回收
        // 活跃缓冲，造成画面撕裂 / "recycled bitmap" 崩溃
        if (retired !== null && (retired === existing || retired?.isRecycled == true)) {
            retired = null
        }
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) {
            return existing
        }
        val created = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            buffers[slot] = null
            null
        } ?: return null
        if (existing != null && !existing.isRecycled) {
            // 上一轮退役缓冲此时已无人绘制，可安全回收
            retired?.recycle()
            retired = existing
        }
        buffers[slot] = created
        return created
    }

    /** 分析器销毁时释放全部缓冲（含延后回收的退役实例） */
    fun release() {
        enabled = false
        buffers.forEach { it?.recycle() }
        buffers[0] = null
        buffers[1] = null
        retired?.recycle()
        retired = null
        lutScratch = null
    }

    /**
     * 径向暗角：与 PresetPixelEffects 条带管线（processBandInto）严格同参数（所见即所得）——
     * 中心 (w-1)/2、半径 0.75×长边、0.55 处开始线性压暗、边缘 alpha=0.62×强度×255。
     */
    private fun drawVignette(out: Bitmap) {
        val w = out.width
        val h = out.height
        if (vignetteWidth != w || vignetteHeight != h) {
            val cx = (w - 1) / 2f
            val cy = (h - 1) / 2f
            val radius = maxOf(w, h) * 0.75f
            val darkAlpha = (vignetteStrength * 0.62f * 255f).toInt().coerceIn(0, 158)
            vignettePaint.alpha = 0xFF
            vignettePaint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(0x00000000, 0x00000000, darkAlpha shl 24),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            vignetteWidth = w
            vignetteHeight = h
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vignettePaint)
    }

    companion object {
        /** 约 30fps 节流：滤镜取景够流畅且省电 */
        private const val FRAME_INTERVAL_MS = 33L
    }
}

/**
 * 按 rotationDegrees（顺时针转正角度）把位图转为正立方向，成功旋转后回收原图。
 *
 * CameraX 的 ImageProxy.toBitmap()（YUV/JPEG 皆然）只转换像素格式、不应用旋转。
 * 【POP 修复】取景预览帧已改为矩阵直绘零分配转正（见 analyze()），
 * 本函数保留供**相机成片路径**（PopCaptureScreen 拍后处理，每次拍摄一次分配，无 GC 压力）。
 */
internal fun rotateToUpright(src: Bitmap, degrees: Int): Bitmap {
    if (degrees == 0) return src
    val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
    val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    if (rotated !== src) src.recycle()
    return rotated
}
