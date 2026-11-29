package com.docscan.offline.data

import android.content.Context
import com.docscan.offline.cv.ScanFilter

object AppSettings {
    private const val PREFS = "scanner_settings"
    private const val KEY_AUTO_CROP = "auto_crop"
    private const val KEY_AUTO_CAPTURE = "auto_capture"
    private const val KEY_DEFAULT_FILTER = "default_filter"
    private const val KEY_JPEG_QUALITY = "jpeg_quality"
    private const val KEY_STABILIZATION = "stabilization"
    private const val KEY_GRID_VIEW = "grid_view"

    fun isGridViewEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_GRID_VIEW, false)

    fun setGridViewEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_GRID_VIEW, enabled).apply()
    }

    fun isStabilizationEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_STABILIZATION, true)

    fun setStabilizationEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_STABILIZATION, enabled).apply()
    }

    fun isAutoCropEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CROP, true)

    fun setAutoCropEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_CROP, enabled).apply()
    }

    fun isAutoCaptureEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CAPTURE, false)

    fun setAutoCaptureEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_AUTO_CAPTURE, enabled).apply()
    }

    fun getDefaultFilter(context: Context): ScanFilter {
        val name = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DEFAULT_FILTER, ScanFilter.MAGIC_COLOR.name)
        return ScanFilter.entries.firstOrNull { it.name == name } ?: ScanFilter.MAGIC_COLOR
    }

    fun setDefaultFilter(context: Context, filter: ScanFilter) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DEFAULT_FILTER, filter.name).apply()
    }

    fun getJpegQuality(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_JPEG_QUALITY, 90)

    fun setJpegQuality(context: Context, quality: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_JPEG_QUALITY, quality.coerceIn(50, 98)).apply()
    }
}
