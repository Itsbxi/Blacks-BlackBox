package com.onebitmonochrome.blacksbbox.view.superuser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivitySuperuserBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

class SuperuserManagerActivity : BaseActivity() {
    private val binding: ActivitySuperuserBinding by inflate()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.superuser_manager, true)
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        val userId = currentUserID()
        val apps = try {
            BlackBoxCore.get().getInstalledApplications(0, userId)
        } catch (_: Throwable) {
            emptyList()
        }.sortedBy { it.loadLabel(packageManager).toString().lowercase() }

        binding.recyclerView.adapter = object : RecyclerView.Adapter<AppHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AppHolder {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_superuser, parent, false)
                return AppHolder(view)
            }
            override fun getItemCount() = apps.size
            override fun onBindViewHolder(holder: AppHolder, position: Int) {
                val app = apps[position]
                holder.name.text = app.loadLabel(packageManager)
                holder.packageName.text = app.packageName
                holder.enable.isChecked = VirtualRootManager.isEnabled(userId, app.packageName)
                holder.enable.setOnCheckedChangeListener { _, checked ->
                    VirtualRootManager.setEnabled(userId, app.packageName, checked)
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
        fun start(context: Context, userId: Int) {
            val intent = Intent(context, SuperuserManagerActivity::class.java)
            intent.putExtra("userID", userId)
            context.startActivity(intent)
        }
    }
}
