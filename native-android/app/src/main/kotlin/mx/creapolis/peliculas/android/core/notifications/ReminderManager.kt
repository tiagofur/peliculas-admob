package mx.creapolis.peliculas.android.core.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import mx.creapolis.peliculas.android.MainActivity
import mx.creapolis.peliculas.android.R
import mx.creapolis.peliculas.android.core.library.LibraryStore
import mx.creapolis.peliculas.android.core.model.MediaItem
import mx.creapolis.peliculas.android.core.network.TmdbClient
import mx.creapolis.peliculas.android.core.network.TmdbFullDetail
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.TimeUnit

/**
 * Gestor de canales de notificación y recordatorios periódicos (port de `ReminderManager` en iOS).
 * - Viernes 19:00: Tendencias de la semana.
 * - Domingo 18:00: Recordatorio de Watchlist.
 */
class ReminderManager(private val context: Context) {

  private val prefs = context.getSharedPreferences("peliculas.reminders.v1", Context.MODE_PRIVATE)

  private val _enabled = kotlinx.coroutines.flow.MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
  /** Desactivados por defecto (como iOS): se piden en contexto desde Cuenta o Siguiente. */
  val enabled: kotlinx.coroutines.flow.StateFlow<Boolean> = _enabled

  private val _promptDismissed = kotlinx.coroutines.flow.MutableStateFlow(prefs.getBoolean(KEY_PROMPT_DISMISSED, false))
  val promptDismissed: kotlinx.coroutines.flow.StateFlow<Boolean> = _promptDismissed

  init {
    createChannels()
  }

  fun dismissOptInPrompt() {
    prefs.edit().putBoolean(KEY_PROMPT_DISMISSED, true).apply()
    _promptDismissed.value = true
  }

  /** Activa/desactiva. El permiso POST_NOTIFICATIONS lo pide la UI antes de activar. */
  fun setEnabled(on: Boolean, watchlistCount: Int) {
    prefs.edit().putBoolean(KEY_ENABLED, on).apply()
    _enabled.value = on
    if (on) {
      reschedule(watchlistCount)
    } else {
      WorkManager.getInstance(context).apply {
        cancelUniqueWork(WORK_FRIDAY_TRENDS)
        cancelUniqueWork(WORK_SUNDAY_WATCHLIST)
        cancelUniqueWork(WORK_DAILY_EPISODES)
      }
    }
  }

  fun createChannels() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

      val remindersChannel = NotificationChannel(
        CHANNEL_REMINDERS,
        context.getString(R.string.channel_reminders_name),
        NotificationManager.IMPORTANCE_DEFAULT,
      ).apply {
        description = context.getString(R.string.channel_reminders_desc)
      }

      val episodesChannel = NotificationChannel(
        CHANNEL_EPISODES,
        context.getString(R.string.channel_episodes_name),
        NotificationManager.IMPORTANCE_HIGH,
      ).apply {
        description = context.getString(R.string.channel_episodes_desc)
      }

      notificationManager.createNotificationChannels(listOf(remindersChannel, episodesChannel))
    }
  }

  /**
   * Programa o actualiza los recordatorios semanales (igual que iOS ReminderManager.reschedule).
   */
  fun reschedule(watchlistCount: Int) {
    if (!_enabled.value) return
    val workManager = WorkManager.getInstance(context)

    // Viernes 19:00: Tendencias
    val delayFriday = calculateDelayToNext(DayOfWeek.FRIDAY, 19, 0)
    val fridayWork = PeriodicWorkRequestBuilder<TrendingReminderWorker>(7, TimeUnit.DAYS)
      .setInitialDelay(delayFriday.toMillis(), TimeUnit.MILLISECONDS)
      .build()

    workManager.enqueueUniquePeriodicWork(
      WORK_FRIDAY_TRENDS,
      ExistingPeriodicWorkPolicy.UPDATE,
      fridayWork,
    )

    // Domingo 18:00: Watchlist (solo si hay elementos por ver)
    if (watchlistCount > 0) {
      val delaySunday = calculateDelayToNext(DayOfWeek.SUNDAY, 18, 0)
      val sundayWork = PeriodicWorkRequestBuilder<WatchlistReminderWorker>(7, TimeUnit.DAYS)
        .setInitialDelay(delaySunday.toMillis(), TimeUnit.MILLISECONDS)
        .setInputData(workDataOf(KEY_WATCHLIST_COUNT to watchlistCount))
        .build()

      workManager.enqueueUniquePeriodicWork(
        WORK_SUNDAY_WATCHLIST,
        ExistingPeriodicWorkPolicy.UPDATE,
        sundayWork,
      )
    } else {
      workManager.cancelUniqueWork(WORK_SUNDAY_WATCHLIST)
    }

    // Diario (con red): alertas locales de episodios nuevos de tus series seguidas (sin Firebase SDK).
    val episodeConstraints = Constraints.Builder()
      .setRequiredNetworkType(NetworkType.CONNECTED)
      .build()
    val dailyEpisodes = PeriodicWorkRequestBuilder<EpisodeAlertWorker>(24, TimeUnit.HOURS)
      .setConstraints(episodeConstraints)
      .build()
    workManager.enqueueUniquePeriodicWork(
      WORK_DAILY_EPISODES,
      ExistingPeriodicWorkPolicy.KEEP,
      dailyEpisodes,
    )
  }

  companion object {
    const val CHANNEL_REMINDERS = "peliculas_reminders"
    const val CHANNEL_EPISODES = "peliculas_episodes"

    const val WORK_FRIDAY_TRENDS = "work_friday_trends"
    const val WORK_SUNDAY_WATCHLIST = "work_sunday_watchlist"
    const val WORK_DAILY_EPISODES = "work_daily_episodes"
    const val KEY_WATCHLIST_COUNT = "watchlist_count"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PROMPT_DISMISSED = "prompt_dismissed"
    internal const val PREFS_NAME = "peliculas.reminders.v1"
    internal const val KEY_SENT_EPISODES = "sent_episode_alerts"

    fun calculateDelayToNext(dayOfWeek: DayOfWeek, hour: Int, minute: Int, now: LocalDateTime = LocalDateTime.now()): Duration {
      var target = now.with(TemporalAdjusters.nextOrSame(dayOfWeek))
        .withHour(hour).withMinute(minute).withSecond(0).withNano(0)
      if (!target.isAfter(now)) {
        target = target.plusWeeks(1)
      }
      return Duration.between(now, target)
    }
  }
}

/** Worker para el recordatorio de tendencias de los viernes. */
class TrendingReminderWorker(
  private val context: Context,
  params: WorkerParameters,
) : CoroutineWorker(context, params) {

  override suspend fun doWork(): Result {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://peliculas.creapolis.dev/trending")).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
      setClass(context, MainActivity::class.java)
    }
    val pendingIntent = PendingIntent.getActivity(
      context, 1001, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val notification = NotificationCompat.Builder(context, ReminderManager.CHANNEL_REMINDERS)
      .setSmallIcon(R.drawable.ic_stat_notification)
      .setContentTitle(context.getString(R.string.reminder_trends_title))
      .setContentText(context.getString(R.string.reminder_trends_body))
      .setAutoCancel(true)
      .setContentIntent(pendingIntent)
      .build()

    try {
      NotificationManagerCompat.from(context).notify(1001, notification)
    } catch (_: SecurityException) {
      // Permiso denegado por el usuario
    }
    return Result.success()
  }
}

/** Worker para el recordatorio dominical de Watchlist. */
class WatchlistReminderWorker(
  private val context: Context,
  params: WorkerParameters,
) : CoroutineWorker(context, params) {

  override suspend fun doWork(): Result {
    val count = inputData.getInt(ReminderManager.KEY_WATCHLIST_COUNT, 0)
    if (count <= 0) return Result.success()

    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://peliculas.creapolis.dev/library")).apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
      setClass(context, MainActivity::class.java)
    }
    val pendingIntent = PendingIntent.getActivity(
      context, 1002, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    val notification = NotificationCompat.Builder(context, ReminderManager.CHANNEL_REMINDERS)
      .setSmallIcon(R.drawable.ic_stat_notification)
      .setContentTitle(context.getString(R.string.reminder_watchlist_title))
      .setContentText(context.getString(R.string.reminder_watchlist_body, count))
      .setAutoCancel(true)
      .setContentIntent(pendingIntent)
      .build()

    try {
      NotificationManagerCompat.from(context).notify(1002, notification)
    } catch (_: SecurityException) {
      // Permiso denegado
    }
    return Result.success()
  }
}

/** Alerta de episodio estrenado hoy (lógica pura testeable sin red ni Android). */
data class EpisodeAlertCandidate(
  val showId: Int,
  val showTitle: String,
  val season: Int,
  val episode: Int,
  val episodeName: String,
  val airDate: LocalDate,
) {
  val key: String get() = "tv:$showId:s$season:e$episode"
  val episodeLabel: String get() = "T$season · E$episode"
}

object EpisodeAlertPlanner {
  const val MAX_ALERTS_PER_RUN = 3

  /**
   * Detecta episodios que se estrenan hoy revisando `nextEpisodeToAir` y
   * `lastEpisodeToAir` (TMDB puede mover el episodio al cruzar medianoche UTC),
   * omitiendo especiales (T0) y claves ya notificadas.
   */
  fun findDueToday(
    shows: List<Pair<MediaItem, TmdbFullDetail>>,
    alreadySent: Set<String>,
    today: LocalDate = LocalDate.now(),
  ): List<EpisodeAlertCandidate> {
    val seenKeys = alreadySent.toMutableSet()
    val found = mutableListOf<EpisodeAlertCandidate>()
    for ((base, detail) in shows) {
      val title = detail.displayTitle.ifEmpty { base.title }
      if (title.isEmpty()) continue
      val refs = listOfNotNull(detail.nextEpisodeToAir, detail.lastEpisodeToAir)
      for (ref in refs) {
        if (ref.seasonNumber <= 0 || ref.episodeNumber <= 0) continue
        val date = ref.airDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: continue
        if (date != today) continue
        val candidate = EpisodeAlertCandidate(
          showId = base.id,
          showTitle = title,
          season = ref.seasonNumber,
          episode = ref.episodeNumber,
          episodeName = ref.name.orEmpty(),
          airDate = date,
        )
        if (seenKeys.add(candidate.key)) {
          found.add(candidate)
        }
      }
    }
    return found.take(MAX_ALERTS_PER_RUN)
  }
}

/** Worker diario que avisa de nuevos episodios de tus series seguidas (sin Firebase SDK). */
class EpisodeAlertWorker(
  private val context: Context,
  params: WorkerParameters,
) : CoroutineWorker(context, params) {

  override suspend fun doWork(): Result {
    val prefs = context.getSharedPreferences(ReminderManager.PREFS_NAME, Context.MODE_PRIVATE)
    val library = LibraryStore.fromContext(context.applicationContext)
    val followed = library.followedShows().take(25)
    if (followed.isEmpty()) return Result.success()

    val fetched = followed.mapNotNull { show ->
      runCatching { TmdbClient.show(show.id) }.getOrNull()?.let { show to it }
    }
    val sent = prefs.getStringSet(ReminderManager.KEY_SENT_EPISODES, emptySet()).orEmpty()
    val due = EpisodeAlertPlanner.findDueToday(fetched, sent)
    if (due.isEmpty()) return Result.success()

    val updatedSent = (sent + due.map { it.key }).toList().takeLast(120).toSet()
    prefs.edit().putStringSet(ReminderManager.KEY_SENT_EPISODES, updatedSent).apply()

    due.forEach { alert ->
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://peliculas.creapolis.dev/serie/${alert.showId}")).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        setClass(context, MainActivity::class.java)
      }
      val notifId = 2000 + (alert.showId % 100_000)
      val pendingIntent = PendingIntent.getActivity(
        context, notifId, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
      val body = if (alert.episodeName.isNotEmpty()) {
        context.getString(R.string.alert_new_episode_body_named, alert.episodeLabel, alert.episodeName)
      } else {
        context.getString(R.string.alert_new_episode_body, alert.episodeLabel)
      }
      val notification = NotificationCompat.Builder(context, ReminderManager.CHANNEL_EPISODES)
        .setSmallIcon(R.drawable.ic_stat_notification)
        .setContentTitle(context.getString(R.string.alert_new_episode_title, alert.showTitle))
        .setContentText(body)
        .setAutoCancel(true)
        .setContentIntent(pendingIntent)
        .build()

      try {
        NotificationManagerCompat.from(context).notify(notifId, notification)
      } catch (_: SecurityException) {
        // Permiso denegado
      }
    }
    return Result.success()
  }
}
