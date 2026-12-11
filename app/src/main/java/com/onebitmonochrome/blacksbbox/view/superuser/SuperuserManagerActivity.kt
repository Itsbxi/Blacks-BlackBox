package com.onebitmonochrome.blacksbbox.view.superuser

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivitySuperuserBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.xposed.ModuleManager
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

class SuperuserManagerActivity : BaseActivity() {
    private val binding: ActivitySuperuserBinding by inflate()
    private lateinit var adapter: AppAdapter
    private var pendingNotifyPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.superuser_manager, true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        val userId = currentUserID()
        adapter = AppAdapter(userId)
        binding.recyclerView.adapter = adapter
        bindNotifyOnSuSwitch()
        lifecycleScope.launch {
            try {
                val apps = withContext(Dispatchers.IO) {
                    val modulePackages = ModuleManager.getModules().map { it.packageName }.toSet()
                    BlackBoxCore.get().getInstalledApplications(0, userId)
                        .filterNot { it.packageName == BlackBoxCore.getHostPkg() }
                        .filterNot { it.packageName in modulePackages }
                        .filterNot { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
                        .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
                }
                adapter.submit(apps)
            } catch (e: Exception) {
                android.widget.Toast.makeText(
                    this@SuperuserManagerActivity,
                    "Could not load virtual apps: ${e.message}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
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

    private inner class AppAdapter(private val userId: Int) : RecyclerView.Adapter<AppHolder>() {
        private val apps = mutableListOf<ApplicationInfo>()

        fun submit(values: List<ApplicationInfo>) {
            apps.clear()
            apps.addAll(values)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_superuser, parent, false)
            return AppHolder(view)
        }

        override fun getItemCount() = apps.size

        override fun onBindViewHolder(holder: AppHolder, position: Int) {
            val app = apps[position]
            holder.name.text = app.loadLabel(packageManager)
            holder.packageName.text = app.packageName
            holder.enable.setOnCheckedChangeListener(null)
            holder.enable.isChecked = VirtualRootManager.isEnabled(userId, app.packageName)
            holder.enable.setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            VirtualRootManager.setEnabled(userId, app.packageName, checked)
                        }
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(
                            this@SuperuserManagerActivity,
                            "Could not update virtual su setting: ${e.message}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        val adapterPosition = holder.bindingAdapterPosition
                        if (adapterPosition != RecyclerView.NO_POSITION) {
                            adapter.notifyItemChanged(adapterPosition)
                        }
                    }
                }
            }
        }
    }

    class AppHolder(view: View) : RecyclerView.ViewHolder(view) {
        val name: TextView = view.findViewById(R.id.name)
        val packageName: TextView = view.findViewById(R.id.packageName)
        val enable: Switch = view.findViewById(R.id.enable)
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
