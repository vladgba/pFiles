package x.vladgba.files

import x.vladgba.files.pui.pColor

import x.vladgba.files.pui.PAboutInfo
import x.vladgba.files.pui.showPAbout

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.content.Intent
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity(), Panel.Host {

    private lateinit var prefs: SharedPreferences
    private lateinit var banner: TextView
    private lateinit var progress: ProgressBar
    private lateinit var opStatus: TextView

    // Two file panels, Total Commander style. The bottom bar, search and paste act on the active one.
    private lateinit var panels: List<Panel>
    private lateinit var panes: LinearLayout
    private lateinit var paneDivider: View
    private var activeIndex = 0
    private val active get() = panels[activeIndex]
    private val other get() = panels[1 - activeIndex]
    private val selecting get() = active.selecting

    private val ui = Handler(Looper.getMainLooper())
    override val loader: ExecutorService = Executors.newFixedThreadPool(4)
    private val worker = Executors.newSingleThreadExecutor()
    private var bookmarks: List<File> = emptyList()
    private var busyCount = 0
    private lateinit var normalIcons: LinearLayout
    private lateinit var selectIcons: LinearLayout
    private val selButtons = HashMap<Int, ImageView>()
    private lateinit var pasteButton: ImageView
    private lateinit var dualButton: ImageView
    private lateinit var searchRow: LinearLayout
    private lateinit var searchInput: EditText

    override var roots: List<Storage.Root> = emptyList()
        private set
    private var clip: List<File> = emptyList()
    private var clipMove = false
    private var sortMode = SORT_NAME
    private var sortDesc = false
    override var showHidden = false
        private set
    private var viewStyle = 0
    private var dualMode = false
    private var pendingShizukuDir: File? = null

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = getSharedPreferences("pfiles", MODE_PRIVATE)
        sortMode = prefs.getInt("sort", SORT_NAME)
        sortDesc = prefs.getBoolean("desc", false)
        showHidden = prefs.getBoolean("hidden", false)
        viewStyle = prefs.getInt("view_style", if (prefs.getBoolean("grid", false)) 2 else 0).coerceIn(0, 4)
        dualMode = prefs.getBoolean("dual", false)
        activeIndex = (state?.getInt("active") ?: prefs.getInt("active", 0)).coerceIn(0, 1)
        roots = Storage.roots(this)
        panels = listOf(Panel(this, this), Panel(this, this))
        setContentView(buildUi())
        val first = startDir(state?.getString("cwd") ?: prefs.getString("cwd", null), Storage.primary())
        panels[0].start(first)
        panels[1].start(startDir(state?.getString("cwd2") ?: prefs.getString("cwd2", null), first))
        panels.forEach { it.applyViewMode(viewStyle) }
        applyPaneLayout()
        refreshBar()
        // Copy/cut list survives the activity being rebuilt (theme switch, process death while in background).
        state?.getStringArrayList("clip")?.let { paths ->
            clip = paths.map(::File)
            clipMove = state.getBoolean("clipMove")
            refreshBar()
        }
        if (state == null) {
            val volumes = Storage.volumes(this)
            Thread { try { Trash.purgeOld(volumes) } catch (_: Exception) {} }.start()
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
            }
        }
    }

    private fun startDir(path: String?, fallback: File) = path?.let(::File) ?: fallback

    override fun onResume() {
        super.onResume()
        ShizukuFiles.onChange = {
            roots = Storage.roots(this)
            banner.visibility = if (Storage.hasAccess(this)) View.GONE else View.VISIBLE
            val pending = pendingShizukuDir
            if (pending != null && ShizukuFiles.available()) {
                pendingShizukuDir = null
                active.navigate(pending)
            } else loadShown()
        }
        roots = Storage.roots(this)
        val ok = Storage.hasAccess(this)
        banner.visibility = if (ok) View.GONE else View.VISIBLE
        loadShown() // also picks up changes made by other apps while we were away
    }

    override fun onPause() {
        super.onPause()
        prefs.edit()
            .putString("cwd", panels[0].cwd.path)
            .putString("cwd2", panels[1].cwd.path)
            .putInt("active", activeIndex)
            .apply()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("cwd", panels[0].cwd.path)
        out.putString("cwd2", panels[1].cwd.path)
        out.putInt("active", activeIndex)
        out.putStringArrayList("clip", ArrayList(clip.map { it.path }))
        out.putBoolean("clipMove", clipMove)
    }

    override fun onDestroy() {
        super.onDestroy()
        ShizukuFiles.onChange = null
        FtpFiles.closeAll()
        loader.shutdownNow()
        worker.shutdown() // let a running paste finish
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        onResume()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selecting) { finishSelection(); return }
        if (searchRow.visibility == View.VISIBLE) { closeSearch(); return }
        if (!active.goUp()) super.onBackPressed()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyPaneLayout() // side by side in landscape, stacked in portrait
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun attrRes(attr: Int): Int = Ui.attrRes(this, attr)

    private fun buildUi(): View {
        banner = TextView(this).apply {
            setText(R.string.grant_access)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(pColor(R.color.p_accent_soft))
            setTextColor(pColor(R.color.p_on_accent_soft))
            visibility = View.GONE
            setOnClickListener { Storage.request(this@MainActivity) }
        }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.INVISIBLE
        }
        opStatus = TextView(this).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(pColor(R.color.p_on_accent_soft))
            setBackgroundColor(pColor(R.color.p_accent_soft))
            setPadding(dp(12), dp(2), dp(12), dp(2))
            visibility = View.GONE
        }
        paneDivider = View(this).apply { setBackgroundColor(pColor(R.color.p_line)) }
        panes = LinearLayout(this).apply {
            addView(panels[0])
            addView(paneDivider)
            addView(panels[1])
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(banner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(panes, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(opStatus, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, dp(4)))
            addView(buildBottomBar(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            // Edge-to-edge: keep clear of the status bar on top and the navigation bar / keyboard below.
            setOnApplyWindowInsetsListener { v, insets ->
                val top = Ui.topInset(insets)
                if (Build.VERSION.SDK_INT >= 30) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    v.setPadding(i.left, top, i.right, i.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, top, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
        }
    }

    // ---------------------------------------------------------------- layout + bottom bar
    //
    //   [ Internal › Docs   12 items  |  Internal › DCIM   40 items ]   breadcrumb + count, one per panel
    //   ...list...                    |  ...list...              second panel: side by side in landscape,
    //                                                            stacked in portrait, hidden in one-panel mode
    //   [ search field (when open)                     ✕ ]
    //   [ search | new | panels | storage | refresh | paste | settings ]

    private fun primaryColor() = TypedValue().also { theme.resolveAttribute(android.R.attr.colorPrimary, it, true) }.data

    private fun buildBottomBar(): View {
        searchInput = EditText(this).apply {
            setSingleLine()
            setHint(R.string.search)
            setTextColor(Ui.fg(context))
            setHintTextColor(Ui.fgHint(context))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable) {
                    finishSelection()
                    active.adapter.filter(s.toString())
                }
            })
        }
        searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), 0, 0, 0)
            addView(searchInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            // Deep search: subfolders and file contents, on its own screen.
            addView(Ui.button(context, getString(R.string.search_subfolders)) { openDeepSearch() }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(44)))
            addView(barIcon(R.drawable.ic_close, R.string.close) { closeSearch() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        pasteButton = barIcon(R.drawable.ic_paste, R.string.paste_short) { paste() }.apply { visibility = View.GONE }
        dualButton = barIcon(R.drawable.ic_dual_pane, R.string.two_panels) { onMenuItem(M_DUAL) }
        normalIcons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(
                barIcon(R.drawable.ic_find, R.string.search) { openSearch() },
                barIcon(R.drawable.ic_new_folder, R.string.new_item) { showNewMenu(it) },
                dualButton,
                barIcon(R.drawable.ic_storage, R.string.storage) { showStorageMenu(it) },
                barIcon(R.drawable.ic_refresh, R.string.refresh) { onMenuItem(M_REFRESH) },
                pasteButton,
                barIcon(R.drawable.ic_more, R.string.settings) { showSettingsMenu(it) },
            ).forEach { addView(it, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        }
        // Selection actions replace the normal icons while items are selected (no top action bar).
        selectIcons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            listOf(
                Triple(A_CLOSE, R.drawable.ic_close, R.string.close),
                Triple(A_COPY, R.drawable.ic_copy, R.string.copy),
                Triple(A_CUT, R.drawable.ic_cut, R.string.cut),
                Triple(A_DELETE, R.drawable.ic_delete, R.string.delete),
                Triple(A_SHARE, R.drawable.ic_share, R.string.share),
                Triple(A_ALL, R.drawable.ic_select_all, R.string.select_all),
                Triple(A_RENAME, R.drawable.ic_rename, R.string.rename),
                Triple(A_OPEN_WITH, R.drawable.ic_open_with, R.string.open_with),
                Triple(A_INFO, R.drawable.ic_info, R.string.properties),
                Triple(A_MORE, R.drawable.ic_more, R.string.more), // zip / extract
            ).forEach { (id, icon, label) ->
                val b = barIcon(icon, label) { v -> onSelectionAction(id, v) }
                selButtons[id] = b
                addView(b, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(primaryColor())
            addView(searchRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(normalIcons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(selectIcons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun barIcon(icon: Int, label: Int, onClick: (View) -> Unit) = ImageView(this).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER
        setBackgroundResource(attrRes(android.R.attr.selectableItemBackgroundBorderless))
        contentDescription = getString(label)
        setOnClickListener { onClick(it) }
        setOnLongClickListener { toast(contentDescription); true }
    }

    private fun openSearch() {
        searchRow.visibility = View.VISIBLE
        searchInput.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(searchInput, 0)
    }

    private fun openDeepSearch() {
        val i = android.content.Intent(this, SearchActivity::class.java)
            .putExtra(Openers.EXTRA_PATH, active.cwd.path)
            .putExtra(SearchActivity.EXTRA_NAME, searchInput.text.toString())
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SEARCH)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_TRASH) { loadShown(); return } // restored items reappear
        if ((requestCode != REQ_SEARCH && requestCode != REQ_ANALYZE) || resultCode != RESULT_OK) {
            if (requestCode == REQ_ANALYZE) loadShown() // files may have been deleted there
            return
        }
        val dir = data?.getStringExtra(Openers.EXTRA_PATH)?.let(::File)
            ?.takeIf { ShizukuFiles.isDirectory(it) } ?: return
        active.navigate(dir)
    }

    private fun closeSearch() {
        if (searchRow.visibility != View.VISIBLE) return
        searchInput.setText("") // also clears the filter
        searchRow.visibility = View.GONE
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput.windowToken, 0)
    }

    /** Icon states: paste only with something to paste, dual shows its current setting. */
    private fun refreshBar() {
        if (!::pasteButton.isInitialized) return
        pasteButton.visibility = if (clip.isEmpty()) View.GONE else View.VISIBLE
        pasteButton.contentDescription = getString(R.string.paste, clip.size)
        dualButton.imageAlpha = if (dualMode) 255 else 110
        updateInfo()
    }

    /** Breadcrumb info of each panel: item count, or "3 selected · 1.2 MB"; the active one also shows the paste list. */
    private fun updateInfo() {
        if (!::panels.isInitialized) return
        if (selecting) updateSelectionButtons()
        for (p in panels) {
            val parts = ArrayList<String>()
            if (p.selecting) {
                val sel = p.selected()
                parts += resources.getQuantityString(R.plurals.selected_count, sel.size, sel.size)
                val bytes = sel.filter { !it.isDir }.sumOf { it.size }
                if (bytes > 0) parts += Formatter.formatShortFileSize(this, bytes)
            } else {
                p.itemCount?.let { parts += resources.getQuantityString(R.plurals.items, it, it) }
            }
            if (p === active && clip.isNotEmpty()) parts += resources.getQuantityString(R.plurals.to_paste, clip.size, clip.size)
            p.setInfo(parts.joinToString(" · "))
        }
    }

    private fun showNewMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        if (FtpFiles.isRoot(active.cwd)) {
            popup.menu.add(0, M_FTP_ADD, 0, R.string.ftp_add_connection)
        } else {
            popup.menu.add(0, M_NEW_DIR, 0, R.string.new_folder)
            popup.menu.add(0, M_NEW_FILE, 1, R.string.new_file)
        }
        popup.setOnMenuItemClickListener { onMenuItem(it.itemId) }
        popup.show()
    }

    private fun showSettingsMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        val sort = popup.menu.addSubMenu(0, M_SORT, 0, R.string.sort)
        sort.add(1, M_SORT_NAME, 0, R.string.sort_name)
        sort.add(1, M_SORT_SIZE, 1, R.string.sort_size)
        sort.add(1, M_SORT_DATE, 2, R.string.sort_date)
        sort.add(1, M_SORT_TYPE, 3, R.string.sort_type)
        sort.setGroupCheckable(1, true, true)
        sort.findItem(M_SORT_NAME + sortMode).isChecked = true
        sort.add(2, M_DESC, 4, R.string.descending).apply {
            isCheckable = true
            isChecked = sortDesc
        }
        val view = popup.menu.addSubMenu(0, M_VIEW, 1, R.string.view_style)
        val labels = intArrayOf(R.string.view_details, R.string.view_compact, R.string.view_grid,
            R.string.view_large_icons, R.string.view_table)
        labels.forEachIndexed { style, label ->
            view.add(3, M_VIEW_BASE + style, style, label).isCheckable = true
        }
        view.setGroupCheckable(3, true, true)
        view.findItem(M_VIEW_BASE + viewStyle).isChecked = true
        popup.menu.add(0, M_HIDDEN, 2, R.string.show_hidden).apply {
            isCheckable = true
            isChecked = showHidden
        }
        popup.menu.add(0, M_DEFAULT_APPS, 3, R.string.default_apps)
        popup.menu.add(0, M_MODULES, 3, R.string.modules)
        popup.menu.add(0, M_SETTINGS, 4, R.string.settings)
        popup.menu.add(0, M_ABOUT, 5, R.string.about)
        popup.setOnMenuItemClickListener { item ->
            when {
                item.itemId in M_VIEW_BASE until M_VIEW_BASE + labels.size -> {
                    viewStyle = item.itemId - M_VIEW_BASE
                    prefs.edit().putInt("view_style", viewStyle).apply()
                    panels.forEach { it.applyViewMode(viewStyle) }
                    true
                }
                item.itemId == M_DEFAULT_APPS -> {
                    SettingsDialog.showDefaultApps(this) { refreshFromSettings() }
                    true
                }
                item.itemId == M_SETTINGS -> {
                    SettingsDialog.showSettings(this) { refreshFromSettings() }
                    true
                }
                item.itemId == M_ABOUT -> {
                    showPAbout(PAboutInfo(repo = "pFiles"))
                    true
                }
                else -> onMenuItem(item.itemId)
            }
        }
        popup.show()
    }

    private fun showStorageMenu(anchor: View) {
        val p = PopupMenu(this, anchor)
        roots.forEachIndexed { i, r -> p.menu.add(0, M_ROOT_BASE + i, i, r.label) }
        bookmarks = Places.bookmarks(this)
        bookmarks.forEachIndexed { i, d -> p.menu.add(0, M_BOOKMARK_BASE + i, roots.size + i, "★ " + d.name.ifEmpty { "/" }) }
        val n = roots.size + bookmarks.size
        p.menu.add(0, M_RECENT, n, R.string.recent_files)
        p.menu.add(0, M_TRASH, n + 1, R.string.trash)
        p.menu.add(0, M_ANALYZE, n + 2, R.string.analyze_storage)
        p.menu.add(0, M_FTP_MANAGE, n + 3, R.string.ftp_manage)
        p.menu.add(0, M_FTP_SERVER, n + 4, R.string.ftp_server)
        p.menu.add(0, M_SHIZUKU, n + 5, if (ShizukuFiles.available())
            R.string.shizuku_connected else R.string.shizuku_access)
        p.setOnMenuItemClickListener { onMenuItem(it.itemId) }
        p.show()
    }

    /** Two panels side by side in landscape, one above the other in portrait; one panel when dual mode is off. */
    private fun applyPaneLayout() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        panes.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        fun weighted() = if (landscape) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f)
        panels.forEachIndexed { i, p ->
            p.layoutParams = weighted()
            p.visibility = if (dualMode || i == activeIndex) View.VISIBLE else View.GONE
            p.setActive(i == activeIndex, dualMode)
        }
        paneDivider.layoutParams = if (landscape) LinearLayout.LayoutParams(dp(1), MATCH_PARENT)
            else LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
        paneDivider.visibility = if (dualMode) View.VISIBLE else View.GONE
    }

    private fun shownPanels() = if (dualMode) panels else listOf(active)

    private fun loadShown() = shownPanels().forEach { it.load() }

    override fun busy(on: Boolean) {
        busyCount += if (on) 1 else -1
        progress.visibility = if (busyCount > 0) View.VISIBLE else View.INVISIBLE
    }

    private fun toast(msg: CharSequence) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- navigation & loading

    // ---------------------------------------------------------------- panel callbacks

    override fun onActivate(p: Panel) {
        val i = panels.indexOf(p)
        if (i == activeIndex) return
        // Selection and the name filter belong to the panel they were made in.
        active.finishSelection()
        closeSearch()
        activeIndex = i
        panels.forEachIndexed { j, q -> q.setActive(j == i, dualMode) }
        updateInfo()
    }

    override fun beforeNavigate(p: Panel) {
        if (p === active) closeSearch()
    }

    override fun onOpen(p: Panel, e: Entry) {
        if (InstalledApps.isRoot(p.cwd)) {
            // Backups go to the other panel's folder by default (when it is a real local folder).
            val second = other.cwd.takeIf { !InstalledApps.isRoot(it) && !FtpFiles.isFtp(it) && !FtpFiles.isRoot(it) }
                ?: File(Storage.primary(), "Download/pFiles Backups")
            InstalledApps.showBackup(this, e.file.name, second,
                { dir ->
                    if (ShizukuFiles.available()) p.navigate(dir)
                    else {
                        pendingShizukuDir = dir
                        ShizukuFiles.request(this)
                    }
                },
                { selection -> runOp { InstalledApps.backup(this, selection) } })
            return
        }
        if (FtpFiles.isRoot(p.cwd)) {
            p.navigate(e.file)
            return
        }
        if (FtpFiles.isFtp(e.file)) {
            if (e.isDir) p.navigate(e.file) else FtpFiles.open(this, e.file)
            return
        }
        if (e.isDir) p.navigate(e.file) else Openers.open(this, e.file)
    }

    override fun onLocationChanged(p: Panel) {
        updateInfo() // every panel shows its own count
    }

    override fun onBreadcrumbLongPress(p: Panel, anchor: View, dir: File) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, R.string.edit)
        menu.menu.add(0, 2, 1, R.string.copy)
        menu.menu.add(0, 3, 2, if (Places.isBookmarked(this, dir)) R.string.bookmark_remove else R.string.bookmark_add)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> editPath(p, dir)
                2 -> copyPath(dir)
                3 -> toast(if (Places.toggleBookmark(this, dir)) R.string.bookmark_added else R.string.bookmark_removed)
            }
            true
        }
        menu.show()
    }

    private fun editPath(panel: Panel, dir: File) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(dir.absolutePath)
            setSelection(text.length)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.edit_path)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val path = input.text.toString().trim()
                val target = try { File(path).let { if (it.isAbsolute) it else File(dir, path) }.canonicalFile }
                    catch (_: IOException) { null }
                if (target != null && ShizukuFiles.isDirectory(target)) {
                    panel.navigate(target)
                    dialog.dismiss()
                } else {
                    input.error = getString(R.string.invalid_folder_path)
                }
            }
        }
        dialog.show()
    }

    private fun copyPath(file: File) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.prop_path), file.absolutePath))
        toast(R.string.copied_text)
    }

    override fun onSelectionChanged(p: Panel) {
        if (p !== active) return
        normalIcons.visibility = if (p.selecting) View.GONE else View.VISIBLE
        selectIcons.visibility = if (p.selecting) View.VISIBLE else View.GONE
        updateInfo()
    }

    /** Files dragged from [source] were dropped on [target] (a folder in either panel): ask copy or move. */
    override fun onDrop(source: Panel, files: List<File>, target: File) {
        if (InstalledApps.areApps(files)) { // apps are not files: dropping them just backs up their APKs
            if (InstalledApps.isRoot(target)) return
            AlertDialog.Builder(this)
                .setTitle(files.singleOrNull()?.name ?: resources.getQuantityString(R.plurals.items, files.size, files.size))
                .setMessage(getString(R.string.backup_apks_to, target.path))
                .setPositiveButton(R.string.backup_app) { _, _ -> source.finishSelection(); backupApps(files, target) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        when (FileOps.checkDrop(files, target)) {
            FileOps.DropCheck.NOTHING_TO_DO -> return
            FileOps.DropCheck.INTO_ITSELF -> { toast(R.string.into_itself); return }
            FileOps.DropCheck.OK -> Unit
        }
        val what = files.singleOrNull()?.name ?: resources.getQuantityString(R.plurals.items, files.size, files.size)
        AlertDialog.Builder(this)
            .setTitle(what)
            .setMessage(getString(R.string.drop_to, target.path))
            .setPositiveButton(R.string.copy) { _, _ -> source.finishSelection(); transfer(files, target, false) }
            .setNeutralButton(R.string.move) { _, _ -> source.finishSelection(); transfer(files, target, true) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun comparator(): Comparator<Entry> {
        val byName = compareBy(String.CASE_INSENSITIVE_ORDER) { e: Entry -> e.name }
        var c: Comparator<Entry> = when (sortMode) {
            SORT_SIZE -> compareBy<Entry> { it.size }.then(byName)
            SORT_DATE -> compareBy<Entry> { it.modified }.then(byName)
            SORT_TYPE -> compareBy(String.CASE_INSENSITIVE_ORDER) { e: Entry -> e.ext }.then(byName)
            else -> byName
        }
        // Not c.reversed(): that's Java 8's Comparator default method, missing below API 24 (minSdk is 21).
        if (sortDesc) c = java.util.Collections.reverseOrder(c)
        return compareBy<Entry> { !it.isDir }.then(c) // folders always on top
    }

    // ---------------------------------------------------------------- options menu

    private fun onMenuItem(id: Int): Boolean {
        when {
            id == M_PASTE -> paste()
            id == M_FTP_ADD -> FtpDialogs.showAddEdit(this) {
                roots = Storage.roots(this)
                loadShown()
            }
            id == M_FTP_MANAGE -> FtpDialogs.showManage(this, { dir -> active.navigate(dir) }) {
                roots = Storage.roots(this)
                loadShown()
            }
            id == M_FTP_SERVER -> FtpDialogs.showServer(this)
            id == M_NEW_DIR -> prompt(R.string.new_folder, "") { name ->
                val f = File(active.cwd, name)
                when {
                    FtpFiles.isFtp(active.cwd) -> {
                        val ok = FtpFiles.mkdir(this, active.cwd, name)
                        if (!ok) toast(R.string.failed) else loadShown()
                    }
                    FileOps.existsNoFollow(f) -> toast(R.string.exists)
                    !(if (ShizukuFiles.useFor(f)) ShizukuFiles.mkdir(f) else f.mkdir()) -> toast(R.string.failed)
                    else -> loadShown()
                }
            }
            id == M_NEW_FILE -> prompt(R.string.new_file, "") { name ->
                val f = File(active.cwd, name)
                when {
                    FtpFiles.isFtp(active.cwd) -> {
                        val ok = FtpFiles.create(this, active.cwd, name)
                        if (!ok) toast(R.string.failed) else loadShown()
                    }
                    else -> {
                        val ok = try { if (ShizukuFiles.useFor(f)) ShizukuFiles.create(f) else f.createNewFile() }
                            catch (e: IOException) { false }
                        if (FileOps.existsNoFollow(f) && !ok) toast(R.string.exists) else if (!ok) toast(R.string.failed) else loadShown()
                    }
                }
            }
            id in M_SORT_NAME..M_SORT_TYPE -> { sortMode = id - M_SORT_NAME; savePrefs(); loadShown() }
            id == M_DESC -> { sortDesc = !sortDesc; savePrefs(); loadShown() }
            id == M_DUAL -> {
                dualMode = !dualMode
                prefs.edit().putBoolean("dual", dualMode).apply()
                if (!dualMode) other.finishSelection()
                applyPaneLayout()
                refreshBar()
                if (dualMode) other.load()
            }
            id == M_HIDDEN -> { showHidden = !showHidden; savePrefs(); refreshBar(); loadShown() }
            id == M_REFRESH -> loadShown()
            id == M_SHIZUKU -> ShizukuFiles.request(this)
            id == M_DEFAULT_APPS -> SettingsDialog.showDefaultApps(this) { refreshFromSettings() }
            id == M_SETTINGS -> SettingsDialog.showSettings(this) { refreshFromSettings() }
            id == M_MODULES -> showModules()
            id == M_RECENT -> showRecents()
            id == M_TRASH -> @Suppress("DEPRECATION") startActivityForResult(Intent(this, TrashActivity::class.java), REQ_TRASH)
            id == M_ANALYZE -> {
                val dir = active.cwd
                if (FtpFiles.isFtp(dir) || FtpFiles.isRoot(dir) || InstalledApps.isRoot(dir) || ShizukuFiles.useFor(dir)) toast(R.string.analyze_local_only)
                else @Suppress("DEPRECATION") startActivityForResult(
                    Intent(this, AnalyzerActivity::class.java).putExtra(Openers.EXTRA_PATH, dir.absolutePath), REQ_ANALYZE)
            }
            id >= M_BOOKMARK_BASE -> bookmarks.getOrNull(id - M_BOOKMARK_BASE)?.let {
                if (it.isDirectory) active.navigate(it) else { Places.toggleBookmark(this, it); toast(R.string.bookmark_gone) }
            }
            id >= M_ROOT_BASE -> roots.getOrNull(id - M_ROOT_BASE)?.let { active.navigate(it.dir) }
            else -> return false // submenu headers: let the popup open the submenu
        }
        return true
    }

    fun refreshFromSettings() {
        sortMode = prefs.getInt("sort", SORT_NAME)
        sortDesc = prefs.getBoolean("desc", false)
        showHidden = prefs.getBoolean("hidden", false)
        val newViewStyle = prefs.getInt("view_style", 0).coerceIn(0, 4)
        if (newViewStyle != viewStyle) {
            viewStyle = newViewStyle
            panels.forEach { it.applyViewMode(viewStyle) }
        }
        val newDualMode = prefs.getBoolean("dual", false)
        if (newDualMode != dualMode) {
            dualMode = newDualMode
            if (!dualMode) other.finishSelection()
            applyPaneLayout()
            if (dualMode) other.load()
        }
        refreshBar()
        loadShown()
    }

    private fun savePrefs() {
        prefs.edit().putInt("sort", sortMode).putBoolean("desc", sortDesc).putBoolean("hidden", showHidden).apply()
    }

    // ---------------------------------------------------------------- selection (long-press)

    private fun selected(): List<Entry> = active.selected()

    private fun finishSelection() = active.finishSelection()

    /** Actions that need exactly one item / no folders hide otherwise. */
    private fun updateSelectionButtons() {
        val sel = selected()
        val one = sel.size == 1
        fun show(id: Int, v: Boolean) { selButtons[id]?.visibility = if (v) View.VISIBLE else View.GONE }
        show(A_RENAME, one)
        show(A_INFO, one)
        show(A_OPEN_WITH, one && !sel[0].isDir)
        show(A_SHARE, sel.isNotEmpty() && sel.none { it.isDir })
    }

    private fun onSelectionAction(id: Int, anchor: View) {
        if (id == A_ALL) { active.selectAll(); return }
        if (id == A_MORE) { showSelectionMore(anchor); return } // keeps the selection until an item is picked
        val sel = selected()
        finishSelection()
        if (sel.isEmpty() || id == A_CLOSE) return
        when (id) {
            A_COPY, A_CUT -> {
                clip = sel.map { it.file }
                clipMove = id == A_CUT
                toast(resources.getQuantityString(R.plurals.copied, clip.size, clip.size))
                refreshBar()
            }
            A_DELETE -> confirmDelete(sel.map { it.file })
            A_RENAME -> rename(sel[0].file)
            A_SHARE -> Openers.share(this, sel.map { it.file })
            A_OPEN_WITH -> Openers.chooser(this, sel[0].file)
            A_INFO -> showInfo(sel[0].file)
        }
    }

    private fun showSelectionMore(anchor: View) {
        val sel = selected()
        if (sel.isEmpty()) return
        val p = PopupMenu(this, anchor)
        p.menu.add(0, A_BATCH_RENAME, 0, R.string.rename_by_pattern)
        p.menu.add(0, A_ZIP, 1, R.string.zip_compress)
        p.menu.add(0, A_ZIP_ENCRYPTED, 2, R.string.zip_compress_encrypted)
        val cmp = compareTargets(sel.map { it.file })
        if (cmp != null) p.menu.add(0, A_COMPARE, 3, R.string.compare)
        if (dualMode) {
            p.menu.add(0, A_COPY_OTHER, 4, R.string.copy_to_other)
            p.menu.add(0, A_MOVE_OTHER, 5, R.string.move_to_other)
        }
        if (sel.size == 1 && !sel[0].isDir && ArchiveOps.isArchive(sel[0].file)) {
            p.menu.add(0, A_ZIP_PREVIEW, 2, R.string.zip_preview)
            p.menu.add(0, A_UNZIP, 3, R.string.zip_extract)
        }
        p.setOnMenuItemClickListener { item ->
            finishSelection()
            when (item.itemId) {
                A_BATCH_RENAME -> batchRename(sel.map { it.file })
                A_ZIP -> compress(sel.map { it.file })
                A_ZIP_ENCRYPTED -> compress(sel.map { it.file }, encrypted = true)
                A_COMPARE -> compareTargets(sel.map { it.file })?.let { DiffActivity.start(this, it.first, it.second) }
                A_ZIP_PREVIEW -> ZipModule.open(this, sel[0].file)
                A_UNZIP -> extract(sel[0].file)
                A_COPY_OTHER, A_MOVE_OTHER -> {
                    val files = sel.map { it.file }
                    val dest = other.cwd
                    when (FileOps.checkDrop(files, dest)) {
                        FileOps.DropCheck.OK -> transfer(files, dest, item.itemId == A_MOVE_OTHER)
                        FileOps.DropCheck.INTO_ITSELF -> toast(R.string.into_itself)
                        FileOps.DropCheck.NOTHING_TO_DO -> toast(R.string.same_folder)
                    }
                }
            }
            true
        }
        p.show()
    }

    /** Two files to compare: the two selected ones, or the selected one and its same-named twin in the other panel. */
    private fun compareTargets(files: List<File>): Pair<File, File>? {
        if (files.any { ShizukuFiles.isDirectory(it) }) return null
        if (files.size == 2) return files[0] to files[1]
        if (files.size == 1 && dualMode) {
            val twin = File(other.cwd, files[0].name)
            if (FileOps.existsNoFollow(twin) && !ShizukuFiles.isDirectory(twin) && twin != files[0]) return files[0] to twin
        }
        return null
    }

    /** Rename by pattern (wildcard or regex, with a counter); see [RenameOps]. */
    private fun batchRename(files: List<File>) {
        BatchRenameDialog.show(this, files) { plan ->
            // Renamed files would no longer be found at their old paths when pasting.
            val moved = plan.renames.map { it.file }.toSet()
            if (clip.any { it in moved }) { clip = clip - moved; refreshBar() }
            runOp { RenameOps.apply(plan) }
        }
    }

    // ---------------------------------------------------------------- zip / unzip

    /** Asks for the archive name (one item: its name; several: the folder's), then packs into the current folder. */
    private fun compress(files: List<File>, encrypted: Boolean = false) {
        val dir = active.cwd
        val one = files.singleOrNull()
        val base = when {
            one == null -> dir.name.ifEmpty { "archive" }
            one.isDirectory -> one.name
            else -> one.name.substringBeforeLast('.').ifEmpty { one.name }
        }
        prompt(R.string.zip_compress, FileOps.unique(dir, "$base.zip").name) { input ->
            val name = if (input.endsWith(".zip", ignoreCase = true)) input else "$input.zip"
            val out = File(dir, name)
            when {
                !FileOps.validName(name) -> toast(R.string.bad_name)
                FileOps.existsNoFollow(out) -> toast(R.string.exists)
                else -> {
                    if (encrypted) ArchivePasswords.choose(this) { password ->
                        compressTo(files, out, password)
                    } else compressTo(files, out, null)
                }
            }
        }
    }

    private fun compressTo(files: List<File>, out: File, password: CharArray?) {
        runOp {
            try {
                if (ShizukuFiles.useFor(out)) ShizukuFiles.zip(files, out, password) ?: 1
                else if (password == null) ZipOps.zip(files, out)
                else PasswordZipOps.create(files, out, password)
            } finally { password?.fill('\u0000') }
        }
    }

    /** Extracts into a new folder named after the archive, next to it ("a.zip" -> "a", or "a (1)" if taken). */
    private fun extract(archive: File) {
        worker.execute {
            val encrypted = try {
                if (ShizukuFiles.useFor(archive)) ShizukuFiles.archiveNeedsPassword(archive)
                else ArchiveOps.needsPassword(archive)
            } catch (_: Exception) { false }
            ui.post {
                if (isFinishing || isDestroyed) return@post
                if (encrypted) ArchivePasswords.ask(this, archive) { extractWithPassword(archive, it) }
                else extractWithPassword(archive, null)
            }
        }
    }

    private fun extractWithPassword(archive: File, password: CharArray?) {
        val parent = archive.parentFile ?: return
        val dest = FileOps.unique(parent, archive.name.substringBeforeLast('.').ifEmpty { archive.name })
        runOp {
            try {
                if (ShizukuFiles.useFor(archive)) ShizukuFiles.extract(archive, dest, password) ?: 1
                    else ArchiveOps.extractAll(archive, dest, password)
            } finally {
                password?.fill('\u0000')
                // Nothing usable came out (empty, unreadable or failed archive): don't leave an empty folder behind.
                if (!ShizukuFiles.useFor(dest) && dest.list()?.isEmpty() == true) dest.delete()
            }
        }
    }

    // ---------------------------------------------------------------- file actions

    private fun prompt(title: Int, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(initial)
            val dot = initial.lastIndexOf('.')
            setSelection(0, if (dot > 0) dot else initial.length) // select name, not extension
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val name = input.text.toString().trim()
                if (FileOps.validName(name)) onOk(name) else toast(R.string.bad_name)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .apply { window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE) }
            .show()
    }

    private fun rename(f: File) = prompt(R.string.rename, f.name) { name ->
        if (name == f.name) return@prompt
        val target = File(f.parentFile, name)
        // Case-only rename ("a.txt" -> "A.txt") is fine on case-insensitive storage, where target "exists" as f.
        val caseOnly = name.equals(f.name, ignoreCase = true)
        when {
            !caseOnly && FileOps.existsNoFollow(target) -> toast(R.string.exists)
            !(if (ShizukuFiles.useFor(f)) ShizukuFiles.rename(f, target) else f.renameTo(target)) -> toast(R.string.failed)
            else -> loadShown()
        }
    }

    private fun confirmDelete(files: List<File>) {
        // The trash is offered for local files on a storage volume; anything else can only be deleted for good.
        val volumes = Storage.volumes(this)
        val canTrash = files.all { !FtpFiles.isFtp(it) && !ShizukuFiles.useFor(it) && Trash.eligible(it, volumes) }
        val toTrash = android.widget.CheckBox(this).apply {
            setText(R.string.trash_move)
            isChecked = prefs.getBoolean("trash", true)
        }
        val box = android.widget.FrameLayout(this).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(toTrash)
        }
        AlertDialog.Builder(this)
            .setMessage(resources.getQuantityString(R.plurals.delete_confirm, files.size, files.size))
            .apply { if (canTrash) setView(box) }
            .setPositiveButton(R.string.delete) { _, _ ->
                clip = clip - files.toSet()
                refreshBar()
                if (canTrash) prefs.edit().putBoolean("trash", toTrash.isChecked).apply()
                if (canTrash && toTrash.isChecked) runOp {
                    var failed = 0
                    files.forEachIndexed { i, f ->
                        OpProgress.report("${f.name} (${i + 1}/${files.size})", i * 100 / files.size)
                        if (!Trash.moveToTrash(f, volumes)) failed++
                    }
                    failed
                } else runOp { FileOps.deleteAll(files) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun paste() {
        val src = clip
        val move = clipMove
        val dest = active.cwd
        if (src.any { FileOps.isInside(dest, it) }) {
            toast(R.string.into_itself)
            return
        }
        if (move) { clip = emptyList(); refreshBar() }
        transferResolving(src, dest, move)
    }

    /** Windows-style: one window listing every name clash with size, date and content hash; differences in bold. */
    private fun backupApps(files: List<File>, dest: File) {
        if (InstalledApps.isRoot(dest)) { toast(R.string.same_folder); return }
        runOp { InstalledApps.backupApks(this, files, dest) }
    }

    private fun transferResolving(files: List<File>, dest: File, move: Boolean) {
        if (InstalledApps.areApps(files)) { backupApps(files, dest); return }
        if (!FileOps.isLocalTransfer(files, dest)) { runOp { FileOps.transfer(files, dest, move) }; return }
        val clashes = FileOps.conflicts(files, dest, move)
        if (clashes.isEmpty()) { runOp { FileOps.transfer(files, dest, move) }; return }
        showMergeDialog(clashes, dest) { choice ->
            runOp { FileOps.transfer(files, dest, move) { choice[it] ?: FileOps.Policy.BOTH } }
        }
    }

    private fun showMergeDialog(clashes: List<File>, dest: File, done: (Map<File, FileOps.Policy>) -> Unit) {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val diffColor = Color.rgb(0xE5, 0x39, 0x35)
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
        val choice = HashMap<File, FileOps.Policy>()
        val groups = ArrayList<android.widget.RadioGroup>()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(16), px(8), px(16), 0) }
        val head = TextView(this).apply { text = getString(R.string.merge_hint, clashes.size) }
        root.addView(head)

        fun bar(label: Int, policy: FileOps.Policy) = android.widget.Button(this).apply {
            setText(label); isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setOnClickListener { groups.forEach { g -> g.check(g.getChildAt(policy.ordinal).id) } }
        }
        root.addView(LinearLayout(this).apply {
            addView(bar(R.string.merge_all_replace, FileOps.Policy.REPLACE))
            addView(bar(R.string.merge_all_both, FileOps.Policy.BOTH))
            addView(bar(R.string.merge_all_skip, FileOps.Policy.SKIP))
        })

        class Side(val file: File) {
            val dir = ShizukuFiles.isDirectory(file)
            val stats = FileOps.stats(file)
            val size = if (dir) stats[1] else file.length()
            val time = file.lastModified()
            @Volatile var hash: String? = null
            @Volatile var hashDone = false
        }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = android.widget.ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        val rows = ArrayList<() -> Unit>()

        clashes.forEach { src ->
            val inc = Side(src)
            val old = Side(File(dest, src.name))
            fun cell(vararg lines: Pair<String, Boolean>) = android.text.SpannableStringBuilder().also { sb ->
                lines.forEachIndexed { i, (t, diff) ->
                    if (i > 0) sb.append('\n')
                    val st = sb.length
                    sb.append(t)
                    if (diff) {
                        sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), st, sb.length, 0)
                        sb.setSpan(android.text.style.ForegroundColorSpan(diffColor), st, sb.length, 0)
                        sb.setSpan(android.text.style.RelativeSizeSpan(1.2f), st, sb.length, 0)
                        // second bold pass via stroke is unavailable; colour + size + bold marks it
                    }
                }
            }
            val tvInc = TextView(this).apply { layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) }
            val tvOld = TextView(this).apply { layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) }
            val sameType = inc.dir == old.dir
            fun render() {
                val sizeDiff = inc.size != old.size
                val timeDiff = inc.time / 1000 != old.time / 1000
                val hashDiff = when {
                    !sameType -> true
                    sizeDiff -> true
                    inc.hashDone && old.hashDone -> inc.hash != old.hash
                    else -> false
                }
                fun hashText(s: Side) = getString(R.string.merge_hash) + " " +
                    (if (s.hashDone) s.hash?.take(12) ?: "?" else "…")
                val note = when {
                    !sameType -> getString(R.string.merge_type_differs)
                    inc.hashDone && old.hashDone -> getString(if (hashDiff) R.string.merge_content_differs else R.string.merge_identical)
                    sizeDiff -> getString(R.string.merge_content_differs)
                    else -> getString(R.string.merge_comparing)
                }
                val noteDiff = hashDiff
                fun build(s: Side, other: Side, title: String) = cell(
                    title to false,
                    (Formatter.formatFileSize(this, s.size) + " (" + s.size + " B)") to sizeDiff,
                    fmt.format(Date(s.time)) + (if (timeDiff) (if (s.time > other.time) "  ▲" else "  ▼") else "") to timeDiff,
                    hashText(s) to hashDiff,
                    (if (s === inc) note else "") to (noteDiff && s === inc)
                )
                tvInc.text = build(inc, old, getString(R.string.merge_incoming))
                tvOld.text = build(old, inc, getString(R.string.merge_existing))
            }
            render()
            rows += { render() }

            val group = android.widget.RadioGroup(this).apply {
                orientation = android.widget.RadioGroup.HORIZONTAL
                val labels = listOf(
                    if (inc.dir && old.dir) R.string.merge_merge else R.string.merge_replace,
                    R.string.merge_both, R.string.merge_skip)
                FileOps.Policy.values().forEachIndexed { i, _ ->
                    addView(android.widget.RadioButton(this@MainActivity).apply {
                        id = View.generateViewId(); setText(labels[i])
                    })
                }
                check(getChildAt(FileOps.Policy.BOTH.ordinal).id)
                setOnCheckedChangeListener { g, id -> choice[src] = FileOps.Policy.values()[g.indexOfChild(g.findViewById(id))] }
            }
            groups += group
            choice[src] = FileOps.Policy.BOTH
            list.addView(TextView(this).apply {
                text = src.name; setTypeface(typeface, android.graphics.Typeface.BOLD); textSize = 16f
                setPadding(0, px(14), 0, px(4))
            })
            list.addView(LinearLayout(this).apply { addView(tvInc); addView(tvOld) })
            list.addView(group)

            Thread {
                for (s in listOf(inc, old)) { s.hash = FileOps.fingerprint(s.file); s.hashDone = true }
                ui.post { render() }
            }.start()
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.merge_title)
            .setView(root)
            .setCancelable(false)
            .setPositiveButton(R.string.merge_continue) { _, _ -> done(choice) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Copy or move [files] into [dest] (drag & drop, "to other panel"); moved files leave the paste list. */
    private fun transfer(files: List<File>, dest: File, move: Boolean) {
        if (move) {
            val moved = files.toSet()
            if (clip.any { it in moved }) { clip = clip - moved; refreshBar() }
        }
        transferResolving(files, dest, move)
    }

    /** Run a blocking op off the UI thread; [op] returns the number of failures. */
    private fun runOp(op: () -> Int) {
        busy(true)
        OpProgress.cancelled = false
        FileOpsService.start(this)
        OpProgress.sink = { text, percent ->
            FileOpsService.update(applicationContext, text, percent)
            ui.post {
                opStatus.text = if (percent >= 0) "$text · $percent%" else text
                opStatus.visibility = View.VISIBLE
                progress.isIndeterminate = percent < 0
                if (percent >= 0) progress.progress = percent
            }
        }
        worker.execute {
            val failed = try { op() } catch (e: Exception) { -1 } finally { FileOpsService.stop(applicationContext) }
            OpProgress.sink = null
            ui.post {
                opStatus.visibility = View.GONE
                progress.isIndeterminate = true
                // isFinishing is false when the activity is recreated (e.g. dark mode switch); isDestroyed isn't.
                if (isFinishing || isDestroyed) return@post
                busy(false)
                when {
                    failed < 0 -> toast(R.string.failed)
                    failed > 0 -> toast(resources.getQuantityString(R.plurals.partly_failed, failed, failed))
                    else -> toast(R.string.done)
                }
                loadShown() // both panels: a copy or move usually touches the other one too
            }
        }
    }

    private fun showInfo(f: File) {
        busy(true)
        worker.execute {
            val (count, bytes) = FileOps.stats(f)
            val remote = ShizukuFiles.stat(f)
            val perms = (if (remote?.optBoolean("read") ?: f.canRead()) "r" else "-") +
                (if (remote?.optBoolean("write") ?: f.canWrite()) "w" else "-") +
                (if (remote?.optBoolean("execute") ?: f.canExecute()) "x" else "-")
            val text = buildString {
                fun field(label: Int, value: String) {
                    if (isNotEmpty()) append("\n\n")
                    append(getString(label)).append('\n').append(value)
                }
                field(R.string.prop_path, f.absolutePath)
                field(R.string.prop_size, getString(R.string.prop_size_value,
                    Formatter.formatFileSize(this@MainActivity, bytes), "%,d".format(bytes)))
                if (remote?.optBoolean("dir") ?: f.isDirectory) {
                    val n = count.toInt()
                    field(R.string.prop_contains, resources.getQuantityString(R.plurals.files, n, n))
                } else {
                    field(R.string.prop_type, Openers.mime(f))
                }
                field(R.string.prop_modified, DateFormat.getDateTimeInstance().format(
                    Date(remote?.optLong("modified") ?: f.lastModified())))
                val access = if (FileOps.isLink(f)) getString(R.string.prop_symlink, perms, f.canonicalPath) else perms
                field(R.string.prop_access, access)
            }
            ui.post {
                if (isFinishing || isDestroyed) return@post
                busy(false)
                val local = !FtpFiles.isFtp(f) && !ShizukuFiles.useFor(f) && f.isFile
                AlertDialog.Builder(this).setTitle(f.name).setMessage(text)
                    .setNeutralButton(R.string.copy_path) { _, _ -> copyPath(f) }
                    .apply { if (local) setNegativeButton(R.string.checksums) { _, _ -> showChecksums(f) } }
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }

    /** CRC32, MD5, SHA-1 and SHA-256 of one file, computed in a single pass with a cancellable progress dialog. */
    private fun showChecksums(f: File) {
        var cancelled = false
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val box = android.widget.FrameLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), 0)
            addView(bar, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val wait = AlertDialog.Builder(this).setTitle(R.string.checksums).setView(box)
            .setNegativeButton(android.R.string.cancel) { _, _ -> cancelled = true }
            .setOnCancelListener { cancelled = true }
            .show()
        Thread {
            val r = try { Checksums.compute(f, { cancelled }) { pct -> ui.post { bar.progress = pct } } } catch (_: Exception) { null }
            ui.post {
                if (isFinishing || isDestroyed) return@post
                wait.dismiss()
                if (cancelled) return@post
                if (r == null) { toast(R.string.failed); return@post }
                val text = "CRC32\n${r.crc32}\n\nMD5\n${r.md5}\n\nSHA-1\n${r.sha1}\n\nSHA-256\n${r.sha256}"
                AlertDialog.Builder(this).setTitle(f.name).setMessage(text)
                    .setNeutralButton(R.string.copy) { _, _ ->
                        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                            .setPrimaryClip(android.content.ClipData.newPlainText("checksums", text))
                    }
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }.start()
    }

    /** Settings > Modules: which built-in viewers claim files and appear in "Open with…". */
    private fun showModules() {
        val all = Openers.all
        val on = BooleanArray(all.size) { Openers.isEnabled(this, all[it]) }
        AlertDialog.Builder(this).setTitle(R.string.modules)
            .setMultiChoiceItems(all.map { getString(it.title) }.toTypedArray(), on) { _, i, checked -> on[i] = checked }
            .setPositiveButton(android.R.string.ok) { _, _ -> all.forEachIndexed { i, m -> Openers.setEnabled(this, m, on[i]) } }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun showRecents() {
        val files = Places.recents(this).filter { it.isFile }
        if (files.isEmpty()) { toast(R.string.recent_none); return }
        AlertDialog.Builder(this).setTitle(R.string.recent_files)
            .setItems(files.map { it.name + "\n" + (it.parent ?: "") }.toTypedArray()) { _, i -> Openers.open(this, files[i]) }
            .setNeutralButton(R.string.recent_clear) { _, _ -> Places.clearRecents(this) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private companion object {
        const val SORT_NAME = 0
        const val SORT_SIZE = 1
        const val SORT_DATE = 2
        const val SORT_TYPE = 3

        const val M_SEARCH = 1
        const val M_PASTE = 2
        const val M_NEW_DIR = 3
        const val M_NEW_FILE = 4
        const val M_SORT = 5
        const val M_SORT_NAME = 10 // M_SORT_NAME + SORT_* must stay contiguous
        const val M_SORT_SIZE = 11
        const val M_SORT_DATE = 12
        const val M_SORT_TYPE = 13
        const val M_DESC = 14
        const val M_HIDDEN = 20
        const val M_STORAGE = 21
        const val M_REFRESH = 22
        const val M_VIEW = 23
        const val M_SHIZUKU = 24
        const val M_DUAL = 25
        const val M_VIEW_BASE = 30
        const val M_ABOUT = 40
        const val M_SETTINGS = 41
        const val M_DEFAULT_APPS = 42
        const val M_FTP_MANAGE = 43
        const val M_FTP_SERVER = 44
        const val M_FTP_ADD = 45
        const val M_MODULES = 46
        const val M_RECENT = 47
        const val M_TRASH = 48
        const val M_ANALYZE = 49
        const val M_ROOT_BASE = 100
        const val M_BOOKMARK_BASE = 1000

        const val A_COPY = 1
        const val A_CUT = 2
        const val A_DELETE = 3
        const val A_ALL = 4
        const val A_RENAME = 5
        const val A_SHARE = 6
        const val A_OPEN_WITH = 7
        const val A_INFO = 8
        const val A_CLOSE = 9
        const val A_MORE = 10
        const val A_ZIP = 11
        const val A_UNZIP = 12
        const val A_BATCH_RENAME = 13
        const val A_ZIP_PREVIEW = 14
        const val A_COPY_OTHER = 15
        const val A_MOVE_OTHER = 16
        const val A_ZIP_ENCRYPTED = 17
        const val A_COMPARE = 18

        const val REQ_SEARCH = 1
        const val REQ_ANALYZE = 2
        const val REQ_TRASH = 3
    }
}
