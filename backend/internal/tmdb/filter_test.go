package tmdb

import (
	"context"
	"encoding/json"
	"net/url"
	"strings"
	"sync"
	"testing"
	"time"
)

// upstreamMulti responde /trending, /discover… con listBody y los detalles de
// keywords por título con lo que le digamos.
type upstreamMulti struct {
	mu       sync.Mutex
	list     string
	keywords map[string]string // "movie/1" -> body
	calls    map[string]int
	err      error
}

func (u *upstreamMulti) Fetch(_ context.Context, path string, _ url.Values) (int, []byte, error) {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.calls == nil {
		u.calls = map[string]int{}
	}
	u.calls[path]++
	if u.err != nil {
		return 500, nil, u.err
	}
	if strings.HasPrefix(path, "/movie/") || strings.HasPrefix(path, "/tv/") {
		body, ok := u.keywords[strings.SplitN(path, "?", 2)[0]]
		if !ok {
			return 404, []byte(`{}`), nil
		}
		return 200, []byte(body), nil
	}
	return 200, []byte(u.list), nil
}

func newFilter(t *testing.T, up *upstreamMulti) *ContentFilter {
	t.Helper()
	return &ContentFilter{Upstream: up, VerdictTTL: time.Hour, Now: func() time.Time { return time.Now() }}
}

const list3 = `{"page":1,"results":[
	{"id":1,"media_type":"movie","title":"Erótica"},
	{"id":2,"media_type":"movie","title":"Odisea"},
	{"id":3,"media_type":"tv","name":"Serie buena"},
	{"id":99,"media_type":"person","name":"Alguien"}
],"total_results":4,"total_pages":1}`

func TestFilterDropsEroticTitles(t *testing.T) {
	up := &upstreamMulti{
		list: list3,
		keywords: map[string]string{
			"/movie/1": `{"keywords":{"keywords":[{"id":9,"name":"erotic thriller"},{"id":4,"name":"suspense"}]}}`,
			"/movie/2": `{"keywords":{"keywords":[{"id":4,"name":"suspense"}]}}`,
			"/tv/3":    `{"keywords":{"results":[{"id":5,"name":"drama"}]}}`,
		},
	}
	f := newFilter(t, up)

	out, err := f.Apply(context.Background(), "/trending/movie/week", []byte(list3))
	if err != nil {
		t.Fatalf("apply: %v", err)
	}
	var got struct {
		Results []struct {
			ID   json.Number `json:"id"`
			Name string      `json:"name"`
		} `json:"results"`
	}
	if err := json.Unmarshal(out, &got); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	if len(got.Results) != 3 {
		t.Fatalf("quería 3 ítems (sin el erótico), hay %d", len(got.Results))
	}
	for _, r := range got.Results {
		if r.ID == "1" {
			t.Fatalf("el título erótico sigue en la lista: %+v", got.Results)
		}
	}
	// La persona no se consulta (nunca se filtran personas).
	if up.calls["/person/99"] != 0 {
		t.Fatalf("se consultó keywords de una persona")
	}
	// La persona se conserva.
	found := false
	for _, r := range got.Results {
		if r.Name == "Alguien" {
			found = true
		}
	}
	if !found {
		t.Fatalf("la persona desapareció de la lista")
	}
}

func TestFilterFailsOpen(t *testing.T) {
	up := &upstreamMulti{list: list3, err: context.DeadlineExceeded}
	f := newFilter(t, up)

	out, err := f.Apply(context.Background(), "/discover/movie", []byte(list3))
	if err != nil {
		t.Fatalf("fail-open no debe devolver error: %v", err)
	}
	var got struct {
		Results []json.RawMessage `json:"results"`
	}
	json.Unmarshal(out, &got)
	if len(got.Results) != 4 {
		t.Fatalf("fail-open debía conservar los 4 ítems, hay %d", len(got.Results))
	}
}

func TestFilterVerdictCache(t *testing.T) {
	up := &upstreamMulti{
		list: list3,
		keywords: map[string]string{
			"/movie/1": `{"keywords":{"keywords":[{"name":"sex comedy"},{"name":"pornography"}]}}`,
			"/movie/2": `{"keywords":{"keywords":[{"name":"action"}]}}`,
			"/tv/3":    `{"keywords":{"results":[{"name":"comedy"}]}}`,
		},
	}
	f := newFilter(t, up)
	ctx := context.Background()
	for i := 0; i < 3; i++ {
		if _, err := f.Apply(ctx, "/trending/movie/week", []byte(list3)); err != nil {
			t.Fatalf("apply %d: %v", i, err)
		}
	}
	for key, want := range map[string]int{"/movie/1": 1, "/movie/2": 1, "/tv/3": 1} {
		if up.calls[key] != want {
			t.Fatalf("%s se consultó %d veces, quería %d (el veredicto debía cachearse)", key, up.calls[key], want)
		}
	}
}

func TestFilterSkipsNonListPaths(t *testing.T) {
	up := &upstreamMulti{
		list: list3,
		keywords: map[string]string{
			"/movie/7": `{"keywords":{"keywords":[{"name":"erotic"}]}}`,
		},
	}
	f := newFilter(t, up)
	detail := `{"id":7,"title":"Lo que sea","keywords":{"keywords":[{"name":"erotic"}]}}`
	out, err := f.Apply(context.Background(), "/movie/7?append_to_response=keywords", []byte(detail))
	if err != nil {
		t.Fatalf("apply: %v", err)
	}
	if string(out) != detail {
		t.Fatalf("un detalle no debe tocarse, cambió: %s", out)
	}
	if len(up.calls) != 0 {
		t.Fatalf("un detalle no debe disparar consultas de keywords")
	}
}

func TestFilterSearchMultiKeepsPersonsAndDropsErotic(t *testing.T) {
	up := &upstreamMulti{
		list: `{"results":[
			{"id":1,"media_type":"movie","title":"Erótica"},
			{"id":99,"media_type":"person","name":"Estrella"}
		]}`,
		keywords: map[string]string{
			"/movie/1": `{"keywords":{"keywords":[{"name":"softcore"}]}}`,
		},
	}
	f := newFilter(t, up)
	out, err := f.Apply(context.Background(), "/search/multi", []byte(up.list))
	if err != nil {
		t.Fatalf("apply: %v", err)
	}
	if strings.Contains(string(out), "Erótica") || strings.Contains(string(out), "softcore") {
		t.Fatalf("el resultado erótico debía filtrarse: %s", out)
	}
	if !strings.Contains(string(out), "Estrella") {
		t.Fatalf("la persona debía conservarse: %s", out)
	}
}
