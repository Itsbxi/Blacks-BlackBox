package com.onebitmonochrome.blacksbbox.view.list

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import cbfg.rvadapter.RVAdapter
import com.ferfalk.simplesearchview.SimpleSearchView
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.bean.InstalledAppBean
import com.onebitmonochrome.blacksbbox.databinding.ActivityListBinding
import com.onebitmonochrome.blacksbbox.util.InjectionUtil
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import com.onebitmonochrome.blacksbbox.view.gallery.BlackBoxGuestGalleryInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ListActivity : BaseActivity() {

    private val viewBinding: ActivityListBinding by inflate()

    private lateinit var mAdapter: RVAdapter<InstalledAppBean>

    private lateinit var viewModel: ListViewModel

    private var appList: List<InstalledAppBean> = ArrayList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)

        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.installed_app, true)

        mAdapter =
                RVAdapter<InstalledAppBean>(this, ListAdapter())
                        .bind(viewBinding.recyclerView)
                        .setItemClickListener { _, item, _ ->
                        if (item.packageName == BlackBoxGuestGalleryInstaller.PACKAGE_NAME) {
                            val uid = intent.getIntExtra("userID", 0)
                            CoroutineScope(Dispatchers.Main).launch {
                                val ok = withContext(Dispatchers.IO) {
                                    BlackBoxGuestGalleryInstaller.ensureInstalled(this@ListActivity, uid)
                                }
                                toast(if (ok) "✓ Gallery added to User $uid" else "Could not add gallery to User $uid")
                                if (ok) finish()
                            }
                        } else finishWithResult(item.packageName)
                    }

        viewBinding.recyclerView.layoutManager = LinearLayoutManager(this)

        initSearchView()
        initViewModel()
    }

    private fun initSearchView() {
        viewBinding.searchView.setOnQueryTextListener(
                object : SimpleSearchView.OnQueryTextListener {
                    override fun onQueryTextChange(newText: String): Boolean {
                        filterApp(newText)
                        return true
                    }

                    override fun onQueryTextCleared(): Boolean {
                        filterApp("")
                        return true
                    }

                    override fun onQueryTextSubmit(query: String): Boolean {
                        return true
                    }
                }
        )
    }

    private fun initViewModel() {
        viewModel =
                ViewModelProvider(this, InjectionUtil.getListFactory())
                        .get(ListViewModel::class.java)
        val userID = intent.getIntExtra("userID", 0)
        viewModel.getInstallAppList(userID)
        viewBinding.toolbarLayout.toolbar.setTitle(R.string.installed_app)

        viewModel.loadingLiveData.observe(this) {
            if (it) {
                viewBinding.stateView.showLoading()
            } else {
                viewBinding.stateView.showContent()
            }
        }

        viewModel.appsLiveData.observe(this) {
            if (it != null) {
                val uid = intent.getIntExtra("userID", 0)
                val galleryInstalled = runCatching {
                    top.niunaijun.blackbox.BlackBoxCore.get()
                        .isInstalled(BlackBoxGuestGalleryInstaller.PACKAGE_NAME, uid)
                }.getOrDefault(false)
                this.appList = listOf(
                    InstalledAppBean(
                        "LainBox Virtual Gallery", null,
                        BlackBoxGuestGalleryInstaller.PACKAGE_NAME, "", galleryInstalled
                    )
                ) + it.filter { a -> a.packageName != BlackBoxGuestGalleryInstaller.PACKAGE_NAME }
                viewBinding.searchView.setQuery("", false)
                filterApp("")
                if (this.appList.isNotEmpty()) {
                    viewBinding.stateView.showContent()
                    viewModel.previewInstalledList()
                } else {
                    viewBinding.stateView.showEmpty()
                }
            }
        }
    }

    private fun filterApp(newText: String) {
        val newList =
                this.appList.filter {
                    it.name.contains(newText, true) or it.packageName.contains(newText, true)
                }
        mAdapter.setItems(newList)
    }

    private val openDocumentedResult =
            registerForActivityResult(ActivityResultContracts.GetContent()) {
                it?.run {
                    val raw = it.toString()
                    val fixed =
                            when {
                                raw.startsWith("/content:/") -> "content://" + raw.removePrefix("/content:/")
                                raw.startsWith("content:/") && !raw.startsWith("content://") -> "content://" + raw.removePrefix("content:/")
                                raw.startsWith("/file:/") -> "file://" + raw.removePrefix("/file:/")
                                raw.startsWith("file:/") && !raw.startsWith("file://") -> "file://" + raw.removePrefix("file:/")
                                else -> raw
                            }
                    finishWithResult(fixed)
                }
            }

    private fun finishWithResult(source: String) {
        intent.putExtra("source", source)
        setResult(Activity.RESULT_OK, intent)
        val imm: InputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        window.peekDecorView()?.run { imm.hideSoftInputFromWindow(windowToken, 0) }
        finish()
    }

    override fun onBackPressed() {
        if (viewBinding.searchView.isSearchOpen) {
            viewBinding.searchView.closeSearch()
        } else {
            super.onBackPressed()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.list_choose) {
            // Allow .apk and bundle-based installers (.apks) to be selectable. We validate at install time.
            openDocumentedResult.launch("*/*")
        }
        return true
    }

    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_list, menu)
        val item = menu!!.findItem(R.id.list_search)
        viewBinding.searchView.setMenuItem(item)

        return true
    }

    // No onStop observer teardown: removing observers there left a
    // dead list when the user returned from the background (onStart
    // without onCreate never re-registered them). Observers bound to
    // this activity are removed by the lifecycle automatically.

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, ListActivity::class.java)
            context.startActivity(intent)
        }
    }
}
