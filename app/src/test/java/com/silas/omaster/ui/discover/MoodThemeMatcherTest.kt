package com.silas.omaster.ui.discover

import com.silas.omaster.data.local.Mood
import com.silas.omaster.ui.theme.BrandTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 【v1.5.10 补齐】心情→品牌主题匹配器单测。
 *
 * matchBrandThemeForMood 以心情渐变主色的 HSV（环形色相差 + 饱和度差×0.35）
 * 在 BrandTheme.entries 中择最近主题。以下期望值由渐变主色 HSV 手算验证：
 * JOYFUL #FF9A56(h≈24°) → Hasselblad #FF6600(h≈24°)；
 * CALM #4FACFE(h≈208°) → Zeiss #005A9C(h≈208°)；
 * ENERGETIC #F7971E(h≈33°,s0.88) → Hasselblad（9.9 < Nikon 11.5）；
 * SERENE #11998E(h≈175°) → Ricoh #00A95C(h≈153°)；
 * ROMANTIC #FF758C(h≈350°,s0.54) → Leica #CC0000(h≈0°)；
 * MELANCHOLY #7F7FD5(h≈240°,s0.40) → OPPOReno17 #3D6DF0(h≈224°)。
 */
@RunWith(RobolectricTestRunner::class)
class MoodThemeMatcherTest {

    @Test
    fun `全量心情映射主题且与手算期望一致`() {
        val expected = mapOf(
            Mood.JOYFUL to BrandTheme.Hasselblad,      // 暖橙 → 哈苏橙
            Mood.CALM to BrandTheme.Zeiss,             // 天蓝 → 蔡司蓝
            Mood.ENERGETIC to BrandTheme.Hasselblad,   // 明橙 → 哈苏橙
            Mood.SERENE to BrandTheme.Ricoh,           // 青绿 → 理光绿
            Mood.ROMANTIC to BrandTheme.Leica,         // 粉红 → 徕卡红
            Mood.MELANCHOLY to BrandTheme.OPPOReno17   // 蓝紫 → Reno17 蓝紫
        )
        expected.forEach { (mood, theme) -> assertEquals(theme, matchBrandThemeForMood(mood)) }
    }

    @Test
    fun `映射确定且全量心情不崩溃`() {
        Mood.entries.forEach { mood ->
            val first = matchBrandThemeForMood(mood)
            val second = matchBrandThemeForMood(mood)
            assertNotNull(first)
            assertEquals(first, second)
        }
    }
}
