package mx.creapolis.peliculas.android.core.prefs

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import mx.creapolis.peliculas.android.core.network.TmdbProvider

/**
 * Plataforma de streaming reconocida por TMDB (IDs coherentes con `ProviderLinks`).
 */
data class StreamingPlatform(
  val id: String,
  val name: String,
  val discoverIds: List<Int>,
  val allTmdbIds: Set<Int>,
  val accentColor: Long,
)

/**
 * Catálogo curado y lógica pura para filtrar por plataformas del usuario y
 * priorizarlas en "Dónde verla" (testeable sin Android).
 */
object StreamingCatalog {
  val ALL: List<StreamingPlatform> = listOf(
    StreamingPlatform("netflix", "Netflix", listOf(8), setOf(8, 1796), 0xFFE50914),
    StreamingPlatform("prime", "Prime Video", listOf(9, 119), setOf(9, 119, 2100, 10), 0xFF00A8E1),
    StreamingPlatform("disney", "Disney+", listOf(337), setOf(337), 0xFF113CCF),
    StreamingPlatform("max", "Max", listOf(1899, 384), setOf(1899, 1825, 384, 425), 0xFF002BE7),
    StreamingPlatform("apple", "Apple TV+", listOf(350), setOf(350, 2), 0xFF5E5CE6),
    StreamingPlatform("paramount", "Paramount+", listOf(531), setOf(531, 582, 2303, 1853), 0xFF0064FF),
    StreamingPlatform("crunchyroll", "Crunchyroll", listOf(283), setOf(283), 0xFFF47521),
    StreamingPlatform("vix", "ViX", listOf(457), setOf(457, 614), 0xFFFF5A00),
    StreamingPlatform("claro", "Claro Video", listOf(167), setOf(167), 0xFFDA291C),
    StreamingPlatform("mubi", "MUBI", listOf(11), setOf(11), 0xFF2D2D2D),
  )

  private val byId: Map<String, StreamingPlatform> = ALL.associateBy { it.id }

  /** Valor para `with_watch_providers` en `/discover` (operador OR `|` en TMDB). */
  fun discoverQuery(selectedIds: Set<String>): String =
    selectedIds.mapNotNull { byId[it] }
      .flatMap { it.discoverIds }
      .distinct()
      .sorted()
      .joinToString("|")

  /** ¿El proveedor de TMDB pertenece a alguna suscripción elegida por el usuario? */
  fun isSubscribed(selectedIds: Set<String>, tmdbProviderId: Int): Boolean {
    if (selectedIds.isEmpty()) return false
    return selectedIds.any { id -> byId[id]?.allTmdbIds?.contains(tmdbProviderId) == true }
  }

  /** Coloca primero las plataformas que el usuario tiene, preservando el orden relativo. */
  fun prioritize(providers: List<TmdbProvider>, selectedIds: Set<String>): List<TmdbProvider> {
    if (selectedIds.isEmpty()) return providers
    val (mine, others) = providers.partition { isSubscribed(selectedIds, it.providerId) }
    return mine + others
  }

  /** Nombres legibles en orden del catálogo. */
  fun selectedNames(selectedIds: Set<String>): List<String> =
    ALL.filter { it.id in selectedIds }.map { it.name }
}

/** Preferencias locales de "Mis plataformas de streaming". */
class StreamingPrefsStore(context: Context) {

  private val prefs = context.getSharedPreferences("peliculas.streaming.v1", Context.MODE_PRIVATE)

  private val _selected = MutableStateFlow(
    prefs.getStringSet(KEY_SELECTED, emptySet()).orEmpty().toSet(),
  )
  val selected: StateFlow<Set<String>> = _selected.asStateFlow()

  private val _promptDismissed = MutableStateFlow(prefs.getBoolean(KEY_PROMPT_DISMISSED, false))
  val promptDismissed: StateFlow<Boolean> = _promptDismissed.asStateFlow()

  fun toggle(platformId: String) {
    val next = _selected.value.toMutableSet().apply {
      if (!add(platformId)) remove(platformId)
    }.toSet()
    save(next)
  }

  fun setAll(platformIds: Set<String>) = save(platformIds)

  fun dismissPrompt() {
    prefs.edit().putBoolean(KEY_PROMPT_DISMISSED, true).apply()
    _promptDismissed.value = true
  }

  private fun save(next: Set<String>) {
    prefs.edit().putStringSet(KEY_SELECTED, next).apply()
    _selected.value = next
  }

  private companion object {
    const val KEY_SELECTED = "selected_platforms"
    const val KEY_PROMPT_DISMISSED = "prompt_dismissed"
  }
}
