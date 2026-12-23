package com.onebitmonochrome.blacksbbox.view.superuser

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blacksbbox.R
import com.google.android.material.switchmaterial.SwitchMaterial
import com.onebitmonochrome.blacksbbox.databinding.ActivitySuperuserBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.xposed.ModuleManager
import top.niunaijun.blackbox.core.xposed.SuGrantPolicy
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

class SuperuserManagerActivity : BaseActivity() {
    private val binding: ActivitySuperuserBinding by inflate()
    private lateinit var adapter: AppAdapter
    private var pendingNotifyPermission = false
    private var userId = 0
    private var selectedFilter = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.superuser_manager, true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        userId = currentUserID()
        adapter = AppAdapter()
        binding.recyclerView.adapter = adapter
        bindFilters()
        bindNotifyOnSuSwitch()
    }

    override fun onResume() {
        super.onResume()
        if (::adapter.isInitialized) loadApps()
    }

    private fun loadApps() {
        lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    val modulePackages = ModuleManager.getModules().map { it.packageName }.toSet()
                    val audit = VirtualRootManager.getSuAuditLog().toList()
                    BlackBoxCore.get().getInstalledApplications(0, userId)
                        .filterNot { it.packageName == BlackBoxCore.getHostPkg() }
                        .filterNot { it.packageName in modulePackages }
                        .filterNot { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                        .map { app ->
                            val grant = VirtualRootManager.getSuGrant(userId, app.packageName)
                            val policy = SuGrantPolicy.fromValue(
                                grant.getInt("policy", SuGrantPolicy.DENY.value)
                            )
                            val expiresAt = grant.getLong("expiresAt", 0L)
                            val hasPolicy = grant.getBoolean("hasPolicy", false)
                            val legacyEnabled = VirtualRootManager.isEnabled(userId, app.packageName)
                            val granted = if (hasPolicy) {
                                policy.isAllowed(expiresAt, System.currentTimeMillis())
                            } else {
                                legacyEnabled
                            }
                            val recentLogs = audit.filter { line ->
                                val fields = line.split('|', limit = 5)
                                fields.size >= 5
                                    && fields[1] == userId.toString()
                                    && fields[2] == app.packageName
                            }.take(10)
                            AppEntry(
                                app = app,
                                label = app.loadLabel(packageManager).toString(),
                                icon = runCatching { app.loadIcon(packageManager) }.getOrNull(),
                                policy = policy,
                                hasPolicy = hasPolicy,
                                expiresAt = expiresAt,
                                granted = granted,
                                recentLogs = recentLogs
                            )
                        }
                        .sortedBy { it.label.lowercase() }
                }
                adapter.submit(entries)
                binding.summaryCounts.text = getString(
                    R.string.superuser_summary_counts,
                    entries.count { it.granted }, entries.size
                )
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    this@SuperuserManagerActivity,
                    "Could not load virtual apps: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun bindFilters() {
        binding.filterChips.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedFilter = when (checkedIds.firstOrNull()) {
                R.id.filterGranted -> 1
                R.id.filterDenied -> 2
                R.id.filterRecent -> 3
                else -> 0
            }
            adapter.setFilter(selectedFilter, binding.search.text.toString())
        }
        binding.search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.setFilter(selectedFilter, s?.toString().orEmpty())
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun bindNotifyOnSuSwitch() {
        lifecycleScope.launch {
            try {
                val enabled = withContext(Dispatchers.IO) {
                    VirtualRootManager.isNotifyOnSu()
                }
                binding.notifyOnSu.setOnCheckedChangeListener(null)
                binding.notifyOnSu.isChecked = enabled
                binding.notifyOnSu.setOnCheckedChangeListener { _, checked ->
                    if (checked && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                        && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                        pendingNotifyPermission = true
                        requestPermissions(
                            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                            NOTIFY_PERMISSION_REQUEST
                        )
                    } else {
                        updateNotifyOnSu(checked)
                    }
                }
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    this@SuperuserManagerActivity,
                    "Could not load notification setting: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateNotifyOnSu(enabled: Boolean) {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    VirtualRootManager.setNotifyOnSu(enabled)
                }
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    this@SuperuserManagerActivity,
                    "Could not update notification setting: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                binding.notifyOnSu.setOnCheckedChangeListener(null)
                binding.notifyOnSu.isChecked = !enabled
                bindNotifyOnSuSwitch()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != NOTIFY_PERMISSION_REQUEST || !pendingNotifyPermission) return
        pendingNotifyPermission = false
        val granted = grantResults.isNotEmpty()
            && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            updateNotifyOnSu(true)
        } else {
            binding.notifyOnSu.setOnCheckedChangeListener(null)
            binding.notifyOnSu.isChecked = false
            bindNotifyOnSuSwitch()
        }
    }

    private inner class AppAdapter : RecyclerView.Adapter<AppHolder>() {
        private val allApps = mutableListOf<AppEntry>()
        private val visibleApps = mutableListOf<AppEntry>()

        fun submit(values: List<AppEntry>) {
            allApps.clear()
            allApps.addAll(values)
            setFilter(selectedFilter, binding.search.text.toString())
        }

        fun setFilter(filterPosition: Int, query: String) {
            val normalizedQuery = query.trim().lowercase()
            visibleApps.clear()
            visibleApps.addAll(allApps.filter { entry ->
                val matchesSearch = normalizedQuery.isEmpty()
                    || entry.label.lowercase().contains(normalizedQuery)
                    || entry.app.packageName.lowercase().contains(normalizedQuery)
                val matchesFilter = when (filterPosition) {
                    1 -> entry.granted
                    2 -> entry.hasPolicy && !entry.granted
                    3 -> entry.recentLogs.isNotEmpty()
                    else -> true
                }
                matchesSearch && matchesFilter
            })
            notifyDataSetChanged()
            binding.emptyView.visibility =
                if (visibleApps.isEmpty()) View.VISIBLE else View.GONE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_superuser, parent, false)
            return AppHolder(view)
        }

        override fun getItemCount() = visibleApps.size

        override fun onBindViewHolder(holder: AppHolder, position: Int) {
            val entry = visibleApps[position]
            holder.name.text = entry.label
            holder.packageName.text = entry.app.packageName
            holder.appIcon.setImageDrawable(entry.icon)
            holder.status.text = grantDescription(entry)
            holder.status.setBackgroundResource(
                when {
                    entry.granted -> R.drawable.bg_superuser_pill_granted
                    entry.hasPolicy -> R.drawable.bg_superuser_pill_denied
                    else -> R.drawable.bg_superuser_pill_prompt
                }
            )
            holder.enable.setOnCheckedChangeListener(null)
            holder.enable.isChecked = entry.granted
            holder.enable.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            VirtualRootManager.setSuGrant(
                                userId,
                                entry.app.packageName,
                                if (checked) SuGrantPolicy.ALWAYS else SuGrantPolicy.DENY,
                                0
                            )
                            VirtualRootManager.setEnabled(userId, entry.app.packageName, checked)
                        }
                        loadApps()
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(
                            this@SuperuserManagerActivity,
                            "Could not update virtual su setting: ${e.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        val adapterPosition = holder.bindingAdapterPosition
                        if (adapterPosition != RecyclerView.NO_POSITION) {
                            notifyItemChanged(adapterPosition)
                        }
                    }
                }
            }
            holder.itemView.setOnClickListener { showAppDetails(entry) }
        }

        private fun showAppDetails(entry: AppEntry) {
            val recent = entry.recentLogs.takeIf { it.isNotEmpty() }
                ?.joinToString("\n") ?: getString(R.string.superuser_no_recent_requests)
            AlertDialog.Builder(this@SuperuserManagerActivity)
                .setTitle(entry.label)
                .setMessage(
                    getString(
                        R.string.superuser_app_details,
                        grantDescription(entry),
                        recent
                    )
                )
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.superuser_revoke) { _, _ ->
                    lifecycleScope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                VirtualRootManager.setSuGrant(
                                    userId, entry.app.packageName, SuGrantPolicy.DENY, 0
                                )
                                VirtualRootManager.setEnabled(userId, entry.app.packageName, false)
                            }
                            loadApps()
                        } catch (e: Exception) {
                            android.widget.Toast.makeText(
                                this@SuperuserManagerActivity,
                                "Could not revoke virtual su: ${e.message}",
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .show()
        }

        private fun grantDescription(entry: AppEntry): String {
            return when {
                entry.granted && entry.hasPolicy && entry.policy == SuGrantPolicy.MINUTES ->
                    getString(
                        R.string.superuser_timed_grant,
                        java.text.DateFormat.getDateTimeInstance()
                            .format(java.util.Date(entry.expiresAt))
                    )
                entry.granted && entry.hasPolicy && entry.policy == SuGrantPolicy.ONCE ->
                    getString(R.string.superuser_allow_once)
                entry.granted -> getString(R.string.superuser_always_allow)
                entry.hasPolicy -> getString(R.string.superuser_denied)
                else -> getString(R.string.superuser_prompt_first_use)
            }
        }
    }

    private data class AppEntry(
        val app: ApplicationInfo,
        val label: String,
        val icon: Drawable?,
        val policy: SuGrantPolicy,
        val hasPolicy: Boolean,
        val expiresAt: Long,
        val granted: Boolean,
        val recentLogs: List<String>
    )

    class AppHolder(view: View) : RecyclerView.ViewHolder(view) {
        val appIcon: ImageView = view.findViewById(R.id.appIcon)
        val name: TextView = view.findViewById(R.id.name)
        val packageName: TextView = view.findViewById(R.id.packageName)
        val status: TextView = view.findViewById(R.id.status)
        val enable: SwitchMaterial = view.findViewById(R.id.enable)
    }

    companion object {
        private const val NOTIFY_PERMISSION_REQUEST = 602

        fun start(context: Context, userId: Int) {
            val intent = Intent(context, SuperuserManagerActivity::class.java)
            intent.putExtra("userID", userId)
            context.startActivity(intent)
        }
    }
}
