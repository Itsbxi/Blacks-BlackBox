package com.onebitmonochrome.blacksbbox.view.base

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.onebitmonochrome.blacksbbox.view.patch.LainUi
import com.onebitmonochrome.blacksbbox.view.ui.AnimatedDotsDrawable

open class BaseActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        // Look & feel font size.
        try {
            val pct = androidx.preference.PreferenceManager
                .getDefaultSharedPreferences(newBase)
                .getInt("font_size_pct", 100)
            if (pct != 100) {
                val cfg = android.content.res.Configuration(
                    newBase.resources.configuration)
                cfg.fontScale = pct / 100f
                super.attachBaseContext(
                    newBase.createConfigurationContext(cfg))
                return
            }
        } catch (_: Exception) { }
        super.attachBaseContext(newBase)
    }

    private fun applyFullScreenPref() {
        try {
            val full = androidx.preference.PreferenceManager
                .getDefaultSharedPreferences(this)
                .getBoolean("full_screen", false)
            val controller = androidx.core.view.WindowCompat
                .getInsetsController(window, window.decorView)
            if (full) {
                controller.hide(
                    androidx.core.view.WindowInsetsCompat.Type.statusBars())
                controller.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat
                        .BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(
                    androidx.core.view.WindowInsetsCompat.Type.statusBars())
            }
        } catch (_: Exception) { }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Lain variant + palette overlay before any inflation, so XML,
        // preference, dialog and sheet screens recolor with Look & feel.
        try {
            for (res in LainUi.overlayRes(this)) theme.applyStyle(res, true)
        } catch (_: Exception) { }
        super.onCreate(savedInstanceState)
        // Never inherit a faded/scaled decor from a theme-change animation:
        // that was the black-screen bug after switching themes.
        window.decorView.animate().cancel()
        window.decorView.alpha = 1f
        window.decorView.scaleX = 1f
        window.decorView.scaleY = 1f
        LainUi.apply(this)
        window.setBackgroundDrawable(ColorDrawable(LainUi.BG))
    }

    override fun setContentView(view: android.view.View) {
        super.setContentView(view)
        styleContent()
    }
    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        styleContent()
    }
    override fun setContentView(view: android.view.View,
            params: android.view.ViewGroup.LayoutParams?) {
        super.setContentView(view, params)
        styleContent()
    }
    private fun styleContent() {
        try {
            window.decorView.post {
                LainUi.styleXmlTree(this, window.decorView)
            }
        } catch (_: Exception) { }
    }

    override fun onResume() {
        super.onResume()
        styleContent()
        applyFullScreenPref()
        window.decorView.alpha = 1f
        window.decorView.scaleX = 1f
        window.decorView.scaleY = 1f
    }

    protected fun initToolbar(toolbar: Toolbar,title:Int, showBack: Boolean = false, onBack: (() -> Unit)? = null) {
        setSupportActionBar(toolbar)
        toolbar.setTitle(title)
        LainUi.apply(this)
        toolbar.setBackgroundColor(Color.TRANSPARENT)
        toolbar.setTitleTextColor(LainUi.TEXT)
        toolbar.setSubtitleTextColor(LainUi.MUTED)
        // Visible animated three-dot overflow on every toolbar.
        val dots = AnimatedDotsDrawable(LainUi.onBg, resources.displayMetrics.density)
        toolbar.overflowIcon = dots
        toolbar.tag = dots
        if (showBack) {
            supportActionBar?.let {
                it.setDisplayHomeAsUpEnabled(true)
                toolbar.setNavigationOnClickListener {
                    if (onBack != null) {
                        onBack()
                    }
                    finish()
                }
            }
        }
    }

    protected fun currentUserID():Int{
        return intent.getIntExtra("userID", 0)
    }
}
