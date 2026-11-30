package com.zenotv.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min

/**
 * Prototype poster/channel art — hue-based gradient art + serif initials
 * + rings, exactly like the interactive prototype (index.html art CSS):
 * radial-gradient(circle at 30% 20%, hsl(h,82%,52%), hsl(h,74%,30%) 55%,
 * hsl(h,78%,17%)) + two ring circles + vignette.
 *
 * No image assets are needed: the art is drawn per hue and cached.
 */
object PosterArt {

    // --- Prototype demo metadata (index.html PACKAGES / MOVIES / SERIES) ---
    private val packageHue = mapOf(
        "BEIN SPORTS SD" to 262, "BEIN SPORTS HD" to 270, "BEIN SPORTS 4K" to 278,
        "ALWAN SPORTS" to 205, "STARS PLAY" to 32, "STARS PLAY 4K" to 40,
        "STARS PLAY HD" to 48, "AL KASS HD" to 150, "AL KASS 4K" to 158,
        "OSN MOVIES" to 300, "MBC GROUP" to 190, "FRANCE TV" to 222
    )
    private val packageQuality = mapOf(
        "BEIN SPORTS SD" to "SD", "BEIN SPORTS HD" to "FHD", "BEIN SPORTS 4K" to "4K",
        "ALWAN SPORTS" to "FHD", "STARS PLAY" to "FHD", "STARS PLAY 4K" to "4K",
        "STARS PLAY HD" to "FHD", "AL KASS HD" to "FHD", "AL KASS 4K" to "4K",
        "OSN MOVIES" to "FHD", "MBC GROUP" to "FHD", "FRANCE TV" to "FHD"
    )
    private val packageBase = mapOf(
        "BEIN SPORTS SD" to "BEIN SPORTS", "BEIN SPORTS HD" to "BEIN SPORTS",
        "BEIN SPORTS 4K" to "BEIN SPORTS", "ALWAN SPORTS" to "ALWAN SPORTS",
        "STARS PLAY" to "STARS PLAY", "STARS PLAY 4K" to "STARS PLAY",
        "STARS PLAY HD" to "STARS PLAY", "AL KASS HD" to "AL KASS",
        "AL KASS 4K" to "AL KASS", "OSN MOVIES" to "OSN MOVIES",
        "MBC GROUP" to "MBC", "FRANCE TV" to "FRANCE"
    )
    private val packageIni = mapOf(
        "BEIN SPORTS SD" to "B", "BEIN SPORTS HD" to "B", "BEIN SPORTS 4K" to "B",
        "ALWAN SPORTS" to "A", "STARS PLAY" to "SP", "STARS PLAY 4K" to "SP",
        "STARS PLAY HD" to "SP", "AL KASS HD" to "AK", "AL KASS 4K" to "AK",
        "OSN MOVIES" to "O", "MBC GROUP" to "M", "FRANCE TV" to "F"
    )

    data class VodMeta(
        val hue: Int, val ini: String, val quality: String,
        val rating: Float, val genre: String, val year: Int, val durMin: Int
    )

    private val movieMeta = mapOf(
        "Le Dernier Phare" to VodMeta(210, "LP", "4K", 8.6f, "Aventure", 2024, 112),
        "Nuit sur la Médina" to VodMeta(28, "NM", "FHD", 8.2f, "Drame", 2023, 98),
        "Vitesse Zéro" to VodMeta(350, "VZ", "4K", 8.9f, "Action", 2024, 125),
        "Le Jardin Secret" to VodMeta(130, "JS", "FHD", 7.8f, "Fantastique", 2022, 107),
        "Horizon Perdu" to VodMeta(200, "HP", "4K", 8.9f, "Science-Fiction", 2025, 136),
        "Opération Phénix" to VodMeta(15, "OP", "FHD", 7.9f, "Action", 2023, 118),
        "Les Sables du Temps" to VodMeta(40, "ST", "4K", 8.4f, "Aventure", 2024, 155),
        "Code Impérial" to VodMeta(265, "CI", "4K", 8.1f, "Espionnage", 2024, 129)
    )
    private val seriesMeta = mapOf(
        "Les Rives du Sud" to VodMeta(190, "RS", "4K", 8.6f, "Drame", 2024, 0),
        "Enquête Capitale" to VodMeta(255, "EC", "FHD", 8.5f, "Policier", 2023, 0),
        "Familles d'Ici" to VodMeta(45, "FI", "FHD", 8.1f, "Comédie", 2024, 0),
        "Orbitale" to VodMeta(285, "OR", "4K", 8.8f, "Science-Fiction", 2025, 0),
        "Dynastie du Sud" to VodMeta(35, "DS", "4K", 9.0f, "Drame historique", 2024, 0),
        "Les Oubliés" to VodMeta(230, "LO", "4K", 8.8f, "Mystère", 2023, 0),
        "La Citadelle" to VodMeta(160, "LC", "4K", 8.3f, "Fantastique", 2025, 0),
        "Sahara Secret" to VodMeta(50, "SS", "FHD", 8.1f, "Documentaire", 2024, 0)
    )

    /** Hue for a channel (by its package) or a VOD title. */
    fun hueFor(title: String, packageName: String? = null): Int {
        packageName?.let { packageHue[it]?.let { return it } }
        packageHue[title]?.let { return it }
        movieMeta[title]?.hue?.let { return it }
        seriesMeta[title]?.hue?.let { return it }
        // Channel "BASE N" — hue = package hue + (N-1)*6, like the prototype.
        val last = title.trim().split(" ").lastOrNull()
        val n = last?.toIntOrNull()
        if (n != null && packageName != null) {
            packageHue[packageName]?.let { return (it + (n - 1) * 6) % 360 }
        }
        return abs(title.hashCode()) % 360
    }

    fun initialsFor(title: String, packageName: String? = null): String {
        movieMeta[title]?.ini?.let { return it }
        seriesMeta[title]?.ini?.let { return it }
        val last = title.trim().split(" ").lastOrNull()
        val n = last?.toIntOrNull()
        if (n != null && packageName != null) {
            return (packageIni[packageName] ?: "") + n
        }
        val words = title.trim().split(" ").filter { it.isNotEmpty() }
        return when {
            words.size >= 2 -> (words.first().first().toString() + words.last().first().toString()).uppercase()
            words.size == 1 -> words.first().take(2).uppercase()
            else -> "?"
        }
    }

    fun qualityFor(title: String, packageName: String? = null): String {
        packageName?.let { packageQuality[it]?.let { return it } }
        packageQuality[title]?.let { return it }
        movieMeta[title]?.quality?.let { return it }
        seriesMeta[title]?.quality?.let { return it }
        return "FHD"
    }

    fun metaFor(title: String): VodMeta? = movieMeta[title] ?: seriesMeta[title]

    // --- Bitmap art -------------------------------------------------------

    private val artCache = LruCache<String, Bitmap>(24)

    private fun hsl(h: Int, s: Float, l: Float): Int {
        val hsv = floatArrayOf(h.toFloat(), s, l)
        return Color.HSVToColor(hsv)
    }

    /**
     * Prototype art: radial gradient (bright at 30%/20%) + two rings +
     * vignette. Drawn once per (hue, size) and cached.
     */
    fun artDrawable(context: Context, hue: Int, widthPx: Int = 288, heightPx: Int = 192): Drawable {
        val key = "$hue-$widthPx-$heightPx"
        var bmp = artCache.get(key)
        if (bmp == null) {
            bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val cx = widthPx * 0.30f
            val cy = heightPx * 0.20f
            val radius = maxOf(widthPx, heightPx) * 0.85f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(hsl(hue, 0.82f, 0.52f), hsl(hue, 0.74f, 0.30f), hsl(hue, 0.78f, 0.17f)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), paint)
            // Rings (prototype .art::before)
            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            val ccx = widthPx * 0.36f
            val ccy = heightPx * 0.42f
            val r = min(widthPx, heightPx)
            ringPaint.color = Color.argb(41, 255, 255, 255); ringPaint.strokeWidth = maxOf(2f, r * 0.012f)
            canvas.drawCircle(ccx, ccy, r * 0.42f, ringPaint)
            ringPaint.color = Color.argb(20, 255, 255, 255)
            canvas.drawCircle(ccx, ccy, r * 0.58f, ringPaint)
            // Vignette (prototype .art::after)
            val vig = Paint(Paint.ANTI_ALIAS_FLAG)
            vig.shader = RadialGradient(
                widthPx * 0.5f, heightPx * 0.5f, maxOf(widthPx, heightPx) * 0.75f,
                intArrayOf(Color.TRANSPARENT, Color.argb(140, 2, 6, 26)),
                floatArrayOf(0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, 0f, widthPx.toFloat(), heightPx.toFloat(), vig)
            artCache.put(key, bmp)
        }
        return BitmapDrawable(context.resources, bmp)
    }

    /** Circular avatar background (prototype avatarSVG radial gradient). */
    fun avatarDrawable(context: Context, hue: Int, sizePx: Int = 120): Drawable {
        val key = "av-$hue-$sizePx"
        var bmp = artCache.get(key)
        if (bmp == null) {
            bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = RadialGradient(
                sizePx * 0.5f, sizePx * 0.32f, sizePx * 0.78f,
                intArrayOf(hsl(hue, 0.85f, 0.62f), hsl(hue, 0.75f, 0.38f), hsl(hue, 0.70f, 0.15f)),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(sizePx * 0.5f, sizePx * 0.5f, sizePx * 0.5f, paint)
            // Silhouette (head + shoulders), like the prototype SVG.
            val sil = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(115, 3, 8, 22) }
            canvas.drawCircle(sizePx * 0.5f, sizePx * 0.38f, sizePx * 0.175f, sil)
            canvas.drawArc(
                sizePx * 0.15f, sizePx * 0.62f, sizePx * 0.85f, sizePx * 1.05f,
                180f, 180f, true, sil
            )
            artCache.put(key, bmp)
        }
        return BitmapDrawable(context.resources, bmp)
    }

    /** Thin white ring (channel logo / preview frame). */
    fun ringDrawable(alpha: Int = 41): Drawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.OVAL
        d.setColor(Color.TRANSPARENT)
        d.setStroke(2, Color.argb(alpha, 255, 255, 255))
        return d
    }

    /** Gold -> cyan gradient text (prototype .rail a span background-clip). */
    fun applyGradientText(view: TextView) {
        view.post {
            if (view.width == 0) return@post
            val shader = LinearGradient(
                0f, 0f, view.width.toFloat(), 0f,
                intArrayOf(
                    Color.parseColor("#ffc94d"), Color.parseColor("#ffe9a8"),
                    Color.parseColor("#7ef0d4"), Color.parseColor("#3fe3ff")
                ),
                null, Shader.TileMode.CLAMP
            )
            view.paint.shader = shader
            view.invalidate()
        }
    }
}
