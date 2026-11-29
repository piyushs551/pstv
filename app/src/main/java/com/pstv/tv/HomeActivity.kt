package com.pstv.tv

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import coil.size.Precision
import coil.size.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shell: tab bar + pages. Tabs: 0 Search (opens its own screen), 1 Home, 2 Live, 3 EPG, 4 Movies, 5 TV shows. */
class HomeActivity : BaseActivity(), CardHost {
    override val baseActivity get() = this

    private lateinit var tabs: LinearLayout
    private lateinit var status: TextView
    private lateinit var rowsPage: View
    private lateinit var livePageView: View
    private lateinit var epgPageView: View
    private lateinit var rowsRv: RecyclerView
    private lateinit var hero: Hero
    private lateinit var live: LivePage
    private lateinit var epg: EpgPage
    private val handler = Handler(Looper.getMainLooper())

    private var tab = 1
    private var adapter: RowsAdapter? = null
    private var rows = ArrayList<RowDesc>()
    private var shownVersion = -1
    private var buildToken = 0
    private var rowsReady = false           // false while a tab's rows are still being built
    private var wantRowFocus = false         // Down was pressed while they were being built: focus the first row when ready
    private var zone = 0                     // where focus last was: 0 banner/tabs, 1 rows (so Right from the side rail returns there)
    private var chromeShown = true
    private var appliedScale = 0
    private var appliedHero = 0
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() { updateClock(); clockHandler.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 300) }
    }

    private fun updateClock() {
        val tv = findViewById<TextView>(R.id.clock)
        if (Prefs.clockMode == "off") { tv.visibility = View.GONE; return }
        tv.visibility = View.VISIBLE
        val f = SimpleDateFormat(if (Prefs.clock24) "EEE, MMM d   HH:mm z" else "EEE, MMM d   h:mm a z", Locale.getDefault())
        f.timeZone = if (Prefs.clockMode == "device") TimeZone.getDefault() else TimeZone.getTimeZone("America/Toronto")
        tv.text = f.format(Date())
    }
    private var curRow = 0
    private var appliedKey = ""
    private lateinit var drawer: RecyclerView

    private val recentsListener: () -> Unit = { refreshPersonalRows() }
    private val repoListener: () -> Unit = {
        status.text = listOf(Repo.status, Epg.status).firstOrNull { it.isNotEmpty() } ?: ""
        if (Db.version != shownVersion) { shownVersion = Db.version; showTab(tab, focus = false) }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_home)
        appliedScale = Prefs.uiScale; appliedKey = Prefs.tmdbKey; appliedHero = Prefs.heroSize
        findViewById<View>(R.id.hero_area).layoutParams.height = heroHeight(this)
        drawer = findViewById(R.id.drawer); drawer.layoutManager = LinearLayoutManager(this)
        tabs = findViewById(R.id.tabs); status = findViewById(R.id.status)
        rowsPage = findViewById(R.id.page_rows); livePageView = findViewById(R.id.page_live); epgPageView = findViewById(R.id.page_epg)
        rowsRv = findViewById(R.id.rows)
        rowsRv.layoutManager = LinearLayoutManager(this)
        rowsRv.itemAnimator = null
        rowsRv.setItemViewCacheSize(2)
        hero = Hero(this)
        live = LivePage(this, livePageView)
        epg = EpgPage(this, epgPageView)

        for (i in 0 until 6) {
            val t = tabs.getChildAt(i)
            t.setOnClickListener { handler.removeCallbacksAndMessages(null); showTab(i, focus = true) }
            t.setOnFocusChangeListener { _, f -> if (f && i != 0 && i != tab && Prefs.tabFocusSwitch) { handler.removeCallbacksAndMessages(null); handler.postDelayed({ showTab(i, focus = false) }, 250) } }
            t.setOnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_DPAD_DOWN && e.action == KeyEvent.ACTION_DOWN) { focusPage(); true } else false }
        }
        findViewById<View>(R.id.rail_search).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<View>(R.id.rail_fav).setOnClickListener { startActivity(Intent(this, FavoritesActivity::class.java)) }
        findViewById<View>(R.id.nav_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        for (id in listOf(R.id.rail_search, R.id.rail_fav, R.id.nav_settings)) findViewById<View>(id).setOnKeyListener { _, k, e ->
            if (k == KeyEvent.KEYCODE_DPAD_RIGHT && e.action == KeyEvent.ACTION_DOWN) { if (drawer.visibility == View.VISIBLE) focusDrawer() else focusPage(); true } else false
        }
        val play = findViewById<View>(R.id.hero_play)
        play.nextFocusUpId = tabs.getChildAt(1).also { if (it.id == View.NO_ID) it.id = View.generateViewId() }.id
        findViewById<View>(R.id.hero_more).nextFocusUpId = play.nextFocusUpId
        val down = View.OnKeyListener { _, k, e -> if (k == KeyEvent.KEYCODE_DPAD_DOWN && e.action == KeyEvent.ACTION_DOWN) { focusRow(0); true } else false }
        play.setOnKeyListener(down); findViewById<View>(R.id.hero_more).setOnKeyListener(down)

        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, n ->
            if (n != null) {
                var x: View? = n; var inRows = false
                while (x != null) { if (x === rowsRv) { inRows = true; break }; x = x.parent as? View }
                if (inRows) zone = 1 else if (inTabs(n) || n.id == R.id.hero_play || n.id == R.id.hero_more) zone = 0
            }
        }
        Repo.recentsListeners.add(recentsListener)
        Repo.listeners.add(repoListener)
        shownVersion = Db.version
        showTab(1, focus = true)
    }

    override fun onStart() {
        super.onStart()
        clockHandler.removeCallbacks(clockTick); clockHandler.post(clockTick)
        Repo.scope.launch { Db.pruneAudioPrefs() }
        if (appliedScale != Prefs.uiScale || appliedHero != Prefs.heroSize) { recreate(); return }
        if (appliedKey != Prefs.tmdbKey) { appliedKey = Prefs.tmdbKey; showTab(tab, false); return }   // TMDB key added/changed in Settings
        repoListener()
        refreshPersonalRows()
    }

    override fun onStop() { clockHandler.removeCallbacks(clockTick); super.onStop() }

    override fun onDestroy() { Repo.listeners.remove(repoListener); Repo.recentsListeners.remove(recentsListener); handler.removeCallbacksAndMessages(null); super.onDestroy() }

    private fun openDrawer() {
        if (rows.isEmpty()) return
        val titles = listOf("") + rows.map { it.title }       // entry 0 = sort control
        drawer.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = titles.size
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder {
                val tv = TextView(p.context).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 3) }
                    setPadding(dp(context, 14), dp(context, 9), dp(context, 14), dp(context, 9))
                    setBackgroundResource(R.drawable.cat_bg); isFocusable = true; maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END; type(R.dimen.type_body)
                    setTextColor(resources.getColorStateList(R.drawable.tab_text, null))
                }
                return object : RecyclerView.ViewHolder(tv) {}
            }
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, i: Int) {
                val tv = h.itemView as TextView
                if (i == 0) {
                    tv.text = "⇅  Sort: ${Sorts.label(Prefs.itemSort)}"; tv.isActivated = false
                    tv.setOnClickListener { Prefs.itemSort = Sorts.next(Prefs.itemSort); tv.text = "⇅  Sort: ${Sorts.label(Prefs.itemSort)}"; buildRows(tab, false); toast("Sorted: ${Sorts.label(Prefs.itemSort)}") }   // list stays open
                } else {
                    tv.text = titles[i]; tv.isActivated = i - 1 == curRow
                    tv.setOnClickListener { closeDrawer(false); focusRow(i - 1) }
                }
                tv.setOnKeyListener { _, k, e ->
                    if (e.action != KeyEvent.ACTION_DOWN) false
                    else when (k) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { closeDrawer(true); true }                           // back to the row you were on
                        KeyEvent.KEYCODE_DPAD_LEFT -> { findViewById<View>(R.id.rail_search).requestFocus(); true }   // to the side tray, list stays open
                        else -> false
                    }
                }
            }
        }
        drawer.visibility = View.VISIBLE
        (drawer.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(curRow + 1, dp(this, 80))
        drawer.post { (drawer.layoutManager as LinearLayoutManager).findViewByPosition(curRow + 1)?.requestFocus() }
    }

    /** Focus the category list entry of the row you were on (entry 0 is the sort control). */
    private fun focusDrawer(tries: Int = 0) {
        val lm = drawer.layoutManager as LinearLayoutManager
        val v = lm.findViewByPosition(curRow + 1)
        if (v != null) { v.requestFocus(); return }
        lm.scrollToPositionWithOffset(curRow + 1, dp(this, 80))
        if (tries < 5) drawer.post { focusDrawer(tries + 1) }
    }

    private fun closeDrawer(refocus: Boolean) { drawer.visibility = View.GONE; if (refocus) focusRow(curRow) }

    private fun inTabs(v: View?): Boolean { var x: View? = v; while (x != null) { if (x === tabs) return true; x = x.parent as? View }; return false }

    /** Back: deep in a page -> top + tab bar focused; on a non-Home tab -> Home; on Home -> exit. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val onTabs = inTabs(currentFocus)
        when {
            drawer.visibility == View.VISIBLE -> closeDrawer(true)
            epg.panelOpen -> epg.closePanel()
            !onTabs && (tab == 1 || tab == 4 || tab == 5) -> {
                (rowsRv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(0, 0)
                setChrome(true); focusTabs()
            }
            !onTabs -> focusTabs()
            tab != 1 -> { showTab(1, focus = false); tabs.getChildAt(1).requestFocus() }
            else -> super.onBackPressed()
        }
    }

    /** Tab bar and hero are shown on the first row only; below it they fade/collapse to give rows more room. */
    private fun setChrome(show: Boolean, force: Boolean = false) {
        if (chromeShown == show && !force) return
        chromeShown = show
        tabs.animate().cancel()
        if (Anim.dur == 0L) tabs.alpha = if (show) 1f else 0f else tabs.animate().alpha(if (show) 1f else 0f).setDuration(Anim.dur).start()
        // The banner stays where it is on every row; only the tab bar fades. Rows always sit below the banner.
        findViewById<View>(R.id.hero_area).visibility = if (Prefs.hero) View.VISIBLE else View.GONE
        rowsPage.setPadding(0, if (Prefs.hero) 0 else dp(this, 84), 0, 0)
    }

    // ---- tabs -----------------------------------------------------------------------------------

    fun focusTabs() { setChrome(true); tabs.getChildAt(tab).requestFocus() }

    private fun focusPage() {
        when (tab) {
            1, 4, 5 -> if (zone == 1 && rows.isNotEmpty()) focusRow(curRow) else if (Prefs.hero) findViewById<View>(R.id.hero_play).requestFocus() else focusRow(0)
            2 -> live.focusFirst()
            3 -> epg.focusFirst()
        }
    }

    private fun showTab(i: Int, focus: Boolean) {
        if (i == 0) { startActivity(Intent(this, SearchActivity::class.java)); return }
        tab = i
        for (k in 1 until 6) tabs.getChildAt(k).isActivated = (k == i)
        val isRows = i == 1 || i == 4 || i == 5
        rowsPage.visibility = if (isRows) View.VISIBLE else View.GONE
        livePageView.visibility = if (i == 2) View.VISIBLE else View.GONE
        epgPageView.visibility = if (i == 3) View.VISIBLE else View.GONE
        if (i != 3) epg.hidePanel()
        setChrome(true, force = true)
        when (i) {
            1, 4, 5 -> { clearRows(); buildRows(i, focus) }
            2 -> live.show(focus)
            3 -> epg.show(focus)
        }
    }

    // ---- rows (Home / Movies / TV shows) --------------------------------------------------------

    private fun groupRows(kind: Kind) = Categories.apply(kind, Db.groups(kind)).map { g -> RowDesc("g:${g.kind}:${g.name}", g.name) { o, l -> Db.page(g.kind, g.name, o, l) } }

    private fun trending(kind: Kind) = RowDesc(if (kind == Kind.MOVIE) "trendm" else "trends",
        if (kind == Kind.MOVIE) "Today's trending movies" else "Today's trending series", ranked = true, lazy = true) { o, _ -> if (o == 0) Tmdb.trendingInPlaylist(kind) else emptyList() }
    private fun popular(kind: Kind) = RowDesc(if (kind == Kind.MOVIE) "popm" else "pops",
        if (kind == Kind.MOVIE) "Popular movies" else "Popular series", lazy = true) { o, _ -> if (o == 0) Tmdb.popularInPlaylist(kind) else emptyList() }
    private fun topRated(kind: Kind) = RowDesc(if (kind == Kind.MOVIE) "topm" else "tops",
        if (kind == Kind.MOVIE) "Top rated movies" else "Top rated series", ranked = true, lazy = true) { o, _ -> if (o == 0) Tmdb.topRatedInPlaylist(kind) else emptyList() }

    private fun homeRow(key: String): RowDesc? = when (key) {
        "recentm" -> RowDesc("recentm", "Continue watching movies") { o, _ -> if (o == 0) Db.recents(30, Kind.MOVIE) else emptyList() }
        "recents" -> RowDesc("recents", "Continue watching series") { o, _ -> if (o == 0) Db.recents(30, Kind.SERIES) else emptyList() }
        "recent" -> RowDesc("recent", "Continue Watching") { o, _ -> if (o == 0) Db.recents() else emptyList() }
        "trendm" -> if (Tmdb.enabled) trending(Kind.MOVIE) else null
        "trends" -> if (Tmdb.enabled) trending(Kind.SERIES) else null
        "popm" -> if (Tmdb.enabled) popular(Kind.MOVIE) else null
        "pops" -> if (Tmdb.enabled) popular(Kind.SERIES) else null
        "topm" -> if (Tmdb.enabled) topRated(Kind.MOVIE) else null
        "tops" -> if (Tmdb.enabled) topRated(Kind.SERIES) else null
        "favs" -> RowDesc("favs", "Favorites") { o, _ -> if (o == 0) Db.favorites() else emptyList() }
        "livehist" -> RowDesc("livehist", "Recently watched channels") { o, _ -> if (o == 0) Db.recentLive() else emptyList() }
        "newm" -> RowDesc("newm", "Recently added (movies)") { o, l -> Db.latest(Kind.MOVIE, o, l) }
        "news" -> RowDesc("news", "Recently added (series)") { o, l -> Db.latest(Kind.SERIES, o, l) }
        else -> null
    }

    /** Empties the list at once when a tab is chosen, so the previous tab's rows are never shown or navigated while the new ones load. */
    private fun clearRows() {
        rowsReady = false; wantRowFocus = false; buildToken++
        rows = ArrayList()
        adapter = RowsAdapter(rows, this).also { rowsRv.adapter = it }
        hero.loading()
    }

    private fun buildRows(which: Int, focus: Boolean) {
        val token = ++buildToken
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                val r = ArrayList<RowDesc>()
                when (which) {
                    1 -> Prefs.homeRows.split(',').filter { it.isNotBlank() && !it.startsWith("!") }.forEach { k -> homeRow(k)?.let(r::add) }
                    4 -> {
                        r += RowDesc("recentm", "Continue watching") { o, _ -> if (o == 0) Db.recents(30, Kind.MOVIE) else emptyList() }
                        if (Tmdb.enabled) { r += trending(Kind.MOVIE); r += popular(Kind.MOVIE); r += topRated(Kind.MOVIE) }
                        r += homeRow("newm")!!; r += groupRows(Kind.MOVIE)
                    }
                    else -> {
                        r += RowDesc("recents", "Continue watching") { o, _ -> if (o == 0) Db.recents(30, Kind.SERIES) else emptyList() }
                        if (Tmdb.enabled) { r += trending(Kind.SERIES); r += popular(Kind.SERIES); r += topRated(Kind.SERIES) }
                        r += homeRow("news")!!; r += groupRows(Kind.SERIES)
                    }
                }
                // Empty non-lazy rows are hidden.
                // Category rows come from the group list, so they are never empty: skip one query per category.
                r.filter { it.ranked || it.lazy || it.key.startsWith("g:") || it.load(0, 1).isNotEmpty() }.toMutableList()
            }
            if (token != buildToken) return@launch
            rows = ArrayList(list)
            adapter = RowsAdapter(rows, this@HomeActivity).also { rowsRv.adapter = it }
            rowsReady = true
            if (rows.isEmpty()) hero.empty() else { if (focus || wantRowFocus) focusRow(0) else hero.show(null) }
            wantRowFocus = false
        }
    }

    /** After coming back from the player/Settings: update Continue Watching / Favorites / Recent channels, adding rows that were empty before. */
    private fun refreshPersonalRows(then: (() -> Unit)? = null) {
        if (tab != 1 && tab != 4 && tab != 5) return
        val keys = when (tab) { 4 -> listOf("recentm"); 5 -> listOf("recents"); else -> listOf("recentm", "recents", "favs", "livehist") }
        scope.launch {
            var rebuild = false
            for (k in keys) {
                if (tab == 1 && !Prefs.homeRows.split(',').contains(k)) continue          // hidden in Settings
                val row = rows.find { it.key == k }
                val fresh = withContext(Dispatchers.IO) { homeRow(k)?.load(0, 60).orEmpty() }
                if (row == null) { if (fresh.isNotEmpty()) rebuild = true; continue }
                if (fresh.isEmpty()) { onRowEmpty(row); continue }
                row.items.clear(); row.items.addAll(fresh); row.done = true; row.started = true
                row.lastPos = row.lastPos.coerceIn(0, maxOf(0, fresh.size - 1))
                adapter?.notifyItemChanged(rows.indexOf(row))
            }
            if (rebuild) buildRows(tab, false)
            then?.let { rowsRv.post(it) }
        }
    }

    private fun focusRow(index: Int, tries: Int = 0) {
        if (!rowsReady && tab in listOf(1, 4, 5)) { wantRowFocus = true; return }
        val a = adapter ?: return
        if (index !in rows.indices) return
        setChrome(index == 0)
        (rowsRv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, 0)
        val vh = rowsRv.findViewHolderForAdapterPosition(index) as? RowsAdapter.VH
        if (vh == null) { if (tries < 8) rowsRv.post { focusRow(index, tries + 1) }; return }
        a.focusRow(vh, rows[index])
    }

    override fun onRowEmpty(row: RowDesc) {
        val i = rows.indexOf(row)
        if (i < 0) return
        rows.removeAt(i)
        adapter?.notifyItemRemoved(i)
        if (rows.isEmpty()) hero.empty()
    }

    // ---- CardHost (rows) ------------------------------------------------------------------------

    override fun onCardFocused(row: RowDesc, pos: Int, item: Item) {
        row.lastPos = pos
        curRow = rows.indexOf(row).coerceAtLeast(0)
        val resume = row.key == "recentm" || row.key == "recents" || row.key == "recent"
        hero.show(item, resume = resume)
        // Warm the hero image for the next few candidates (size-matched so the cache key hits).
        for (j in pos - 1..pos + 4) if (j != pos && j in row.items.indices) Images.preload(row.items[j].heroArt, hero.w, hero.h)
        Enricher.ensure(item) { fresh ->
            val i = row.items.indexOfFirst { it.id == fresh.id }
            if (i >= 0) row.items[i] = fresh
            if (hero.current?.id == fresh.id) hero.show(fresh, instant = true, resume = resume)
        }
    }

    private var navBusyUntil = 0L
    private val dpad = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)

    /** Explicit move inside a row (default focus search loses focus when a held key outruns the layout). */
    private fun moveInRow(rv: RecyclerView, target: Int, tries: Int = 0) {
        val v = (rv.layoutManager as LinearLayoutManager).findViewByPosition(target)
        if (v != null) { v.requestFocus(); return }
        rv.scrollToPosition(target)
        if (tries < 4) rv.post { moveInRow(rv, target, tries + 1) }
    }

    /** Safety net: if a fast key hold ever leaves nothing focused, put focus back where it was. */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Options / Menu button on the remote: jump to the side icon tray with Search highlighted.
        if (e.keyCode == KeyEvent.KEYCODE_MENU) {
            if (e.action == KeyEvent.ACTION_UP) { if (drawer.visibility == View.VISIBLE) closeDrawer(false); setChrome(true); findViewById<View>(R.id.rail_search).requestFocus() }
            return true
        }
        val r = super.dispatchKeyEvent(e)
        if (e.action == KeyEvent.ACTION_UP && e.keyCode in dpad) rowsRv.postDelayed({
            if (currentFocus == null && drawer.visibility != View.VISIBLE && !epg.panelOpen) when (tab) { 1, 4, 5 -> focusRow(curRow); 2 -> live.focusFirst(); 3 -> epg.focusFirst() }
        }, 160)
        return r
    }

    override fun onCardKey(row: RowDesc, pos: Int, keyCode: Int, e: KeyEvent): Boolean {
        val idx = rows.indexOf(row)
        val now = android.os.SystemClock.uptimeMillis()
        // A held key repeats faster than rows can lay out: drop repeats while the previous move settles.
        if (e.repeatCount > 0 && keyCode in dpad && now < navBusyUntil) return true
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { navBusyUntil = now + 170; focusRow(idx + 1); true }
            KeyEvent.KEYCODE_DPAD_UP -> {
                navBusyUntil = now + 170
                if (idx <= 0) { if (Prefs.hero) findViewById<View>(R.id.hero_play).requestFocus() else focusTabs() } else focusRow(idx - 1); true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (pos == 0) { if (tab == 4 || tab == 5) openDrawer() else findViewById<View>(R.id.rail_search).requestFocus() }
                else { navBusyUntil = now + 70; (currentFocus?.parent as? RecyclerView)?.let { moveInRow(it, pos - 1) } }
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (pos < row.items.size - 1) { navBusyUntil = now + 70; (currentFocus?.parent as? RecyclerView)?.let { moveInRow(it, pos + 1) } }
                true
            }
            else -> false
        }
    }

    override fun onCardClick(item: Item) = Nav.open(this, item)

    override fun onCardLongClick(item: Item) = Nav.info(this, item) { refreshPersonalRows() }

    override fun onCardMenu(row: RowDesc, item: Item, anchor: View) {
        val extra = ArrayList<CardMenu.Entry>()
        val cw = when (row.key) { "recentm" -> Kind.MOVIE; "recents" -> Kind.SERIES; else -> null }
        when (row.key) {
            "recentm", "recents", "recent" -> {
                extra += CardMenu.Entry("Remove from Continue watching") { dropCard(row, item) { Db.removeRecent(item.url) } }
                extra += CardMenu.Entry("Clear this list") { dropCard(row, null) { Db.clearRecents(cw) } }
            }
            "livehist" -> {
                extra += CardMenu.Entry("Remove from recent channels") { dropCard(row, item) { Db.removeLiveHist(item.url) } }
                extra += CardMenu.Entry("Clear this list") { dropCard(row, null) { Db.clearLiveHist() } }
            }
        }
        CardMenu.show(this, anchor, CardMenu.forItem(this, item, extra) { refreshPersonalRows { focusRow(curRow) } })
    }

    /** Takes the card (or, with item == null, the whole row) off the screen at once; the database write runs in the background. */
    private fun dropCard(row: RowDesc, item: Item?, op: () -> Unit) {
        val ri = rows.indexOf(row)
        if (item == null) row.items.clear() else row.items.removeAll { it.id == item.id }
        if (ri >= 0) {
            if (row.items.isEmpty()) onRowEmpty(row) else { row.lastPos = row.lastPos.coerceIn(0, row.items.size - 1); adapter?.notifyItemChanged(ri) }
        }
        rowsRv.post { focusRow(curRow.coerceIn(0, maxOf(0, rows.size - 1))) }
        CardMenu.io(this, op)
    }

    fun openCurrent(details: Boolean) {
        val it = hero.current ?: return
        if (details) Nav.details(this, it) else Nav.open(this, it)
    }
}

/**
 * Hero banner. Text (title/chips/plot) comes from local data and is set immediately on focus;
 * the image is debounced ~150 ms and cross-fades between two ImageViews. Nothing here waits on the network.
 */
class Hero(private val act: HomeActivity) {
    private val a: ImageView = act.findViewById(R.id.hero_a)
    private val b: ImageView = act.findViewById(R.id.hero_b)
    private val title: TextView = act.findViewById(R.id.hero_title)
    private val chips = listOf<TextView>(act.findViewById(R.id.hero_c1), act.findViewById(R.id.hero_c2), act.findViewById(R.id.hero_c3))
    private val desc: TextView = act.findViewById(R.id.hero_desc)
    private val handler = Handler(Looper.getMainLooper())
    private var front = a
    private var back = b
    private var shownUrl: String? = null
    private var token = 0

    var current: Item? = null
        private set

    val w = act.resources.displayMetrics.widthPixels
    val h = heroHeight(act)

    init {
        act.findViewById<View>(R.id.hero_play).setOnClickListener { act.openCurrent(false) }
        act.findViewById<View>(R.id.hero_more).setOnClickListener { act.openCurrent(true) }
    }

    private fun setChips(vararg v: String?) { chips.forEachIndexed { i, c -> val t = v.getOrNull(i); c.text = t; c.visibility = if (t.isNullOrBlank()) View.GONE else View.VISIBLE } }

    fun loading() {
        current = null
        title.text = ""; setChips(); desc.text = ""
    }

    fun empty() {
        current = null
        title.text = if (Prefs.hasSource) "Loading your library…" else "Welcome to PSTV"
        setChips()
        desc.text = if (Prefs.hasSource) "Your playlist is being downloaded. This only happens once; it refreshes in the background after that."
        else "Open Settings and add your own M3U URL or Xtream login to get started."
    }

    private val apply = Runnable {
        val item = current ?: return@Runnable
        val url = item.heroArt
        if (url == shownUrl) return@Runnable
        val my = ++token
        if (url.isNullOrBlank()) { swap(null, item, my); return@Runnable }
        back.scaleType = if (item.backdrop != null) ImageView.ScaleType.CENTER_CROP else if (Prefs.heroPoster == "right" || item.kind == Kind.LIVE) ImageView.ScaleType.FIT_END else ImageView.ScaleType.MATRIX
        back.load(url, Images.loader) {
            size(Size(w, h)); precision(Precision.INEXACT)
            listener(onSuccess = { _, _ -> swap(url, item, my) }, onError = { _, _ -> swap(null, item, my) })
        }
    }

    /** Poster-only items in "fill" mode: scale to the banner width and keep the top part (faces) visible. */
    private fun fitTop(v: ImageView) {
        val d = v.drawable ?: return
        val dw = d.intrinsicWidth; val dh = d.intrinsicHeight
        if (dw <= 0 || dh <= 0) return
        val s = maxOf(w.toFloat() / dw, h.toFloat() / dh)
        v.scaleType = ImageView.ScaleType.MATRIX
        v.imageMatrix = android.graphics.Matrix().apply { setScale(s, s); postTranslate(-(dw * s - w) / 2f, -(dh * s - h) * 0.18f) }
    }

    private fun swap(url: String?, item: Item, my: Int) {
        if (my != token) return
        if (url != null && item.backdrop == null && item.kind != Kind.LIVE && Prefs.heroPoster != "right") fitTop(back)
        if (url == null) back.scaleType = ImageView.ScaleType.FIT_XY
        if (url == null) back.setImageDrawable(NameTile(item.name, act, when (item.kind) { Kind.LIVE -> R.drawable.ic_live; Kind.MOVIE -> R.drawable.ic_movies; Kind.SERIES -> R.drawable.ic_shows }))
        shownUrl = url
        back.animate().cancel(); front.animate().cancel()
        if (Anim.dur == 0L) { back.alpha = 1f; front.alpha = 0f }
        else {
            back.alpha = 0f
            back.animate().alpha(1f).setDuration(Anim.dur + 10).setInterpolator(Anim.interp).start()
            front.animate().alpha(0f).setDuration(Anim.dur + 10).setInterpolator(Anim.interp).start()
        }
        val t = front; front = back; back = t
    }

    /** [item] null = keep what is shown (tab switch). */
    fun show(item: Item?, instant: Boolean = false, resume: Boolean = false) {
        if (item == null) return
        current = item
        act.findViewById<TextView>(R.id.hero_play).text = if (resume) "Continue" else "Play"
        title.text = cleanTitle(item.name)
        setChips(
            item.year?.toString() ?: when (item.kind) { Kind.LIVE -> "Live"; Kind.MOVIE -> "Movie"; Kind.SERIES -> "Series" },
            item.rating?.let { "★ %.1f".format(it) },
            item.genres ?: item.group.takeIf { it.isNotBlank() && item.kind != Kind.LIVE },
        )
        desc.text = item.overview ?: if (item.kind == Kind.LIVE) item.group else ""
        handler.removeCallbacks(apply)
        if (instant || !Prefs.hero) apply.run() else handler.postDelayed(apply, 150)
    }
}

/** Banner height as a share of the screen: small 32 %, medium 42 %, large 52 % (Settings > Appearance). */
fun heroHeight(c: android.content.Context): Int =
    (c.resources.displayMetrics.heightPixels * when (Prefs.heroSize) { 0 -> 0.32f; 2 -> 0.52f; else -> 0.42f }).toInt()
