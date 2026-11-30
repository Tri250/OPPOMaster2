package com.silas.omaster.ui.discover

import com.silas.omaster.data.local.Mood
import com.silas.omaster.model.DeviceProfile
import com.silas.omaster.model.MasterPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 【v1.5.10 补齐】ColorMood 心情灵感匹配引擎单测（发现页审计"可测未测"缺口之二）。
 *
 * 覆盖 matchPresetsForMood 评分契约：关键词命中 +2 / 色温同向 +1（差值 ≤120），
 * 不足 count 时机型专属池补齐（mood id + 当日 epochDay 种子，同日稳定），
 * 空库返回空。
 */
class PresetMoodMatcherTest {

    /** 通用设备档案（brandTag/deviceKey 均为 generic 回退档） */
    private val profile = DeviceProfile(
        deviceKey = "generic", brand = "OPPO", model = "PJD110", brandTag = "generic"
    )

    private fun preset(
        id: String,
        name: String,
        warmCool: Int? = null,
        tags: List<String>? = null,
        deviceProfile: DeviceProfile? = null,
        deviceSupport: List<String>? = null
    ) = MasterPreset(
        id = id, name = name, coverPath = "", warmCool = warmCool,
        tags = tags, deviceProfile = deviceProfile, deviceSupport = deviceSupport
    )

    @Test
    fun `空预设库返回空列表`() {
        assertTrue(matchPresetsForMood(Mood.CALM, emptyList(), profile).isEmpty())
    }

    @Test
    fun `无id预设被过滤`() {
        val noId = MasterPreset(name = "日落人像", coverPath = "")
        val result = matchPresetsForMood(Mood.JOYFUL, listOf(noId), profile)
        // 无可评分候选 → matched 为空，机型池补齐池也为空 → 返回空
        assertTrue(result.isEmpty())
    }

    @Test
    fun `关键词命中优先入选`() {
        val hit = preset("sunset_p", name = "日落暖调", warmCool = 60)
        val miss = preset("urban_p", name = "城市扫街", tags = listOf("urban"))
        val result = matchPresetsForMood(Mood.JOYFUL, listOf(miss, hit), profile)
        // JOYFUL 关键词命中"日落" → hit +2 入选；miss 0 分不入选（仅作补齐池）
        assertEquals("sunset_p", result.first().id)
        assertTrue("miss 不应出现在关键词命中位", result.indexOfFirst { it.id == "urban_p" } > 0)
    }

    @Test
    fun `色温同向加分参与排序`() {
        val a = preset("cold_aligned", name = "海风清透", warmCool = -60)
        val c = preset("sky_aligned", name = "天空之镜", warmCool = -30)
        val b = preset("warm_conflict", name = "海天夜色", warmCool = 60)
        val result = matchPresetsForMood(Mood.CALM, listOf(a, c, b), profile)
        // CALM warmBias=-60：a=海(+2)+同向(+1)=3；c=天空(+2)+同向(+1)=3（稳定排序保持原序）；
        // b=海(+2)+反向(+0)=2 → 排在两位同向者之后
        assertEquals("cold_aligned", result[0].id)
        assertTrue(
            "反向色温应排在同向之后",
            result.indexOfFirst { it.id == "warm_conflict" } > result.indexOfFirst { it.id == "sky_aligned" }
        )
    }

    @Test
    fun `无命中时机型专属池补齐且隔离通用池`() {
        val deviceSpecific = preset("p_device", name = "人像质感", deviceProfile = profile)
        val deviceSupport = preset("p_support", name = "花间人像", deviceSupport = listOf("generic"))
        val genericOnly = preset("p_generic", name = "街拍光影")
        val result = matchPresetsForMood(
            Mood.SERENE,   // 关键词 风光/森林/绿 —— 三个预设均不命中
            listOf(genericOnly, deviceSpecific, deviceSupport),
            profile
        )
        // 补齐池只从机型专属（deviceProfile 匹配 + deviceSupport 包含）抽取
        assertTrue(result.any { it.id == "p_device" })
        assertTrue(result.any { it.id == "p_support" })
        assertFalse("非机型专属预设不应进入补齐池", result.any { it.id == "p_generic" })
    }

    @Test
    fun `补齐结果同日稳定`() {
        val presets = (1..8).map { preset("filler_$it", name = "标准预设 $it") }
        val first = matchPresetsForMood(Mood.ENERGETIC, presets, profile)
        val second = matchPresetsForMood(Mood.ENERGETIC, presets, profile)
        // 种子 = mood.hashCode() + 当日 epochDay → 同日多次调用逐位一致
        assertEquals(first.map { it.id }, second.map { it.id })
    }

    @Test
    fun `命中数超过count时截取前count`() {
        val presets = listOf(
            preset("p1", name = "夕照人像"),   // 人像 +2
            preset("p2", name = "春日花卉"),   // 花 +2
            preset("p3", name = "人像街拍"),   // 人像 +2
            preset("p4", name = "人像特写"),   // 人像 +2
            preset("p5", name = "日落花卉")    // 日落+花 双命中 +4 最高分
        )
        val result = matchPresetsForMood(Mood.JOYFUL, presets, profile, count = 2)
        assertEquals(2, result.size)
        assertEquals("p5", result[0].id)   // 双关键词命中最高分居首
    }
}
