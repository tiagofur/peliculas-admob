package mx.creapolis.peliculas.android.core.play

import android.app.Activity
import android.content.Context
import com.google.android.play.core.review.ReviewManagerFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mx.creapolis.peliculas.android.BuildConfig
import java.util.concurrent.TimeUnit

/**
 * Reglas puras (testeables sin Android) para pedir reseña en Google Play
 * únicamente en momentos positivos y sin saturar al usuario.
 */
object ReviewPromptPolicy {
  const val MIN_HOURS_SINCE_INSTALL = 24L
  const val COOLDOWN_DAYS = 30L
  const val MAX_PROMPTS_PER_VERSION = 2
  const val MIN_POSITIVE_RATING = 8.0
  const val MIN_ACHIEVEMENTS_FOR_PROMPT = 2
  const val MIN_EPISODES_FOR_PROMPT = 3

  fun shouldPrompt(
    firstSeenMs: Long,
    lastPromptMs: Long,
    promptsInVersion: Int,
    lastPromptVersion: Int,
    currentVersion: Int,
    nowMs: Long,
  ): Boolean {
    if (firstSeenMs <= 0L) return false
    val elapsedSinceInstall = nowMs - firstSeenMs
    if (elapsedSinceInstall < TimeUnit.HOURS.toMillis(MIN_HOURS_SINCE_INSTALL)) return false

    val effectiveCount = if (lastPromptVersion == currentVersion) promptsInVersion else 0
    if (effectiveCount >= MAX_PROMPTS_PER_VERSION) return false

    if (lastPromptMs > 0L) {
      val elapsedSinceLast = nowMs - lastPromptMs
      if (elapsedSinceLast < TimeUnit.DAYS.toMillis(COOLDOWN_DAYS)) return false
    }
    return true
  }
}

/**
 * Coordina la API nativa Google Play In-App Review.
 * Emite una señal cuando ocurre un momento de satisfacción y las guardas de
 * [ReviewPromptPolicy] lo permiten; la Activity dispara el flujo de Play.
 */
class ReviewPromptManager(
  context: Context,
  private val currentVersion: Int = BuildConfig.VERSION_CODE,
  private val clock: () -> Long = { System.currentTimeMillis() },
) {

  private val prefs = context.getSharedPreferences("peliculas.review.v1", Context.MODE_PRIVATE)
  private val _pendingPrompt = MutableStateFlow(false)
  val pendingPrompt: StateFlow<Boolean> = _pendingPrompt.asStateFlow()

  init {
    if (prefs.getLong(KEY_FIRST_SEEN, 0L) == 0L) {
      prefs.edit().putLong(KEY_FIRST_SEEN, clock()).apply()
    }
  }

  /** Momento positivo: el usuario dio una nota alta (≥ 8/10). */
  fun onRatingSaved(score: Double?) {
    if (score != null && score >= ReviewPromptPolicy.MIN_POSITIVE_RATING) {
      considerPrompt()
    }
  }

  /** Momento positivo: el usuario desbloqueó su 2.º logro (o posterior). */
  fun onAchievementUnlocked(unlockedCount: Int) {
    if (unlockedCount >= ReviewPromptPolicy.MIN_ACHIEVEMENTS_FOR_PROMPT) {
      considerPrompt()
    }
  }

  /** Momento positivo: el usuario marcó episodios en "Siguiente". */
  fun onEpisodeMarkedInUpNext() {
    val next = prefs.getInt(KEY_UPNEXT_EPISODES, 0) + 1
    prefs.edit().putInt(KEY_UPNEXT_EPISODES, next).apply()
    if (next >= ReviewPromptPolicy.MIN_EPISODES_FOR_PROMPT) {
      considerPrompt()
    }
  }

  private fun considerPrompt() {
    if (_pendingPrompt.value) return
    val ok = ReviewPromptPolicy.shouldPrompt(
      firstSeenMs = prefs.getLong(KEY_FIRST_SEEN, 0L),
      lastPromptMs = prefs.getLong(KEY_LAST_PROMPT, 0L),
      promptsInVersion = prefs.getInt(KEY_PROMPTS_IN_VERSION, 0),
      lastPromptVersion = prefs.getInt(KEY_LAST_PROMPT_VERSION, 0),
      currentVersion = currentVersion,
      nowMs = clock(),
    )
    if (ok) _pendingPrompt.value = true
  }

  /** Ejecuta el diálogo nativo de Play Review (Play regula su propia cuota). */
  fun launchIfPending(activity: Activity) {
    if (!_pendingPrompt.value) return
    _pendingPrompt.value = false
    recordPromptAttempt()

    runCatching {
      val manager = ReviewManagerFactory.create(activity)
      manager.requestReviewFlow().addOnCompleteListener { task ->
        if (task.isSuccessful) {
          runCatching { manager.launchReviewFlow(activity, task.result) }
        }
      }
    }
  }

  private fun recordPromptAttempt() {
    val lastVersion = prefs.getInt(KEY_LAST_PROMPT_VERSION, 0)
    val count = if (lastVersion == currentVersion) prefs.getInt(KEY_PROMPTS_IN_VERSION, 0) + 1 else 1
    prefs.edit()
      .putLong(KEY_LAST_PROMPT, clock())
      .putInt(KEY_LAST_PROMPT_VERSION, currentVersion)
      .putInt(KEY_PROMPTS_IN_VERSION, count)
      .apply()
  }

  private companion object {
    const val KEY_FIRST_SEEN = "first_seen_ms"
    const val KEY_LAST_PROMPT = "last_prompt_ms"
    const val KEY_LAST_PROMPT_VERSION = "last_prompt_version"
    const val KEY_PROMPTS_IN_VERSION = "prompts_in_version"
    const val KEY_UPNEXT_EPISODES = "upnext_episodes"
  }
}
