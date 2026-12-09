package com.pstv.tv

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Favorites in the same layout as Search: filter chips on top and one row per kind (posters for movies/series, 16:9 for channels). */
class FavoritesActivity : BaseActivity(), CardHost {
    override val baseActivity get() = this
    private lateinit var rv: RecyclerView
    private lateinit var chips: List<TextView>
    private var rows = ArrayList<RowDesc>()
    private var all: List<Item> = emptyList()
    private var filter = 0                                   // 0 All, 1 Movies, 2 TV shows, 3 Live
    private var navBusyUntil = 0L

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        setContentView(R.layout.activity_favorites)
        rv = findViewById(R.id.rows)
        rv.layoutManager = LinearLayoutManager(this); rv.itemAnimator = null
        chips = listOf(R.id.chip_all, R.id.chip_movies, R.id.chip_shows, R.id.chip_live).map { findViewById<TextView>(it) }
        chips.forEachIndexed { i, c ->
            c.setOnClickListener { setFilter(i) }
            c.setOnKeyListener { _, k, e ->
                if (e.action == KeyEvent.ACTION_DOWN && k == KeyEvent.KEYCODE_DPAD_DOWN) { focusRow(0); true } else false
            }
        }
        chips[0].isActivated = true
        reload(focus = true)
    }

    private fun setFilter(i: Int) { filter = i; chips.forEachIndexed { k, c -> c.isActivated = k == i }; build(false) }

    private fun reload(focus: Boolean = false) {
        scope.launch {
            all = withContext(Dispatchers.IO) { Db.favorites(500) }
            build(focus)
        }
    }

    private fun rowOf(key: String, title: String, items: List<Item>) =
        RowDesc(key, title) { _, _ -> emptyList() }.also { it.items.addAll(items); it.started = true; it.done = true }

    private fun build(focus: Boolean) {
        val m = all.filter { it.kind == Kind.MOVIE }; val s = all.filter { it.kind == Kind.SERIES }; val l = all.filter { it.kind == Kind.LIVE }
        rows = ArrayList<RowDesc>().apply {
            if ((filter == 0 || filter == 1) && m.isNotEmpty()) add(rowOf("fav_m", "Movies", m))
            if ((filter == 0 || filter == 2) && s.isNotEmpty()) add(rowOf("fav_s", "TV shows", s))
            if ((filter == 0 || filter == 3) && l.isNotEmpty()) add(rowOf("fav_l", "Channels", l))
        }
        rv.adapter = RowsAdapter(rows, this)
        findViewById<TextView>(R.id.fav_msg).text = when {
            all.isEmpty() -> "Nothing here yet. Press and hold OK on any card, then choose Add to Favorites."
            rows.isEmpty() -> "No favorites in this filter."
            else -> "${all.size} saved  ·  press and hold OK on a card for options"
        }
        if (focus && rows.isNotEmpty()) rv.post { focusRow(0) } else if (focus) chips[filter].requestFocus()
    }

    private fun focusRow(i: Int, tries: Int = 0) {
        val a = rv.adapter as? RowsAdapter ?: return
        if (i !in rows.indices) return
        (rv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, 0)
        val vh = rv.findViewHolderForAdapterPosition(i) as? RowsAdapter.VH
        if (vh == null) { if (tries < 8) rv.post { focusRow(i, tries + 1) }; return }
        a.focusRow(vh, rows[i])
    }

    override fun onCardKey(row: RowDesc, pos: Int, keyCode: Int, e: KeyEvent): Boolean {
        val idx = rows.indexOf(row)
        val now = SystemClock.uptimeMillis()
        if (e.repeatCount > 0 && now < navBusyUntil) return true
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> { navBusyUntil = now + 170; focusRow(idx + 1); true }
            KeyEvent.KEYCODE_DPAD_UP -> { navBusyUntil = now + 170; if (idx <= 0) chips[filter].requestFocus() else focusRow(idx - 1); true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (pos > 0) { navBusyUntil = now + 70; (currentFocus?.parent as? RecyclerView)?.let { moveInRow(it, pos - 1) } }; true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (pos < row.items.size - 1) { navBusyUntil = now + 70; (currentFocus?.parent as? RecyclerView)?.let { moveInRow(it, pos + 1) } }; true }
            else -> false
        }
    }

    override fun onCardClick(item: Item) = Nav.open(this, item)
    override fun onCardLongClick(item: Item) = Nav.info(this, item) { reload() }
    override fun onCardMenu(row: RowDesc, item: Item, anchor: View) = CardMenu.show(this, anchor, CardMenu.forItem(this, item) { reload(true) })
}
