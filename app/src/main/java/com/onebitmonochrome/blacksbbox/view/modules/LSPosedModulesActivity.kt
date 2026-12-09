package com.onebitmonochrome.blacksbbox.view.modules

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityXpBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.xposed.ModuleManager

class LSPosedModulesActivity : BaseActivity() {
    private val binding: ActivityXpBinding by inflate()
    private lateinit var adapter: ModuleAdapter

    private val importApk = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openInputStream(uri)?.use {
                ModuleManager.importModule(it)
                refresh()
                Toast.makeText(this, "Module imported", Toast.LENGTH_SHORT).show()
            }
        } catch (t: Throwable) {
            Toast.makeText(this, "Import failed: ${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.modules_lsposed, true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = ModuleAdapter(
            onToggle = { info, enabled ->
                try {
                    ModuleManager.setEnabled(info.packageName, enabled)
                    refresh()
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not update module state: ${e.message}", Toast.LENGTH_LONG).show()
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
        refresh()
    }

    private fun refresh() {
        adapter.submit(ArrayList(ModuleManager.getModules()))
    }

    private fun removeModule(info: ModuleManager.ModuleInfo) {
        AlertDialog.Builder(this)
            .setTitle(R.string.module_remove)
            .setMessage(info.name)
            .setPositiveButton(R.string.done) { _, _ ->
                ModuleManager.removeModule(info.packageName)
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showLogs() {
        val logs = ModuleManager.getLogs()
        AlertDialog.Builder(this)
            .setTitle(R.string.module_logs)
            .setMessage(if (logs.isEmpty()) "No activation logs" else logs.joinToString("\n"))
            .setPositiveButton(R.string.done, null)
            .show()
    }

    private fun showScope(info: ModuleManager.ModuleInfo) {
        val packages = LinkedHashSet<String>()
        try {
            for (user in BlackBoxCore.get().users) {
                for (app in BlackBoxCore.get().getInstalledApplications(0, user.id)) {
                    packages.add(app.packageName)
                }
            }
        } catch (_: Throwable) {}
        val names = packages.sorted().toTypedArray()
        val checked = BooleanArray(names.size) { index -> names[index] in info.scopes }
        AlertDialog.Builder(this)
            .setTitle(R.string.module_scope)
            .setMultiChoiceItems(names, checked) { _, index, value -> checked[index] = value }
            .setPositiveButton(R.string.done) { _, _ ->
                try {
                    val selected = LinkedHashSet<String>()
                    names.forEachIndexed { index, name -> if (checked[index]) selected.add(name) }
                    ModuleManager.setScopes(info.packageName, selected)
                    refresh()
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not save module scope: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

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
            holder.desc.text = "${info.version}\n${info.description.ifBlank { info.packageName }} • ${info.scopes.size} scoped app(s)"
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

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.name)
            val desc: TextView = view.findViewById(R.id.desc)
            val enable: CheckBox = view.findViewById(R.id.enable)
        }
    }
}
