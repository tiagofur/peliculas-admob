package mx.creapolis.peliculas.android.features.stats

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mx.creapolis.peliculas.android.R
import mx.creapolis.peliculas.android.core.library.LibraryStore
import mx.creapolis.peliculas.android.core.model.MediaKind
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneId

/** Entrada del Top calificadas dentro del resumen. */
data class RecapTopPick(val title: String, val score: Double)

/**
 * Datos puros para el resumen anual compartible (testeables sin Android).
 * Si el usuario tiene actividad en el año indicado, resume ese año; si todas
 * sus marcas son de años previos, resume el total histórico (`isAllTime = true`).
 */
data class YearRecapData(
  val year: Int,
  val isAllTime: Boolean,
  val watchedTotal: Int,
  val watchedMovies: Int,
  val watchedShows: Int,
  val episodesWatched: Int,
  val averageScore: Double,
  val favoriteDecade: String?,
  val topPicks: List<RecapTopPick>,
  val levelNumber: Int,
  val levelName: String,
  val totalPoints: Int,
) {
  companion object {
    fun build(
      state: LibraryStore.State,
      levelNumber: Int,
      levelName: String,
      totalPoints: Int,
      year: Int = LocalDate.now().year,
      zone: ZoneId = ZoneId.systemDefault(),
    ): YearRecapData {
      val allWatched = state.marks[LibraryStore.Kind.WATCHED].orEmpty().filter { !it.value.deleted }
      val yearWatched = allWatched.filter { (_, stamp) ->
        stamp.updatedAt.toInstant().atZone(zone).year == year
      }
      val allTime = yearWatched.isEmpty() && allWatched.isNotEmpty()
      val targetWatched = if (allTime) allWatched else yearWatched

      val allEpisodes = state.episodes.values.filter { !it.deleted }
      val yearEpisodes = allEpisodes.count { it.updatedAt.toInstant().atZone(zone).year == year }
      val episodesCount = if (allTime || yearEpisodes == 0) allEpisodes.size else yearEpisodes

      val liveRatings = state.ratings.filter { !it.value.deleted && it.value.score > 0 }
      val yearRatings = liveRatings.filter { (_, stamp) ->
        stamp.updatedAt.toInstant().atZone(zone).year == year
      }
      val targetRatings = if (allTime || yearRatings.isEmpty()) liveRatings else yearRatings
      val avgScore = if (targetRatings.isEmpty()) 0.0
      else targetRatings.values.sumOf { it.score } / targetRatings.size

      val stats = LibraryStats.build(
        watched = targetWatched,
        ratings = targetRatings,
        episodeCount = episodesCount,
        items = state.items,
      )
      val favoriteDecade = stats.byDecade.maxByOrNull { it.count }?.label

      val topPicks = targetRatings.entries
        .sortedWith(compareByDescending<Map.Entry<*, LibraryStore.RatingStamp>> { it.value.score }
          .thenByDescending { it.value.updatedAt })
        .mapNotNull { (key, stamp) ->
          val title = state.items[key]?.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
          RecapTopPick(title = title, score = stamp.score)
        }
        .take(3)

      return YearRecapData(
        year = year,
        isAllTime = allTime,
        watchedTotal = targetWatched.size,
        watchedMovies = targetWatched.count { it.key.kind == MediaKind.MOVIE },
        watchedShows = targetWatched.count { it.key.kind == MediaKind.TV },
        episodesWatched = episodesCount,
        averageScore = avgScore,
        favoriteDecade = favoriteDecade,
        topPicks = topPicks,
        levelNumber = levelNumber,
        levelName = levelName,
        totalPoints = totalPoints,
      )
    }
  }
}

/**
 * Renderiza una tarjeta vertical 9:16 (1080×1920) lista para compartir en
 * Stories o WhatsApp, usando únicamente Android Canvas (sin dependencias extra).
 */
object YearRecapSharer {

  private const val WIDTH = 1080
  private const val HEIGHT = 1920

  suspend fun share(context: Context, data: YearRecapData) {
    val file = withContext(Dispatchers.IO) {
      val bitmap = render(context, data)
      val dir = File(context.cacheDir, "recap").apply { mkdirs() }
      val out = File(dir, "peliculas-recap-${data.year}.png")
      FileOutputStream(out).use { stream ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 95, stream)
      }
      bitmap.recycle()
      out
    }

    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val shareText = if (data.isAllTime) {
      context.getString(R.string.recap_share_caption_alltime, data.watchedTotal, data.episodesWatched)
    } else {
      context.getString(R.string.recap_share_caption, data.year, data.watchedTotal, data.episodesWatched)
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
      type = "image/png"
      putExtra(Intent.EXTRA_STREAM, uri)
      putExtra(Intent.EXTRA_TEXT, shareText)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    runCatching {
      context.startActivity(Intent.createChooser(intent, context.getString(R.string.recap_share_chooser)))
    }
  }

  private fun render(context: Context, data: YearRecapData): Bitmap {
    val bmp = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    val c = Canvas(bmp)
    val margin = 80f
    val contentW = WIDTH - margin * 2f

    // Fondo oscuro cinematográfico + brillo coral superior
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      shader = LinearGradient(
        0f, 0f, 0f, HEIGHT.toFloat(),
        intArrayOf(0xFF1F120E.toInt(), 0xFF120E0E.toInt(), 0xFF0A0A0C.toInt()),
        floatArrayOf(0f, 0.45f, 1f),
        Shader.TileMode.CLAMP,
      )
    }
    c.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), bgPaint)

    val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      shader = RadialGradient(
        WIDTH * 0.85f, 260f, 700f,
        intArrayOf(0x55FF7043, 0x00FF7043),
        null,
        Shader.TileMode.CLAMP,
      )
    }
    c.drawRect(0f, 0f, WIDTH.toFloat(), HEIGHT.toFloat(), glowPaint)

    val coral = 0xFFFF7043.toInt()
    val gold = 0xFFFFC94D.toInt()
    val cardBg = 0x1AFFFFFF
    val cardStroke = 0x26FFFFFF

    // Píldora superior de marca
    val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FF7043 }
    val pillRect = RectF(margin, 120f, margin + 360f, 184f)
    c.drawRoundRect(pillRect, 32f, 32f, pillPaint)

    val eyebrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = coral
      textSize = 28f
      typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      letterSpacing = 0.08f
    }
    c.drawText(context.getString(R.string.app_name).uppercase(), margin + 28f, 162f, eyebrowPaint)

    // Título principal
    val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = 0xFFFFFFFF.toInt()
      textSize = 92f
      typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    val heading = if (data.isAllTime) {
      context.getString(R.string.recap_heading_alltime)
    } else {
      context.getString(R.string.recap_heading_year, data.year)
    }
    c.drawText(heading, margin, 310f, titlePaint)

    val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = 0xB3FFFFFF.toInt()
      textSize = 36f
    }
    c.drawText(
      context.getString(R.string.recap_level_line, data.levelNumber, data.levelName, data.totalPoints),
      margin,
      376f,
      subPaint,
    )

    // Grid 2x2 de métricas
    val gap = 28f
    val tileW = (contentW - gap) / 2f
    val tileH = 260f
    val gridTop = 450f

    fun drawTile(col: Int, row: Int, label: String, value: String, detail: String) {
      val left = margin + col * (tileW + gap)
      val top = gridTop + row * (tileH + gap)
      val rect = RectF(left, top, left + tileW, top + tileH)
      c.drawRoundRect(rect, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cardBg })
      c.drawRoundRect(rect, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = cardStroke
      })
      c.drawText(label.uppercase(), left + 36f, top + 66f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = coral
        textSize = 26f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        letterSpacing = 0.05f
      })
      c.drawText(value, left + 36f, top + 166f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 84f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      })
      c.drawText(detail, left + 36f, top + 220f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        textSize = 28f
      })
    }

    drawTile(
      col = 0,
      row = 0,
      label = context.getString(R.string.stats_watched),
      value = "${data.watchedTotal}",
      detail = context.getString(R.string.recap_movies_shows_fmt, data.watchedMovies, data.watchedShows),
    )
    drawTile(
      col = 1,
      row = 0,
      label = context.getString(R.string.stats_episodes),
      value = "${data.episodesWatched}",
      detail = context.getString(R.string.stats_from_shows),
    )
    drawTile(
      col = 0,
      row = 1,
      label = context.getString(R.string.stats_avg),
      value = if (data.averageScore > 0) "%.1f".format(data.averageScore) else "—",
      detail = context.getString(R.string.stats_out_of_10),
    )
    drawTile(
      col = 1,
      row = 1,
      label = context.getString(R.string.recap_fav_era),
      value = data.favoriteDecade ?: "—",
      detail = context.getString(R.string.stats_decade),
    )

    // Bloque Top 3 mejor calificadas (si existen)
    val topStartY = gridTop + 2 * tileH + gap + 64f
    if (data.topPicks.isNotEmpty()) {
      val boxH = 120f + data.topPicks.size * 116f
      val boxRect = RectF(margin, topStartY, margin + contentW, topStartY + boxH)
      c.drawRoundRect(boxRect, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cardBg })
      c.drawRoundRect(boxRect, 36f, 36f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = cardStroke
      })

      c.drawText(
        context.getString(R.string.recap_top_rated).uppercase(),
        margin + 40f,
        topStartY + 70f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
          color = gold
          textSize = 28f
          typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
          letterSpacing = 0.06f
        },
      )

      val itemTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 40f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      }
      val rankPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = coral
        textSize = 44f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
      }
      val scorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = gold
        textSize = 36f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.RIGHT
      }

      data.topPicks.forEachIndexed { i, pick ->
        val y = topStartY + 162f + i * 112f
        c.drawText("#${i + 1}", margin + 40f, y, rankPaint)
        val ellipsized = TextUtils.ellipsize(
          pick.title,
          itemTitlePaint,
          contentW - 280f,
          TextUtils.TruncateAt.END,
        ).toString()
        c.drawText(ellipsized, margin + 124f, y, itemTitlePaint)
        val formattedScore = if (pick.score % 1.0 == 0.0) "★ %.0f".format(pick.score) else "★ %.1f".format(pick.score)
        c.drawText(formattedScore, margin + contentW - 40f, y, scorePaint)
      }
    }

    // Pie de marca discreto
    val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = 0x80FFFFFF.toInt()
      textSize = 30f
      textAlign = Paint.Align.CENTER
    }
    c.drawText("peliculas.creapolis.dev", WIDTH / 2f, HEIGHT - 96f, footerPaint)

    return bmp
  }
}
