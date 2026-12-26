package com.majkeylab.scanit

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal val translationDirectories =
    listOf("values", "values-cs", "values-de", "values-es", "values-zh-rCN", "values-zh-rTW")

class AppLanguageTest {
    @Test
    fun translatableKeysMatchAcrossAllLocales() {
        val repository = File("..").canonicalFile
        val keyPattern = Regex("""<(?:string|plurals)\s+name="([^"]+)"([^>]*)>""")
        val required =
            setOf(
                "document_action_section_read",
                "document_action_section_use",
                "document_action_section_protect",
                "document_action_section_improve",
                "document_actions_close",
                "clean_whiteboard",
                "clean_whiteboard_preparing",
                "clean_whiteboard_before",
                "clean_whiteboard_after",
                "apply_clean_whiteboard",
                "clean_whiteboard_scope_title",
                "clean_whiteboard_scope_body",
                "redact_document",
                "redact_document_scope_title",
                "redact_document_scope_body",
                "pdf_import_body",
            )
        val keysByDirectory =
            translationDirectories.associateWith { directory ->
                File(repository, "app/src/main/res/$directory")
                    .listFiles { file -> file.isFile && file.extension == "xml" }
                    .orEmpty()
                    .flatMap { file ->
                        keyPattern.findAll(file.readText())
                            .filterNot { it.groupValues[2].contains("translatable=\"false\"") }
                            .map { it.groupValues[1] }
                    }.toSet()
            }

        assertTrue(required.all(keysByDirectory.getValue("values")::contains))
        keysByDirectory.forEach { (directory, keys) ->
            assertEquals(directory, keysByDirectory.getValue("values"), keys)
        }
    }

    @Test
    fun supportedLanguageTagsResolveToExactPickerOptions() {
        assertEquals(AppLanguage.System, appLanguageForTag(null))
        assertEquals(AppLanguage.English, appLanguageForTag("en"))
        assertEquals(AppLanguage.Czech, appLanguageForTag("cs"))
        assertEquals(AppLanguage.German, appLanguageForTag("de"))
        assertEquals(AppLanguage.Spanish, appLanguageForTag("es"))
        assertEquals(AppLanguage.SimplifiedChinese, appLanguageForTag("zh-Hans"))
        assertEquals(AppLanguage.TraditionalChinese, appLanguageForTag("zh-Hant"))
    }

    @Test
    fun automaticSpeechRequestsTheSameRegionAsExplicitChineseVoices() {
        for ((language, voice) in listOf(
            AppLanguage.TraditionalChinese to ReadAloudLanguage.TraditionalChinese,
            AppLanguage.SimplifiedChinese to ReadAloudLanguage.SimplifiedChinese,
        )) {
            assertEquals(
                voice.languageTag,
                resolveReadAloudLanguageTag(ReadAloudLanguage.Auto, language.languageTag, "en-US"),
            )
            assertEquals(voice.languageTag, resolveReadAloudLanguageTag(voice, "cs", "en-US"))
        }
        assertEquals("zh-HK", resolveReadAloudLanguageTag(ReadAloudLanguage.Auto, null, "zh-HK"))
        assertEquals("de", resolveReadAloudLanguageTag(ReadAloudLanguage.German, "zh-Hant", "cs"))
    }

    @Test
    fun unsupportedLanguageTagFallsBackToSystem() {
        assertEquals(AppLanguage.System, appLanguageForTag("fr"))
        assertEquals(AppLanguage.System, appLanguageForTag(""))
    }
}
