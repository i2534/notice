package com.notice.android.ui.theme

import androidx.appcompat.app.AppCompatDelegate
import com.notice.android.ui.ThemeMode

/**
 * 三模式主题控制器:把 [ThemeMode](Task 3) 映射为 AppCompatDelegate 夜间模式。
 *
 * 前提(M1):应用须用 AppCompat 主题(Theme.AppCompat.DayNight.NoActionBar)
 * 且 Activity 继承 AppCompatActivity,setDefaultNightMode 才生效。
 */
class ThemeController {
    fun apply(mode: ThemeMode) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }
}
