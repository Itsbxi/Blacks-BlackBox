package com.onebitmonochrome.blacksbbox.view.modules

import android.app.AlertDialog
import android.app.ProgressDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityXpBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.xposed.ModuleManager

class LSPosedModulesActivity : BaseActivity() {
    private val binding: ActivityXpBinding by inflate()
    private lateinit var adapter: ModuleAdapter
    private var pendingExportText = ""

    private val importApk = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val progress = ProgressDialog(this).apply {
            setProgressStyle(ProgressDialog.STYLE_SPINNER)
            setMessage(getString(R.string.module_importing))
            setCancelable(false)
        }
        progress.show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { ModuleManager.importModule(it) }
                        ?: throw IllegalStateException("Unable to open the selected APK")
                }
                refresh()
                Toast.makeText(this@LSPosedModulesActivity, "Module imported", Toast.LENGTH_SHORT).show()
            } catch (t: Exception) {
                Toast.makeText(this@LSPosedModulesActivity, "Import failed: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                progress.dismiss()
            }
        }
    }

    private val exportLogs = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri -> if (uri != null) saveText(uri, pendingExportText, "Module logs exported") }

    private val exportBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                try {
                    val json = withContext(Dispatchers.IO) { ModuleManager.createBackupJson() }
                    saveText(uri, json, "Module settings backup exported")
                } catch (e: Exception) {
                    Toast.makeText(this@LSPosedModulesActivity, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val importBackup = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            lifecycleScope.launch {
                try {
                    val restored = withContext(Dispatchers.IO) {
                        val json = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: throw IllegalStateException("Unable to open the selected backup")
                        ModuleManager.restoreBackupJson(json)
                    }
                    refresh()
                    Toast.makeText(
                        this@LSPosedModulesActivity,
                        "Restored settings for $restored installed module(s)",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(this@LSPosedModulesActivity, "Restore failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.modules_lsposed, true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = ModuleAdapter(
            onToggle = { info, enabled ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            ModuleManager.setEnabled(info.packageName, enabled)
                        }
                    } catch (e: Exception) {
                        Toast.makeText(this@LSPosedModulesActivity, "Could not update module state: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                    refresh()
                }
            },
            onScope = ::showScope,
            onRemove = ::removeModule,
            onLogs = ::showLogs
        )
        binding.recyclerView.adapter = adapter
        binding.fab.setOnClickListener { importApk.launch(arrayOf("application/vnd.android.package-archive")) }
        binding.fab.contentDescription = getString(R.string.module_import)
        binding.logsButton.setOnClickListener { showLogs() }
        binding.backupButton.setOnClickListener { exportBackup.launch("lsposed-module-settings.json") }
        binding.restoreButton.setOnClickListener {
            importBackup.launch(arrayOf("application/json", "text/*"))
        }
        refresh()
    }

    private fun saveText(uri: Uri, text: String, message: String) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(text) }
                        ?: throw IllegalStateException("Unable to open the selected output file")
                }
                Toast.makeText(this@LSPosedModulesActivity, message, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this@LSPosedModulesActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A module cloned/imported while this screen was in the back
        // stack must show up when returning to it.
        if (::adapter.isInitialized) refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            try {
                val modules = withContext(Dispatchers.IO) {
                    // Surface module APKs whose record was lost (failed import)
                    ModuleManager.recoverImportedModules()
                    // Register cloned guest apps that are modules but
                    // were missed at clone time, so they appear here
                    // without a manual import
                    ModuleManager.registerInstalledGuestModules()
                    ModuleManager.getModules()
                }
                adapter.submit(ArrayList(modules))
                binding.emptyView.visibility = if (modules.isEmpty()) View.VISIBLE else View.GONE
                binding.recyclerView.visibility = if (modules.isEmpty()) View.GONE else View.VISIBLE
            } catch (e: Exception) {
                Toast.makeText(this@LSPosedModulesActivity, "Could not load modules: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun removeModule(info: ModuleManager.ModuleInfo) {
        AlertDialog.Builder(this)
            .setTitle(R.string.module_remove)
            .setMessage(info.name)
            .setPositiveButton(R.string.done) { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { ModuleManager.removeModule(info.packageName) }
                        refresh()
                    } catch (e: Exception) {
                        Toast.makeText(this@LSPosedModulesActivity, "Could not remove module: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLogs() {
        lifecycleScope.launch {
            try {
                val logs = withContext(Dispatchers.IO) { ModuleManager.getLogs() }
                val filter = EditText(this@LSPosedModulesActivity).apply {
                    hint = getString(R.string.module_filter_logs)
                    setSingleLine(true)
                }
                val logText = TextView(this@LSPosedModulesActivity).apply {
                    setTextIsSelectable(true)
                    setPadding(16, 8, 16, 8)
                }
                val scroll = ScrollView(this@LSPosedModulesActivity).apply {
                    addView(logText)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (resources.displayMetrics.density * 360).toInt()
                    )
                }
                var displayedLogs = logs.joinToString("\n").ifEmpty { getString(R.string.module_no_logs) }
                fun render(query: String) {
                    displayedLogs = logs.filter { it.contains(query, ignoreCase = true) }
                        .joinToString("\n").ifEmpty { getString(R.string.module_no_matching_logs) }
                    logText.text = displayedLogs
                }
                val content = LinearLayout(this@LSPosedModulesActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(16, 8, 16, 0)
                    addView(filter)
                    addView(scroll)
                }
                filter.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        render(s?.toString().orEmpty())
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
                logText.text = displayedLogs
                val dialog = AlertDialog.Builder(this@LSPosedModulesActivity)
                    .setTitle(R.string.module_logs)
                    .setView(content)
                    .setNegativeButton(R.string.done, null)
                    .setNeutralButton(R.string.module_copy_logs, null)
                    .setPositiveButton(R.string.module_export_logs, null)
                    .create()
                dialog.setOnShowListener {
                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Module logs", displayedLogs))
                        Toast.makeText(this@LSPosedModulesActivity, R.string.module_logs_copied, Toast.LENGTH_SHORT).show()
                    }
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        pendingExportText = displayedLogs
                        exportLogs.launch("lsposed-module-logs.txt")
                    }
                }
                dialog.show()
            } catch (e: Exception) {
                Toast.makeText(this@LSPosedModulesActivity, "Could not load module logs: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showScope(info: ModuleManager.ModuleInfo) {
        lifecycleScope.launch {
            val targets = try {
                withContext(Dispatchers.IO) {
                    val result = mutableListOf<ScopeTarget>()
                    for (user in BlackBoxCore.get().users) {
                        for (app in BlackBoxCore.get().getInstalledApplications(0, user.id)) {
                            result.add(
                                ScopeTarget(
                                    userId = user.id,
                                    packageName = app.packageName,
                                    label = "User ${user.id} • ${app.loadLabel(packageManager)} (${app.packageName})",
                                    enabled = ModuleManager.isScopedForApplication(
                                        info.packageName, app.packageName, user.id
                                    )
                                )
                            )
                        }
                    }
                    result.sortedBy { it.label.lowercase() }
                }
            } catch (e: Exception) {
                Toast.makeText(this@LSPosedModulesActivity, "Could not load module scope: ${e.message}", Toast.LENGTH_LONG).show()
                return@launch
            }
            val labels = targets.map { it.label }.toTypedArray()
            val checked = BooleanArray(targets.size) { index -> targets[index].enabled }
            val dialog = AlertDialog.Builder(this@LSPosedModulesActivity)
                .setTitle(R.string.module_scope)
                .setMultiChoiceItems(labels, checked) { _, index, value -> checked[index] = value }
                .setPositiveButton(R.string.done) { _, _ ->
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                targets.forEachIndexed { index, target ->
                                    ModuleManager.setScopeForApplication(
                                        info.packageName,
                                        target.packageName,
                                        target.userId,
                                        checked[index]
                                    )
                                }
                            }
                            refresh()
                        } catch (e: Exception) {
                            Toast.makeText(this@LSPosedModulesActivity, "Could not save module scope: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.module_restart_selected, null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    val selected = targets.filterIndexed { index, _ -> checked[index] }
                    if (selected.isEmpty()) {
                        Toast.makeText(this@LSPosedModulesActivity, R.string.module_select_apps_to_restart, Toast.LENGTH_SHORT).show()
                    } else {
                        lifecycleScope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    selected.forEach { target ->
                                        BlackBoxCore.getBActivityManager()
                                            .restartApp(target.packageName, target.userId)
                                    }
                                }
                                Toast.makeText(
                                    this@LSPosedModulesActivity,
                                    getString(R.string.module_restart_requested, selected.size),
                                    Toast.LENGTH_SHORT
                                ).show()
                                dialog.dismiss()
                            } catch (e: Exception) {
                                Toast.makeText(
                                    this@LSPosedModulesActivity,
                                    "Could not restart selected apps: ${e.message}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
            dialog.show()
        }
    }

    private data class ScopeTarget(
        val userId: Int,
        val packageName: String,
        val label: String,
        val enabled: Boolean
    )

    companion object {
        fun start(context: Context, userId: Int) {
            val intent = Intent(context, LSPosedModulesActivity::class.java)
            intent.putExtra("userID", userId)
            context.startActivity(intent)
        }
    }

    private class ModuleAdapter(
        private val onToggle: (ModuleManager.ModuleInfo, Boolean) -> Unit,
        private val onScope: (ModuleManager.ModuleInfo) -> Unit,
        private val onRemove: (ModuleManager.ModuleInfo) -> Unit,
        private val onLogs: () -> Unit
    ) : RecyclerView.Adapter<ModuleAdapter.Holder>() {
        private val items = mutableListOf<ModuleManager.ModuleInfo>()

        fun submit(values: List<ModuleManager.ModuleInfo>) {
            items.clear()
            items.addAll(values)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, type: Int): Holder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_xp, parent, false)
            return Holder(view)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val info = items[position]
            holder.name.text = info.name
            holder.icon.setImageDrawable(loadModuleIcon(holder.itemView.context, info))
            holder.desc.text = buildString {
                val api = when {
                    info.format == "legacy" && info.legacyMinVersion >= 0 ->
                        "Legacy Xposed (min API ${info.legacyMinVersion})"
                    info.format == "legacy" -> "Legacy Xposed"
                    info.apiLevel >= 0 -> "API ${info.apiLevel}"
                    else -> "legacy API"
                }
                append("$api • ${info.version}\n${info.description.ifBlank { info.packageName }} • ${info.scopes.size} scoped app(s)")
                if (info.lastLoadStatus.isNotBlank()) append("\n${info.lastLoadStatus}")
                if (info.failureReason.isNotBlank()) append("\n${info.failureReason}")
            }
            // Clear the recycled listener first, or setting isChecked would
            // fire the previous module's toggle.
            holder.enable.setOnCheckedChangeListener(null)
            holder.enable.isChecked = info.enabled
            holder.enable.setOnCheckedChangeListener { _, checked -> onToggle(info, checked) }
            holder.itemView.setOnLongClickListener {
                AlertDialog.Builder(holder.itemView.context)
                    .setTitle(info.name)
                    .setItems(arrayOf(
                        holder.itemView.context.getString(R.string.module_scope),
                        holder.itemView.context.getString(R.string.module_logs),
                        holder.itemView.context.getString(R.string.module_remove)
                    )) { _, index ->
                        when (index) {
                            0 -> onScope(info)
                            1 -> onLogs()
                            2 -> onRemove(info)
                        }
                    }.show()
                true
            }
        }

        private val iconCache = mutableMapOf<String, android.graphics.drawable.Drawable?>()

        private fun loadModuleIcon(
            context: Context,
            info: ModuleManager.ModuleInfo
        ): android.graphics.drawable.Drawable? {
            if (iconCache.containsKey(info.packageName)) return iconCache[info.packageName]
            val icon = try {
                val pm = context.packageManager
                val archive = pm.getPackageArchiveInfo(info.apkPath, 0)
                archive?.applicationInfo?.apply {
                    sourceDir = info.apkPath
                    publicSourceDir = info.apkPath
                }?.loadIcon(pm)
            } catch (t: Throwable) {
                null
            }
            iconCache[info.packageName] = icon
            return icon
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: android.widget.ImageView = view.findViewById(R.id.icon)
            val name: TextView = view.findViewById(R.id.name)
            val desc: TextView = view.findViewById(R.id.desc)
            val enable: CheckBox = view.findViewById(R.id.enable)
        }
    }
}
