package top.yuxingyizhou.reader

import android.content.SharedPreferences

internal data class TypographyOptions(val article: Boolean, val size: Float, val spacing: Float,
                                      val paper: String, val curl: Boolean) {
    val sizeRange get() = if (article) 15f..27f else .8f..2f
    val lines get() = if (article) 1.3f..2.1f else 1.2f..2.2f

    fun save(prefs: SharedPreferences) {
        val editor = prefs.edit().putFloat("size", size.coerceIn(sizeRange))
            .putFloat("spacing", spacing.coerceIn(lines)).putString(if (article) "tone" else "paper", paper)
        if (!article) editor.putBoolean("curl", curl)
        editor.apply()
    }

    companion object {
        fun read(prefs: SharedPreferences, article: Boolean): TypographyOptions {
            val name = prefs.getString(if (article) "tone" else "paper", null)
            val options = TypographyOptions(article, prefs.getFloat("size", if (article) 19f else 1.15f),
                prefs.getFloat("spacing", if (article) 1.6f else 1.65f),
                name?.takeIf { it in setOf("WARM", "WHITE", "NIGHT") } ?: "WARM", prefs.getBoolean("curl", true))
            return options.copy(size = options.size.coerceIn(options.sizeRange), spacing = options.spacing.coerceIn(options.lines))
        }
    }
}
