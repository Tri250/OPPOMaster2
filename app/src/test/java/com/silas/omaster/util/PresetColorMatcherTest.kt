package com.silas.omaster.util

import com.silas.omaster.model.MasterPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 【v1.5.9 补齐】AI 场景预设匹配器单测（发现页审计指出的"可测未测"缺口）。
 *
 * 覆盖 PresetColorMatcher 四维加权评分的行为契约：
 * 色温一致性（权重 45）/ 饱和度匹配（25）/ 明度暗调（15）/ 色相语义（15），
 * 以及 28 分"宁缺毋滥"阈值与 hex 解析容错。
 */
@RunWith(RobolectricTestRunner::class)
class PresetColorMatcherTest {

    private fun preset(
        id: String,
        filter: String? = null,
        warmCool: Int? = null,
        tags: List<String>? = null
    ) = MasterPreset(id = id, name = id, coverPath = "", filter = filter, warmCool = warmCool, tags = tags)

    @Test
    fun `空预设库返回null`() {
        assertNull(PresetColorMatcher.matchPreset("#FF6A00", emptyList(), emptyList()))
    }

    @Test
    fun `全部非法hex返回null`() {
        // 长度错误 / 非十六进制字符均解析失败 → 色彩画像为空 → 不匹配
        val presets = listOf(preset("p1", filter = "日落", warmCool = 50))
        assertNull(PresetColorMatcher.matchPreset("#AABBC", listOf("GGHHII", "12345", ""), presets))
    }

    @Test
    fun `非法hex被容忍_有效主色仍参与匹配`() {
        val presets = listOf(preset("warm", filter = "日落暖调", warmCool = 60))
        // 主色合法、色板含非法值 → 仅合法色参与画像
        assertEquals("warm", PresetColorMatcher.matchPreset("#FF7A1E", listOf("xyz", "#000000"), presets))
    }

    @Test
    fun `暖色照片匹配暖调预设而非冷调`() {
        val warm = preset("warm", filter = "日落暖调", warmCool = 60)
        val cold = preset("cold", filter = "海风蓝调", warmCool = -60)
        // 橙色主照片：色温维度暖预设得分显著更高，且命中"日落"色相语义
        assertEquals("warm", PresetColorMatcher.matchPreset("#FF7A1E", listOf("#FFB366"), listOf(cold, warm)))
    }

    @Test
    fun `冷色照片匹配冷调预设而非暖调`() {
        val warm = preset("warm", filter = "日落暖调", warmCool = 60)
        val cold = preset("cold", filter = "海洋蓝调", warmCool = -60)
        // 深蓝主照片
        assertEquals("cold", PresetColorMatcher.matchPreset("#1E5AFF", listOf("#66A3FF"), listOf(warm, cold)))
    }

    @Test
    fun `低饱和照片匹配黑白风格`() {
        val mono = preset("mono", filter = "黑白胶片")
        val plain = preset("plain", filter = "标准")
        // 灰度照片：黑白风格拿满饱和度权重，标准风格仅 6 分明度基础分
        assertEquals("mono", PresetColorMatcher.matchPreset("#8A8A8A", listOf("#999999"), listOf(plain, mono)))
    }

    @Test
    fun `高饱和彩色照片对黑白风格宁缺毋滥`() {
        val mono = preset("mono", filter = "黑白")
        val plain = preset("plain", filter = "标准")
        // 高饱和照片：黑白低分 + 标准风格总分低于阈值 → 无合格匹配（不乱点鸳鸯谱）
        assertNull(PresetColorMatcher.matchPreset("#FF3366", listOf("#FF77AA"), listOf(plain, mono)))
    }

    @Test
    fun `暗调照片匹配夜景关键词`() {
        val night = preset("night", filter = "夜景霓虹")
        // 暗调照片（V < 0.4）命中夜景权重，且色相落入冷色区间命中"夜"语义
        assertEquals("night", PresetColorMatcher.matchPreset("#0A0A20", listOf("#10103A"), listOf(night)))
    }

    @Test
    fun `明亮照片不触发夜景加分`() {
        val night = preset("night", filter = "夜景霓虹")
        // 高明度灰：无夜景加分（lightness > 0.4）、无色温项、语义不命中 → 远低于阈值
        assertNull(PresetColorMatcher.matchPreset("#F0F0F0", listOf("#FFFFFF"), listOf(night)))
    }

    @Test
    fun `中性照片无合格候选时宁缺毋滥`() {
        val plain = preset("plain", filter = "标准")
        // 中性灰 + 无任何风格特征的预设 → 各维度低分 → null
        assertNull(PresetColorMatcher.matchPreset("#808080", listOf("#888888"), listOf(plain)))
    }

    @Test
    fun `标签语义参与评分`() {
        // filter 无语义词，但 tags 命中"日落" → 暖色相语义加分达标
        val byTags = preset("tagged", filter = "柔和", tags = listOf("sunset", "warm"))
        assertEquals("tagged", PresetColorMatcher.matchPreset("#FF8C42", listOf("#FFAA55"), listOf(byTags)))
    }

    @Test
    fun `预设无id被跳过且大候选库不崩溃`() {
        val noId = MasterPreset(name = "no-id", coverPath = "", filter = "日落", warmCool = 100)
        val many = (1..150).map { preset("p$it", filter = "标准") } + listOf(noId)
        // 150 候选（> MAX_CANDIDATES=120）+ 无 id 预设混入 → 不崩溃、结果要么 null 要么有 id
        val result = PresetColorMatcher.matchPreset("#FF6A00", emptyList(), many)
        assertTrue(result == null || result.startsWith("p"))
    }
}
