package com.onebitmonochrome.blacksbbox.view.base

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.fragment.app.DialogFragment
import com.onebitmonochrome.blacksbbox.R

/**
 * Material You loading indicator: tonal M3 card with a circular progress
 * indicator, following the auto light/dark dynamic-color theme. Replaces
 * the old CatLoadingView animation.
 */
abstract class LoadingActivity : BaseActivity() {

    private var loadingDialog: LoadingDialogFragment? = null

    fun showLoading() {
        if (loadingDialog?.isAdded == true) return
        val dialog = LoadingDialogFragment()
        loadingDialog = dialog
        dialog.isCancelable = false
        dialog.show(supportFragmentManager, "loading")
        supportFragmentManager.executePendingTransactions()
        dialog.dialog?.setOnKeyListener { _, keyCode, _ ->
            keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_ESCAPE
        }
    }

    fun hideLoading() {
        loadingDialog?.dismissAllowingStateLoss()
        loadingDialog = null
    }

    class LoadingDialogFragment : DialogFragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
        ): View {
            dialog?.window?.requestFeature(Window.FEATURE_NO_TITLE)
            dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val view = inflater.inflate(R.layout.dialog_loading, container, false)
            view.alpha = 0f
            view.scaleX = 0.92f
            view.scaleY = 0.92f
            view.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220)
                .start()
            return view
        }
    }
}
