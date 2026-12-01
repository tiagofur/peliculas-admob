package tmdb

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
)

// El catálogo muestra lo que TMDB trae por tendencia, y entre eso se cuelan
// títulos eróticos que TMDB no marca como adulto (Emmanuelle, softcore, etc.).
// Apple los considera contenido sexual explícito (1.1.4) aunque la app tenga
// clasificación 18+. Este filtro elimina de las respuestas de lista todo título
// cuyas palabras clave de TMDB caigan en la lista de bloqueo, de modo que ni la
// app ni la ficha llegan a mostrarlos. Falla abierto: si no podemos consultar
// las keywords, servimos la lista tal cual para nunca romper el catálogo.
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

const blockedTTL = 7 * day

type verdict struct {
	blocked   bool
	expiresAt time.Time
}

// La lista de bloqueo va por nombre de keyword de TMDB, en minúsculas.
// Dejamos fuera la "nudity" genérica (salta en dramas serios con póster
// inocente) y "prostitution" (tema legítimo de clásicos); bloqueamos las
// keywords que delatan contenido erótico o imágenes subidas de tono.
// `\bsex\b` cubre "sex comedy", "sex scene", "sex tape"… sin atrapar "sexy".
var blockRe = regexp.MustCompile(
	`(?i)(erotic|porn|softcore|hardcore sex|\bsex\b|unsimulated|orgy|bdsm|` +
		`fetish|striptease|swinger|full frontal|explicit nudity|female nudity|male nudity|brief nudity)`)

// listRe: solo las respuestas de lista se filtran. Los detalles y sus anexos
// quedan intactos — los parsea la app con append_to_response y un título que
// el usuario abre a propósito no es contenido editorial.
var listRe = regexp.MustCompile(
	`^/(trending/(all|movie|tv)/(day|week)|discover/(movie|tv)|search/(movie|tv|multi)|` +
		`(movie|tv)/(popular|top_rated)|movie/now_playing|movie/upcoming|tv/(airing_today|on_the_air))$`)

type listResult struct {
	ID        json.Number `json:"id"`
	MediaType string      `json:"media_type,omitempty"`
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

// Apply quita los títulos bloqueados del body de una lista. Devuelve el body
// original si el path no es filtrable o si algo falla (fail-open).
func (f *ContentFilter) Apply(ctx context.Context, path string, body []byte) ([]byte, error) {
	if !listRe.MatchString(path) || f.Upstream == nil {
		return body, nil
	}
	var raw struct {
		Results []json.RawMessage `json:"results"`
	}
	if err := json.Unmarshal(body, &raw); err != nil || len(raw.Results) == 0 {
		return body, err
	}

	mediaDefault := "movie"
	if strings.Contains(path, "/tv") || strings.HasPrefix(path, "/tv/") {
		mediaDefault = "tv"
	}

	type pending struct {
		idx int
		key string
	}
	var (
		keep    = make([]json.RawMessage, 0, len(raw.Results))
		wg      sync.WaitGroup
		mu      sync.Mutex
		blocked = map[int]bool{}
	)
	sem := make(chan struct{}, 8)
	for i, item := range raw.Results {
		var r listResult
		if err := json.Unmarshal(item, &r); err != nil || r.ID == "" {
			keep = append(keep, item)
			continue
		}
		media := r.MediaType
		if media != "movie" && media != "tv" {
			media = mediaDefault
		}
		if media != "movie" && media != "tv" { // person y otros: no se filtran
			keep = append(keep, item)
			continue
		}
		key := media + "/" + r.ID.String()
		wg.Add(1)
		go func(i int, item json.RawMessage, key, media string) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			b, err := f.blocked(ctx, media, key)
			if err != nil {
				f.logger().Warn("tmdb content filter lookup", "key", key, "err", err)
				mu.Lock()
				keep = append(keep, item) // fail-open por ítem
				mu.Unlock()
				return
			}
			if b {
				mu.Lock()
				blocked[i] = true
				mu.Unlock()
				return
			}
			mu.Lock()
			keep = append(keep, item)
			mu.Unlock()
		}(i, item, key, media)
	}
	wg.Wait()

	if len(blocked) == 0 {
		return body, nil
	}

	var out struct {
		Results []json.RawMessage `json:"results"`
	}
	if err := json.Unmarshal(body, &out); err != nil {
		return body, err
	}
	out.Results = keep
	if out.Results == nil {
		out.Results = []json.RawMessage{}
	}
	return json.Marshal(out)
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
		q := url.Values{"append_to_response": {"keywords"}}
		_, body, err := f.Upstream.Fetch(ctx, "/"+media+"/"+id, q)
		if err != nil {
			return nil, err
		}
		b := hasBlockedKeyword(body)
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
