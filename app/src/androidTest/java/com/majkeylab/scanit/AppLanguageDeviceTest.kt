package com.majkeylab.scanit

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class AppLanguageDeviceTest {
    @Test
    fun autoOcrAndPageLabelsFollowLanguageChangesWithoutChangingThePhoneLocale() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "language-test-" + UUID.randomUUID()
        val original = Locale.getDefault()
        fun phone(locale: Locale): Context {
            val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
            return object : ContextWrapper(base.createConfigurationContext(config)) {
                override fun getSharedPreferences(key: String, mode: Int): SharedPreferences =
                    base.getSharedPreferences(name, mode)
            }
        }

        val english = phone(Locale.US)
        val chinese = phone(Locale.TAIWAN)
        try {
            english.saveLegacyAppLanguage(AppLanguage.English)
            assertEquals(OcrScript.Latin, english.resolveAppOcrScript(OcrScript.Auto))
            english.saveLegacyAppLanguage(AppLanguage.TraditionalChinese)
            val platform = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            assertEquals(if (platform) OcrScript.Latin else OcrScript.Chinese, english.resolveAppOcrScript(OcrScript.Auto))
            assertEquals(
                if (platform) "Page 1" else "第 1 頁",
                english.withAppLanguage().getString(R.string.document_action_page, 1),
            )
            assertEquals(OcrScript.Latin, english.resolveAppOcrScript(OcrScript.Latin))

            english.saveLegacyAppLanguage(AppLanguage.SimplifiedChinese)
            assertEquals(if (platform) OcrScript.Latin else OcrScript.Chinese, english.resolveAppOcrScript(OcrScript.Auto))

            english.saveLegacyAppLanguage(AppLanguage.English)
            assertEquals(OcrScript.Latin, english.resolveAppOcrScript(OcrScript.Auto))
            assertEquals(if (platform) OcrScript.Chinese else OcrScript.Latin, chinese.resolveAppOcrScript(OcrScript.Auto))
            assertEquals(OcrScript.Chinese, english.resolveAppOcrScript(OcrScript.Chinese))

            english.saveLegacyAppLanguage(AppLanguage.System)
            assertEquals(OcrScript.Chinese, chinese.resolveAppOcrScript(OcrScript.Auto))
            assertEquals("第 1 頁", chinese.withAppLanguage().getString(R.string.document_action_page, 1))
            assertEquals(original, Locale.getDefault())
        } finally {
            base.deleteSharedPreferences(name)
        }
    }
}
