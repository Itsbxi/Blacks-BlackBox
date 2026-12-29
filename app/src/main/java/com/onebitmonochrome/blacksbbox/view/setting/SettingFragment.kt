package com.onebitmonochrome.blacksbbox.view.setting

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.Build
import androidx.core.content.FileProvider
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import top.niunaijun.blackbox.BlackBoxCore
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.app.AppFreezeManager
import com.onebitmonochrome.blacksbbox.app.AppManager
import com.onebitmonochrome.blacksbbox.util.Motion
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.gms.GmsManagerActivity
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingFragment : PreferenceFragmentCompat() {

    private val vpnPermissionResult =
            registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                val vpnPref =
                        findPreference<SwitchPreferenceCompat>("use_vpn_network")
                                ?: return@registerForActivityResult
                if (result.resultCode == android.app.Activity.RESULT_OK) {
                    AppManager.mBlackBoxLoader.invalidUseVpnNetwork(true)
                    vpnPref.isChecked = true
                    toast(R.string.restart_module)
                } else {
                    AppManager.mBlackBoxLoader.invalidUseVpnNetwork(false)
                    vpnPref.isChecked = false
                    toast("VPN permission denied")
                }
            }


    // ---- Orion bento settings hub (pastel cards, drag to reorder) ----
    private val hubDefault = listOf("look_feel","use_vpn_network","gms_manager","send_logs","about_owner","all")
    private fun hubOrder(): MutableList<String> {
        val sp = PreferenceManager.getDefaultSharedPreferences(requireContext())
        val saved = sp.getString("settings_hub_order", null)
            ?.split(",")?.filter { it in hubDefault }?.toMutableList()
        return if (saved != null && saved.size == hubDefault.size) saved else hubDefault.toMutableList()
    }
    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): android.view.View {
        val list = super.onCreateView(inflater, container, savedInstanceState)
        val ctx = requireContext()
        com.onebitmonochrome.blacksbbox.view.patch.LainUi.apply(ctx)
        val ui = com.onebitmonochrome.blacksbbox.view.patch.LainUi
        fun dp(v:Int)=ui.dp(ctx,v)
        val root = android.widget.LinearLayout(ctx).apply{
            orientation=android.widget.LinearLayout.VERTICAL
            background=ui.screenBackground(ctx) }
        val scroll = android.widget.ScrollView(ctx)
        val col = android.widget.LinearLayout(ctx).apply{
            orientation=android.widget.LinearLayout.VERTICAL
            setPadding(dp(16),dp(8),dp(16),dp(4)) }
        // Section header + Reset
        val head = android.widget.LinearLayout(ctx).apply{
            orientation=android.widget.LinearLayout.HORIZONTAL
            gravity=android.view.Gravity.CENTER_VERTICAL }
        val headTexts = android.widget.LinearLayout(ctx).apply{
            orientation=android.widget.LinearLayout.VERTICAL
            layoutParams=android.widget.LinearLayout.LayoutParams(0,android.view.ViewGroup.LayoutParams.WRAP_CONTENT,1f) }
        headTexts.addView(android.widget.TextView(ctx).apply{
            text="Everything else"; textSize=19f; setTextColor(ui.ACCENT)
            typeface=ui.font(ctx) })
        headTexts.addView(android.widget.TextView(ctx).apply{
            text="Long-press a card to move it"; textSize=13f; setTextColor(ui.MUTED)
            typeface=ui.font(ctx) })
        head.addView(headTexts)
        head.addView(android.widget.TextView(ctx).apply{
            text="Reset"; textSize=16f; setTextColor(ui.BLUE); typeface=ui.font(ctx)
            setPadding(dp(12),dp(8),dp(4),dp(8)); isClickable=true
            setOnClickListener{
                PreferenceManager.getDefaultSharedPreferences(ctx).edit()
                    .remove("settings_hub_order").apply()
                activity?.recreate() } })
        col.addView(head)
        val grid = android.widget.LinearLayout(ctx).apply{ orientation=android.widget.LinearLayout.VERTICAL }
        col.addView(grid)
        val meta = mapOf(
            "look_feel" to arrayOf("◉","Look & feel","Theme, font, motion and density"),
            "use_vpn_network" to arrayOf("◎","Network","Cloned VPN real TUN"),
            "gms_manager" to arrayOf("⬢","Google services","GMS manager"),
            "send_logs" to arrayOf("♫","Send logs","Share, copy or export logs"),
            "about_owner" to arrayOf("✿","About","Itsbxi on GitHub"),
            "all" to arrayOf("▦","All settings","Every option below"))
        var showList: () -> Unit = {}
        fun buildGrid(){
            grid.removeAllViews()
            val order = hubOrder()
            var i=0
            while(i<order.size){
                val row = android.widget.LinearLayout(ctx).apply{
                    orientation=android.widget.LinearLayout.HORIZONTAL
                    layoutParams=android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply{ topMargin=dp(12) } }
                for(j in 0..1){
                    if(i+j>=order.size) break
                    val key=order[i+j]; val m=meta[key]!!
                    val seed=hubDefault.indexOf(key)
                    val card = android.widget.LinearLayout(ctx).apply{
                        orientation=android.widget.LinearLayout.VERTICAL
                        background=ui.blobCard(ctx,seed,animated=true)
                        setPadding(dp(20),dp(20),dp(20),dp(20))
                        minimumHeight=dp(if(key=="look_feel")190 else 132)
                        layoutParams=android.widget.LinearLayout.LayoutParams(0,android.view.ViewGroup.LayoutParams.WRAP_CONTENT,1f).apply{
                            if(j==1) leftMargin=dp(12) }
                        isClickable=true; isLongClickable=true
                        tag=key
                    }
                    card.addView(android.widget.TextView(ctx).apply{
                        text=m[0]; textSize=20f; gravity=android.view.Gravity.CENTER
                        setTextColor(ui.pastelFg(seed)); background=ui.badge(ctx,seed,animated=true)
                        layoutParams=android.widget.LinearLayout.LayoutParams(dp(48),dp(48)) })
                    card.addView(android.widget.TextView(ctx).apply{
                        text=m[1]; textSize=23f; setTextColor(ui.pastelFg(seed))
                        typeface=ui.font(ctx); setPadding(0,dp(28),0,0) })
                    card.addView(android.widget.TextView(ctx).apply{
                        text=m[2]; textSize=13f; setTextColor(ui.pastelFg(seed))
                        alpha=0.75f; typeface=ui.font(ctx) })
                    if(key=="look_feel"){
                        val circles=android.widget.LinearLayout(ctx).apply{
                            orientation=android.widget.LinearLayout.HORIZONTAL; setPadding(0,dp(10),0,0) }
                        intArrayOf(ui.BLUE,0xFF5A5A6E.toInt(),0xFF4C7A34.toInt()).forEachIndexed{ci,c->
                            circles.addView(android.view.View(ctx).apply{
                                background=android.graphics.drawable.GradientDrawable().apply{
                                    shape=android.graphics.drawable.GradientDrawable.OVAL; setColor(c)
                                    setStroke(dp(2),android.graphics.Color.WHITE) }
                                layoutParams=android.widget.LinearLayout.LayoutParams(dp(26),dp(26)).apply{
                                    if(ci>0) leftMargin=-dp(7) } }) }
                        card.addView(circles)
                        card.addView(android.widget.TextView(ctx).apply{
                            text="Space Grotesk · Pastel"; textSize=13f
                            setTextColor(ui.pastelFg(seed)); typeface=ui.font(ctx)
                            setPadding(0,dp(8),0,0) })
                    }
                    ui.press(card)
                    card.setOnClickListener{
                        if(key=="all"){ showList() }
                        else findPreference<androidx.preference.Preference>(key)
                            ?.let{ p ->
                                if(p is SwitchPreferenceCompat){ com.onebitmonochrome.blacksbbox.util.LainSounds.play(ctx, if(p.isChecked) "toggle_off" else "toggle_on"); p.isChecked=!p.isChecked }
                                else p.onPreferenceClickListener?.onPreferenceClick(p) }
                    }
                    card.setOnLongClickListener{ v->
                        v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                        v.animate().scaleX(1.03f).scaleY(1.03f).setDuration(200L)
                            .setInterpolator(ui.spring).start()
                        if (android.os.Build.VERSION.SDK_INT >= 24)
                            v.startDragAndDrop(android.content.ClipData.newPlainText("hub",key),
                                android.view.View.DragShadowBuilder(v),key,0)
                        else @Suppress("DEPRECATION") v.startDrag(
                            android.content.ClipData.newPlainText("hub",key),
                            android.view.View.DragShadowBuilder(v),key,0)
                        true }
                    card.setOnDragListener{ v,e->
                        when(e.action){
                            android.view.DragEvent.ACTION_DROP -> {
                                val dragged=e.localState as? String
                                val target=v.tag as? String
                                if(dragged!=null&&target!=null&&dragged!=target){
                                    val o=hubOrder(); o.remove(dragged)
                                    o.add(o.indexOf(target),dragged)
                                    PreferenceManager.getDefaultSharedPreferences(ctx).edit()
                                        .putString("settings_hub_order",o.joinToString(",")).apply()
                                    buildGrid()
                                }; true }
                            else -> true } }
                    row.addView(card)
                    ui.enter(card,(i+j)*55L)
                }
                grid.addView(row); i+=2
            }
        }
        buildGrid()
        scroll.addView(col)
        // One surface at a time: hub cards OR the full preference
        // list. Splitting the screen between both (old weights)
        // looked like two glitching Settings pages overlapping.
        val listWrap = android.widget.LinearLayout(ctx).apply{
            orientation=android.widget.LinearLayout.VERTICAL
            visibility=android.view.View.GONE }
        val backRow = android.widget.TextView(ctx).apply{
            text="‹  Cards"; textSize=16f; setTextColor(ui.ACCENT)
            typeface=ui.font(ctx); setPadding(dp(20),dp(14),dp(20),dp(6))
            isClickable=true
            setOnClickListener{
                listWrap.visibility=android.view.View.GONE
                scroll.visibility=android.view.View.VISIBLE } }
        listWrap.addView(backRow)
        list?.let{
            it.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            listWrap.addView(it, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,0,1f)) }
        list?.let { ui.styleXmlTree(ctx, it) }
        // Pastel card rows + visible switches in the full list.
        listView?.let { rv ->
            rv.setPadding(dp(4), dp(4), dp(4), dp(24))
            rv.clipToPadding = false
            rv.addOnChildAttachStateChangeListener(object :
                androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: android.view.View) { try {
                    val pos = rv.getChildAdapterPosition(child)
                    val title = child.findViewById<android.widget.TextView>(android.R.id.title)
                    val summary = child.findViewById<android.widget.TextView>(android.R.id.summary)
                    val isCategory = summary == null &&
                        child.findViewById<android.view.View>(android.R.id.widget_frame) == null
                    if (isCategory) {
                        child.background = null
                        title?.setTextColor(ui.ACCENT)
                    } else {
                        child.background = ui.blobCard(ctx, if (pos >= 0) pos else 0)
                        title?.setTextColor(ui.TEXT)
                        summary?.setTextColor(ui.MUTED)
                        (child.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { lp ->
                            lp.setMargins(dp(12), dp(6), dp(12), dp(6))
                            child.layoutParams = lp
                        }
                        child.setPadding(dp(18), dp(14), dp(14), dp(14))
                    }
                    // Guarantee the switch is present and sized: fixed
                    // widget frame on the right, switch visible inside it.
                    // If AndroidX ever fails to inflate the widget, add
                    // one bound to the preference at this position.
                    val frame = child.findViewById<android.view.ViewGroup>(android.R.id.widget_frame)
                    frame?.let { f ->
                        f.visibility = android.view.View.VISIBLE
                        f.layoutParams = f.layoutParams.apply {
                            width = dp(72); height = dp(48) }
                        var sw = f.findViewById<android.view.View>(android.R.id.switch_widget)
                        if (sw == null && pos >= 0) {
                            val pref = (rv.adapter as? androidx.preference.PreferenceGroupAdapter)
                                ?.getItem(pos) as? SwitchPreferenceCompat
                            if (pref != null) {
                                val created = androidx.appcompat.widget.SwitchCompat(ctx).apply {
                                    id = android.R.id.switch_widget
                                    isChecked = pref.isChecked
                                    isClickable = false
                                    isFocusable = false
                                }
                                f.addView(created, android.widget.FrameLayout.LayoutParams(
                                    dp(64), dp(40), android.view.Gravity.CENTER))
                                sw = created
                            }
                        }
                        sw?.let { w ->
                            w.visibility = android.view.View.VISIBLE
                            w.alpha = 1f
                            w.minimumWidth = dp(64)
                            w.minimumHeight = dp(40)
                            w.layoutParams = w.layoutParams.apply {
                                width = dp(64); height = dp(40) }
                        }
                    }
                    ui.styleXmlTree(ctx, child)
                    } catch (_: Throwable) {}
                }
                override fun onChildViewDetachedFromWindow(child: android.view.View) {}
            })
        }
        showList = {
            scroll.visibility=android.view.View.GONE
            listWrap.visibility=android.view.View.VISIBLE
            ui.enter(listWrap, 0L) }
        root.addView(scroll, android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
        root.addView(listWrap, android.widget.LinearLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,0,1f))
        return root
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.setting, rootKey)
        // Colored squircle icon badge on every row.
        run {
            val ui = com.onebitmonochrome.blacksbbox.view.patch.LainUi
            val keys = listOf("gms_manager","root_hide","daemon_enable","use_vpn_network",
                "disable_flag_secure","look_feel","host_signing_fallback",
                "freeze_app_instantly","send_logs","about_owner")
            keys.forEachIndexed { i, k ->
                try { findPreference<Preference>(k)?.icon = ui.badge(requireContext(), i) } catch (_: Throwable) {}
            }
        }

        initGms()

        initLookFeel()

        initHostSigningFallback()
        initInstantFreezeButton()


        invalidHideState {
            val rootHidePreference: Preference = (findPreference("root_hide")!!)
            val hideRoot = AppManager.mBlackBoxLoader.hideRoot()
            rootHidePreference.setDefaultValue(hideRoot)
            rootHidePreference
        }

        invalidHideState {
            val daemonPreference: Preference = (findPreference("daemon_enable")!!)
            val mDaemonEnable = AppManager.mBlackBoxLoader.daemonEnable()
            daemonPreference.setDefaultValue(mDaemonEnable)
            daemonPreference
        }

        invalidHideState {
            val vpnPreference: SwitchPreferenceCompat = (findPreference("use_vpn_network")!!)
            val mUseVpnNetwork = AppManager.mBlackBoxLoader.useVpnNetwork()
            vpnPreference.setDefaultValue(mUseVpnNetwork)
            vpnPreference.isChecked = mUseVpnNetwork
            vpnPreference
        }

        invalidHideState {
            val disableFlagSecurePreference: Preference = (findPreference("disable_flag_secure")!!)
            val mDisableFlagSecure = AppManager.mBlackBoxLoader.disableFlagSecure()
            disableFlagSecurePreference.setDefaultValue(mDisableFlagSecure)
            disableFlagSecurePreference
        }

        initSendLogs()
        initAboutLinks()
    }

    private fun initHostSigningFallback() {
        val pref = findPreference<SwitchPreferenceCompat>("host_signing_fallback") ?: return

        // Ensure UI reflects persisted value.
        try {
            val sp = PreferenceManager.getDefaultSharedPreferences(requireContext())
            pref.isChecked = sp.getBoolean(pref.key, false)
        } catch (_: Exception) {
        }

        var programmaticChange = false
        pref.setOnPreferenceChangeListener { _, newValue ->
            if (programmaticChange) {
                return@setOnPreferenceChangeListener true
            }

            val enable = (newValue == true)
            if (!enable) {
                toast(R.string.restart_module)
                return@setOnPreferenceChangeListener true
            }

            AlertDialog.Builder(requireContext())
                .setTitle(R.string.host_signing_fallback_dialog_title)
                .setMessage(R.string.host_signing_fallback_dialog_message)
                .setPositiveButton(R.string.enable) { _, _ ->
                    programmaticChange = true
                    try {
                        pref.isChecked = true
                    } finally {
                        programmaticChange = false
                    }
                    toast(R.string.restart_module)
                }
                .setNegativeButton(R.string.cancel) { _, _ ->
                    programmaticChange = true
                    try {
                        pref.isChecked = false
                    } finally {
                        programmaticChange = false
                    }
                }
                .show()

            // Cancel immediate enabling; we'll apply it if the user confirms.
            false
        }
    }

    private fun initInstantFreezeButton() {
        val pref = findPreference<SwitchPreferenceCompat>("freeze_app_instantly") ?: return
        pref.isChecked = AppFreezeManager.isInstantFreezeButtonEnabled()

        var programmaticChange = false
        pref.setOnPreferenceChangeListener { _, newValue ->
            if (programmaticChange) {
                return@setOnPreferenceChangeListener true
            }

            val enable = (newValue == true)
            if (!enable) {
                AppFreezeManager.setInstantFreezeButtonEnabled(false)
                return@setOnPreferenceChangeListener true
            }

            AlertDialog.Builder(requireContext())
                    .setTitle(R.string.freeze_app_instantly_dialog_title)
                    .setMessage(R.string.freeze_app_instantly_dialog_message)
                    .setPositiveButton(R.string.enable) { _, _ ->
                        AppFreezeManager.setInstantFreezeButtonEnabled(true)
                        programmaticChange = true
                        try {
                            pref.isChecked = true
                        } finally {
                            programmaticChange = false
                        }
                    }
                    .setNegativeButton(R.string.cancel) { _, _ ->
                        programmaticChange = true
                        try {
                            pref.isChecked = false
                        } finally {
                            programmaticChange = false
                        }
                    }
                    .show()

            false
        }
    }

    private fun initLookFeel() {
        val pref = findPreference<Preference>("look_feel") ?: return
        try {
            val sp = PreferenceManager.getDefaultSharedPreferences(requireContext())
            pref.summary = when (sp.getString("ui_theme", "orion_light")) {
                "orion_light" -> "Lain Light · shapes, motion and density"
                "orion_dusk" -> "Lain Dusk · shapes, motion and density"
                "orion_dark" -> "Lain Dark · shapes, motion and density"
                "orion_oled" -> "Lain OLED · shapes, motion and density"
                else -> "Material You auto · shapes, motion and density"
            }
        } catch (_: Exception) { }
        pref.setOnPreferenceClickListener {
            LookFeelActivity.start(requireContext()); true
        }
    }

    @Suppress("unused")
    private fun initThemeMode() {
        val themePref = findPreference<ListPreference>("theme_mode") ?: return

        // Reflect the persisted value (migrating the old dark_mode boolean).
        try {
            val sp = PreferenceManager.getDefaultSharedPreferences(requireContext())
            val stored = sp.getString("theme_mode", null)
                ?: if (sp.contains("dark_mode")) {
                    if (sp.getBoolean("dark_mode", false)) "dark" else "light"
                } else {
                    "auto"
                }
            themePref.value = stored
        } catch (_: Exception) {
        }

        themePref.setOnPreferenceChangeListener { _, newValue ->
            val mode = when (newValue?.toString()) {
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            val act = activity
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                if (AppCompatDelegate.getDefaultNightMode() != mode)
                    AppCompatDelegate.setDefaultNightMode(mode)
                else act.recreate()
            }
            true
        }
    }

    private fun initUiTheme() {
        val pref = findPreference<ListPreference>("ui_theme") ?: return
        pref.setOnPreferenceChangeListener { _, newValue ->
            val v = newValue?.toString() ?: "material"
            // Orion palettes pin light/dark; Material returns to theme_mode.
            val mode = when (v) {
                "orion_light" -> AppCompatDelegate.MODE_NIGHT_NO
                "orion_dusk", "orion_dark", "orion_oled" ->
                    AppCompatDelegate.MODE_NIGHT_YES
                else -> when (PreferenceManager.getDefaultSharedPreferences(requireContext())
                        .getString("theme_mode", "auto")) {
                    "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                    "light" -> AppCompatDelegate.MODE_NIGHT_NO
                    else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                }
            }
            val act = activity
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                if (AppCompatDelegate.getDefaultNightMode() != mode)
                    AppCompatDelegate.setDefaultNightMode(mode)
                else act.recreate()
            }
            true
        }
    }

    private fun initGms() {
        val gmsManagerPreference: Preference = (findPreference("gms_manager")!!)

        if (BlackBoxCore.get().isSupportGms) {

            gmsManagerPreference.setOnPreferenceClickListener {
                GmsManagerActivity.start(requireContext())
                true
            }
        } else {
            gmsManagerPreference.summary = getString(R.string.no_gms)
            gmsManagerPreference.isEnabled = false
        }
    }

    private fun invalidHideState(block: () -> Preference) {
        val pref = block()
        pref.setOnPreferenceChangeListener { preference, newValue ->
            val tmpHide = (newValue == true)
            when (preference.key) {
                "root_hide" -> {

                    AppManager.mBlackBoxLoader.invalidHideRoot(tmpHide)
                }
                "daemon_enable" -> {
                    AppManager.mBlackBoxLoader.invalidDaemonEnable(tmpHide)
                }
                "use_vpn_network" -> {

                    val enableVpn = tmpHide
                    if (!enableVpn) {
                        AppManager.mBlackBoxLoader.invalidUseVpnNetwork(false)
                        toast(R.string.cloned_vpn_disabled)
                        return@setOnPreferenceChangeListener true
                    }

                    val vpnIntent = VpnService.prepare(requireContext())
                    if (vpnIntent == null) {
                        AppManager.mBlackBoxLoader.invalidUseVpnNetwork(true)
                        toast(R.string.restart_module)
                        return@setOnPreferenceChangeListener true
                    }

                    vpnPermissionResult.launch(vpnIntent)
                    return@setOnPreferenceChangeListener false
                }
                "disable_flag_secure" -> {
                    AppManager.mBlackBoxLoader.invalidDisableFlagSecure(tmpHide)
                }
            }

            toast(R.string.restart_module)
            return@setOnPreferenceChangeListener true
        }
    }
    private fun initSendLogs() {
        val sendLogsPreference: Preference? = findPreference("send_logs")
        sendLogsPreference?.setOnPreferenceClickListener {
            it.isEnabled = false
            toast(R.string.share_logs_preparing)
            val appContext = requireContext().applicationContext
            Thread {
                try {
                    val logFile = buildShareableLogFile(appContext)
                    activity?.runOnUiThread {
                        sendLogsPreference.isEnabled = true
                        // Fragment may be detached by now; sharing
                        // via requireContext() would crash.
                        if (isAdded) shareLogFile(logFile)
                    }
                } catch (_: Exception) {
                    activity?.runOnUiThread {
                        sendLogsPreference.isEnabled = true
                        if (isAdded) toast(R.string.share_logs_failed)
                    }
                }
            }.start()
            true
        }
    }

    private fun initAboutLinks() {
        val linkMap = mapOf(
            "about_owner" to "https://github.com/Itsbxi"
        )

        for ((key, url) in linkMap) {
            findPreference<Preference>(key)?.setOnPreferenceClickListener {
                openLink(url)
                true
            }
        }

    }

    private fun openLink(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            toast(R.string.share_logs_failed)
        }
    }

    private fun buildShareableLogFile(context: android.content.Context): File {
        val outDir = File(context.cacheDir, "shared_logs")
        if (!outDir.exists()) {
            outDir.mkdirs()
        }

        val fileName = "blackbox_log_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.txt"
        val outFile = File(outDir, fileName)
        FileOutputStream(outFile).use { fos ->
            val header = buildString {
                append("Caption: Manual Log Share from Settings\n\n")
                append(getDeviceInfoString())
                append("\n\n--- LOGCAT ---\n")
            }
            fos.write(header.toByteArray(StandardCharsets.UTF_8))

            val process = Runtime.getRuntime().exec("logcat -d -v threadtime")
            process.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val len = input.read(buffer)
                    if (len <= 0) break
                    fos.write(buffer, 0, len)
                }
            }
            process.waitFor()
        }
        return outFile
    }

    private fun shareLogFile(file: File) {
        val context = requireContext()
        val authority = context.packageName + ".fileprovider"
        val uri = FileProvider.getUriForFile(context, authority, file)

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Blacks BlackBox debug logs")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(sendIntent, getString(R.string.share_logs_chooser_title)))
    }

    private fun getDeviceInfoString(): String {
        return buildString {
            append("DEVICE INFORMATION\n")
            append("------------------\n")
            append("Android Version: ").append(Build.VERSION.RELEASE).append("\n")
            append("SDK Level: ").append(Build.VERSION.SDK_INT).append("\n")
            append("Build ID: ").append(Build.ID).append("\n")
            append("Build Display: ").append(Build.DISPLAY).append("\n")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                append("Security Patch: ").append(Build.VERSION.SECURITY_PATCH).append("\n")
            }
            append("Manufacturer: ").append(Build.MANUFACTURER).append("\n")
            append("Brand: ").append(Build.BRAND).append("\n")
            append("Model: ").append(Build.MODEL).append("\n")
            append("Device: ").append(Build.DEVICE).append("\n")
            append("Product: ").append(Build.PRODUCT).append("\n")
            append("Board: ").append(Build.BOARD).append("\n")
            append("Hardware: ").append(Build.HARDWARE).append("\n")
            append("Supported ABIs: ").append(Build.SUPPORTED_ABIS.joinToString()).append("\n")
        }
    }
}
