package com.onebitmonochrome.blacksbbox.view.base

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import com.onebitmonochrome.blacksbbox.view.patch.LainUi
import com.onebitmonochrome.blacksbbox.view.ui.AnimatedDotsDrawable

open class BaseActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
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

    override fun onResume() {
        super.onResume()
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
        val dots = AnimatedDotsDrawable(LainUi.TEXT, resources.displayMetrics.density)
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
