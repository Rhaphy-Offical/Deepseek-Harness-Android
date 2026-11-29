package ai.deepseek.dsh.android.host

import android.content.Context
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * “用户元信息标记 latest_reminder”的开关状态与内容格式化。
 *
 * 开关默认关闭，写入与应用其它本地偏好共用的 `dsh_android` SharedPreferences。
 * 内容格式严格遵循 DeepSeek 官方文档：
 * `<date>,<weekday>,<location>,<platform>,<language>`
 * - date 为本地时区的当天日期（YYYY-MM-DD）；
 * - weekday 用 language 对应语言书写；
 * - location 留空（DSHA 不申请位置权限）；
 * - platform 固定为 App；
 * - language 用该语言自身书写的语言名。
 *
 * 该文件只负责状态与格式，不触碰任何 LLM 注入路径，便于两套栈分别读取。
 */
object LatestReminderPrefs {
    const val PREFS_NAME = "dsh_android"
    const val KEY_ENABLED = "latest_reminder_enabled"

    /** DSH settings 中 `llm-deepseek` 命名空间的字段名，供预览 Worker 读取。 */
    const val SETTINGS_KEY = "latestReminderEnabled"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** @returns 开关是否开启；缺省关闭。 */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    /** 写入开关；调用方负责在需要时同步 DSH settings 命名空间。 */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * 生成一条 latest_reminder 的 content。
     * @param context 用于读取应用语言偏好（locale.changed 写入的值优先于系统默认）。
     * @returns `YYYY-MM-DD,weekday,,App,language`。
     */
    fun content(context: Context): String {
        val locale = appLocale(context)
        val date = LocalDate.now()
        val dateText = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val weekday = date.format(DateTimeFormatter.ofPattern("EEEE", locale))
        return "$dateText,$weekday,,App,${languageName(locale)}"
    }

    /** 应用语言优先取 DSH 的 locale 偏好，未设置时回退系统 Locale。 */
    private fun appLocale(context: Context): Locale {
        val pref = prefs(context).getString("locale", null)
        return if (pref.isNullOrBlank()) Locale.getDefault()
        else runCatching { Locale.forLanguageTag(pref) }.getOrDefault(Locale.getDefault())
    }

    /**
     * DeepSeek 官方支持的语言取值。至少覆盖中文与 English；未收录语言回退 English，
     * 避免把不受支持的值发给服务端。
     */
    fun languageName(locale: Locale): String {
        return when (locale.language.lowercase(Locale.ROOT)) {
            "zh" -> when {
                locale.country.equals("HK", ignoreCase = true) -> "中文香港"
                locale.script.equals("Hant", ignoreCase = true) ||
                    locale.country.equals("TW", ignoreCase = true) -> "中文繁體"
                else -> "中文"
            }
            "en" -> "English"
            "ja" -> "日本語"
            "ko" -> "한국어"
            "fr" -> "Français"
            "de" -> "Deutsch"
            "es" -> "Español"
            "pt" -> "Português"
            "ru" -> "Русский"
            else -> "English"
        }
    }
}
