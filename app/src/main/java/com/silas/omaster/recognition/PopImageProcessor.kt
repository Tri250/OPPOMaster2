package com.silas.omaster.recognition

import android.graphics.Bitmap
import com.silas.omaster.model.MasterPreset

/**
 * 【v1.7.8】POP 即拍全分辨率画质管线（Bitmap 编排层）。
 *
 * 目标画质对标 OPPO Reno17 Pro：保留传感器全分辨率（不再 2048px 降采样），
 * 条带化处理把峰值内存压在堆上限 62% 预算内，低端机不 OOM；
 * 高 ISO 手动曝光自动启用保边降噪，压噪点同时保边缘。
 *
 * 【v1.5.8 OPPO 影像算法对标】确有可见效果（或 XDR 开启）的成片进入"画质档"：
 * 纹理保护降噪 v2（ISO 分档）+ Vibrance 选择性饱和 + 场景微色彩（天空/绿植/
 * 肤色，1/8 下采样统计一次）+ Filmic 基础影调 + 多频段锐化（r2 细节 + r6 结构，
 * 光晕钳制）+ 肤色保护阻尼；中性预设保持 legacy 逐位路径（单测契约锁定）。
 *
 * 处理顺序（条带内，纯像素部分见 [PresetPixelEffects.processBandInto]）：
 * 画质档：色彩矩阵 → Vibrance/场景色 → 纹理保护降噪 → XDR → Filmic → 多频段锐化 → 暗角；
 * legacy：色彩矩阵 → 保边降噪（ISO≥400）→ XDR → unsharp 锐化 → 暗角。
 *
 * 调用方持有 src 所有权：返回值为全新 Bitmap（或 src 本身，当尺寸过小无需处理）。
 * 【v1.5.7 所有权细化】发生内存守卫缩放（或 OOM 兜底再缩放）时，src 已无
 * 使用价值，由本函数内部即时回收——否则"原图 + 缩放图 + 输出图"三者共存，
 * 50MP 级输入峰值 3 张整图必 OOM；未缩放时 src 保持有效，仍由调用方回收
 * （重复 recycle 为幂等 no-op，调用方无需判空，但推荐 isRecycled 守卫）。
 */
object PopImageProcessor {

    /** 每带中心行数：192 行 @12MP ≈ 3MB/带，峰值内存与处理进度兼顾 */
    private const val BAND_ROWS = 192

    /** ISO ≥ 此值启用保边降噪（手动曝光高感场景）——legacy 路径（quality=0）口径 */
    private const val DENOISE_ISO_THRESHOLD = 400

    /**
     * 【v1.5.8】画质档降噪强度（ISO 分档，纹理保护型）。
     *
     * OPPO 自动模式在任何感光度都做降噪（低感轻、高感重），而 legacy 路径
     * 只在 ISO≥400 时以固定 0.55 启用——低感成片噪点完全不管、高感又偏糊。
     * 画质档按 ISO 分档，且强度经"纹理门控 + 肤色阻尼"消耗（[PresetPixelEffects]），
     * 低感轻降噪只碰平坦区噪点，不糊细节。
     */
    private fun qualityDenoiseStrength(iso: Int): Float = when {
        iso <= 0 || iso < 200 -> 0.30f   // Auto/低感：基础降噪（OPPO 自动模式口径）
        iso < 800 -> 0.42f
        iso < 1600 -> 0.55f
        else -> 0.68f                     // 高感：重点压噪
    }

    /**
     * 全分辨率处理入口。
     *
     * @param maxMemoryBytes Runtime.getRuntime().maxMemory()，用于内存守卫
     * @param xdr Pro XDR 动态范围增强（默认关闭；开启后阴影提亮/高光回收/局部对比，成片更有质感）
     * @param sharpeningScale 锐化强度倍率（机型调校）：
     *        【v1.5.6 Reno15/16/17 机型适配】ColorOS 静态出片自带 HAL 锐化，
     *        该档位传 0.8 降权防双重锐化光晕（RenoDeviceProfile.sharpeningMultiplier）；
     *        默认 1.0 与既有引擎输出逐位一致
     * @param applyExposureEv 是否在拍后矩阵施加预设曝光补偿（默认 true）。
     *        【v1.5.6 P1 修复】相机路径传感器 AE 已写入 EV 时须传 false，
     *        避免"传感器 + 拍后矩阵"双重施加使净曝光翻倍；相册/系统相机路径
     *        无传感器写入，保持 true
     * @param actualIso 传感器实际写入的 ISO（设备钳制后的真实值）。
     *        【POP 修复】降噪分档此前取预设标称 ISO——设备按曝光量守恒钳制后
     *        实际写入值可能完全不同（预设 ISO 800 被钳到 3200 时按 800 取 0.42 档，
     *        真实噪点水平却是 3200 档的 0.55），高感降噪强度与真实噪点错位。
     *        相机路径传 CapturePlan.iso（实际写入值）；相册/系统相机路径无传感器
     *        写入概念，传 null 回落预设标称 ISO
     * @return 处理后的新 Bitmap；尺寸过小（<3px）无法做邻域运算时返回 src 本身
     */
    fun process(
        src: Bitmap,
        preset: MasterPreset,
        maxMemoryBytes: Long,
        xdr: Boolean = false,
        sharpeningScale: Float = 1f,
        applyExposureEv: Boolean = true,
        actualIso: Int? = null
    ): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return src

        val matrix = PresetColorTransform.buildColorMatrix(preset, applyExposureEv)
        val sharpen = PresetColorTransform.sharpnessAmount(preset) * sharpeningScale
        val vignette = PresetColorTransform.vignetteStrength(preset)
        // 【POP 修复】降噪分档 ISO 归属：优先传感器实际写入值（钳制后），
        // 无传感器写入（相册/系统相机路径）回落预设标称值
        val iso = actualIso ?: PresetCapturePlan.parseIso(preset.iso) ?: 0

        // 【v1.5.8 OPPO 级画质档】确有可见效果（或 XDR 开启）时启用画质档：
        // 纹理保护降噪 v2 / Vibrance + 场景微色彩 / Filmic 影调 / 多频段锐化。
        // 中性预设（无任何效果且 XDR 关）保持 legacy 逐位路径——单测
        // `处理管线_中性预设不改像素` 等契约锁定，不进任何新阶段。
        val quality = if (PresetColorTransform.hasVisibleEffect(preset, applyExposureEv) || xdr) 1f else 0f
        val denoise = if (quality > 0f) {
            qualityDenoiseStrength(iso)
        } else {
            if (iso >= DENOISE_ISO_THRESHOLD) 0.55f else 0f
        }

        // 内存守卫：极端分辨率（108MP 模式 / 超大堆外设备）按面积等比收缩
        var work = src
        val guardMax = PresetPixelEffects.chooseStyleMaxSide(w, h, maxMemoryBytes)
        if (guardMax > 0 && maxOf(w, h) > guardMax) {
            val scale = guardMax.toFloat() / maxOf(w, h)
            val sw = (w * scale).toInt().coerceAtLeast(1)
            val sh = (h * scale).toInt().coerceAtLeast(1)
            work = Bitmap.createScaledBitmap(src, sw, sh, true)
            // 缩放后立即释放原图：缩放路径峰值 = 缩放图 + 输出图（2 张），
            // 与全分辨率路径一致（旧实现三者共存，50MP 级输入 3 张整图必 OOM）
            if (work !== src) src.recycle()
        }

        // 场景统计（1/8 下采样一次，画质档专属；失败/NONE 时场景微色彩关闭）
        val scene = if (quality > 0f) PresetPixelEffects.analyzeSceneStats(work) else PresetPixelEffects.SceneStats.NONE
        // Vibrance：满灰度滤镜（黑白/单色 100%）不重新引入色彩；部分灰度按 (1−a)
        // 保留百分比语义（与 v1.8.8 调色盘百分比契约同向）
        val grayAmount = PresetColorTransform.filterAdjustment(preset.filter)
            .let { if (it.grayscale) it.grayscaleAmount else 0f }
        val chromaBoost = if (quality > 0f) PresetPixelEffects.VIBRANCE_BASE * (1f - grayAmount) else 0f

        return try {
            renderBands(work, maxMemoryBytes, matrix, sharpen, denoise, vignette, xdr, quality, scene, chromaBoost)
        } catch (e: OutOfMemoryError) {
            // 极端设备兜底（厂商 ROM 堆压缩 / Skia 解码缓冲超预估）：缩到 2048
            // 长边重渲染——宁小不崩，保证成片可保存；work 仍有效（只读）
            val side = maxOf(work.width, work.height)
            if (side <= 2048) throw e
            val scale = 2048f / side
            val sw = (work.width * scale).toInt().coerceAtLeast(1)
            val sh = (work.height * scale).toInt().coerceAtLeast(1)
            val smaller = Bitmap.createScaledBitmap(work, sw, sh, true)
            work.recycle()
            renderBands(smaller, maxMemoryBytes, matrix, sharpen, denoise, vignette, xdr, quality, scene, chromaBoost)
        }
    }

    // ── 【POP 修复】并行条带渲染 ──────────────────────────────────────
    // v1.5.8 及以前所有条带在单线程串行处理，12MP 成片（约 60 条带 × 全效果
    // 逐像素邻域运算）在多核设备上只用到 1 个核心，成片等待 2~6s。条带之间
    // 数据完全独立（重叠行只读、中心行区间互不重叠），天然可并行。
    //
    // 内存约束与串行版逐位一致：单条带瞬态 ≈ 5 个 w×bandRows 整型数组
    // （band/out/lum/blur/blur6），worker 数按"瞬态预算 / 单带字节"钳制，
    // 小堆设备自动退回串行（= 旧行为），大堆设备（largeHeap ~512MB）用满
    // 瞬态余量并行 2~4 带。输出与串行逐位一致（processBandInto 纯函数，
    // 单测 `并行条带渲染与串行逐位一致` 锁定）。

    /**
     * 条带渲染并行度决策（纯 JVM 可测）。
     *
     * @param bandWidth 条带宽度（= 图宽）
     * @param bandRows 单条带行数（含上下重叠行）
     * @param cores 可用核心数（Runtime.availableProcessors()）
     * @param maxMemoryBytes 堆上限；<=0 按 256MB 保守估计
     * @return worker 数：min(核心数上限 4, 瞬态预算/单带字节)，小堆/单核 = 1（串行）
     */
    internal fun bandWorkerCount(bandWidth: Int, bandRows: Int, cores: Int, maxMemoryBytes: Long): Int {
        if (cores <= 1 || bandWidth <= 0 || bandRows <= 0) return 1
        val heap = if (maxMemoryBytes > 0) maxMemoryBytes else 256L * 1024 * 1024
        // 单带瞬态：band/out/lum/blur/blur6 五个 ARGB 整型数组（+模糊 tmp≈1 数组量级，保守并入）
        val perBandBytes = bandWidth.toLong() * bandRows * 4L * 6L
        // 瞬态预算与内存守卫同源：下限 24MB（守卫减项，串行单带即此量级），
        // 大堆按堆 1/8 放宽（512MB → 64MB → 4032 宽单带 ~19MB 可容 3 worker）
        val transientBudget = maxOf(24L * 1024 * 1024, heap / 8)
        val byMemory = (transientBudget / perBandBytes).toInt().coerceAtLeast(1)
        return minOf(4, cores, byMemory)
    }

    /** 条带范围切分（与串行版完全同界：每带 BAND_ROWS 中心行，末带取余） */
    internal fun bandRanges(height: Int): List<IntRange> {
        val ranges = mutableListOf<IntRange>()
        var y = 0
        while (y < height) {
            val y1 = minOf(height, y + BAND_ROWS)
            ranges += y until y1
            y = y1
        }
        return ranges
    }

    /**
     * 按并行度执行条带任务。workers <= 1 时串行（与旧实现一致）；
     * > 1 时固定线程池并发执行、按提交顺序收齐。任务异常（含 OOM）经
     * ExecutionException 解包后原样上抛——保持 process() 既有 OOM 兜底可捕获。
     * 纯 JVM 可测：`并行条带渲染与串行逐位一致` 锁定输出一致性与多线程真实并行。
     */
    internal fun <T> runBands(ranges: List<IntRange>, workers: Int, task: (IntRange) -> T): List<T> {
        if (ranges.isEmpty()) return emptyList()
        if (workers <= 1) return ranges.map(task)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(workers) { r ->
            Thread(r, "pop-band").apply { isDaemon = true }
        }
        try {
            // 显式 Callable：规避 submit(Runnable) 重载歧义，保证 Future<T> 泛型完整
            val futures = ranges.map { range -> pool.submit(java.util.concurrent.Callable { task(range) }) }
            return try {
                futures.map { it.get() }
            } catch (e: java.util.concurrent.ExecutionException) {
                throw (e.cause ?: e)
            }
        } finally {
            pool.shutdown()
        }
    }

    /**
     * 条带渲染：分配输出位图并按带全效果处理（内存允许时多核并行）。
     * OOM 时回收半成品输出再上抛（供 [process] 的 2048 兜底或调用方处理）。
     */
    private fun renderBands(
        work: Bitmap,
        maxMemoryBytes: Long,
        matrix: FloatArray,
        sharpen: Float,
        denoise: Float,
        vignette: Float,
        xdr: Boolean,
        quality: Float = 0f,
        scene: PresetPixelEffects.SceneStats = PresetPixelEffects.SceneStats.NONE,
        chromaBoost: Float = 0f
    ): Bitmap {
        val out = Bitmap.createBitmap(work.width, work.height, Bitmap.Config.ARGB_8888)
        try {
            val ranges = bandRanges(work.height)
            // 单带行数含上下重叠（r6 结构频段重叠 4 行，与 processBitmapBand 内部口径一致）
            val overlap = maxOf(PresetPixelEffects.DEFAULT_RADIUS, if (quality > 0.01f) PresetPixelEffects.STRUCTURE_BOX_RADIUS else 0)
            val bandRows = minOf(work.height, BAND_ROWS + 2 * overlap)
            val workers = bandWorkerCount(work.width, bandRows, Runtime.getRuntime().availableProcessors(), maxMemoryBytes)
            runBands(ranges, workers) { range ->
                PresetPixelEffects.processBitmapBand(
                    work, out, range.first, range.last + 1, matrix, sharpen, denoise, vignette,
                    xdr = if (xdr) 1f else 0f,
                    quality = quality,
                    scene = scene,
                    chromaBoost = chromaBoost
                )
            }
        } catch (e: OutOfMemoryError) {
            out.recycle()
            throw e
        }
        return out
    }
}
