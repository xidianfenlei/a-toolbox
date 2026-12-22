package com.filetoolbox.app

import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PICK = 1001
        private const val REQ_COVER = 1002
        private const val PREF = "filetoolbox"
        private const val KEY_TREE = "tree_uri"
        private const val KEY_TREES = "tree_uris"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)

    private lateinit var prefs: SharedPreferences
    private var treeUri: Uri? = null
    private val savedTrees = LinkedHashSet<String>()
    private val dirStack = ArrayList<Pair<String, String>>()
    private var entries: List<DocEntry> = emptyList()
    private val selection = LinkedHashSet<String>()
    private var sortMode = 0
    private var keyword = ""

    private lateinit var tvPath: TextView
    private lateinit var etSearch: EditText
    private lateinit var rv: RecyclerView
    private lateinit var adapter: FileAdapter
    private lateinit var bar: LinearProgressIndicator
    private lateinit var btnCancel: MaterialButton
    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logBox: LinearLayout
    private lateinit var cbRecursive: MaterialCheckBox
    private val actionButtons = ArrayList<MaterialButton>()
    private val logLines = ArrayList<String>()
    private var pendingCoverTarget: DocEntry? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREF, MODE_PRIVATE)
        setContentView(buildUi())

        savedTrees.addAll(prefs.getStringSet(KEY_TREES, mutableSetOf()).orEmpty())
        prefs.getString(KEY_TREE, null)?.let { savedTrees.add(it) }
        val persisted = contentResolver.persistedUriPermissions
            .filter { it.isReadPermission && it.isWritePermission }
            .map { it.uri.toString() }
            .toSet()
        savedTrees.retainAll(persisted)
        val selected = prefs.getString(KEY_TREE, null)?.takeIf { it in savedTrees }
            ?: savedTrees.firstOrNull()
        prefs.edit()
            .putStringSet(KEY_TREES, savedTrees.toSet())
            .putString(KEY_TREE, selected)
            .apply()
        if (!prefs.getBoolean("welcome_shown", false)) showWelcome()
        if (selected == null) {
            log("请先点「选择」授权一个目录")
            tvPath.text = "未选择目录"
        } else {
            treeUri = Uri.parse(selected)
            val rootId = DocumentsContract.getTreeDocumentId(treeUri!!)
            dirStack.add(rootId to rootLabel(rootId))
            loadDir()
            syncRules()
        }
    }

    // ---------------- UI 构建 ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(10))
        }

        // 顶部：标题 + 撤销
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "文件工具箱"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        // 版本号：一眼确认装的是哪个构建，不用再去设置里翻
        header.addView(TextView(this).apply {
            text = appVersion()
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, dp(8), dp(6), 0)
        })
        header.addView(MaterialButton(this).apply {
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            text = "✔ 自检"
            isAllCaps = false
            setOnClickListener { runSelfTest() }
        })
        header.addView(MaterialButton(this).apply {
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            text = "?"
            isAllCaps = false
            minWidth = 0
            setOnClickListener { showHelp() }
        })
        header.addView(MaterialButton(this).apply {
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            text = "↩ 撤销"
            isAllCaps = false
            setOnClickListener { showUndoDialog() }
        })
        root.addView(header)

        // 路径卡片
        val pathCard = MaterialCardView(this).apply {
            radius = dp(14).toFloat()
            cardElevation = 0f
        }
        val pathRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
        }
        tvPath = TextView(this).apply {
            text = "未选择目录"
            textSize = 12f
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        pathRow.addView(tvPath)
        pathRow.addView(MaterialButton(this).apply {
            text = "⬆"
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            isAllCaps = false
            minWidth = 0
            setOnClickListener { goUp() }
        })
        pathRow.addView(MaterialButton(this).apply {
            text = "位置"
            isAllCaps = false
            setOnClickListener { showLocations() }
        })
        pathCard.addView(pathRow)
        root.addView(pathCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(8) })

        // 搜索 + 排序
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etSearch = EditText(this).apply {
            hint = "搜索当前目录"
            textSize = 14f
            setSingleLine()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    keyword = s?.toString().orEmpty()
                    render()
                }
            })
        }
        searchRow.addView(etSearch)
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("名称", "大小", "时间", "类型")
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    sortMode = position
                    render()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        searchRow.addView(spinner, LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(searchRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(4) })

        cbRecursive = MaterialCheckBox(this).apply {
            text = "包含子文件夹（分类 / 查重 / 相似图 / 归档生效）"
            textSize = 12f
        }
        root.addView(cbRecursive)

        // 进度
        bar = LinearProgressIndicator(this).apply {
            max = 100
            isIndeterminate = false
            visibility = View.GONE
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).also { it.topMargin = dp(2) })

        btnCancel = MaterialButton(this).apply {
            text = "取消任务"
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            isAllCaps = false
            textSize = 12f
            visibility = View.GONE
            setOnClickListener {
                cancelFlag.set(true)
                toast("正在停止，当前文件处理完就退出")
            }
        }
        root.addView(btnCancel)

        // 文件列表
        adapter = FileAdapter(this, accentColor(), { e -> onTap(e) }, { e -> onHold(e) })
        rv = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = this@MainActivity.adapter
            clipToPadding = false
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(rv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        tvStatus = TextView(this).apply {
            textSize = 11f
            alpha = 0.7f
        }
        root.addView(tvStatus)

        // 日志抽屉开关
        val logToggle = MaterialButton(this).apply {
            text = "显示日志"
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            isAllCaps = false
            textSize = 12f
            setOnClickListener {
                val show = logBox.visibility != View.VISIBLE
                logBox.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "隐藏日志" else "显示日志"
            }
        }
        root.addView(logToggle)

        logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        tvLog = TextView(this).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        logScroll = ScrollView(this).apply {
            addView(tvLog)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120))
        }
        logBox.addView(logScroll)
        root.addView(logBox)

        // 动作区：两行四列
        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        grid.addView(makeRow(
            listOf(
                "分类" to { startOrganize() },
                "查重" to { startFindDuplicates() },
                "相似图" to { showSimilarDialog() },
                "归档" to { startArchive() }
            )
        ))
        grid.addView(makeRow(
            listOf(
                "压缩" to { showCompressDialog() },
                "重命名" to { showRenameDialog() },
                "换封面" to { showCoverPicker() },
                "去 EXIF" to { startStripExif() }
            )
        ))
        grid.addView(makeRow(
            listOf(
                "规则" to { showRulesDialog() },
                "分析" to { runStorageAnalysis() },
                "ID3" to { showId3Dialog() },
                "更多" to { showMoreMenu() }
            )
        ))
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also { it.topMargin = dp(6) })

        return root
    }

    private fun makeRow(items: List<Pair<String, () -> Unit>>): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }
        for ((label, action) in items) {
            val b = MaterialButton(this).apply {
                text = label
                isAllCaps = false
                textSize = 12.5f
                minWidth = 0
                insetTop = 0
                insetBottom = 0
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).also { it.rightMargin = dp(6) }
                setOnClickListener { action() }
            }
            actionButtons.add(b)
            row.addView(b)
        }
        return row
    }

    private fun accentColor(): Int {
        val attr = intArrayOf(androidx.appcompat.R.attr.colorPrimary)
        val a = obtainStyledAttributes(attr)
        val c = a.getColor(0, 0xFF2F6FED.toInt())
        a.recycle()
        return c
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 标题栏显示的版本号，用来确认装的到底是哪个构建 */
    private fun appVersion(): String = try {
        "v" + (packageManager.getPackageInfo(packageName, 0).versionName ?: "")
    } catch (e: Exception) {
        ""
    }

    /** 规则落盘到选定目录，重装 / 换签名后不丢 */
    private fun writeRulesToFolder() {
        val uri = treeUri ?: return
        val list = Rules.load(this)
        io.execute { Rules.writeToFolder(contentResolver, uri, list) }
    }

    /**
     * 启动或选目录时同步规则：
     *   SharedPreferences 空（重装 / 换签名清数据）→ 用文件夹里的 rules.tsv 恢复；
     *   否则把当前规则写回文件夹，保证文件一直是最新的。
     */
    private fun syncRules() {
        val uri = treeUri ?: return
        val ctx = this
        io.execute {
            try {
                val saved = Rules.readFromFolder(contentResolver, uri)
                if (!Rules.hasStored(ctx) && saved != null && saved.isNotEmpty()) {
                    Rules.save(ctx, saved)
                    ui.post { log("☁ 已从 rules.tsv 恢复 ${saved.size} 条分类规则") }
                } else {
                    Rules.writeToFolder(contentResolver, uri, Rules.load(ctx))
                }
            } catch (t: Throwable) {
                ui.post { log("⚠️ 规则同步失败：${t.message}") }
            }
        }
    }

    // ---------------- 目录与列表 ----------------

    private fun currentDirId(): String? = dirStack.lastOrNull()?.first

    private fun loadDir() {
        val uri = treeUri ?: return
        val id = currentDirId() ?: return
        tvPath.text = dirStack.joinToString(" / ") { it.second }
        if (!busy.compareAndSet(false, true)) return
        io.execute {
            val list = try {
                val children = FileOps.childrenStrict(contentResolver, uri, id)
                val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
                val remaining = ArrayList<DocEntry>()
                for (entry in children) {
                    val staleTemp = entry.name.startsWith(FileOps.TEMP_PREFIX) &&
                        !entry.name.startsWith("${FileOps.TEMP_PREFIX}old_") &&
                        entry.lastModified > 0 && entry.lastModified < cutoff
                    if (!staleTemp) {
                        remaining.add(entry)
                        continue
                    }
                    try {
                        val deleted = if (entry.isDir) {
                            ZipOps.deleteTree(contentResolver, uri, entry.documentId)
                            true
                        } else {
                            FileOps.delete(contentResolver, entry.uri)
                        }
                        if (!deleted) remaining.add(entry)
                        else ui.post { log("🧹 已清理过期临时文件：${entry.name}") }
                    } catch (t: Throwable) {
                        remaining.add(entry)
                        ui.post { log("⚠️ 临时文件清理失败 ${entry.name}：${t.message}") }
                    }
                }
                remaining
            } catch (t: Throwable) {
                ui.post {
                    val message = if (t is SecurityException) {
                        "目录授权已失效，请在「位置」中重新授权"
                    } else {
                        "读取目录失败: ${t.message}"
                    }
                    toast(message)
                    log("⚠️ $message")
                }
                emptyList()
            }
            ui.post {
                busy.set(false)
                entries = list
                selection.clear()
                render()
            }
        }
    }

    private fun render() {
        val filtered = entries.filter {
            keyword.isBlank() || it.name.contains(keyword, ignoreCase = true)
        }
        val sorted = when (sortMode) {
            1 -> filtered.sortedWith(compareByDescending<DocEntry> { it.isDir }.thenByDescending { it.size })
            2 -> filtered.sortedWith(compareByDescending<DocEntry> { it.isDir }.thenByDescending { it.lastModified })
            3 -> filtered.sortedWith(compareByDescending<DocEntry> { it.isDir }.thenBy { ext(it.name) })
            else -> filtered.sortedWith(compareByDescending<DocEntry> { it.isDir }.thenBy { it.name.lowercase() })
        }
        adapter.submit(sorted, selection)
        tvStatus.text = when {
            sorted.isEmpty() && keyword.isNotBlank() -> "没有匹配「$keyword」的文件"
            sorted.isEmpty() -> "这个文件夹是空的，或还没选择目录"
            selection.isEmpty() -> "共 ${sorted.size} 项 · 长按可多选"
            else -> "共 ${sorted.size} 项 · 已选 ${selection.size} 项"
        }
    }

    private fun ext(name: String): String {
        val i = name.lastIndexOf('.')
        return if (i > 0) name.substring(i + 1).lowercase(Locale.ROOT) else ""
    }

    private fun onTap(e: DocEntry) {
        if (selection.isNotEmpty()) {
            toggle(e)
            return
        }
        if (e.isDir) {
            dirStack.add(e.documentId to e.name)
            loadDir()
        } else {
            if (isTextLike(e.name)) showTextEditor(e)
            else toast("${e.name}")
        }
    }

    private fun onHold(e: DocEntry) {
        toggle(e)
    }

    private fun toggle(e: DocEntry) {
        if (!selection.add(e.documentId)) selection.remove(e.documentId)
        render()
    }

    private fun goUp() {
        if (dirStack.size > 1) {
            dirStack.removeAt(dirStack.size - 1)
            loadDir()
        } else {
            toast("已经在最上层")
        }
    }

    private fun targets(): List<DocEntry> {
        val files = entries.filter { !it.isDir }
        if (selection.isEmpty()) return files
        return files.filter { it.documentId in selection }
    }

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            startActivityForResult(intent, REQ_PICK)
        } catch (e: Exception) {
            toast("无法打开系统文件选择器: ${e.message}")
        }
    }

    private fun showLocations() {
        val options = arrayListOf("＋ 添加授权目录")
        val locationUris = savedTrees.toList()
        locationUris.forEachIndexed { index, value ->
            val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(value)) }.getOrNull()
            val marker = if (value == treeUri?.toString()) "✓ " else ""
            options.add("$marker${id?.let { rootLabel(it) } ?: "授权目录 ${index + 1}"}")
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("已授权位置")
            .setItems(options.toTypedArray()) { _, which ->
                if (which == 0) {
                    pickFolder()
                } else {
                    activateTree(Uri.parse(locationUris[which - 1]))
                }
            }
            .setNeutralButton("移除当前位置", null)
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val current = treeUri?.toString()
            if (current == null || current !in savedTrees) {
                toast("当前没有可移除的位置")
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setMessage("从应用中移除此位置授权？不会删除该目录或其中的文件。")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除") { _, _ ->
                    try {
                        contentResolver.releasePersistableUriPermission(
                            Uri.parse(current),
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        )
                    } catch (_: SecurityException) {
                        // The grant may already have been revoked by Android.
                    }
                    savedTrees.remove(current)
                    treeUri = null
                    persistTrees()
                    dialog.dismiss()
                    toast("已移除位置授权，文件未删除")
                    val next = savedTrees.firstOrNull()
                    if (next != null) {
                        activateTree(Uri.parse(next))
                    } else {
                        dirStack.clear()
                        entries = emptyList()
                        render()
                        tvPath.text = "未选择目录"
                    }
                }
                .show()
        }
    }

    private fun persistTrees() {
        prefs.edit()
            .putStringSet(KEY_TREES, savedTrees.toSet())
            .putString(KEY_TREE, treeUri?.toString())
            .apply()
    }

    private fun activateTree(uri: Uri) {
        treeUri = uri
        val rootId = DocumentsContract.getTreeDocumentId(uri)
        dirStack.clear()
        dirStack.add(rootId to rootLabel(rootId))
        selection.clear()
        keyword = ""
        etSearch.setText("")
        persistTrees()
        loadDir()
        syncRules()
    }

    private fun rootLabel(documentId: String): String =
        documentId.substringAfter(':', documentId).substringAfterLast('/').ifBlank { "根目录" }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                val grantFlags = (data.flags and
                    (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
                if ((grantFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0 ||
                    (grantFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0
                ) {
                    throw SecurityException("系统未授予完整读写权限")
                }
                contentResolver.takePersistableUriPermission(
                    uri,
                    grantFlags
                )
            } catch (e: SecurityException) {
                toast("目录未授权读写：${e.message}")
                log("⚠️ 授权失败：${e.message}")
                return
            }
            savedTrees.add(uri.toString())
            activateTree(uri)
            return
        }
        if (requestCode == REQ_COVER && resultCode == RESULT_OK) {
            val img = data?.data ?: return
            val target = pendingCoverTarget
            pendingCoverTarget = null
            if (target == null) {
                toast("目标文件记录丢失，请重新选")
                return
            }
            applyCover(target, img)
        }
    }

    // ---------------- 任务框架 ----------------

    private fun runTask(title: String, block: () -> Unit) {
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在运行")
            return
        }
        cancelFlag.set(false)
        logLines.clear()
        tvLog.text = ""
        bar.setProgressCompat(0, false)
        setRunning(true)
        log("▶ $title")
        io.execute {
            try {
                block()
            } catch (t: Throwable) {
                ui.post { log("❌ ${t.javaClass.simpleName}: ${t.message}") }
            } finally {
                ui.post {
                    setRunning(false)
                    busy.set(false)
                    loadDir()
                }
            }
        }
    }

    private fun setRunning(running: Boolean) {
        bar.visibility = if (running) View.VISIBLE else View.GONE
        btnCancel.visibility = if (running) View.VISIBLE else View.GONE
        if (!running) bar.isIndeterminate = false
        for (b in actionButtons) b.isEnabled = !running
    }

    private fun log(line: String) {
        logLines.add(line)
        if (logLines.size > 300) logLines.subList(0, logLines.size - 300).clear()
        tvLog.text = logLines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------- 分类 ----------------

    private fun startOrganize() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        val recursive = cbRecursive.isChecked
        runTask("智能分类") {
            val ops = ArrayList<Journal.Item>()
            val stats = FileOrganizer.organize(
                cr = contentResolver,
                treeUri = uri,
                recursive = recursive,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                isCancelled = { cancelFlag.get() },
                record = { ops.add(it) },
                rootDocId = dir
            )
            try {
                Journal.append(contentResolver, uri, "智能分类", ops)
            } catch (t: Throwable) {
                ui.post { log("⚠️ 日志写入失败: ${t.message}") }
            }
            ui.post { log("🎉 移动 ${stats.moved} 个，跳过 ${stats.skipped} 个") }
        }
    }

    // ---------------- 查重 ----------------

    private fun startFindDuplicates() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        runTask("精确查重") {
            val groups = DuplicateFinder.find(
                cr = contentResolver,
                treeUri = uri,
                rootDocId = dir,
                recursive = cbRecursive.isChecked,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                isCancelled = { cancelFlag.get() }
            )
            ui.post {
                if (groups.isEmpty()) {
                    toast("没有发现完全重复的文件")
                } else {
                    showSelectableDialog(
                        "发现 ${groups.size} 组重复文件",
                        groups.map { g -> "${fmt(g.files[0].size)} × ${g.files.size}" to g.files }
                    )
                }
            }
        }
    }

    // ---------------- 相似图 ----------------

    private fun showSimilarDialog() {
        val levels = SimilarImages.Level.values()
        MaterialAlertDialogBuilder(this)
            .setTitle("相似图片检测")
            .setItems(levels.map { it.label }.toTypedArray()) { _, which ->
                startFindSimilar(levels[which])
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startFindSimilar(level: SimilarImages.Level) {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        runTask("相似图检测（${level.label}）") {
            val groups = SimilarImages.find(
                cr = contentResolver,
                treeUri = uri,
                rootDocId = dir,
                recursive = cbRecursive.isChecked,
                level = level,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                isCancelled = { cancelFlag.get() }
            )
            ui.post {
                if (groups.isEmpty()) toast("没有找到相似图片")
                else showSelectableDialog(
                    "找到 ${groups.size} 组相似图片",
                    groups.map { g -> "${g.files.size} 张可能重复" to g.files }
                )
            }
        }
    }

    /** 分组勾选面板：每组默认只留第一个 */
    private fun showSelectableDialog(title: String, groups: List<Pair<String, List<DocEntry>>>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val checks = ArrayList<Pair<MaterialCheckBox, DocEntry>>()
        groups.forEachIndexed { gi, (label, files) ->
            box.addView(TextView(this).apply {
                text = "第 ${gi + 1} 组 · $label"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(10), 0, dp(2))
            })
            files.forEachIndexed { fi, f ->
                val cb = MaterialCheckBox(this).apply {
                    text = if (fi == 0) "${f.name}（默认保留）" else f.name
                    textSize = 12.5f
                    isChecked = fi != 0
                }
                box.addView(cb)
                checks.add(cb to f)
            }
        }
        val scroll = ScrollView(this).apply { addView(box) }
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(340))
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .setPositiveButton("删除选中") { _, _ ->
                val targets = checks.filter { it.first.isChecked }.map { it.second }
                if (targets.isEmpty()) {
                    toast("未选中任何文件")
                } else {
                    val totalBytes = targets.sumOf { maxOf(0L, it.size) }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("确认永久删除")
                        .setMessage("即将删除 ${targets.size} 个文件，约 ${fmt(totalBytes)}。此操作不能撤销，确定继续吗？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("永久删除") { _, _ -> deleteFiles(targets) }
                        .show()
                }
            }
            .show()
    }

    private fun deleteFiles(targets: List<DocEntry>) {
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在运行")
            return
        }
        cancelFlag.set(false)
        setRunning(true)
        log("▶ 删除 ${targets.size} 个文件")
        io.execute {
            var ok = 0
            var fail = 0
            var freed = 0L
            targets.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                if (FileOps.delete(contentResolver, f.uri)) {
                    ok++
                    freed += maxOf(0L, f.size)
                } else fail++
                ui.post { bar.setProgressCompat((i + 1) * 100 / targets.size, true) }
            }
            ui.post {
                log("🎉 删除 $ok 个，失败 $fail 个，释放 ${fmt(freed)}")
                setRunning(false)
                busy.set(false)
                loadDir()
            }
        }
    }

    // ---------------- 按日期归档 ----------------

    private fun startArchive() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        var rename = false
        MaterialAlertDialogBuilder(this)
            .setTitle("按拍摄日期归档")
            .setMultiChoiceItems(arrayOf("同时按拍摄时间重命名（IMG_20240115_143022.jpg）"), null) { _, which, checked ->
                if (which == 0) rename = checked
            }
            .setMessage("会按 EXIF 拍摄时间建 年/月 目录；没有 EXIF 的用修改时间。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始") { _, _ ->
                runTask("按日期归档") {
                    val ops = ArrayList<Journal.Item>()
                    val stats = DateArchiver.archive(
                        cr = contentResolver,
                        treeUri = uri,
                        recursive = cbRecursive.isChecked,
                        renameByDate = rename,
                        log = { line -> ui.post { log(line) } },
                        progress = { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                        isCancelled = { cancelFlag.get() },
                        record = { ops.add(it) },
                        rootDocId = dir
                    )
                    try {
                        Journal.append(contentResolver, uri, "按日期归档", ops)
                    } catch (t: Throwable) {
                        ui.post { log("⚠️ 日志写入失败: ${t.message}") }
                    }
                    ui.post { log("🎉 归档 ${stats.moved} 个，跳过 ${stats.skipped} 个，无 EXIF ${stats.noExif} 个") }
                }
            }
            .show()
    }

    // ---------------- 图片压缩 ----------------

    private fun showCompressDialog() {
        val sizes = listOf("最长边 1280 px" to 1280, "1920 px" to 1920, "2560 px" to 2560, "保持原尺寸" to 99999)
        MaterialAlertDialogBuilder(this)
            .setTitle("图片压缩：选择尺寸")
            .setItems(sizes.map { it.first }.toTypedArray()) { _, which ->
                val maxSize = sizes[which].second
                MaterialAlertDialogBuilder(this)
                    .setTitle("输出方式")
                    .setItems(arrayOf("另存为新文件（安全）", "替换原图（不可撤销）")) { _, mode ->
                        startCompress(maxSize, replace = mode == 1)
                    }
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startCompress(maxSize: Int, replace: Boolean) {
        val uri = treeUri ?: return
        val list = targets().filter { SimilarImages.isImage(it.name) }
        if (list.isEmpty()) {
            toast("当前没有图片可压缩")
            return
        }
        runTask("图片压缩（${list.size} 张）") {
            var saved = 0L
            var ok = 0
            var fail = 0
            list.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                var cmpTemp: Uri? = null
                try {
                    val dot = f.name.lastIndexOf('.')
                    val stem = if (dot > 0) f.name.substring(0, dot) else f.name
                    var before: Long
                    if (replace) {
                        val tempName = FileOps.TEMP_PREFIX + "cmp_" + f.name.take(50)
                        val temp = FileOps.createFile(contentResolver, uri, f.parentDocId, tempName, "image/jpeg")
                            .also { cmpTemp = it }
                        val out = contentResolver.openOutputStream(temp, "wt") ?: throw IllegalStateException("无法写临时文件")
                        val r = out.use {
                            ImageCompressor.compressTo(contentResolver, f.uri, maxSize, 82, false, it)
                        }
                        verifyImage(temp)
                        before = r.before
                        if (r.after >= before) {
                            FileOps.delete(contentResolver, temp)
                            cmpTemp = null
                        } else {
                            val swap = FileOps.swapIn(contentResolver, uri, f, temp)
                            if (swap == FileOps.SwapResult.FAILED_BEFORE_SWAP ||
                                swap == FileOps.SwapResult.FAILED_RESTORED
                            ) {
                                throw IllegalStateException(
                                    if (swap == FileOps.SwapResult.FAILED_RESTORED) "替换失败，原图已还原"
                                    else "无法暂存原图，未执行替换"
                                )
                            }
                            cmpTemp = null
                            saved += before - r.after
                            ok++
                            if (swap == FileOps.SwapResult.BACKUP_REMAINS) {
                                ui.post { log("⚠️ ${f.name} 已替换；原图隐藏备份未能删除") }
                            }
                        }
                    } else {
                        val name = FileOps.uniqueName(
                            "${stem}_compressed.jpg",
                            entries.map { it.name.lowercase() }.toSet()
                        )
                        val tempName = "${FileOps.TEMP_PREFIX}compressed_${System.nanoTime()}.tmp"
                        val temp = FileOps.createFile(
                            contentResolver, uri, f.parentDocId, tempName, "application/octet-stream"
                        ).also { cmpTemp = it }
                        try {
                            val out = contentResolver.openOutputStream(temp, "wt")
                                ?: throw IllegalStateException("无法写文件")
                            val r = out.use {
                                ImageCompressor.compressTo(contentResolver, f.uri, maxSize, 82, false, it)
                            }
                            verifyImage(temp)
                            if (FileOps.renameRaw(contentResolver, temp, name) == null) {
                                throw IllegalStateException("压缩完成但无法发布 $name")
                            }
                            cmpTemp = null
                            before = r.before
                            saved += r.saved
                            ok++
                        } catch (t: Throwable) {
                            FileOps.delete(contentResolver, temp)
                            cmpTemp = null
                            throw t
                        }
                    }
                } catch (t: Throwable) {
                    cmpTemp?.let { FileOps.delete(contentResolver, it) }
                    fail++
                    ui.post { log("✖ ${f.name}: ${t.message}") }
                }
                ui.post { bar.setProgressCompat((i + 1) * 100 / list.size, true) }
            }
            ui.post { log("🎉 压缩 $ok 张，失败 $fail 张，节省约 ${fmt(saved)}") }
        }
    }

    // ---------------- EXIF 剥离 ----------------

    private fun startStripExif() {
        val uri = treeUri ?: return
        val list = targets().filter { it.name.lowercase().endsWith(".jpg") || it.name.lowercase().endsWith(".jpeg") }
        if (list.isEmpty()) {
            toast("当前没有 JPEG 图片")
            return
        }
        runTask("去 EXIF（${list.size} 张）") {
            var ok = 0
            var fail = 0
            val taken = entries.map { it.name.lowercase() }.toMutableSet()
            list.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                try {
                    val dot = f.name.lastIndexOf('.')
                    val stem = if (dot > 0) f.name.substring(0, dot) else f.name
                    val name = FileOps.uniqueName("${stem}_noexif.jpg", taken)
                    val tempName = "${FileOps.TEMP_PREFIX}noexif_${System.nanoTime()}.tmp"
                    val temp = FileOps.createFile(
                        contentResolver, uri, f.parentDocId, tempName, "application/octet-stream"
                    )
                    val removed = try {
                        val input = contentResolver.openInputStream(f.uri) ?: throw IllegalStateException("无法读取")
                        val out = contentResolver.openOutputStream(temp, "wt")
                            ?: throw IllegalStateException("无法写入")
                        input.use { ins -> out.use { os -> ExifUtil.strip(ins, os) } }.also {
                            verifyImage(temp)
                            if (FileOps.renameRaw(contentResolver, temp, name) == null) {
                                throw IllegalStateException("处理完成但无法发布 $name")
                            }
                        }
                    } catch (t: Throwable) {
                        FileOps.delete(contentResolver, temp)
                        throw t
                    }
                    taken.add(name.lowercase())
                    ok++
                    ui.post { log("✔ ${f.name} → $name（移除 $removed 段元数据）") }
                } catch (t: Throwable) {
                    fail++
                    ui.post { log("✖ ${f.name}: ${t.message}") }
                }
                ui.post { bar.setProgressCompat((i + 1) * 100 / list.size, true) }
            }
            ui.post { log("🎉 完成 $ok 张，失败 $fail 张") }
        }
    }

    private fun verifyImage(uri: Uri) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsInput = contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法验证图片")
        boundsInput.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalStateException("输出不是有效图片")
        }
        var sample = 1
        while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
        val bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IllegalStateException("图片数据校验失败")
        bitmap.recycle()
    }

    // ---------------- 重命名 ----------------

    private fun showRenameDialog() {
        val uri = treeUri ?: return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val etPrefix = EditText(this).apply { hint = "前缀，可留空"; textSize = 14f }
        val cbDate = MaterialCheckBox(this).apply { text = "加文件修改日期 yyyyMMdd"; isChecked = true }
        val cbIndex = MaterialCheckBox(this).apply { text = "加序号 01、02…"; isChecked = true }
        box.addView(etPrefix)
        box.addView(cbDate)
        box.addView(cbIndex)
        box.addView(TextView(this).apply {
            text = "结果示例：旅行_20240101_01_原名.jpg（执行前会先预览）"
            textSize = 11f
            alpha = 0.7f
        })
        MaterialAlertDialogBuilder(this)
            .setTitle("批量重命名")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步") { _, _ ->
                val prefix = etPrefix.text.toString().trim()
                if (prefix.isEmpty() && !cbDate.isChecked && !cbIndex.isChecked) {
                    toast("请至少设置一项规则")
                    return@setPositiveButton
                }
                if (BatchRenamer.containsIllegal(prefix)) {
                    toast("前缀含非法字符")
                    return@setPositiveButton
                }
                buildRenamePlan(uri, BatchRenamer.Options(prefix, cbDate.isChecked, cbIndex.isChecked))
            }
            .show()
    }

    private fun buildRenamePlan(uri: Uri, options: BatchRenamer.Options) {
        runTask("生成重命名计划") {
            val files = targets()
            if (files.isEmpty()) {
                ui.post { log("没有可重命名的文件") }
                return@runTask
            }
            val plan = BatchRenamer
                .buildPlan(files, options, entries.map { it.name }.toSet())
                .filter { it.oldName != it.newName }
            if (plan.isEmpty()) {
                ui.post { log("没有文件名需要变更") }
                return@runTask
            }
            ui.post { showRenamePreview(plan) }
        }
    }

    private fun showRenamePreview(plan: List<BatchRenamer.PlanItem>) {
        val shown = plan.take(40).joinToString("\n") { "${it.oldName}\n  → ${it.newName}" } +
            if (plan.size > 40) "\n… 另有 ${plan.size - 40} 条" else ""
        val tv = TextView(this).apply {
            text = shown
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320))
        MaterialAlertDialogBuilder(this)
            .setTitle("确认重命名 ${plan.size} 个文件")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("执行") { _, _ -> applyRename(plan) }
            .show()
    }

    private fun applyRename(plan: List<BatchRenamer.PlanItem>) {
        val uri = treeUri ?: return
        runTask("批量重命名") {
            val ops = ArrayList<Journal.Item>()
            val (ok, fail) = BatchRenamer.apply(
                contentResolver,
                plan,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                isCancelled = { cancelFlag.get() },
                record = { ops.add(it) }
            )
            try {
                Journal.append(contentResolver, uri, "批量重命名", ops)
            } catch (t: Throwable) {
                ui.post { log("⚠️ 日志写入失败: ${t.message}") }
            }
            ui.post { log("🎉 成功 $ok 个，失败 $fail 个") }
        }
    }

    // ---------------- 换封面 ----------------

    private fun showCoverPicker() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        val files = entries.filter { !it.isDir && CoverChanger.kindOf(it.name) != null }
        if (files.isEmpty()) {
            toast("当前目录没有 MP3 或 EPUB")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("选一个文件换封面")
            .setItems(files.map { it.name }.toTypedArray()) { _, which ->
                pendingCoverTarget = files[which]
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    startActivityForResult(intent, REQ_COVER)
                } catch (e: Exception) {
                    toast("无法打开图片选择器: ${e.message}")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyCover(target: DocEntry, imageUri: Uri) {
        val tree = treeUri ?: return
        runTask("换封面：${target.name}") {
            val cover = CoverArt.prepare(contentResolver, imageUri, 512)
            ui.post { log("封面已压缩为 JPEG ${fmt(cover.size.toLong())}") }
            val msg = CoverChanger.replace(contentResolver, tree, target, cover)
            // 换完主动刷媒体库，否则相册/音乐库还是旧封面（Android 9 走 scanFile 回退）
            val scanned = MediaRefresh.rescanChild(this@MainActivity, target.parentDocId, target.name)
            ui.post { log("🎉 ${target.name}：$msg" + if (scanned) "（已刷新媒体库）" else "") }
        }
    }

    // ---------------- 内置自检 ----------------

    private fun runSelfTest() {
        runTask("内置自检") {
            val (ok, fail) = SelfTest.run(cacheDir, contentResolver) { line -> ui.post { log(line) } }
            ui.post {
                if (fail == 0) log("🎉 自检全部通过（$ok 项）")
                else log("⚠️ 自检完成：通过 $ok 项，失败 $fail 项")
                log("提示：自检不涉及目录权限，分类/查重/撤销仍建议实际点一遍")
            }
        }
    }

    // ---------------- 撤销 ----------------

    private fun showUndoDialog() {
        val uri = treeUri ?: return
        val tasks = try {
            Journal.tasks(contentResolver, uri)
        } catch (t: Throwable) {
            toast("读取日志失败: ${t.message}")
            return
        }
        if (tasks.isEmpty()) {
            toast("还没有可撤销的记录")
            return
        }
        val df = SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
        MaterialAlertDialogBuilder(this)
            .setTitle("选择要撤销的任务")
            .setItems(tasks.map { "${df.format(Date(it.time))} · ${it.title} · ${it.undoable}/${it.total}" }.toTypedArray()) { _, which ->
                val task = tasks[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle("撤销：${task.title}")
                    .setMessage("将反向执行 ${task.undoable} 个操作（搬回原处 / 改回原名）。删除与换封面无法撤销。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("撤销") { _, _ ->
                        runTask("撤销：${task.title}") {
                            val (ok, fail) = Journal.undo(contentResolver, uri, task.id) { line -> ui.post { log(line) } }
                            ui.post { log("🎉 撤销成功 $ok 条，失败 $fail 条") }
                        }
                    }
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    // ---------------- 杂项 ----------------

    private fun fmt(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.size - 1) {
            v /= 1024
            i++
        }
        return String.format(Locale.ROOT, "%.1f %s", v, units[i])
    }

    // ---------------- 帮助与首次引导 ----------------

    private fun showWelcome() {
        val tv = TextView(this).apply {
            text = Help.WELCOME
            textSize = 12f
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420))
        MaterialAlertDialogBuilder(this)
            .setTitle("第一次使用")
            .setView(scroll)
            .setPositiveButton("选择文件夹") { _, _ -> pickFolder() }
            .setNegativeButton("稍后再说", null)
            .show()
        prefs.edit().putBoolean("welcome_shown", true).apply()
    }

    private fun showHelp() {
        val tv = TextView(this).apply {
            text = Help.fullText()
            textSize = 11.5f
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(440))
        MaterialAlertDialogBuilder(this)
            .setTitle("使用说明")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------------- 规则引擎 ----------------

    private fun kindLabel(kind: String): String = when (kind) {
        Rules.KIND_WILDCARD -> "通配符"
        Rules.KIND_REGEX -> "正则"
        else -> "后缀"
    }

    private fun showRulesDialog() {
        val rules = Rules.load(this)
        val labels = rules.map { r ->
            (if (r.enabled) "✓ " else "✗ ") + "${r.name} → ${r.target}\n      ${kindLabel(r.kind)}：${r.pattern}"
        }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("分类规则（点一条可编辑）")
            .setItems(labels) { _, which -> editRule(rules, which) }
            .setPositiveButton("新增") { _, _ -> editRule(rules, -1) }
            .setNeutralButton("执行整理") { _, _ -> runRules() }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun editRule(rules: MutableList<Rules.Rule>, index: Int) {
        val current = if (index in rules.indices) rules[index]
        else Rules.Rule(System.currentTimeMillis(), "", Rules.KIND_EXT, "", "")

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val etName = EditText(this).apply { hint = "规则名，如 图片"; setText(current.name); textSize = 14f }
        val spKind = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("后缀列表", "通配符", "正则")
            )
            setSelection(
                when (current.kind) {
                    Rules.KIND_WILDCARD -> 1
                    Rules.KIND_REGEX -> 2
                    else -> 0
                }
            )
        }
        val etPattern = EditText(this).apply { hint = "jpg,png,heic"; setText(current.pattern); textSize = 14f }
        val etTarget = EditText(this).apply { hint = "IMAGE 或 照片/{yyyy}/{MM}"; setText(current.target); textSize = 14f }
        val cbEnabled = MaterialCheckBox(this).apply { text = "启用这条规则"; isChecked = current.enabled }

        fun label(t: String) = TextView(this).apply { text = t; textSize = 11f; alpha = 0.7f }

        box.addView(label("名称")); box.addView(etName)
        box.addView(label("匹配方式")); box.addView(spKind)
        box.addView(label("匹配内容")); box.addView(etPattern)
        box.addView(label("目标路径，支持 {yyyy} {MM} {dd} {name} {ext}")); box.addView(etTarget)
        box.addView(cbEnabled)

        MaterialAlertDialogBuilder(this)
            .setTitle(if (index >= 0) "编辑规则" else "新增规则")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val kind = when (spKind.selectedItemPosition) {
                    1 -> Rules.KIND_WILDCARD
                    2 -> Rules.KIND_REGEX
                    else -> Rules.KIND_EXT
                }
                val rule = Rules.Rule(
                    id = current.id,
                    name = etName.text.toString().ifBlank { "规则" },
                    kind = kind,
                    pattern = etPattern.text.toString(),
                    target = etTarget.text.toString().ifBlank { "OTHER" },
                    enabled = cbEnabled.isChecked
                )
                if (index in rules.indices) rules[index] = rule else rules.add(rule)
                Rules.save(this, rules)
                writeRulesToFolder()
                toast("已保存，共 ${rules.size} 条规则")
            }
            .show()
    }

    private fun runRules() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        val rules = Rules.load(this)
        runTask("按规则整理") {
            val ops = ArrayList<Journal.Item>()
            val stats = Rules.organize(
                contentResolver, uri, dir, cbRecursive.isChecked, rules,
                { line -> ui.post { log(line) } },
                { d, t -> ui.post { bar.setProgressCompat(if (t > 0) d * 100 / t else 0, true) } },
                { cancelFlag.get() },
                { ops.add(it) }
            )
            try {
                Journal.append(contentResolver, uri, "按规则整理", ops)
            } catch (t: Throwable) {
                ui.post { log("⚠️ 日志写入失败: ${t.message}") }
            }
            ui.post { log("🎉 移动 ${stats.moved}，跳过 ${stats.skipped}，未匹配 ${stats.unmatched}") }
        }
    }

    // ---------------- 存储分析 ----------------

    private fun runStorageAnalysis() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        runTask("存储分析") {
            val report = StorageAnalyzer.analyze(
                contentResolver, uri, dir,
                { line -> ui.post { log(line) } },
                { _, _ -> },
                { cancelFlag.get() }
            )
            ui.post { showAnalysis(report) }
        }
    }

    private fun showAnalysis(r: StorageAnalyzer.Report) {
        val sb = StringBuilder()
        sb.append("总计 ").append(fmt(r.totalBytes)).append("，").append(r.totalFiles).append(" 个文件\n\n")
        if (r.dirs.isNotEmpty()) {
            sb.append("目录占用前 10：\n")
            r.dirs.take(10).forEach { sb.append("  ").append(fmt(it.bytes)).append("  ").append(it.path).append("（").append(it.files).append(" 个）\n") }
            sb.append('\n')
        }
        if (r.topFiles.isNotEmpty()) {
            sb.append("最大文件前 10：\n")
            r.topFiles.take(10).forEach { sb.append("  ").append(fmt(it.size)).append("  ").append(it.name).append('\n') }
            sb.append('\n')
        }
        if (r.zeroFiles.isNotEmpty()) sb.append("0 字节文件：").append(r.zeroFiles.size).append(" 个\n")
        if (r.emptyDirs.isNotEmpty()) {
            sb.append("空目录：").append(r.emptyDirs.size).append(" 个\n")
            r.emptyDirs.take(10).forEach { sb.append("  ").append(it).append('\n') }
        }
        if (r.dirs.isEmpty() && r.topFiles.isEmpty()) sb.append("这个目录里没有文件。")

        val tv = TextView(this).apply {
            text = sb.toString()
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        scroll.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420))
        MaterialAlertDialogBuilder(this)
            .setTitle("存储分析")
            .setView(scroll)
            .setPositiveButton("知道了", null)
            .show()
    }

    // ---------------- 批量 ID3 ----------------

    private fun showId3Dialog() {
        val uri = treeUri ?: return
        val list = targets().filter { it.name.lowercase().endsWith(".mp3") }
        if (list.isEmpty()) {
            toast("当前没有 MP3 文件")
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val etAlbum = EditText(this).apply { hint = "专辑（留空不改）"; textSize = 14f }
        val etArtist = EditText(this).apply { hint = "艺术家（留空不改）"; textSize = 14f }
        val etTrack = EditText(this).apply {
            hint = "起始音轨号，如 1（留空不改）"
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(etAlbum)
        box.addView(etArtist)
        box.addView(etTrack)
        box.addView(TextView(this).apply {
            text = "共 ${list.size} 个 MP3；音轨号按文件名顺序自动递增。封面不会被动。"
            textSize = 11f
            alpha = 0.7f
        })
        MaterialAlertDialogBuilder(this)
            .setTitle("批量修改 ID3 标签")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("执行") { _, _ ->
                val album = etAlbum.text.toString().trim().ifEmpty { null }
                val artist = etArtist.text.toString().trim().ifEmpty { null }
                val start = etTrack.text.toString().trim().toIntOrNull()
                if (album == null && artist == null && start == null) {
                    toast("至少填一项")
                    return@setPositiveButton
                }
                startId3(uri, list, album, artist, start)
            }
            .show()
    }

    private fun startId3(uri: Uri, list: List<DocEntry>, album: String?, artist: String?, trackStart: Int?) {
        runTask("批量改 ID3") {
            var ok = 0
            var fail = 0
            list.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                var temp: Uri? = null
                try {
                    val track = trackStart?.let { (it + i).toString().padStart(2, '0') }
                    val tags = Id3Editor.Tags(artist = artist, album = album, track = track)
                    val tempName = FileOps.TEMP_PREFIX + "id3_" + f.name.take(40)
                    val tmp = FileOps.createFile(
                        contentResolver, uri, f.parentDocId, tempName,
                        if (f.mime.isBlank()) "audio/mpeg" else f.mime
                    )
                    temp = tmp
                    val out = contentResolver.openOutputStream(tmp, "wt")
                        ?: throw IllegalStateException("无法写临时文件")
                    out.use { Id3Editor.writeWithTags(contentResolver, f.uri, tags, it) }

                    val checkId = when {
                        album != null -> "TALB"
                        artist != null -> "TPE1"
                        else -> "TRCK"
                    }
                    if (!Id3Editor.hasFrame(contentResolver, tmp, checkId)) {
                        throw IllegalStateException("校验失败：缺少 $checkId")
                    }
                    val swap = FileOps.swapIn(contentResolver, uri, f, tmp)
                    if (swap == FileOps.SwapResult.FAILED_BEFORE_SWAP ||
                        swap == FileOps.SwapResult.FAILED_RESTORED
                    ) {
                        throw IllegalStateException(
                            if (swap == FileOps.SwapResult.FAILED_RESTORED) "替换失败，原文件已还原"
                            else "无法暂存原文件，未执行替换"
                        )
                    }
                    temp = null      // 已交给 swapIn 改名成正式文件，绝不能再删
                    ok++
                    ui.post { log("✔ ${f.name}") }
                    if (swap == FileOps.SwapResult.BACKUP_REMAINS) {
                        ui.post { log("⚠️ ${f.name} 已更新；原文件隐藏备份未能删除") }
                    }
                } catch (t: Throwable) {
                    temp?.let { FileOps.delete(contentResolver, it) }   // 拒收/失败时把临时文件清掉
                    fail++
                    ui.post { log("✖ ${f.name}: ${t.message}") }
                }
                ui.post { bar.setProgressCompat((i + 1) * 100 / list.size, true) }
            }
            ui.post { log("🎉 成功 $ok 个，失败 $fail 个") }
        }
    }

    // ---------------- 更多 ----------------

    private fun showMoreMenu() {
        MaterialAlertDialogBuilder(this)
            .setTitle("更多")
            .setItems(arrayOf("ZIP 压缩 / 解压", "文本批处理（换行 / 编码）", "生成 SHA-256 清单", "用最近清单校验", "使用说明")) { _, which ->
                when (which) {
                    0 -> showZipMenu()
                    1 -> showTextBatch()
                    2 -> runManifest()
                    3 -> runVerify()
                    else -> showHelp()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showZipMenu() {
        MaterialAlertDialogBuilder(this)
            .setTitle("ZIP 工具")
            .setItems(arrayOf("压缩为 ZIP", "解压 ZIP")) { _, which ->
                if (which == 0) promptCreateZip() else startZipExtract()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun promptCreateZip() {
        val roots = if (selection.isNotEmpty()) {
            entries.filter { it.documentId in selection }
        } else {
            entries.filter { !it.isDir && !it.name.startsWith(".") }
        }
        if (roots.isEmpty()) {
            toast("没有可压缩的文件或文件夹")
            return
        }

        val nameInput = EditText(this).apply {
            setText("archive.zip")
            setSelection(text.length)
            hint = "ZIP 文件名"
            setSingleLine()
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("压缩 ${roots.size} 个项目")
            .setMessage("所选文件夹会递归打包；未选择时仅打包当前目录中的文件。隐藏文件和临时文件会跳过。")
            .setView(nameInput)
            .setPositiveButton("开始压缩", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            var name = nameInput.text.toString().trim()
            if (name.isBlank() || BatchRenamer.containsIllegal(name)) {
                toast("请输入有效的 ZIP 文件名")
                return@setOnClickListener
            }
            if (!name.endsWith(".zip", ignoreCase = true)) name += ".zip"
            val taken = entries.map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
            name = FileOps.uniqueName(name, taken)
            dialog.dismiss()
            startZipCreate(roots, name)
        }
    }

    private fun startZipCreate(roots: List<DocEntry>, archiveName: String) {
        val uri = treeUri ?: return
        val parentId = currentDirId() ?: return
        runTask("ZIP 压缩") {
            try {
                val sources = ZipOps.collectSources(contentResolver, uri, roots) { cancelFlag.get() }
                if (sources.isEmpty()) throw IllegalStateException("没有可压缩的文件")
                ZipOps.createArchive(
                    contentResolver, uri, parentId, archiveName, sources,
                    { cancelFlag.get() },
                    { done, total ->
                        ui.post {
                            if (total > 0) bar.setProgressCompat(done * 100 / total, true)
                        }
                    }
                )
                ui.post { log("✔ 已创建 $archiveName（${sources.size} 个文件）") }
            } catch (t: Throwable) {
                if (t is java.io.InterruptedIOException) {
                    ui.post { log("⏹ ZIP 压缩已取消") }
                } else {
                    throw t
                }
            }
        }
    }

    private fun startZipExtract() {
        val archives = targets().filter { it.name.endsWith(".zip", ignoreCase = true) }
        if (archives.isEmpty()) {
            toast("当前没有可解压的 ZIP 文件")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("解压 ${archives.size} 个 ZIP")
            .setMessage("每个压缩包会解压到当前目录下一个独立的新文件夹；不会覆盖已有文件。")
            .setPositiveButton("开始解压") { _, _ -> extractArchives(archives) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun extractArchives(archives: List<DocEntry>) {
        val uri = treeUri ?: return
        val parentId = currentDirId() ?: return
        runTask("ZIP 解压") {
            ui.post { bar.isIndeterminate = true }
            val taken = entries.map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
            var completed = 0
            var failed = 0
            var cancelled = false
            for (archive in archives) {
                if (cancelFlag.get()) {
                    cancelled = true
                    break
                }
                val base = archive.name.dropLast(4).ifBlank { "解压文件" }
                val folderName = FileOps.uniqueName(base, taken)
                taken.add(folderName.lowercase(Locale.ROOT))
                var stagingDocId: String? = null
                try {
                    val stagingName = "${FileOps.TEMP_PREFIX}unzip_${System.nanoTime()}"
                    val staging = FileOps.ensureDirStrict(contentResolver, uri, parentId, stagingName)
                    stagingDocId = staging.documentId
                    val result = ZipOps.extract(
                        contentResolver, uri, archive, staging.documentId,
                        { cancelFlag.get() }
                    )
                    if (FileOps.renameRaw(contentResolver, staging.uri, folderName) == null) {
                        throw IllegalStateException("解压完成，但无法发布目标文件夹 $folderName")
                    }
                    stagingDocId = null
                    completed++
                    ui.post {
                        log("✔ ${archive.name} → $folderName（${result.files} 个文件，${result.bytes} 字节）")
                    }
                } catch (t: Throwable) {
                    var cleanupError: String? = null
                    stagingDocId?.let { stagingId ->
                        try {
                            ZipOps.deleteTree(contentResolver, uri, stagingId)
                        } catch (cleanup: Throwable) {
                            cleanupError = cleanup.message
                        }
                    }
                    if (t is java.io.InterruptedIOException) {
                        cancelled = true
                        val detail = cleanupError?.let { "；暂存清理失败：$it" } ?: "；未生成可见半成品"
                        ui.post { log("⏹ ZIP 解压已取消$detail") }
                        break
                    }
                    failed++
                    val detail = cleanupError?.let { "；暂存清理失败：$it" } ?: "；未留下可见半成品"
                    ui.post { log("✖ ${archive.name} 解压失败：${t.message}$detail") }
                }
            }
            if (cancelled) {
                ui.post { log("⏹ ZIP 解压已停止：成功 $completed，失败 $failed") }
            } else {
                ui.post { log("🎉 ZIP 解压完成：成功 $completed，失败 $failed") }
            }
        }
    }

    private fun isTextLike(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return false
        val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
        return ext in setOf(
            "txt", "md", "csv", "json", "xml", "html", "htm", "ini", "yaml", "yml",
            "log", "kt", "java", "js", "ts", "css", "gradle", "properties", "srt"
        )
    }

    private fun showTextEditor(target: DocEntry) {
        if (treeUri == null) return
        io.execute {
            val text = try {
                contentResolver.openInputStream(target.uri)?.use {
                    TextBatch.readText(it)
                } ?: throw IllegalStateException("无法读取文件")
            } catch (t: Throwable) {
                ui.post { toast("无法打开 ${target.name}: ${t.message}") }
                return@execute
            }

            ui.post {
                val editor = EditText(this).apply {
                    setText(text)
                    setTextSize(13f)
                    typeface = Typeface.MONOSPACE
                    setHorizontallyScrolling(true)
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    minHeight = dp(300)
                    isSingleLine = false
                }
                val scroll = ScrollView(this).apply {
                    addView(editor)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }
                val dialog = MaterialAlertDialogBuilder(this)
                    .setTitle("编辑 ${target.name}")
                    .setMessage("保存时会创建 UTF-8 副本，不会覆盖原文件")
                    .setView(scroll)
                    .setPositiveButton("保存副本", null)
                    .setNegativeButton("关闭编辑", null)
                    .create()
                var dirty = false
                editor.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        dirty = true
                    }
                    override fun afterTextChanged(s: Editable?) = Unit
                })
                dialog.setCancelable(false)
                dialog.show()
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val edited = editor.text.toString()
                    val lowerName = target.name.lowercase(Locale.ROOT)
                    if (lowerName.endsWith(".json")) {
                        try {
                            TextBatch.validateJson(edited)
                        } catch (t: Throwable) {
                            toast("JSON 格式有误：${t.message}")
                            return@setOnClickListener
                        }
                    }
                    dialog.dismiss()
                    saveTextCopy(target, edited)
                }
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                    if (!dirty) {
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    MaterialAlertDialogBuilder(this)
                        .setMessage("放弃尚未保存的修改？")
                        .setPositiveButton("放弃") { _, _ -> dialog.dismiss() }
                        .setNegativeButton("继续编辑", null)
                        .show()
                }
                dialog.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                        event.action == android.view.KeyEvent.ACTION_UP
                    ) {
                        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                        true
                    } else {
                        false
                    }
                }
            }
        }
    }

    private fun saveTextCopy(target: DocEntry, text: String) {
        val uri = treeUri ?: return
        runTask("保存文本副本") {
            try {
                val dot = target.name.lastIndexOf('.')
                val stem = if (dot > 0) target.name.substring(0, dot) else target.name
                val ext = if (dot > 0) target.name.substring(dot) else ""
                val taken = entries.map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
                val name = FileOps.uniqueName("${stem}_edited$ext", taken)
                val tempName = "${FileOps.TEMP_PREFIX}edited_${System.nanoTime()}.tmp"
                val temp = FileOps.createFile(
                    contentResolver, uri, target.parentDocId, tempName, "application/octet-stream"
                )
                try {
                    val out = contentResolver.openOutputStream(temp, "wt")
                        ?: throw IllegalStateException("无法写入副本")
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    if (FileOps.renameRaw(contentResolver, temp, name) == null) {
                        throw IllegalStateException("副本写入完成，但无法改名为 $name")
                    }
                } catch (t: Throwable) {
                    FileOps.delete(contentResolver, temp)
                    throw t
                }
                ui.post { log("✔ 已保存副本：$name") }
            } catch (t: Throwable) {
                ui.post { log("✖ 保存副本失败：${t.message}") }
            }
        }
    }

    private fun showTextBatch() {
        val list = targets().filter { isTextLike(it.name) }
        if (list.isEmpty()) {
            toast("当前没有文本文件")
            return
        }
        val endings = TextBatch.Ending.values()
        MaterialAlertDialogBuilder(this)
            .setTitle("换行符（${list.size} 个文件）")
            .setItems(endings.map { it.label }.toTypedArray()) { _, e ->
                val encs = TextBatch.Enc.values()
                MaterialAlertDialogBuilder(this)
                    .setTitle("编码")
                    .setItems(encs.map { it.label }.toTypedArray()) { _, c ->
                        MaterialAlertDialogBuilder(this)
                            .setTitle("BOM")
                            .setItems(arrayOf("去掉 BOM", "保留 BOM")) { _, bom ->
                                startTextBatch(list, TextBatch.Options(endings[e], encs[c], bom == 0))
                            }
                            .show()
                    }
                    .show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startTextBatch(list: List<DocEntry>, options: TextBatch.Options) {
        val uri = treeUri ?: return
        runTask("文本批处理") {
            var ok = 0
            var fail = 0
            val taken = entries.map { it.name.lowercase() }.toMutableSet()
            list.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                try {
                    val dot = f.name.lastIndexOf('.')
                    val stem = if (dot > 0) f.name.substring(0, dot) else f.name
                    val extPart = if (dot > 0) f.name.substring(dot) else ""
                    val name = FileOps.uniqueName("${stem}_fixed$extPart", taken)
                    taken.add(name.lowercase(Locale.ROOT))

                    val bytes = (contentResolver.openInputStream(f.uri)
                        ?: throw IllegalStateException("无法读取")).use { TextBatch.convert(it, options) }
                    val tempName = "${FileOps.TEMP_PREFIX}text_${System.nanoTime()}.tmp"
                    val temp = FileOps.createFile(
                        contentResolver, uri, f.parentDocId, tempName, "application/octet-stream"
                    )
                    try {
                        val out = contentResolver.openOutputStream(temp, "wt")
                            ?: throw IllegalStateException("无法写入")
                        out.use { it.write(bytes) }
                        if (FileOps.renameRaw(contentResolver, temp, name) == null) {
                            throw IllegalStateException("无法发布处理结果 $name")
                        }
                    } catch (t: Throwable) {
                        FileOps.delete(contentResolver, temp)
                        throw t
                    }
                    ok++
                    ui.post { log("✔ ${f.name} → $name（${bytes.size} 字节）") }
                } catch (t: Throwable) {
                    fail++
                    ui.post { log("✖ ${f.name}: ${t.message}") }
                }
                ui.post { bar.setProgressCompat((i + 1) * 100 / list.size, true) }
            }
            ui.post { log("🎉 完成 $ok 个，失败 $fail 个") }
        }
    }

    private fun runManifest() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        runTask("生成 SHA-256 清单") {
            val (name, count) = Checksum.buildManifest(
                contentResolver, uri, dir,
                { line -> ui.post { log(line) } },
                { _, _ -> },
                { cancelFlag.get() }
            )
            ui.post {
                if (count == 0) log("没有可校验的文件")
                else log("🎉 已生成 $name，共 $count 条")
            }
        }
    }

    private fun runVerify() {
        val uri = treeUri ?: return
        val dir = currentDirId() ?: return
        runTask("校验清单") {
            val r = Checksum.verifyLatest(
                contentResolver, uri, dir,
                { line -> ui.post { log(line) } },
                { cancelFlag.get() }
            )
            ui.post {
                if (r == null) log("没有找到清单，请先执行「生成 SHA-256 清单」")
                else log("🎉 一致 ${r.ok}，内容变化 ${r.changed}，缺失 ${r.missing}，清单外新增 ${r.extra}")
            }
        }
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        io.shutdownNow()
        super.onDestroy()
    }
}
