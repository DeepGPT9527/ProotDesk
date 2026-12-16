package dev.prootdesk

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.prootdesk.ui.Callout
import dev.prootdesk.ui.Panel
import dev.prootdesk.ui.SectionTitle
import dev.prootdesk.ui.Segmented
import dev.prootdesk.ui.Tone
import java.util.Locale

internal enum class AppLanguage(val tag: String) {
    SYSTEM(""), CHINESE("zh-CN"), ENGLISH("en");

    companion object {
        fun fromTag(tag: String?): AppLanguage {
            val locale = Locale.forLanguageTag(tag.orEmpty().substringBefore(','))
            return when (locale.language) {
                "en" -> ENGLISH
                "zh" -> if (locale.script == "Hant" || locale.country in setOf("HK", "MO", "TW")) SYSTEM else CHINESE
                else -> SYSTEM
            }
        }
    }
}

internal const val LANGUAGE_KEY = "appLanguage"
internal fun Context.languagePreferences(): SharedPreferences = getSharedPreferences("prootdesk-ui", Context.MODE_PRIVATE)

private fun Context.currentLanguage(): AppLanguage {
    val tag = if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java).applicationLocales.toLanguageTags()
    } else languagePreferences().getString(LANGUAGE_KEY, null)
    return AppLanguage.fromTag(tag)
}

/** Android 13+ supplies the application locale to both the Activity and the Service. */
internal fun Context.withAppLanguage(): Context {
    if (Build.VERSION.SDK_INT >= 33) return this
    val language = currentLanguage()
    if (language == AppLanguage.SYSTEM) return this
    val override = Configuration().apply { setLocale(Locale.forLanguageTag(language.tag)) }
    return createConfigurationContext(override)
}

private tailrec fun Context.requireActivity(): Activity = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.requireActivity()
    else -> error("No activity available")
}

private fun Activity.applyLanguage(language: AppLanguage) {
    if (Build.VERSION.SDK_INT >= 33) {
        getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(language.tag)
    } else {
        languagePreferences().edit().putString(LANGUAGE_KEY, language.tag).apply()
        recreate()
    }
}

@Composable
internal fun LanguageSettings() {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    var selected by remember(context, configuration) { mutableStateOf(context.currentLanguage()) }
    var failed by remember { mutableStateOf(false) }
    SectionTitle(stringResource(R.string.language_heading)) {
        HelpButton(stringResource(R.string.language_heading), stringResource(R.string.language_hint))
    }
    Panel {
        Segmented(listOf(
            AppLanguage.SYSTEM to stringResource(R.string.language_system),
            AppLanguage.CHINESE to "简体中文",
            AppLanguage.ENGLISH to "English",
        ), selected, onSelect = { language ->
            if (language != selected) {
                failed = try {
                    context.requireActivity().applyLanguage(language)
                    selected = language
                    false
                } catch (_: RuntimeException) { true }
            }
        })
        if (failed) Callout(stringResource(R.string.language_failed), tone = Tone.Danger)
    }
}
