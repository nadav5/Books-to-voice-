package il.booksvoice.reader

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import java.io.File

/** Cover pictures: the one from the EPUB, or a drawn one with the title for books that have none. */
object Covers {
    const val AUTHORITY = "il.booksvoice.reader.covers"

    /** The stamp makes the car fetch the picture again after it changes. */
    fun uri(id: String): Uri {
        return Uri.parse("content://$AUTHORITY/${Store.key(id)}.jpg?v=${stamp(id)}")
    }
    fun stamp(id: String): Long = Store.coverFile(id).let { if (it.exists()) it.lastModified() / 1000 else 0 }

    /** A tile with the chapter's number, for the car's lists. */
    fun number(id: String, n: Int): Uri = Uri.parse("content://$AUTHORITY/${Store.key(id)}.jpg?n=$n")
    fun numberTile(title: String, n: Int, size: Int = 192): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        backdrop(c, title, size)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = size * (if (n > 99) .38f else .48f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        c.drawText("$n", size / 2f, size / 2f - (p.ascent() + p.descent()) / 2, p)
        return out
    }

    /** Same number as in the web UI, so a book has one colour everywhere. */
    fun hue(title: String): Int {
        var h = 0L
        title.codePoints().forEach { h = (h * 31 + it) % 360 }
        return h.toInt()
    }

    fun bitmap(id: String, title: String, author: String, size: Int = 512): Bitmap {
        val f = Store.coverFile(id)
        if (f.exists()) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            o.inSampleSize = maxOf(1, maxOf(o.outWidth, o.outHeight) / size)
            o.inJustDecodeBounds = false
            BitmapFactory.decodeFile(f.path, o)?.let { return square(it, title, size) }
        }
        return drawn(title, author, size)
    }

    private fun backdrop(c: Canvas, title: String, size: Int) {
        val h = hue(title).toFloat()
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), Paint().apply {
            shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
                Color.HSVToColor(floatArrayOf(h, .55f, .52f)), Color.HSVToColor(floatArrayOf((h + 28) % 360, .65f, .24f)), Shader.TileMode.CLAMP)
        })
    }

    /** Car and notification artwork is square; a tall cover is shown whole on a matching background. */
    private fun square(src: Bitmap, title: String, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        backdrop(c, title, size)
        val k = size.toFloat() / maxOf(src.width, src.height)
        val w = src.width * k; val h = src.height * k
        c.drawBitmap(src, null, android.graphics.RectF((size - w) / 2, (size - h) / 2, (size + w) / 2, (size + h) / 2),
            Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun drawn(title: String, author: String, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        backdrop(c, title, size)
        val pad = size * .1f
        val width = (size - 2 * pad).toInt()
        fun text(s: String, px: Float, bold: Boolean, alpha: Int, lines: Int): StaticLayout {
            val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE; this.alpha = alpha; textSize = px
                typeface = Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
            }
            return StaticLayout.Builder.obtain(s, 0, s.length, p, width).setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL).setMaxLines(lines)
                .setEllipsize(TextUtils.TruncateAt.END).setLineSpacing(0f, 1.05f).build()
        }
        c.save(); c.translate(pad, pad)
        text(title, size * (if (title.length > 28) .12f else .16f), true, 255, 4).draw(c)
        c.restore()
        if (author.isNotBlank()) {
            val a = text(author, size * .065f, false, 205, 1)
            c.save(); c.translate(pad, size - pad - a.height); a.draw(c); c.restore()
        }
        return out
    }
}

/** Hands cover pictures to the car, which may only load them from a content address. Read only. */
class CoverProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("read only")
        val ctx: Context = context ?: return null
        Store.init(ctx)
        val key = (uri.lastPathSegment ?: "").removeSuffix(".jpg")
        val m = Store.list().firstOrNull { Store.key(it.id) == key } ?: throw java.io.FileNotFoundException(key)
        val n = uri.getQueryParameter("n")?.toIntOrNull()?.takeIf { it in 1..m.titles.size }
        // Named by what is really there, not by what was asked for: any app may call this.
        val out = File(ctx.cacheDir, if (n != null) "car-$key-n$n.jpg" else "car-$key-${Covers.stamp(m.id)}.jpg")
        if (!out.exists()) synchronized(this) {
            val tmp = File(out.path + ".tmp")
            tmp.outputStream().use { (if (n != null) Covers.numberTile(m.title, n) else Covers.bitmap(m.id, m.title, m.author, 400)).compress(Bitmap.CompressFormat.JPEG, 88, it) }
            tmp.renameTo(out)
        }
        return ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "image/jpeg"
    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
