package tmdb

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
)

// El catálogo muestra lo que TMDB trae, y entre eso se cuelan títulos eróticos
// que TMDB no marca como adulto (Emmanuelle, softcore, series "Erotic …" sin
// keywords…). Apple los considera contenido sexual explícito (1.1.4) aunque la
// app tenga clasificación 17+. Este filtro:
//
//   - corta en seco las búsquedas con términos explícitos (BlocksQuery);
//   - quita de toda respuesta con títulos (listas, búsquedas, recomendaciones,
//     similares, filmografías, known_for) los que tengan adult=true, un título
//     o sinopsis explícitos, o keywords de TMDB de la lista de bloqueo;
//   - responde 404 al detalle de un título bloqueado.
//
// Falla abierto por ítem: si no podemos consultar las keywords, el ítem se
// queda (los filtros de texto ya se aplicaron sin red).
type ContentFilter struct {
	Upstream Fetcher
	// Cuánto dura el veredicto "limpio"; los bloqueados duran blockedTTL
	// porque su metadata casi nunca cambia.
	VerdictTTL time.Duration
	Now        func() time.Time
	Log        *slog.Logger

	mu      sync.Mutex
	verdict map[string]verdict
	group   singleflight.Group
}

// FilterVersion entra en la clave de caché del proxy: al endurecer el filtro se
// sube y las respuestas cacheadas con el filtro viejo dejan de servirse.
const FilterVersion = "cf3"

const blockedTTL = 7 * day

type verdict struct {
	blocked   bool
	expiresAt time.Time
}

// blockRe va por nombre de keyword de TMDB, en minúsculas. Tras dos rechazos
// por 1.1.4 es agresivo a propósito: también caen dramas con desnudos o con
// trabajo sexual (perder algún clásico es mejor que otro rechazo). `\bsex`
// cubre sex comedy/sexual/sexuality/sexploitation; "sexy" también.
var blockRe = regexp.MustCompile(
	`(?i)(erotic|eroticism|porn|softcore|hardcore|\bsex|unsimulated|orgy|bdsm|fetish|kinky|` +
		`striptease|strip club|stripper|swinger|nudity|nudist|naked|topless|` +
		`nymphomania|pink film|pinku|hentai|ecchi|sensual|seduction|lust|taboo|` +
		`sadomasochism|dominatrix|submission|brothel|prostitut|call girl|escort|gigolo|` +
		`threesome|masturbat|voyeur|incest|lolita)`)

// titleRe: títulos (y títulos originales) explícitos. Es más agresivo que las
// keywords a propósito: preferimos perder "Sex and the City" a que un revisor
// encuentre "Erotic Confessions". `\bsex` cubre sex/sexy/sexual/sexo/sexe.
// RE2 solo entiende \b en ASCII: las palabras que empiezan con tilde no lo llevan.
var titleRe = regexp.MustCompile(
	`(?i)(\berot|\berót|érot|\bporn|\bxxx\b|softcore|\bnude|\bnudis|desnud|\bnudez|` +
		`\bsex|\bseks|hentai|strip ?tease|stripper|\borg(y|ies|ia|ias)\b|\borgía|bdsm|fetish|fetich|` +
		`playboy|penthouse|\bmilf\b|onlyfans|emm?anuell?e|lolita|lujuria|luxúria|kama ?sutra|\blust\b|` +
		`\btits\b|\bboobs?\b|\bsensual|swinger|\bhorny\b|nymphoman|ninfóman|ninfoman)`)

// overviewRe: sinopsis. Más estrecha que titleRe porque las sinopsis de dramas
// serios mencionan sexo o desnudos sin ser eróticas.
var overviewRe = regexp.MustCompile(
	`(?i)(\berotic|\beróti|érotique|\berotisch|\bporn|\bxxx\b|softcore|hentai|\borgy|\borgies|\borgía|` +
		`bdsm|striptease|explicit sex|sexually explicit|sexo explícito|sexo explicito|sex tape|swinger|` +
		`sexual fantas|fantasías sexuales|fantasias sexuais|nymphoman|ninfóman|ninfoman|` +
		`sexual (relationship|affair|awakening|encounter|obsession|escapade|adventure|odyssey|desire)|` +
		`relación sexual|relaciones sexuales|despertar sexual|relação sexual|despertar sexual)`)

// queryRe: términos de búsqueda que no deben devolver nada.
var queryRe = regexp.MustCompile(
	`(?i)(\berot|\berót|érot|\bporn|\bxxx|softcore|hardcore|\bnud|desnud|\bsex|\bseks|hentai|` +
		`strip ?tease|stripper|\borg(y|ies|ia|ias|ía|ías)\b|bdsm|fetish|fetich|playboy|penthouse|\bmilf|` +
		`onlyfans|kama ?sutra|\blust\b|lujuria|luxúria|\btits\b|\bboob|\bhorny|\bnsfw|nymph|ninfo|` +
		`\b365 ?(days|dni|días|dias)|fifty shades|\b50 shades|cincuenta sombras|\b50 sombras|` +
		`\b9 songs|nine songs|emm?anuell?e|lolita)`)

// Rutas cuyo body es {"results":[…títulos o personas…]}.
var listRe = regexp.MustCompile(
	`^/(trending/(all|movie|tv|person)/(day|week)|discover/(movie|tv)|search/(movie|tv|multi|person)|` +
		`(movie|tv)/(popular|top_rated)|movie/now_playing|movie/upcoming|tv/(airing_today|on_the_air)|` +
		`(movie|tv)/\d+/(recommendations|similar))$`)

var (
	detailRe = regexp.MustCompile(`^/(movie|tv)/(\d+)$`)
	// Anexos de un título (videos, temporadas, proveedores…): si el título está
	// bloqueado, tampoco se sirven.
	subRe     = regexp.MustCompile(`^/(movie|tv)/(\d+)/(videos|credits|aggregate_credits|images|season/\d+(/episode/\d+)?|watch/providers|external_ids)$`)
	personRe  = regexp.MustCompile(`^/person/\d+$`)
	creditsRe = regexp.MustCompile(`^/person/\d+/(combined_credits|movie_credits|tv_credits)$`)
)

// EmptyList es lo que recibe una búsqueda bloqueada.
var EmptyList = []byte(`{"page":1,"results":[],"total_pages":0,"total_results":0}`)

var notFoundBody = []byte(`{"success":false,"status_code":34,"status_message":"The resource you requested could not be found."}`)

// BlocksQuery dice si una búsqueda trae términos explícitos y debe devolver EmptyList.
func (f *ContentFilter) BlocksQuery(path string, q url.Values) bool {
	if !strings.HasPrefix(path, "/search/") {
		return false
	}
	return queryRe.MatchString(q.Get("query"))
}

type titleItem struct {
	ID            json.Number       `json:"id"`
	MediaType     string            `json:"media_type,omitempty"`
	Adult         bool              `json:"adult"`
	Title         string            `json:"title"`
	Name          string            `json:"name"`
	OriginalTitle string            `json:"original_title"`
	OriginalName  string            `json:"original_name"`
	Overview      string            `json:"overview"`
	VoteCount     int               `json:"vote_count"`
	ReleaseDate   string            `json:"release_date"`
	FirstAirDate  string            `json:"first_air_date"`
	KnownFor      []json.RawMessage `json:"known_for"`
}

// minVotes: por debajo, un título es "cola larga" de TMDB. Ahí se esconde la
// erótica sin keywords ni sinopsis explícita (French Lolita: 9 votos, póster
// con desnudo; fue lo que vio el revisor el 2026-12-11). En búsquedas,
// recomendaciones y filmografías se quita salvo que sea reciente o futuro
// (los estrenos aún no tienen votos).
const minVotes = 10

func (t titleItem) longTail(now time.Time) bool {
	if t.VoteCount >= minVotes {
		return false
	}
	date := t.ReleaseDate
	if date == "" {
		date = t.FirstAirDate
	}
	d, err := time.Parse("2006-01-02", date)
	if err != nil {
		return true // sin fecha ni votos: nada que mostrar
	}
	return now.Sub(d) > 365*day
}

// adultCerts: clasificaciones que en ese país significan "solo adultos".
// Muchas películas populares son 18 en Reino Unido (Pulp Fiction), así que la
// clasificación solo bloquea títulos con pocos votos (ver certVotes).
var adultCerts = map[string]map[string]bool{
	"US": {"NC-17": true, "X": true},
	"GB": {"18": true, "R18": true},
	"DE": {"18": true},
	"FR": {"18": true, "X": true},
	"ES": {"18": true, "X": true},
	"IT": {"VM18": true},
	"NL": {"18": true},
	"BR": {"18": true},
	"MX": {"C": true, "D": true},
	"HK": {"III": true},
	"KR": {"19": true, "Restricted Screening": true},
	"JP": {"R18+": true},
	"AU": {"R18+": true, "X18+": true},
}

// certVotes: con clasificación de adultos y menos votos que esto, se bloquea.
const certVotes = 300

func hasAdultCert(body []byte) bool {
	var d struct {
		VoteCount    int `json:"vote_count"`
		ReleaseDates struct {
			Results []struct {
				Country string `json:"iso_3166_1"`
				Dates   []struct {
					Certification string `json:"certification"`
				} `json:"release_dates"`
			} `json:"results"`
		} `json:"release_dates"`
	}
	if json.Unmarshal(body, &d) != nil || d.VoteCount >= certVotes {
		return false
	}
	for _, r := range d.ReleaseDates.Results {
		for _, c := range r.Dates {
			if adultCerts[r.Country][strings.TrimSpace(c.Certification)] {
				return true
			}
		}
	}
	return false
}

// textBlocked mira lo que no necesita red: adult, título y sinopsis.
func (t titleItem) textBlocked() bool {
	if t.Adult {
		return true
	}
	for _, s := range []string{t.Title, t.Name, t.OriginalTitle, t.OriginalName} {
		if s != "" && titleRe.MatchString(s) {
			return true
		}
	}
	return t.Overview != "" && overviewRe.MatchString(t.Overview)
}

func (f *ContentFilter) logger() *slog.Logger {
	if f.Log != nil {
		return f.Log
	}
	return slog.Default()
}

func (f *ContentFilter) now() time.Time {
	if f.Now != nil {
		return f.Now()
	}
	return time.Now()
}

// mediaOf deduce si una ruta habla de películas, series o personas.
func mediaOf(path string) string {
	switch {
	case strings.Contains(path, "person"):
		return "person"
	case strings.HasPrefix(path, "/tv") || strings.Contains(path, "/tv") || strings.HasSuffix(path, "tv_credits"):
		return "tv"
	default:
		return "movie"
	}
}

// Apply depura un body de TMDB. Devuelve el status y body a cachear; si algo
// falla devuelve los originales (fail-open).
func (f *ContentFilter) Apply(ctx context.Context, path string, status int, body []byte) (int, []byte, error) {
	if status != http.StatusOK || f.Upstream == nil {
		return status, body, nil
	}
	switch {
	case listRe.MatchString(path):
		media := mediaOf(path)
		if strings.Contains(path, "/multi") || strings.HasPrefix(path, "/trending/all") {
			media = "movie"
		}
		if strings.HasPrefix(path, "/search/person") || strings.HasPrefix(path, "/trending/person") {
			media = "person"
		}
		tail := strings.HasPrefix(path, "/search/") || strings.HasSuffix(path, "/recommendations") || strings.HasSuffix(path, "/similar")
		out, err := f.filterFields(ctx, body, media, tail, "results")
		return status, out, err

	case detailRe.MatchString(path):
		m := detailRe.FindStringSubmatch(path)
		media, id := m[1], m[2]
		var t titleItem
		if err := json.Unmarshal(body, &t); err != nil {
			return status, body, err
		}
		blocked := t.textBlocked()
		if !blocked {
			if b, err := f.blocked(ctx, media, media+"/"+id); err == nil {
				blocked = b
			} else {
				f.logger().Warn("tmdb content filter lookup", "key", media+"/"+id, "err", err)
			}
		}
		if blocked {
			return http.StatusNotFound, notFoundBody, nil
		}
		out, err := f.filterNested(ctx, body, media, "recommendations", "similar")
		return status, out, err

	case subRe.MatchString(path):
		m := subRe.FindStringSubmatch(path)
		media, id := m[1], m[2]
		b, err := f.blocked(ctx, media, media+"/"+id)
		if err != nil {
			f.logger().Warn("tmdb content filter lookup", "key", media+"/"+id, "err", err)
			return status, body, nil
		}
		if b {
			return http.StatusNotFound, notFoundBody, nil
		}
		return status, body, nil

	case creditsRe.MatchString(path):
		out, err := f.filterFields(ctx, body, mediaOf(strings.TrimPrefix(path, "/person")), true, "cast", "crew")
		return status, out, err

	case personRe.MatchString(path):
		var top map[string]json.RawMessage
		if json.Unmarshal(body, &top) != nil {
			return status, body, nil
		}
		if string(top["adult"]) == "true" { // intérpretes de cine para adultos
			return http.StatusNotFound, notFoundBody, nil
		}
		// Por si algún cliente añade los créditos con append_to_response.
		changed := false
		for field, media := range map[string]string{"combined_credits": "movie", "movie_credits": "movie", "tv_credits": "tv"} {
			raw, ok := top[field]
			if !ok {
				continue
			}
			out, err := f.filterFields(ctx, raw, media, true, "cast", "crew")
			if err == nil && string(out) != string(raw) {
				top[field] = out
				changed = true
			}
		}
		if !changed {
			return status, body, nil
		}
		out, err := json.Marshal(top)
		if err != nil {
			return status, body, err
		}
		return status, out, nil
	}
	return status, body, nil
}

// filterNested aplica filterFields(…, "results") a objetos anidados del detalle
// (recommendations, similar).
func (f *ContentFilter) filterNested(ctx context.Context, body []byte, media string, fields ...string) ([]byte, error) {
	var top map[string]json.RawMessage
	if err := json.Unmarshal(body, &top); err != nil {
		return body, err
	}
	changed := false
	for _, field := range fields {
		raw, ok := top[field]
		if !ok || string(raw) == "null" {
			continue
		}
		out, err := f.filterFields(ctx, raw, media, true, "results")
		if err == nil && string(out) != string(raw) {
			top[field] = out
			changed = true
		}
	}
	if !changed {
		return body, nil
	}
	out, err := json.Marshal(top)
	if err != nil {
		return body, err
	}
	return out, nil
}

// filterFields filtra los arrays `fields` de un objeto JSON, conservando el
// resto de campos (page, total_pages…) y el orden de los ítems.
func (f *ContentFilter) filterFields(ctx context.Context, body []byte, media string, tail bool, fields ...string) ([]byte, error) {
	var top map[string]json.RawMessage
	if err := json.Unmarshal(body, &top); err != nil {
		return body, err
	}
	changed := false
	for _, field := range fields {
		raw, ok := top[field]
		if !ok {
			continue
		}
		var items []json.RawMessage
		if json.Unmarshal(raw, &items) != nil || len(items) == 0 {
			continue
		}
		kept, ch := f.filterItems(ctx, items, media, tail)
		if !ch {
			continue
		}
		out, err := json.Marshal(kept)
		if err != nil {
			return body, err
		}
		top[field] = out
		changed = true
	}
	if !changed {
		return body, nil
	}
	return json.Marshal(top)
}

// filterItems devuelve los ítems que pasan, en su orden original. Las personas
// nunca se quitan, pero se depura su known_for.
func (f *ContentFilter) filterItems(ctx context.Context, items []json.RawMessage, mediaDefault string, tail bool) ([]json.RawMessage, bool) {
	now := f.now()
	out := make([]json.RawMessage, len(items))
	drop := make([]bool, len(items))
	var wg sync.WaitGroup
	sem := make(chan struct{}, 8)

	for i, raw := range items {
		out[i] = raw
		var t titleItem
		if err := json.Unmarshal(raw, &t); err != nil {
			continue
		}
		media := t.MediaType
		if media == "" {
			media = mediaDefault
		}
		if media == "person" {
			if t.Adult {
				drop[i] = true
				continue
			}
			if len(t.KnownFor) > 0 {
				kept, ch := f.filterItems(ctx, t.KnownFor, "movie", true)
				if ch {
					out[i] = replaceField(raw, "known_for", kept)
				}
			}
			continue
		}
		if media != "movie" && media != "tv" {
			continue
		}
		if t.textBlocked() || (tail && t.longTail(now)) {
			drop[i] = true
			continue
		}
		if t.ID == "" {
			continue
		}
		key := media + "/" + t.ID.String()
		wg.Add(1)
		go func(i int, media, key string) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			b, err := f.blocked(ctx, media, key)
			if err != nil {
				f.logger().Warn("tmdb content filter lookup", "key", key, "err", err)
				return // fail-open por ítem
			}
			if b {
				drop[i] = true // cada goroutine escribe solo su índice
			}
		}(i, media, key)
	}
	wg.Wait()

	kept := make([]json.RawMessage, 0, len(items))
	changed := false
	for i := range items {
		if drop[i] {
			changed = true
			continue
		}
		if string(out[i]) != string(items[i]) {
			changed = true
		}
		kept = append(kept, out[i])
	}
	return kept, changed
}

func replaceField(raw json.RawMessage, field string, v []json.RawMessage) json.RawMessage {
	var m map[string]json.RawMessage
	if json.Unmarshal(raw, &m) != nil {
		return raw
	}
	b, err := json.Marshal(v)
	if err != nil {
		return raw
	}
	m[field] = b
	out, err := json.Marshal(m)
	if err != nil {
		return raw
	}
	return out
}

// blocked consulta (y recuerda) si media/id tiene keywords de la lista de bloqueo.
func (f *ContentFilter) blocked(ctx context.Context, media, key string) (bool, error) {
	f.mu.Lock()
	if v, ok := f.verdict[key]; ok && f.now().Before(v.expiresAt) {
		f.mu.Unlock()
		return v.blocked, nil
	}
	f.mu.Unlock()

	v, err, _ := f.group.Do(key, func() (any, error) {
		f.mu.Lock()
		if v, ok := f.verdict[key]; ok && f.now().Before(v.expiresAt) {
			f.mu.Unlock()
			return v.blocked, nil
		}
		f.mu.Unlock()

		id := key[strings.Index(key, "/")+1:]
		extra := "keywords,release_dates"
		if media == "tv" {
			extra = "keywords"
		}
		q := url.Values{"append_to_response": {extra}}
		status, body, err := f.Upstream.Fetch(ctx, "/"+media+"/"+id, q)
		if err != nil {
			return nil, err
		}
		b := false
		if status == http.StatusOK {
			var t titleItem
			if json.Unmarshal(body, &t) == nil && t.textBlocked() {
				b = true
			} else {
				b = hasBlockedKeyword(body) || hasAdultCert(body)
			}
		}
		now := f.now()
		ttl := f.VerdictTTL
		if ttl <= 0 {
			ttl = 12 * time.Hour
		}
		if b {
			ttl = blockedTTL
		}
		f.mu.Lock()
		if f.verdict == nil {
			f.verdict = map[string]verdict{}
		}
		f.verdict[key] = verdict{blocked: b, expiresAt: now.Add(ttl)}
		f.mu.Unlock()
		return b, nil
	})
	if err != nil {
		return false, err
	}
	return v.(bool), nil
}

// hasBlockedKeyword lee las keywords de un detalle de TMDB. Movie anida en
// keywords.keywords y TV en keywords.results.
func hasBlockedKeyword(body []byte) bool {
	var d struct {
		Keywords struct {
			Keywords []struct{ Name string } `json:"keywords"`
			Results  []struct{ Name string } `json:"results"`
		} `json:"keywords"`
	}
	if json.Unmarshal(body, &d) != nil {
		return false
	}
	for _, k := range d.Keywords.Keywords {
		if blockRe.MatchString(k.Name) {
			return true
		}
	}
	for _, k := range d.Keywords.Results {
		if blockRe.MatchString(k.Name) {
			return true
		}
	}
	return false
}
