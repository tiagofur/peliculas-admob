package mx.creapolis.peliculas.android

import mx.creapolis.peliculas.android.core.library.LibraryStore
import mx.creapolis.peliculas.android.core.model.MediaItem
import mx.creapolis.peliculas.android.core.model.MediaKey
import mx.creapolis.peliculas.android.core.model.MediaKind
import mx.creapolis.peliculas.android.core.network.MediaListSource
import mx.creapolis.peliculas.android.core.network.TmdbClient
import mx.creapolis.peliculas.android.core.network.TmdbEpisodeRef
import mx.creapolis.peliculas.android.core.network.TmdbFullDetail
import mx.creapolis.peliculas.android.core.network.TmdbProvider
import mx.creapolis.peliculas.android.core.notifications.EpisodeAlertPlanner
import mx.creapolis.peliculas.android.core.play.ReviewPromptPolicy
import mx.creapolis.peliculas.android.core.prefs.StreamingCatalog
import mx.creapolis.peliculas.android.features.library.pickNextRandom
import mx.creapolis.peliculas.android.features.stats.YearRecapData
import mx.creapolis.peliculas.android.ui.navigation.DeepLinkRouter
import mx.creapolis.peliculas.android.ui.navigation.DeepLinkTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Pruebas unitarias de v2.1: ReviewPrompt, Mis plataformas, alertas de episodios, ruleta Watchlist y Resumen anual. */
class RetentionV21Tests {

  @Test
  fun `reviewPrompt respeta ventana inicial, cooldown de 30 dias y tope por version`() {
    val day0 = 1_700_000_000_000L
    val hour12 = day0 + TimeUnit.HOURS.toMillis(12)
    val day2 = day0 + TimeUnit.DAYS.toMillis(2)
    val day20 = day2 + TimeUnit.DAYS.toMillis(18)
    val day35 = day2 + TimeUnit.DAYS.toMillis(33)

    // Primer día: nunca molestar
    assertFalse(ReviewPromptPolicy.shouldPrompt(day0, 0L, 0, 0, 12, hour12))
    // Después de 24h sin intentos previos: permitido
    assertTrue(ReviewPromptPolicy.shouldPrompt(day0, 0L, 0, 0, 12, day2))
    // Dentro de los 30 días de cooldown: bloqueado
    assertFalse(ReviewPromptPolicy.shouldPrompt(day0, day2, 1, 12, 12, day20))
    // Tras 30 días con solo 1 intento en esta versión: permitido
    assertTrue(ReviewPromptPolicy.shouldPrompt(day0, day2, 1, 12, 12, day35))
    // Al llegar al tope de 2 intentos en la misma versión: bloqueado
    assertFalse(ReviewPromptPolicy.shouldPrompt(day0, day2, 2, 12, 12, day35))
    // En una nueva versión tras cooldown: contador reinicia
    assertTrue(ReviewPromptPolicy.shouldPrompt(day0, day2, 2, 12, 13, day35))
  }

  @Test
  fun `streamingCatalog genera query discover, detecta alias y prioriza suscripciones`() {
    val selected = setOf("netflix", "max")
    assertEquals("8|384|1899", StreamingCatalog.discoverQuery(selected))
    assertTrue(StreamingCatalog.isSubscribed(selected, 8))
    assertTrue("detecta alias 1796 de Netflix", StreamingCatalog.isSubscribed(selected, 1796))
    assertTrue("detecta alias 1825 de Max", StreamingCatalog.isSubscribed(selected, 1825))
    assertFalse(StreamingCatalog.isSubscribed(selected, 337))

    val providers = listOf(
      TmdbProvider(337, "Disney+"),
      TmdbProvider(1899, "Max"),
      TmdbProvider(9, "Prime Video"),
      TmdbProvider(8, "Netflix"),
    )
    val sorted = StreamingCatalog.prioritize(providers, selected)
    assertEquals(listOf(1899, 8, 337, 9), sorted.map { it.providerId })

    val (path, query) = TmdbClient.route(
      MediaListSource.WatchProviders(MediaKind.MOVIE, "8|384|1899", "MX"),
      page = 1,
    )
    assertEquals("/discover/movie", path)
    assertEquals("MX", query["watch_region"])
    assertEquals("8|384|1899", query["with_watch_providers"])
    assertEquals("flatrate", query["with_watch_monetization_types"])
  }

  @Test
  fun `episodeAlertPlanner detecta estrenos de hoy en next y last sin duplicar`() {
    val today = LocalDate.of(2026, 12, 2)
    val showA = MediaItem(id = 100, title = "Severance", kind = MediaKind.TV)
    val detailA = TmdbFullDetail(
      id = 100,
      name = "Severance",
      nextEpisodeToAir = TmdbEpisodeRef(2, 5, name = "Trojan's Horse", airDate = "2026-12-02"),
      lastEpisodeToAir = TmdbEpisodeRef(2, 5, name = "Trojan's Horse", airDate = "2026-12-02"),
    )
    val showB = MediaItem(id = 200, title = "Andor", kind = MediaKind.TV)
    val detailB = TmdbFullDetail(
      id = 200,
      name = "Andor",
      lastEpisodeToAir = TmdbEpisodeRef(2, 1, name = "One Year Later", airDate = "2026-12-02"),
    )
    val showC = MediaItem(id = 300, title = "Especial", kind = MediaKind.TV)
    val detailC = TmdbFullDetail(
      id = 300,
      name = "Especial",
      nextEpisodeToAir = TmdbEpisodeRef(0, 1, name = "Special", airDate = "2026-12-02"),
    )
    val showTomorrow = MediaItem(id = 400, title = "Mañana", kind = MediaKind.TV)
    val detailTomorrow = TmdbFullDetail(
      id = 400,
      name = "Mañana",
      nextEpisodeToAir = TmdbEpisodeRef(1, 2, name = "Next", airDate = "2026-12-03"),
    )

    val due = EpisodeAlertPlanner.findDueToday(
      shows = listOf(showA to detailA, showB to detailB, showC to detailC, showTomorrow to detailTomorrow),
      alreadySent = setOf("tv:200:s2:e1"),
      today = today,
    )

    assertEquals("solo Severance (Andor ya enviado, Especial T0 ignorado, Mañana fuera de fecha)", 1, due.size)
    assertEquals(100, due.first().showId)
    assertEquals("T2 · E5", due.first().episodeLabel)
    assertEquals("tv:100:s2:e5", due.first().key)
  }

  @Test
  fun `pickNextRandom nunca repite el anterior cuando hay dos o mas titulos`() {
    val a = MediaItem(id = 1, title = "A", kind = MediaKind.MOVIE)
    val b = MediaItem(id = 2, title = "B", kind = MediaKind.MOVIE)
    assertNull(pickNextRandom(emptyList()))
    assertEquals(a, pickNextRandom(listOf(a), previous = a))

    val rng = Random(42)
    repeat(20) {
      val picked = pickNextRandom(listOf(a, b), previous = a, random = rng)
      assertNotEquals(a.key, picked?.key)
    }
  }

  @Test
  fun `yearRecapData resume actividad del ano, decada favorita y top 3`() {
    val dec2026 = Date.from(LocalDate.of(2026, 11, 10).atStartOfDay().toInstant(ZoneOffset.UTC))
    val old2024 = Date.from(LocalDate.of(2024, 5, 1).atStartOfDay().toInstant(ZoneOffset.UTC))
    val m1 = MediaItem(id = 1, title = "Dune", year = "2021", kind = MediaKind.MOVIE)
    val m2 = MediaItem(id = 2, title = "Arrival", year = "2016", kind = MediaKind.MOVIE)
    val m3 = MediaItem(id = 3, title = "Interstellar", year = "2014", kind = MediaKind.MOVIE)
    val s1 = MediaItem(id = 4, title = "Dark", year = "2017", kind = MediaKind.TV)

    val state = LibraryStore.State(
      marks = mapOf(
        LibraryStore.Kind.WATCHED to mapOf(
          m1.key to LibraryStore.Stamp(dec2026, deleted = false),
          m2.key to LibraryStore.Stamp(dec2026, deleted = false),
          m3.key to LibraryStore.Stamp(old2024, deleted = false),
          s1.key to LibraryStore.Stamp(dec2026, deleted = false),
        ),
      ),
      ratings = mapOf(
        m1.key to LibraryStore.RatingStamp(9.5, "", dec2026, deleted = false),
        m2.key to LibraryStore.RatingStamp(9.0, "", dec2026, deleted = false),
        s1.key to LibraryStore.RatingStamp(10.0, "", dec2026, deleted = false),
      ),
      episodes = mapOf(
        "4:1:1" to LibraryStore.EpisodeStamp(4, 1, 1, dec2026, deleted = false),
        "4:1:2" to LibraryStore.EpisodeStamp(4, 1, 2, dec2026, deleted = false),
      ),
      items = listOf(m1, m2, m3, s1).associateBy { it.key },
    )

    val recap = YearRecapData.build(
      state = state,
      levelNumber = 3,
      levelName = "Cinéfilo",
      totalPoints = 450,
      year = 2026,
      zone = ZoneOffset.UTC,
    )
    assertFalse(recap.isAllTime)
    assertEquals(3, recap.watchedTotal)
    assertEquals(2, recap.watchedMovies)
    assertEquals(1, recap.watchedShows)
    assertEquals(2, recap.episodesWatched)
    assertEquals("10s", recap.favoriteDecade)
    assertEquals(listOf("Dark", "Dune", "Arrival"), recap.topPicks.map { it.title })

    // Si no hubo actividad en 2027, hace fallback honesto a todo el historial
    val fallback = YearRecapData.build(
      state = state,
      levelNumber = 3,
      levelName = "Cinéfilo",
      totalPoints = 450,
      year = 2027,
      zone = ZoneOffset.UTC,
    )
    assertTrue(fallback.isAllTime)
    assertEquals(4, fallback.watchedTotal)
  }

  @Test
  fun `deepLinkRouter soporta ruta web upnext`() {
    assertEquals(DeepLinkTarget.UpNext, DeepLinkRouter.parse("https://peliculas.creapolis.dev/upnext"))
    assertEquals(DeepLinkTarget.UpNext, DeepLinkRouter.parse("https://peliculas.creapolis.dev/siguiente"))
  }
}
