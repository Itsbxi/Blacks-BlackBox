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
import com.onebitmonochrome.blacksbbox.util.Motion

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
        val dialog = loadingDialog ?: return
        loadingDialog = null
        val view = dialog.view
        if (view != null && Motion.animationsEnabled(this) && dialog.isAdded) {
            view.animate().cancel()
            view.animate()
                .alpha(0f)
                .scaleX(0.94f)
                .scaleY(0.94f)
                .setDuration(160L)
                .setInterpolator(Motion.emphasizedAccelerate)
                .withEndAction { dialog.dismissAllowingStateLoss() }
                .start()
        } else {
            dialog.dismissAllowingStateLoss()
        }
    }

    class LoadingDialogFragment : DialogFragment() {
        override fun onCreateView(
            inflater: LayoutInflater,
            container: ViewGroup?,
            savedInstanceState: Bundle?
        ): View {
            dialog?.window?.requestFeature(Window.FEATURE_NO_TITLE)
            dialog?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            dialog?.window?.attributes?.windowAnimations = R.style.Motion_Dialog
            val view = inflater.inflate(R.layout.dialog_loading, container, false)
            if (Motion.animationsEnabled(requireContext())) {
                view.alpha = 0f
                view.scaleX = 0.9f
                view.scaleY = 0.9f
                view.translationY = 24f
                view.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(Motion.DURATION_MEDIUM)
                    .setInterpolator(Motion.emphasizedDecelerate)
                    .start()
            }
            return view
        }

        override fun onDestroyView() {
            view?.animate()?.cancel()
            super.onDestroyView()
        }
    }
}
