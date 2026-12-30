package com.notice.android.ui

import android.view.View
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** 测试用:给某个 View 派发一组顶部/底部系统栏 inset。 */
object ViewCompatDispatch {
    fun dispatchTopBottom(view: View, top: Int, bottom: Int) {
        ViewCompat.dispatchApplyWindowInsets(
            view,
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, top, 0, bottom))
                .build(),
        )
    }
}
