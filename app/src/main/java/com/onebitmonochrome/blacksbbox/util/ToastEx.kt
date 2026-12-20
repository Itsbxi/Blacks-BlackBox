package com.onebitmonochrome.blacksbbox.util

import android.content.Context
import android.widget.Toast
import androidx.annotation.StringRes
import com.onebitmonochrome.blacksbbox.app.App


var toastImpl:Toast? = null

fun Context.toast(msg:String){
    toastImpl?.cancel()
    // applicationContext: toastImpl is static, so an Activity context
    // here would leak that activity until the next toast.
    toastImpl = Toast.makeText(applicationContext,msg,Toast.LENGTH_SHORT)
    toastImpl?.show()
}

fun toast(msg: String){
    App.getContext().toast(msg)
}

fun toast(@StringRes msgID:Int){
    toast(getString(msgID))
}