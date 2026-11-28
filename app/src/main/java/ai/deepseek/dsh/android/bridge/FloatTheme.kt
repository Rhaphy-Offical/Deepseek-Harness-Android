package ai.deepseek.dsh.android.bridge

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import org.json.JSONObject

/**
 * 悬浮窗的原生配色/圆角映射。
 *
 * 取值来自设备内已部署的 DSH 主题实现：
 * - `assets/plugins/@deepseek-ai/dsh-client-ui-theme/client.js` 中的 design-platform.css：
 *   `--dsw-alias-bg-layer-2` = `--dsw-static-neutral-bluish-00|850`；
 *   `--dsw-alias-border-l3` = `#0000001f|#ffffff29`；
 *   `--dsw-alias-label-primary/secondary/tertiary` =
 *   `--dsw-static-neutral-bluish-1000|50 / 700|300 / 600|400`。
 * - `body[data-ds-dark-theme]` 的明暗切换由 `ui-theme` 命名空间 `preference` 决定
 *   （见 `assets/dsh-rpc.json` 的 `ui-theme` schema，默认 system）。
 * - 圆角：panel 28dp、lg 16dp、md 12dp；按钮胶囊 15dp；输入框 8dp。
 * - 阴影：`--dsw-shadow-lv3` 的 12px/32px 模糊映射为 8dp elevation。
 *
 * 本对象只读，不缓存"当前主题"全局状态；调用方每次从宿主偏好/系统配置解析。
 */
internal data class FloatTheme(
    val dark: Boolean,
    val panelBg: Int,
    val panelGlass: Int,
    val border: Int,
    val primary: Int,
    val secondary: Int,
    val tertiary: Int,
    val inputBg: Int,
    val inputBorder: Int,
    val pillFill: Int,
    val pressedFill: Int,
    val error: Int,
    val panelRadiusDp: Float = 28f,
    val inputRadiusDp: Float = 8f,
    val pillRadiusDp: Float = 15f,
    val elevationDp: Float = 8f,
    val source: String,
)

internal object FloatThemeResolver {

    /** 从 `settings.describe` 的 `ui-theme` 命名空间读取真实偏好；缺失时返回 null。 */
    fun fromSettingsDescribe(settings: JSONObject, context: Context): FloatTheme? {
        val namespaces = settings.optJSONArray("namespaces") ?: return null
        for (i in 0 until namespaces.length()) {
            val ns = namespaces.optJSONObject(i) ?: continue
            if (ns.optString("ns") != "ui-theme") continue
            val value = ns.optJSONObject("value") ?: continue
            val preference = value.optString("preference").ifBlank { null } ?: continue
            return fromPreference(preference, context, "settings.describe/ui-theme.preference")
        }
        return null
    }

    /**
     * 主线程安全的本地解析：SharedPreferences 中可能存在的偏好键 → 系统夜间模式。
     * 页面偏好由 [fromSettingsDescribe] 异步覆盖，这里只提供首帧不闪烁的近似值。
     */
    fun local(context: Context): FloatTheme {
        val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
        for (key in PREFERENCE_KEYS) {
            val raw = prefs.getString(key, null)?.trim()?.lowercase() ?: continue
            val preference = when (raw) {
                "dark", "true", "1" -> "dark"
                "light", "false", "0" -> "light"
                "system", "auto" -> "system"
                else -> continue
            }
            return fromPreference(preference, context, "SharedPreferences/$key")
        }
        val dark = isSystemDark(context)
        return fromPreference(if (dark) "dark" else "light", context, "system night mode")
    }

    private fun fromPreference(preference: String, context: Context, source: String): FloatTheme {
        val dark = when (preference.lowercase()) {
            "dark" -> true
            "light" -> false
            else -> isSystemDark(context)
        }
        val base = if (dark) DARK else LIGHT
        // 毛玻璃需要半透明底色；alpha 只是把同一 token 色变透明，不引入新色相。
        val glassAlpha = if (dark) 0xF0 else 0xEB
        val pressAlpha = if (dark) 0x80 else 0x66
        return base.copy(
            source = source,
            panelGlass = Color.argb(
                glassAlpha, Color.red(base.panelBg), Color.green(base.panelBg), Color.blue(base.panelBg),
            ),
            pressedFill = Color.argb(
                pressAlpha, Color.red(base.inputBg), Color.green(base.inputBg), Color.blue(base.inputBg),
            ),
        )
    }

    private fun isSystemDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private val LIGHT = FloatTheme(
        dark = false,
        panelBg = Color.parseColor("#FFFFFF"),           // neutral-bluish-00
        panelGlass = Color.TRANSPARENT,                  // 由 fromPreference 按同一 token 加 alpha
        border = Color.parseColor("#1F000000"),          // #0000001f
        primary = Color.parseColor("#0F1115"),           // neutral-bluish-1000
        secondary = Color.parseColor("#61666B"),         // neutral-bluish-700
        tertiary = Color.parseColor("#81858C"),          // neutral-bluish-600
        inputBg = Color.parseColor("#F9FAFB"),           // neutral-bluish-50
        inputBorder = Color.parseColor("#E1E5EE"),       // neutral-bluish-200
        pillFill = Color.TRANSPARENT,
        pressedFill = Color.TRANSPARENT,
        error = Color.parseColor("#B3261E"),
        source = "light",
    )

    private val DARK = FloatTheme(
        dark = true,
        panelBg = Color.parseColor("#2C2C2E"),           // neutral-bluish-850
        panelGlass = Color.TRANSPARENT,                  // 由 fromPreference 按同一 token 加 alpha
        border = Color.parseColor("#29FFFFFF"),          // #ffffff29
        primary = Color.parseColor("#F9FAFB"),           // neutral-bluish-50
        secondary = Color.parseColor("#CFD3D6"),         // neutral-bluish-300
        tertiary = Color.parseColor("#ADB2B8"),          // neutral-bluish-400
        inputBg = Color.parseColor("#232324"),           // neutral-bluish-875
        inputBorder = Color.parseColor("#353638"),       // neutral-bluish-800
        pillFill = Color.TRANSPARENT,
        pressedFill = Color.TRANSPARENT,
        error = Color.parseColor("#FFB4AB"),
        source = "dark",
    )

    private val PREFERENCE_KEYS = listOf("ui-theme.preference", "theme", "dsh_theme", "appearance")
}
