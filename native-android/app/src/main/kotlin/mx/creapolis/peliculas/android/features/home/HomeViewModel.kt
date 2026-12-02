package mx.creapolis.peliculas.android.features.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mx.creapolis.peliculas.android.core.lists.PagedList
import mx.creapolis.peliculas.android.core.lists.PagedListState
import mx.creapolis.peliculas.android.core.model.MediaItem
import mx.creapolis.peliculas.android.core.model.MediaKey
import mx.creapolis.peliculas.android.core.model.MediaKind
import mx.creapolis.peliculas.android.core.model.toMediaItem
import mx.creapolis.peliculas.android.core.network.MediaListSource
import mx.creapolis.peliculas.android.core.network.TmdbClient
import mx.creapolis.peliculas.android.core.network.TmdbMovie
import mx.creapolis.peliculas.android.core.prefs.StreamingCatalog
import mx.creapolis.peliculas.android.ui.navigation.SeeAllRoute

/** Sources fijos del Inicio (mismos endpoints que iOS). */
object HomeSources {
  val trendingMovieDay = MediaListSource.Trending(MediaKind.MOVIE, "day")
  val trendingMovieWeek = MediaListSource.Trending(MediaKind.MOVIE, "week")
  val trendingTvWeek = MediaListSource.Trending(MediaKind.TV, "week")
  val nowPlaying = MediaListSource.NowPlaying
  val upcoming = MediaListSource.Upcoming
  val topRatedMovie = MediaListSource.TopRated(MediaKind.MOVIE)
}

/**
 * Datos de Inicio (port de `HomeLoader` en iOS). Carga todo en paralelo;
 * si una fila falla, las demás se muestran igual.
 */
class HomeViewModel : ViewModel() {

  data class UiState(
    val featured: List<MediaItem> = emptyList(),
    val trending: List<MediaItem> = emptyList(),
    val trendingShows: List<MediaItem> = emptyList(),
    val nowPlaying: List<MediaItem> = emptyList(),
    val upcoming: List<MediaItem> = emptyList(),
    val topRated: List<MediaItem> = emptyList(),
    /** "Porque te gustó X": recomendaciones del favorito más reciente. */
    val personal: List<MediaItem> = emptyList(),
    val personalSeedTitle: String? = null,
    /** "En tus plataformas": populares disponibles en las suscripciones elegidas. */
    val onMyPlatforms: List<MediaItem> = emptyList(),
    val loading: Boolean = false,
    /** Todo el Inicio falló (sin red al arrancar). */
    val failed: Boolean = false,
    /** El héroe (`/trending/day`) falló o vino vacío aunque el resto cargó.
     *  Espejo de `featuredFailed` en iOS: el placeholder ofrece reintentar. */
    val featuredFailed: Boolean = false,
    /** Filas paginadas (sembradas con la página 1 de arriba): piden la siguiente
     *  al acercarse al final, y "Ver todo" sigue desde lo ya cargado. */
    val rails: Map<SeeAllRoute, PagedList> = emptyMap(),
  ) {
    val isEmpty: Boolean get() = featured.isEmpty() && trending.isEmpty()
  }

  private val _state = MutableStateFlow(UiState())
  val state: StateFlow<UiState> = _state.asStateFlow()

  private var personalSeed: MediaKey? = null
  private var platformsQueryKey: String? = null

  /** "En tus plataformas": mezcla películas y series disponibles en las suscripciones del usuario. */
  suspend fun loadMyPlatforms(selectedIds: Set<String>, force: Boolean = false) = coroutineScope {
    val query = StreamingCatalog.discoverQuery(selectedIds)
    if (query.isEmpty()) {
      platformsQueryKey = null
      _state.update { it.copy(onMyPlatforms = emptyList()) }
      return@coroutineScope
    }
    if (!force && platformsQueryKey == query && _state.value.onMyPlatforms.isNotEmpty()) return@coroutineScope
    val region = TmdbClient.userRegion
    val moviesDeferred = async {
      runCatching { TmdbClient.pagedList(MediaListSource.WatchProviders(MediaKind.MOVIE, query, region), 1).results }
        .getOrDefault(emptyList())
        .map { it.toMediaItem(MediaKind.MOVIE) }
    }
    val showsDeferred = async {
      runCatching { TmdbClient.pagedList(MediaListSource.WatchProviders(MediaKind.TV, query, region), 1).results }
        .getOrDefault(emptyList())
        .map { it.toMediaItem(MediaKind.TV) }
    }
    val movies = moviesDeferred.await()
    val shows = showsDeferred.await()
    val mixed = buildList {
      val max = maxOf(movies.size, shows.size)
      for (i in 0 until max) {
        movies.getOrNull(i)?.let(::add)
        shows.getOrNull(i)?.let(::add)
      }
    }.distinctBy { it.key }.take(20)
    platformsQueryKey = query
    _state.update { it.copy(onMyPlatforms = mixed) }
  }

  /** "Porque te gustó X": recomendaciones de tu favorito más reciente. */
  suspend fun loadPersonal(seed: MediaItem?) {
    if (seed == null || seed.title.isEmpty()) {
      personalSeed = null
      _state.update { it.copy(personal = emptyList(), personalSeedTitle = null) }
      return
    }
    if (personalSeed == seed.key && _state.value.personal.isNotEmpty()) return
    val recs = runCatching { TmdbClient.recommendations(seed.kind, seed.id) }.getOrNull().orEmpty()
    if (recs.isEmpty()) return
    personalSeed = seed.key
    _state.update { st ->
      st.copy(personal = recs.take(15).map { it.toMediaItem(seed.kind) }, personalSeedTitle = seed.title)
    }
  }

  fun refresh() {
    viewModelScope.launch { load() }
  }

  init {
    refresh()
  }

  suspend fun load() = coroutineScope {
    _state.update { it.copy(loading = true) }
    val day = async { runCatching { TmdbClient.pagedList(HomeSources.trendingMovieDay, 1).results } }
    val week = async { runCatching { TmdbClient.pagedList(HomeSources.trendingMovieWeek, 1).results } }
    val shows = async { runCatching { TmdbClient.pagedList(HomeSources.trendingTvWeek, 1).results } }
    val cinema = async { runCatching { TmdbClient.pagedList(HomeSources.nowPlaying, 1).results } }
    val soon = async { runCatching { TmdbClient.pagedList(HomeSources.upcoming, 1).results } }
    val rated = async { runCatching { TmdbClient.pagedList(HomeSources.topRatedMovie, 1).results } }

    val dayMovies = day.await().getOrDefault(emptyList()).map { it.toMediaItem(MediaKind.MOVIE) }
    val weekMovies = week.await().getOrDefault(emptyList()).map { it.toMediaItem(MediaKind.MOVIE) }
    val weekShows = shows.await().getOrDefault(emptyList()).map { it.toMediaItem(MediaKind.TV) }
    val cinemaMovies = cinema.await().getOrDefault(emptyList()).map { it.toMediaItem(MediaKind.MOVIE) }
    val upcomingMovies = filterUpcoming(soon.await().getOrDefault(emptyList()), TodayIso())
      .map { it.toMediaItem(MediaKind.MOVIE) }
    val topRatedMovies = rated.await().getOrDefault(emptyList()).map { it.toMediaItem(MediaKind.MOVIE) }

    val heroes = buildHeroes(dayMovies, weekShows)
    val today = TodayIso()
    val fresh = mapOf(
      SeeAllRoute.TRENDING_TV to (weekShows to { _: TmdbMovie -> true }),
      SeeAllRoute.NOW_PLAYING to (cinemaMovies to { _: TmdbMovie -> true }),
      SeeAllRoute.UPCOMING to (upcomingMovies to { m: TmdbMovie -> filterUpcoming(listOf(m), today).isNotEmpty() }),
      SeeAllRoute.TOP_RATED to (topRatedMovies to { _: TmdbMovie -> true }),
    )
    _state.update { st ->
      st.copy(
        // Si una fila falla al refrescar, se queda lo que ya había (como iOS).
        featured = heroes.ifEmpty { st.featured },
        trending = weekMovies.ifEmpty { st.trending },
        trendingShows = weekShows.ifEmpty { st.trendingShows },
        nowPlaying = cinemaMovies.ifEmpty { st.nowPlaying },
        upcoming = upcomingMovies.ifEmpty { st.upcoming },
        topRated = topRatedMovies.ifEmpty { st.topRated },
        // Página 1 nueva = fila nueva desde la 2; si falló, se queda la anterior.
        rails = st.rails + fresh.filterValues { (seed, _) -> seed.isNotEmpty() }
          .mapValues { (route, v) -> PagedList(PagedListState(route.source, v.first, keep = v.second), viewModelScope) },
        loading = false,
        featuredFailed = heroes.isEmpty() && st.featured.isEmpty(),
        failed = weekMovies.isEmpty() && cinemaMovies.isEmpty() && topRatedMovies.isEmpty() && heroes.isEmpty() &&
          st.trending.isEmpty(),
      )
    }
  }
}

/** Sustituible en tests; en producción, la fecha de hoy en ISO (como iOS). */
internal var TodayIso: () -> String = {
  java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE)
}

/** Héroe: mezcla de películas y series del día con fondo disponible (misma
 *  receta que iOS: intercalar las 4 primeras de cada una + resto de películas). */
fun buildHeroes(dayMovies: List<MediaItem>, weekShows: List<MediaItem>): List<MediaItem> {
  val mixed = dayMovies.take(4).zip(weekShows.take(4)).flatMap { (m, s) -> listOf(m, s) } +
    dayMovies.drop(4)
  return mixed.filter { it.backdropPath.isNotEmpty() }.take(6)
}

/** "Próximos estrenos": solo estrenos con fecha >= hoy (filtra sobre la fecha
 *  completa de TMDB antes de mapear, igual que iOS). */
fun filterUpcoming(movies: List<TmdbMovie>, todayIso: String): List<TmdbMovie> =
  movies.filter { (it.releaseDate ?: "") >= todayIso }
