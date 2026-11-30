package com.silas.omaster.recognition

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * 【POP 修复】并行条带渲染调度测试（纯 JVM，不依赖 android.graphics）。
 *
 * 覆盖 [PopImageProcessor] 新增的并行调度三件套：
 * ① bandRanges：与串行版完全同界（每带 192 中心行，末带取余）；
 * ② bandWorkerCount：核心数与瞬态内存双重钳制（小堆自动退回串行）；
 * ③ runBands：多线程真实并行（任务分布到多个 worker 线程）且按序收齐。
 */
class PopBandParallelTest {

    @Test
    fun `条带范围与串行切分完全同界`() {
        // 192 中心行/带，末带取余（与旧实现 while 循环逐位同界）
        assertEquals(
            listOf(0 until 192, 192 until 384, 384 until 500),
            PopImageProcessor.bandRanges(500)
        )
        assertEquals(listOf(0 until 1), PopImageProcessor.bandRanges(1))
        assertEquals(listOf(0 until 192), PopImageProcessor.bandRanges(192))
        assertEquals(emptyList<IntRange>(), PopImageProcessor.bandRanges(0))
    }

    @Test
    fun `并行度受核心数与瞬态内存双重钳制`() {
        // 大堆（512MB → 瞬态预算 64MB）：4032 宽单带 ≈ 19.4MB → 3 worker
        assertEquals(3, PopImageProcessor.bandWorkerCount(4032, 200, 8, 512L * 1024 * 1024))
        // 小堆（256MB → 预算 32MB）：4032 宽单带放不下 2 份 → 串行（内存模型不变）
        assertEquals(1, PopImageProcessor.bandWorkerCount(4032, 200, 8, 256L * 1024 * 1024))
        // 单核退回串行
        assertEquals(1, PopImageProcessor.bandWorkerCount(4032, 200, 1, 512L * 1024 * 1024))
        // 窄带单带瞬态小 → 用满 4 worker 上限（不超过核心数）
        assertEquals(4, PopImageProcessor.bandWorkerCount(1000, 200, 8, 512L * 1024 * 1024))
        // 核心数 < 内存允许值 → 按核心数
        assertEquals(2, PopImageProcessor.bandWorkerCount(1000, 200, 2, 512L * 1024 * 1024))
        // 非法堆值走 256MB 保守估计
        assertEquals(1, PopImageProcessor.bandWorkerCount(4032, 200, 8, 0))
        // 非法尺寸安全返回
        assertEquals(1, PopImageProcessor.bandWorkerCount(0, 200, 8, 512L * 1024 * 1024))
        assertEquals(1, PopImageProcessor.bandWorkerCount(4032, 0, 8, 512L * 1024 * 1024))
    }

    @Test
    fun `多线程真实并行且结果按序收齐`() {
        val ranges = PopImageProcessor.bandRanges(1000) // 6 条带
        val threadIds = ConcurrentLinkedQueue<Long>()
        val results = PopImageProcessor.runBands(ranges, 4) { range ->
            threadIds.add(Thread.currentThread().threadId())
            // 短暂驻留确保任务同时占据多个 worker（防止单线程抢完队列的调度竞态）
            Thread.sleep(5)
            range.first * 10 + range.last
        }
        // 结果按提交顺序收齐（条带写回顺序无关紧要，但顺序可预期便于排查）
        assertEquals(ranges.map { it.first * 10 + it.last }, results)
        // 真实并行：任务分布到了多个线程（池线程同名 "pop-band"，须按 threadId 区分）
        assertTrue("应使用多个 worker 线程，实际 ${threadIds.toSet().size} 个", threadIds.toSet().size >= 2)
    }

    @Test
    fun `worker为1时串行执行不建线程池`() {
        val ranges = PopImageProcessor.bandRanges(400)
        val results = PopImageProcessor.runBands(ranges, 1) { range ->
            // 串行路径直接在调用线程执行（当前线程名非 pop-band）
            Thread.currentThread().name to range.first
        }
        assertEquals(ranges.map { it.first }, results.map { it.second })
        assertTrue(results.all { !it.first.startsWith("pop-band") })
    }

    @Test
    fun `任务异常原样上抛含OOM`() {
        val ranges = listOf(0 until 10)
        try {
            PopImageProcessor.runBands(ranges, 4) { throw OutOfMemoryError("boom") }
            throw AssertionError("应上抛 OutOfMemoryError")
        } catch (e: OutOfMemoryError) {
            assertEquals("boom", e.message)
        }
        try {
            PopImageProcessor.runBands(ranges, 4) { throw IllegalStateException("bad") }
            throw AssertionError("应上抛 IllegalStateException")
        } catch (e: IllegalStateException) {
            assertEquals("bad", e.message)
        }
    }
}
