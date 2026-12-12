package com.filetoolbox.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {

    companion object {
        private const val REQ_PICK = 1001
        private const val REQ_COVER = 1002
        private const val PREF = "filetoolbox"
        private const val KEY_TREE = "tree_uri"
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)

    private var cBg = 0
    private var cCard = 0
    private var cInk = 0
    private var cInk2 = 0
    private var cAccent = 0

    private lateinit var prefs: SharedPreferences
    private lateinit var tvPath: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var progress: ProgressBar
    private lateinit var cbRecursive: CheckBox
    private lateinit var btnPick: Button
    private lateinit var btnOrganize: Button
    private lateinit var btnDuplicate: Button
    private lateinit var btnRename: Button
    private lateinit var btnCover: Button
    private lateinit var btnCancel: Button

    private var treeUri: Uri? = null
    private var pendingCoverTarget: DocEntry? = null
    private val logLines = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences(PREF, MODE_PRIVATE)
        applyPalette()
        setContentView(buildUi())

        prefs.getString(KEY_TREE, null)?.let {
            treeUri = Uri.parse(it)
            refreshPath()
            log("已恢复上次选择的目录")
        } ?: log("请先点击「选择文件夹」授权一个目录；建议先拿一个测试文件夹跑一遍")
    }

    private fun applyPalette() {
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        if (night) {
            cBg = 0xFF121417.toInt()
            cCard = 0xFF1E2126.toInt()
            cInk = 0xFFE6E8EB.toInt()
            cInk2 = 0xFF9AA0A6.toInt()
            cAccent = 0xFF6E9BFF.toInt()
        } else {
            cBg = 0xFFF5F6FA.toInt()
            cCard = 0xFFFFFFFF.toInt()
            cInk = 0xFF1A1C1E.toInt()
            cInk2 = 0xFF6B7280.toInt()
            cAccent = 0xFF2F6FED.toInt()
        }
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(cBg)
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }

        root.addView(TextView(this).apply {
            text = "智能文件工具箱"
            textSize = 22f
            setTextColor(cInk)
            typeface = Typeface.DEFAULT_BOLD
        })

        root.addView(TextView(this).apply {
            text = "分类 · 查重 · 批量重命名 · 媒体换封面"
            textSize = 12f
            setTextColor(cInk2)
            setPadding(0, dp(4), 0, dp(12))
        })

        tvPath = TextView(this).apply {
            text = "未选择文件夹"
            textSize = 13f
            setTextColor(cInk)
            background = rounded(cCard, dp(12))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(tvPath, lpMatch(dp(58)))

        btnPick = Button(this).apply {
            text = "选择文件夹"
            isAllCaps = false
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
            stateListAnimator = null
            background = rounded(cAccent, dp(12))
            setOnClickListener { pickFolder() }
        }
        root.addView(btnPick, lpMatch(dp(46)).also { it.topMargin = dp(10) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnOrganize = moduleButton("智能分类") { startOrganize() }
        btnDuplicate = moduleButton("文件查重") { startFindDuplicates() }
        btnRename = moduleButton("批量重命名") { showRenameDialog() }
        btnCover = moduleButton("换封面") { showCoverPicker() }
        row.addView(btnOrganize, weighted(dp(6)))
        row.addView(btnDuplicate, weighted(dp(6)))
        row.addView(btnRename, weighted(dp(6)))
        row.addView(btnCover, weighted(0))
        root.addView(row, lpMatch(dp(42)).also { it.topMargin = dp(12) })

        cbRecursive = CheckBox(this).apply {
            text = "包含子文件夹（递归，作用于分类与查重）"
            textSize = 12f
            setTextColor(cInk2)
            isChecked = false
        }
        root.addView(cbRecursive, lpMatch(dp(40)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(cAccent)
        }
        root.addView(progress, lpMatch(dp(8)).also { it.topMargin = dp(4) })

        btnCancel = Button(this).apply {
            text = "取消任务"
            isAllCaps = false
            textSize = 12f
            setTextColor(cInk)
            stateListAnimator = null
            background = rounded(cCard, dp(10))
            visibility = View.GONE
            setOnClickListener {
                cancelFlag.set(true)
                toast("正在停止，当前文件处理完就退出…")
            }
        }
        root.addView(btnCancel, lpMatch(dp(34)).also { it.topMargin = dp(4) })

        tvLog = TextView(this).apply {
            textSize = 11.5f
            setTextColor(cInk)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            background = rounded(cCard, dp(12))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            text = ""
        }
        logScroll = ScrollView(this).apply { isFillViewport = true; addView(tvLog) }
        root.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).also { it.topMargin = dp(10) })

        return root
    }

    private fun moduleButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12.5f
        setTextColor(cInk)
        stateListAnimator = null
        background = rounded(cCard, dp(12))
        setOnClickListener { onClick() }
    }

    private fun weighted(rightMargin: Int) =
        LinearLayout.LayoutParams(0, dp(42), 1f).also { it.rightMargin = rightMargin }

    private fun lpMatch(h: Int) =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, h)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radius.toFloat()
        setColor(color)
    }

    // ---------------- 目录选择 ----------------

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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: SecurityException) {
                log("⚠️ 持久授权失败，重启应用后需重新选择目录")
            }
            treeUri = uri
            prefs.edit().putString(KEY_TREE, uri.toString()).apply()
            refreshPath()
            log("✅ 已选择目录: ${uri.lastPathSegment}")
            return
        }
        if (requestCode == REQ_COVER && resultCode == RESULT_OK) {
            val img = data?.data ?: return
            val target = pendingCoverTarget
            pendingCoverTarget = null
            if (target == null) {
                toast("目标文件记录丢失，请重新选一次")
                return
            }
            applyCover(target, img)
        }
    }

    private fun refreshPath() {
        val uri = treeUri ?: return
        tvPath.text = "当前目录：${uri.lastPathSegment ?: uri.toString()}"
    }

    // ---------------- 模块 1：智能分类 ----------------

    private fun startOrganize() {
        val uri = treeUri
        if (uri == null) {
            toast("请先选择要整理的文件夹")
            return
        }
        val recursive = cbRecursive.isChecked
        runTask(if (recursive) "智能分类（含子文件夹）" else "智能分类") {
            val stats = FileOrganizer.organize(
                cr = contentResolver,
                treeUri = uri,
                recursive = recursive,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { progress.progress = if (t > 0) d * 100 / t else 0 } },
                isCancelled = { cancelFlag.get() }
            )
            ui.post { log("🎉 完成：移动 ${stats.moved} 个，跳过 ${stats.skipped} 个") }
        }
    }

    // ---------------- 模块 2：文件查重 ----------------

    private fun startFindDuplicates() {
        val uri = treeUri
        if (uri == null) {
            toast("请先选择文件夹")
            return
        }
        val recursive = cbRecursive.isChecked
        runTask(if (recursive) "文件查重（含子文件夹）" else "文件查重") {
            val rootId = DocumentsContract.getTreeDocumentId(uri)
            val groups = DuplicateFinder.find(
                cr = contentResolver,
                treeUri = uri,
                rootDocId = rootId,
                recursive = recursive,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { progress.progress = if (t > 0) d * 100 / t else 0 } },
                isCancelled = { cancelFlag.get() }
            )
            ui.post {
                log("🎉 找到 ${groups.size} 组重复文件")
                showDuplicateDialog(groups)
            }
        }
    }

    private fun showDuplicateDialog(groups: List<DuplicateFinder.Group>) {
        if (groups.isEmpty()) {
            toast("没有发现重复文件")
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val checks = ArrayList<Pair<CheckBox, DocEntry>>()

        groups.forEachIndexed { gi, g ->
            box.addView(TextView(this).apply {
                text = "第 ${gi + 1} 组 · ${fmtSize(g.size)} × ${g.files.size} · 可省 ${fmtSize(g.size * (g.files.size - 1))}"
                textSize = 13f
                setTextColor(cInk)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(10), 0, dp(2))
            })
            g.files.forEachIndexed { fi, f ->
                val cb = CheckBox(this).apply {
                    text = if (fi == 0) "${f.name}（默认保留）" else f.name
                    textSize = 12.5f
                    setTextColor(cInk)
                    isChecked = fi != 0
                }
                box.addView(cb)
                checks.add(cb to f)
            }
        }

        val scroll = ScrollView(this).apply { addView(box) }
        scroll.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(340)
        )

        AlertDialog.Builder(this)
            .setTitle("发现 ${groups.size} 组重复文件")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .setPositiveButton("删除选中") { _, _ ->
                val targets = checks.filter { it.first.isChecked }.map { it.second }
                if (targets.isEmpty()) {
                    toast("未选中任何文件")
                    return@setPositiveButton
                }
                deleteFiles(targets)
            }
            .show()
    }

    private fun deleteFiles(targets: List<DocEntry>) {
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在运行，请稍候")
            return
        }
        cancelFlag.set(false)
        progress.progress = 0
        setRunning(true)
        log("▶ 删除 ${targets.size} 个重复文件")
        io.execute {
            var ok = 0
            var fail = 0
            var freed = 0L
            targets.forEachIndexed { i, f ->
                if (cancelFlag.get()) return@forEachIndexed
                if (FileOps.delete(contentResolver, f.uri)) {
                    ok++
                    freed += maxOf(0L, f.size)
                } else {
                    fail++
                }
                ui.post { progress.progress = (i + 1) * 100 / targets.size }
            }
            ui.post {
                log("🎉 已删除 $ok 个，失败 $fail 个，释放约 ${fmtSize(freed)}")
                setRunning(false)
                busy.set(false)
            }
        }
    }

    // ---------------- 模块 3：批量重命名 ----------------

    private fun showRenameDialog() {
        val uri = treeUri
        if (uri == null) {
            toast("请先选择文件夹")
            return
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val etPrefix = EditText(this).apply {
            hint = "前缀，可留空；例如 旅行"
            textSize = 14f
            setTextColor(cInk)
        }
        val cbDate = CheckBox(this).apply {
            text = "加入文件修改日期（yyyyMMdd）"
            textSize = 13f
            setTextColor(cInk)
            isChecked = true
        }
        val cbIndex = CheckBox(this).apply {
            text = "加入序号（01、02…）"
            textSize = 13f
            setTextColor(cInk)
            isChecked = true
        }
        box.addView(etPrefix)
        box.addView(cbDate)
        box.addView(cbIndex)
        box.addView(TextView(this).apply {
            text = "结果示例：旅行_20240101_01_原文件名.jpg\n执行前会先显示完整预览，可确认后再动手。"
            textSize = 11.5f
            setTextColor(cInk2)
            setPadding(0, dp(6), 0, 0)
        })

        AlertDialog.Builder(this)
            .setTitle("批量重命名（仅当前目录第一层）")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("下一步") { _, _ ->
                val prefix = etPrefix.text.toString().trim()
                if (prefix.isEmpty() && !cbDate.isChecked && !cbIndex.isChecked) {
                    toast("请至少设置一项规则")
                    return@setPositiveButton
                }
                if (BatchRenamer.containsIllegal(prefix)) {
                    toast("前缀里有非法字符：\\ / : * ? \" < > |")
                    return@setPositiveButton
                }
                buildRenamePlan(uri, BatchRenamer.Options(prefix, cbDate.isChecked, cbIndex.isChecked))
            }
            .show()
    }

    private fun buildRenamePlan(uri: Uri, options: BatchRenamer.Options) {
        runTask("生成重命名计划") {
            val rootId = DocumentsContract.getTreeDocumentId(uri)
            val entries = FileOps.children(contentResolver, uri, rootId)
            val files = entries.filter { !it.isDir && !it.name.startsWith(".") }
            if (files.isEmpty()) {
                ui.post { log("目录内没有可重命名的文件") }
                return@runTask
            }
            val plan = BatchRenamer
                .buildPlan(files, options, entries.map { it.name }.toSet())
                .filter { it.oldName != it.newName }
            if (plan.isEmpty()) {
                ui.post { log("按当前规则，没有文件名需要变更") }
                return@runTask
            }
            ui.post {
                log("计划重命名 ${plan.size} 个文件，等待确认")
                showRenamePreview(plan)
            }
        }
    }

    private fun showRenamePreview(plan: List<BatchRenamer.PlanItem>) {
        val shown = plan.take(40).joinToString("\n") { "${it.oldName}\n  → ${it.newName}" }
        val tail = if (plan.size > 40) "\n… 另有 ${plan.size - 40} 条未显示" else ""
        val tv = TextView(this).apply {
            text = shown + tail
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(cInk)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        scroll.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, dp(320)
        )
        AlertDialog.Builder(this)
            .setTitle("确认重命名 ${plan.size} 个文件")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("执行") { _, _ -> applyRename(plan) }
            .show()
    }

    private fun applyRename(plan: List<BatchRenamer.PlanItem>) {
        runTask("批量重命名") {
            val (ok, fail) = BatchRenamer.apply(
                contentResolver,
                plan,
                log = { line -> ui.post { log(line) } },
                progress = { d, t -> ui.post { progress.progress = if (t > 0) d * 100 / t else 0 } },
                isCancelled = { cancelFlag.get() }
            )
            ui.post { log("🎉 完成：成功 $ok 个，失败 $fail 个") }
        }
    }

    // ---------------- 模块 4：换封面 ----------------

    private fun showCoverPicker() {
        val uri = treeUri
        if (uri == null) {
            toast("请先选择文件夹")
            return
        }
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在运行，请稍候")
            return
        }
        cancelFlag.set(false)
        logLines.clear()
        tvLog.text = ""
        setRunning(true)
        log("▶ 扫描可换封面的文件（MP3 / EPUB，仅当前目录第一层）")

        io.execute {
            val files = try {
                val rootId = DocumentsContract.getTreeDocumentId(uri)
                FileOps.children(contentResolver, uri, rootId)
                    .filter { !it.isDir && !it.name.startsWith(".") && CoverChanger.kindOf(it.name) != null }
            } catch (t: Throwable) {
                ui.post {
                    log("❌ ${t.message}")
                    setRunning(false)
                    busy.set(false)
                }
                return@execute
            }
            ui.post {
                setRunning(false)
                busy.set(false)
                if (files.isEmpty()) {
                    log("这个目录里没有 MP3 或 EPUB 文件")
                    return@post
                }
                log("找到 ${files.size} 个候选文件")
                val names = files.map { "${it.name}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("选一个文件换封面")
                    .setItems(names) { _, which ->
                        pendingCoverTarget = files[which]
                        log("已选：${files[which].name}")
                        pickCoverImage()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun pickCoverImage() {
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

    private fun applyCover(target: DocEntry, imageUri: Uri) {
        val tree = treeUri ?: return
        runTask("换封面：${target.name}") {
            val cover = CoverArt.prepare(contentResolver, imageUri, 512)
            ui.post { log("封面已压缩为 JPEG（最长边 512px，${fmtSize(cover.size.toLong())}）") }
            val msg = CoverChanger.replace(contentResolver, tree, target, cover)
            ui.post { log("🎉 ${target.name}：$msg") }
        }
    }

    // ---------------- 任务调度 ----------------

    private fun runTask(title: String, block: () -> Unit) {
        if (!busy.compareAndSet(false, true)) {
            toast("已有任务在运行，请稍候")
            return
        }
        cancelFlag.set(false)
        logLines.clear()
        tvLog.text = ""
        progress.progress = 0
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
                }
            }
        }
    }

    private fun setRunning(running: Boolean) {
        progress.visibility = if (running) View.VISIBLE else View.GONE
        btnCancel.visibility = if (running) View.VISIBLE else View.GONE
        btnOrganize.isEnabled = !running
        btnDuplicate.isEnabled = !running
        btnRename.isEnabled = !running
        btnCover.isEnabled = !running
    }

    private fun fmtSize(bytes: Long): String {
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

    private fun log(line: String) {
        logLines.add(line)
        if (logLines.size > 400) logLines.subList(0, logLines.size - 400).clear()
        tvLog.text = logLines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        cancelFlag.set(true)
        io.shutdownNow()
        super.onDestroy()
    }
}
