package com.skullcane.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Lists everything downloaded into the app, with play, share, save-a-copy and delete. */
class DownloadsActivity : AppCompatActivity() {

    private lateinit var list: ListView
    private lateinit var empty: TextView
    private val files = ArrayList<File>()
    private val handler = Handler(Looper.getMainLooper())
    private var wasActive = false
    private val selected = LinkedHashSet<String>()
    private val selecting get() = selected.isNotEmpty()

    private val ticker = object : Runnable {
        override fun run() {
            updateActiveBar()
            handler.postDelayed(this, 1000L)
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = files.size
        override fun getItem(position: Int): Any = files[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_download, parent, false)
            val f = files[position]
            v.findViewById<TextView>(R.id.name).text = f.name
            v.findViewById<TextView>(R.id.meta).text =
                Formatter.formatShortFileSize(this@DownloadsActivity, f.length()) + "  -  " +
                    DateFormat.getDateInstance().format(Date(f.lastModified()))
            val on = selected.contains(f.absolutePath)
            v.findViewById<View>(R.id.row).setBackgroundColor(if (on) 0x33FF9D21 else 0x00000000)
            v.findViewById<View>(R.id.check).visibility = if (on) View.VISIBLE else View.GONE
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)
        list = findViewById(R.id.list)
        empty = findViewById(R.id.empty)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            if (selecting) toggle(files[position]) else showActions(files[position])
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            toggle(files[position])
            true
        }
        findViewById<View>(R.id.selClose).setOnClickListener { clearSelection() }
        findViewById<View>(R.id.selAll).setOnClickListener {
            if (selected.size == files.size) clearSelection() else {
                files.forEach { selected.add(it.absolutePath) }
                updateSelection()
            }
        }
        findViewById<View>(R.id.selRename).setOnClickListener { selectedFiles().singleOrNull()?.let { promptRename(it) } }
        findViewById<View>(R.id.selSave).setOnClickListener { saveMany(selectedFiles()) }
        findViewById<View>(R.id.selShare).setOnClickListener { shareMany(selectedFiles()) }
        findViewById<View>(R.id.selDelete).setOnClickListener { confirmDeleteMany(selectedFiles()) }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (selecting) clearSelection() else finish()
            }
        })
        Toast.makeText(this, R.string.dl_hint_select, Toast.LENGTH_SHORT).show()
    }

    private fun selectedFiles(): List<File> = files.filter { selected.contains(it.absolutePath) }

    private fun toggle(f: File) {
        if (!selected.remove(f.absolutePath)) selected.add(f.absolutePath)
        updateSelection()
    }

    private fun clearSelection() {
        selected.clear()
        updateSelection()
    }

    private fun updateSelection() {
        val on = selecting
        findViewById<View>(R.id.selBar).visibility = if (on) View.VISIBLE else View.GONE
        findViewById<View>(R.id.topBar).visibility = if (on) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.selCount).text = getString(R.string.sel_count, selected.size)
        findViewById<View>(R.id.selRename).visibility = if (selected.size == 1) View.VISIBLE else View.GONE
        adapter.notifyDataSetChanged()
    }

    private fun promptRename(file: File) {
        val dot = file.name.lastIndexOf('.')
        val base = if (dot > 0) file.name.substring(0, dot) else file.name
        val input = android.widget.EditText(this).apply {
            setText(base)
            setSelectAllOnFocus(true)
            setSingleLine(true)
            setTextColor(resources.getColor(R.color.text, theme))
        }
        val box = android.widget.FrameLayout(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_rename)
            .setView(box)
            .setPositiveButton(R.string.dl_rename) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val result = Downloads.rename(file, name)
                    Toast.makeText(
                        this,
                        if (result != null) R.string.dl_renamed else R.string.dl_rename_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                    selected.clear()
                    refresh()
                    updateSelection()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Copies the selected files to the phone's Downloads/Skullcane folder (in the background). */
    private fun saveMany(list: List<File>) {
        if (list.isEmpty()) return
        Toast.makeText(this, R.string.dl_saving, Toast.LENGTH_LONG).show()
        val app = applicationContext
        Thread {
            var ok = 0
            for (f in list) if (Downloads.exportCopy(app, f)) ok++
            runOnUiThread {
                val msg = if (Build.VERSION.SDK_INT < 29) getString(R.string.dl_copy_failed)
                else getString(R.string.dl_saved_n, ok, list.size)
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun shareMany(list: List<File>) {
        if (list.isEmpty()) return
        try {
            val i = if (list.size == 1) {
                Intent(Intent.ACTION_SEND)
                    .setType(Downloads.mimeOf(list[0].name))
                    .putExtra(Intent.EXTRA_STREAM, uriFor(list[0]))
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType("*/*")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(list.map { uriFor(it) }))
            }
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.dl_share)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteMany(list: List<File>) {
        if (list.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dl_delete_many, list.size))
            .setMessage(list.joinToString("\n") { it.name })
            .setPositiveButton(R.string.dl_delete) { _, _ ->
                list.forEach { it.delete() }
                selected.clear()
                refresh()
                updateSelection()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    private fun updateActiveBar() {
        val bar = findViewById<View>(R.id.activeBar)
        val title = findViewById<TextView>(R.id.activeTitle)
        val progress = findViewById<ProgressBar>(R.id.activeProgress)
        val info = findViewById<TextView>(R.id.activeInfo)
        val button = findViewById<Button>(R.id.activeButton)
        val clear = findViewById<Button>(R.id.activeClear)
        val waiting = Downloads.waitingLabels()
        val queueNote = if (waiting.isEmpty()) "" else
            "\n" + getString(R.string.dl_queue_waiting, waiting.joinToString(", "))
        clear.text = getString(R.string.dl_clear_queue)
        clear.visibility = if (waiting.isEmpty()) View.GONE else View.VISIBLE
        clear.setOnClickListener {
            Downloads.clearQueue()
            updateActiveBar()
        }
        val file = if (HlsState.active) null else Downloads.progress(this)
        if (HlsState.active) {
            wasActive = true
            bar.visibility = View.VISIBLE
            title.text = getString(R.string.hls_active_title, HlsState.name)
            val total = HlsState.total
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = total == 0
            progress.max = if (total > 0) total else 1
            progress.progress = HlsState.done
            info.text = (if (total > 0) {
                HlsState.phase + ": " + HlsState.done + " / " + total + "  (" + (HlsState.done * 100 / total) + "%)"
            } else {
                HlsState.phase
            }) + queueNote
            button.text = getString(R.string.cancel)
            button.setOnClickListener { HlsState.cancel = true }
        } else if (file != null) {
            wasActive = true
            bar.visibility = View.VISIBLE
            title.text = getString(R.string.dl_active_title, file.name)
            progress.visibility = View.VISIBLE
            if (file.total > 0) {
                progress.isIndeterminate = false
                progress.max = 1000
                progress.progress = (file.done * 1000 / file.total).toInt().coerceIn(0, 1000)
                info.text = (file.done * 100 / file.total).toString() + "%  -  " +
                    Formatter.formatShortFileSize(this, file.done) + " / " +
                    Formatter.formatShortFileSize(this, file.total) + queueNote
            } else {
                progress.isIndeterminate = true
                info.text = (if (file.waitingNetwork) getString(R.string.dl_waiting_network)
                else Formatter.formatShortFileSize(this, file.done)) + queueNote
            }
            button.text = getString(R.string.cancel)
            button.setOnClickListener {
                Downloads.cancelCurrent(this)
                updateActiveBar()
                refresh()
            }
        } else {
            if (wasActive) {
                wasActive = false
                refresh()
            }
            val msg = HlsState.lastMessage
            val unfinished = HlsResume.list(this).firstOrNull()
            if (unfinished != null) {
                bar.visibility = View.VISIBLE
                title.text = getString(R.string.hls_unfinished_title, unfinished.name)
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = false
                progress.max = maxOf(unfinished.total, 1)
                progress.progress = unfinished.done
                val line = getString(R.string.hls_unfinished_info, unfinished.done, unfinished.total)
                info.text = (if (msg.isEmpty()) line else msg + "\n" + line) + queueNote
                button.text = getString(R.string.resume)
                button.setOnClickListener {
                    HlsState.lastMessage = ""
                    HlsService.resume(this, unfinished)
                    updateActiveBar()
                }
                clear.text = getString(R.string.discard)
                clear.visibility = View.VISIBLE
                clear.setOnClickListener {
                    HlsResume.discard(this, unfinished)
                    HlsState.lastMessage = ""
                    updateActiveBar()
                }
            } else if (msg.isEmpty()) {
                bar.visibility = View.GONE
            } else {
                bar.visibility = View.VISIBLE
                title.text = getString(R.string.hls_last_title)
                progress.visibility = View.GONE
                info.text = msg
                button.text = getString(R.string.dismiss)
                button.setOnClickListener {
                    HlsState.lastMessage = ""
                    updateActiveBar()
                }
            }
        }
    }

    private fun refresh() {
        files.clear()
        val found = Downloads.dir(this).listFiles()
            ?.filter {
                it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".part") &&
                    it.name != Downloads.activeFileName
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        files.addAll(found)
        selected.retainAll(files.map { it.absolutePath }.toSet())
        adapter.notifyDataSetChanged()
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showActions(file: File) {
        val items = arrayOf(
            getString(R.string.dl_play),
            getString(R.string.dl_open_with),
            getString(R.string.dl_share),
            getString(R.string.dl_save_copy),
            getString(R.string.dl_rename),
            getString(R.string.dl_delete)
        )
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> PlayerActivity.start(this, file.absolutePath)
                    1 -> openWith(file)
                    2 -> share(file)
                    3 -> saveCopy(file)
                    4 -> promptRename(file)
                    5 -> confirmDelete(file)
                }
            }
            .show()
    }

    private fun uriFor(file: File) = FileProvider.getUriForFile(this, packageName + ".files", file)

    private fun openWith(file: File) {
        try {
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uriFor(file), Downloads.mimeOf(file.name))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.open_with)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun share(file: File) {
        try {
            val i = Intent(Intent.ACTION_SEND)
                .setType(Downloads.mimeOf(file.name))
                .putExtra(Intent.EXTRA_STREAM, uriFor(file))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, getString(R.string.dl_share)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveCopy(file: File) {
        val ok = Downloads.exportCopy(this, file)
        Toast.makeText(
            this,
            if (ok) R.string.dl_copy_saved else R.string.dl_copy_failed,
            Toast.LENGTH_LONG
        ).show()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_delete)
            .setMessage(file.name)
            .setPositiveButton(R.string.dl_delete) { _, _ ->
                file.delete()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
