package pl.czytnikpdf

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private var renderer: PdfRenderer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var file: File? = null
    private var docName = "dokument.pdf"
    private var zoom = 1f
    private var pinch = 1f
    private var night = false
    private var pageRatio = 1.414f
    private var generation = 0
    private val lock = Any()
    private val pool = Executors.newSingleThreadExecutor()

    private lateinit var list: RecyclerView
    private lateinit var scroller: HorizontalScrollView
    private lateinit var empty: View
    private lateinit var scaleDetector: ScaleGestureDetector
    private var adapter: PageAdapter? = null

    private val invertFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )

    private val openDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) loadUri(uri)
    }
    private val saveDoc = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) saveTo(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        File(cacheDir, "docs").deleteRecursively()

        list = findViewById(R.id.list)
        scroller = findViewById(R.id.scroller)
        empty = findViewById(R.id.empty)
        list.layoutManager = LinearLayoutManager(this)
        findViewById<Button>(R.id.openBtn).setOnClickListener { pick() }

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinch = 1f
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                pinch *= d.scaleFactor
                return true
            }

            override fun onScaleEnd(d: ScaleGestureDetector) {
                setZoom(zoom * pinch)
            }
        })
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateInfo()
            }
        })
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (adapter != null) {
            list.post {
                applyWidth()
                adapter?.notifyDataSetChanged()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        synchronized(lock) {
            try {
                renderer?.close()
                pfd?.close()
            } catch (e: Exception) {
            }
            renderer = null
            pfd = null
        }
    }

    // ---------- menu ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val has = file != null
        for (id in listOf(R.id.save, R.id.share, R.id.goto_page, R.id.zoom_in, R.id.zoom_out, R.id.night)) {
            menu.findItem(id)?.isEnabled = has
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.open -> { pick(); true }
            R.id.save -> { saveDoc.launch(safeName(docName)); true }
            R.id.share -> { share(); true }
            R.id.goto_page -> { gotoDialog(); true }
            R.id.zoom_in -> { setZoom(zoom * 1.4f); true }
            R.id.zoom_out -> { setZoom(zoom / 1.4f); true }
            R.id.night -> {
                night = !night
                adapter?.notifyDataSetChanged()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ---------- opening ----------

    private fun pick() {
        openDoc.launch(arrayOf("application/pdf"))
    }

    @Suppress("DEPRECATION")
    private fun streamUri(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM)

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> streamUri(i)
            else -> null
        }
        if (uri != null) loadUri(uri)
    }

    private fun queryName(uri: Uri): String {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) return c.getString(idx)
            }
        } catch (e: Exception) {
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "dokument.pdf"
    }

    private fun safeName(n: String): String {
        var s = n.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
        if (!s.endsWith(".pdf", ignoreCase = true)) s += ".pdf"
        return s
    }

    private fun loadUri(uri: Uri) {
        pool.execute {
            try {
                val name = queryName(uri)
                val dir = File(cacheDir, "docs/" + System.currentTimeMillis())
                dir.mkdirs()
                val out = File(dir, safeName(name))
                val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("brak danych")
                input.use { inp -> out.outputStream().use { o -> inp.copyTo(o) } }
                runOnUiThread { show(out, name) }
            } catch (e: Exception) {
                runOnUiThread { toast("Nie można otworzyć pliku") }
            }
        }
    }

    private fun show(f: File, name: String) {
        var newPfd: ParcelFileDescriptor? = null
        try {
            newPfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
            val newR = PdfRenderer(newPfd)
            val p0 = newR.openPage(0)
            pageRatio = p0.height.toFloat() / p0.width
            p0.close()
            var gen = 0
            synchronized(lock) {
                try {
                    renderer?.close()
                    pfd?.close()
                } catch (e: Exception) {
                }
                renderer = newR
                pfd = newPfd
                generation++
                gen = generation
            }
            val old = file
            file = f
            docName = name
            if (old != null && old != f) old.parentFile?.deleteRecursively()

            zoom = 1f
            adapter = PageAdapter(newR.pageCount, gen)
            list.adapter = adapter
            empty.visibility = View.GONE
            scroller.visibility = View.VISIBLE
            supportActionBar?.title = name
            applyWidth()
            list.post { updateInfo() }
            invalidateOptionsMenu()
        } catch (e: Exception) {
            try {
                newPfd?.close()
            } catch (x: Exception) {
            }
            toast("Nie można otworzyć PDF (uszkodzony lub chroniony hasłem)")
        }
    }

    // ---------- save / share ----------

    private fun saveTo(uri: Uri) {
        val f = file ?: return
        pool.execute {
            try {
                val o = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("brak dostępu")
                o.use { out -> f.inputStream().use { it.copyTo(out) } }
                runOnUiThread { toast("Zapisano") }
            } catch (e: Exception) {
                runOnUiThread { toast("Nie udało się zapisać") }
            }
        }
    }

    private fun share() {
        val f = file ?: return
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, docName)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(i, "Udostępnij PDF"))
        } catch (e: Exception) {
            toast("Nie można udostępnić")
        }
    }

    // ---------- view helpers ----------

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun baseWidth(): Int =
        if (scroller.width > 0) scroller.width else resources.displayMetrics.widthPixels

    private fun pageWidth(): Int = (baseWidth() * zoom).toInt()

    private fun applyWidth() {
        val lp = list.layoutParams
        lp.width = pageWidth()
        list.layoutParams = lp
    }

    private fun setZoom(z: Float) {
        val nz = z.coerceIn(1f, 3f)
        if (adapter == null || nz == zoom) return
        zoom = nz
        applyWidth()
        adapter?.notifyDataSetChanged()
    }

    private fun updateInfo() {
        val a = adapter ?: return
        val lm = list.layoutManager as LinearLayoutManager
        val p = lm.findFirstVisibleItemPosition()
        if (p >= 0) supportActionBar?.subtitle = "${p + 1} / ${a.itemCount}"
    }

    private fun gotoDialog() {
        val a = adapter ?: return
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER
        et.hint = "1–${a.itemCount}"
        AlertDialog.Builder(this)
            .setTitle("Przejdź do strony")
            .setView(et)
            .setPositiveButton("OK") { _, _ ->
                val n = et.text.toString().toIntOrNull()
                if (n != null) {
                    val lm = list.layoutManager as LinearLayoutManager
                    lm.scrollToPositionWithOffset(n.coerceIn(1, a.itemCount) - 1, 0)
                }
            }
            .setNegativeButton("Anuluj", null)
            .show()
    }

    private fun renderPage(i: Int, w: Int, gen: Int): Bitmap? {
        return synchronized(lock) {
            val r = renderer
            if (r == null || gen != generation || i >= r.pageCount) {
                null
            } else {
                r.openPage(i).use { p ->
                    val rw = minOf(w, 2200)
                    val h = (rw.toFloat() * p.height / p.width).toInt().coerceAtLeast(1)
                    val bmp = Bitmap.createBitmap(rw, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                }
            }
        }
    }

    // ---------- adapter ----------

    inner class PageAdapter(private val count: Int, private val gen: Int) :
        RecyclerView.Adapter<PageAdapter.VH>() {

        inner class VH(val img: ImageView) : RecyclerView.ViewHolder(img) {
            var token = 0
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val iv = ImageView(parent.context)
            val lp = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 100)
            lp.setMargins(0, 0, 0, 8)
            iv.layoutParams = lp
            iv.scaleType = ImageView.ScaleType.FIT_XY
            return VH(iv)
        }

        override fun getItemCount(): Int = count

        override fun onBindViewHolder(h: VH, position: Int) {
            val w = pageWidth()
            val lp = h.img.layoutParams
            lp.width = w
            lp.height = (w * pageRatio).toInt()
            h.img.layoutParams = lp
            h.img.setImageBitmap(null)
            if (night) {
                h.img.setColorFilter(invertFilter)
                h.img.setBackgroundColor(Color.BLACK)
            } else {
                h.img.clearColorFilter()
                h.img.setBackgroundColor(Color.WHITE)
            }
            h.token++
            val tok = h.token
            pool.execute {
                val bmp = renderPage(position, w, gen)
                if (bmp != null) {
                    runOnUiThread {
                        if (h.token == tok) {
                            h.img.setImageBitmap(bmp)
                            val l = h.img.layoutParams
                            l.height = (w.toFloat() * bmp.height / bmp.width).toInt()
                            h.img.layoutParams = l
                        }
                    }
                }
            }
        }
    }
}
