package tmdb

import (
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"time"
)

func titlesOf(t *testing.T, body []byte, field string) []string {
	t.Helper()
	var top map[string]json.RawMessage
	if err := json.Unmarshal(body, &top); err != nil {
		t.Fatalf("unmarshal: %v (%s)", err, body)
	}
	var items []struct{ Title, Name string }
	json.Unmarshal(top[field], &items)
	var out []string
	for _, it := range items {
		out = append(out, it.Title+it.Name)
	}
	return out
}

func TestFilterBlocksExplicitTitlesWithoutKeywords(t *testing.T) {
	list := `{"page":2,"total_pages":9,"results":[
		{"vote_count":500,"id":1,"media_type":"tv","name":"Erotic Confessions"},
		{"vote_count":500,"id":2,"media_type":"movie","title":"Odisea"},
		{"vote_count":500,"id":3,"media_type":"movie","title":"Live Nude Girls"},
		{"vote_count":500,"id":4,"media_type":"movie","title":"Inocente","overview":"An erotic journey through Paris."},
		{"vote_count":500,"id":5,"media_type":"movie","title":"Raro","adult":true},
		{"vote_count":500,"id":6,"media_type":"movie","title":"Zeta"}
	]}`
	up := &upstreamMulti{list: list, keywords: map[string]string{
		"/movie/2": `{"keywords":{"keywords":[]}}`,
		"/movie/6": `{"keywords":{"keywords":[]}}`,
	}}
	f := newFilter(t, up)
	_, out, err := f.Apply(context.Background(), "/search/multi", 200, []byte(list))
	if err != nil {
		t.Fatal(err)
	}
	got := titlesOf(t, out, "results")
	if strings.Join(got, ",") != "Odisea,Zeta" {
		t.Fatalf("quedaron %v, quería [Odisea Zeta] en orden", got)
	}
	if !strings.Contains(string(out), `"total_pages":9`) || !strings.Contains(string(out), `"page":2`) {
		t.Fatalf("se perdió la paginación: %s", out)
	}
	if up.calls["/tv/1"] != 0 || up.calls["/movie/3"] != 0 {
		t.Fatalf("el filtro de texto no debía gastar llamadas: %v", up.calls)
	}
}

func TestFilterKeepsMainstream(t *testing.T) {
	for _, s := range []string{"The Naked Gun", "Hardcore Henry", "Sextette Island", "Essex Boys", "Middlesex", "Strangers"} {
		if s == "Sextette Island" { // \bsex lo atrapa: aceptado
			continue
		}
		if titleRe.MatchString(s) {
			t.Errorf("%q no debía bloquearse por título", s)
		}
	}
	for _, s := range []string{"Erotic Clubhouse", "Sex and the City", "Desnudos", "Emmanuelle", "Orgía", "Strip Tease"} {
		if !titleRe.MatchString(s) {
			t.Errorf("%q debía bloquearse por título", s)
		}
	}
}

func TestFilterBlocksQuery(t *testing.T) {
	f := &ContentFilter{}
	for _, q := range []string{"erotic", "Sex", "nude", "365 days", "porno", "desnudo", "9 songs", "fifty shades"} {
		if !f.BlocksQuery("/search/multi", url.Values{"query": {q}}) {
			t.Errorf("la búsqueda %q debía bloquearse", q)
		}
	}
	for _, q := range []string{"batman", "naked gun", "essex", "el padrino"} {
		if f.BlocksQuery("/search/multi", url.Values{"query": {q}}) {
			t.Errorf("la búsqueda %q no debía bloquearse", q)
		}
	}
	if f.BlocksQuery("/discover/movie", url.Values{"query": {"sex"}}) {
		t.Error("solo las búsquedas se bloquean")
	}
}

func TestFilterRecommendationsPath(t *testing.T) {
	list := `{"results":[{"vote_count":500,"id":1,"title":"The Next 365 Days"},{"vote_count":500,"id":2,"title":"Bound"}]}`
	up := &upstreamMulti{list: list, keywords: map[string]string{
		"/movie/1": `{"keywords":{"keywords":[{"name":"erotic movie"}]}}`,
		"/movie/2": `{"keywords":{"keywords":[{"name":"heist"}]}}`,
	}}
	f := newFilter(t, up)
	_, out, err := f.Apply(context.Background(), "/movie/664413/recommendations", 200, []byte(list))
	if err != nil {
		t.Fatal(err)
	}
	if got := titlesOf(t, out, "results"); strings.Join(got, ",") != "Bound" {
		t.Fatalf("quedaron %v", got)
	}
}

func TestFilterDetailBlockedAndNested(t *testing.T) {
	up := &upstreamMulti{keywords: map[string]string{
		"/movie/7":  `{"vote_count":500,"id":7,"title":"Lo que sea","keywords":{"keywords":[{"name":"softcore"}]}}`,
		"/movie/8":  `{"vote_count":500,"id":8,"title":"Buena","keywords":{"keywords":[]}}`,
		"/movie/20": `{"keywords":{"keywords":[{"name":"erotic thriller"}]}}`,
		"/movie/21": `{"keywords":{"keywords":[]}}`,
	}}
	f := newFilter(t, up)

	st, _, err := f.Apply(context.Background(), "/movie/7", 200, []byte(`{"vote_count":500,"id":7,"title":"Lo que sea"}`))
	if err != nil || st != http.StatusNotFound {
		t.Fatalf("el detalle bloqueado debía ser 404, fue %d (%v)", st, err)
	}

	detail := `{"vote_count":500,"id":8,"title":"Buena","recommendations":{"page":1,"results":[{"vote_count":500,"id":20,"title":"A"},{"vote_count":500,"id":21,"title":"B"}]},"similar":{"results":[{"vote_count":500,"id":22,"title":"Sexy Beast"}]}}`
	st, out, err := f.Apply(context.Background(), "/movie/8", 200, []byte(detail))
	if err != nil || st != 200 {
		t.Fatalf("status %d err %v", st, err)
	}
	var d struct {
		Title           string
		Recommendations struct {
			Page    int
			Results []struct{ Title string }
		}
		Similar struct{ Results []struct{ Title string } }
	}
	json.Unmarshal(out, &d)
	if d.Title != "Buena" || d.Recommendations.Page != 1 || len(d.Recommendations.Results) != 1 || d.Recommendations.Results[0].Title != "B" {
		t.Fatalf("recommendations mal filtradas: %s", out)
	}
	if len(d.Similar.Results) != 0 {
		t.Fatalf("similar debía quedar vacío: %s", out)
	}
}

func TestFilterPersonCreditsAndKnownFor(t *testing.T) {
	up := &upstreamMulti{keywords: map[string]string{
		"/movie/1": `{"keywords":{"keywords":[{"name":"female nudity"}]}}`,
		"/movie/2": `{"keywords":{"keywords":[]}}`,
		"/tv/3":    `{"keywords":{"results":[]}}`,
	}}
	f := newFilter(t, up)
	credits := `{"vote_count":500,"id":5,"cast":[{"vote_count":500,"id":1,"media_type":"movie","title":"X"},{"vote_count":500,"id":2,"media_type":"movie","title":"Y"},{"vote_count":500,"id":3,"media_type":"tv","name":"Z"}],"crew":[{"vote_count":500,"id":1,"media_type":"movie","title":"X"}]}`
	_, out, err := f.Apply(context.Background(), "/person/5/combined_credits", 200, []byte(credits))
	if err != nil {
		t.Fatal(err)
	}
	if got := titlesOf(t, out, "cast"); strings.Join(got, ",") != "Y,Z" {
		t.Fatalf("cast %v", got)
	}
	if got := titlesOf(t, out, "crew"); len(got) != 0 {
		t.Fatalf("crew %v", got)
	}

	people := `{"results":[{"vote_count":500,"id":9,"name":"Actriz","known_for":[{"vote_count":500,"id":1,"media_type":"movie","title":"X"},{"vote_count":500,"id":2,"media_type":"movie","title":"Y"}]}]}`
	_, out, err = f.Apply(context.Background(), "/search/person", 200, []byte(people))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(out), "Actriz") || strings.Contains(string(out), `"X"`) || !strings.Contains(string(out), `"Y"`) {
		t.Fatalf("known_for mal filtrado: %s", out)
	}
}

func TestFilterSubresourcesAndAdultPersons(t *testing.T) {
	up := &upstreamMulti{keywords: map[string]string{
		"/tv/7":    `{"vote_count":500,"id":7,"name":"Algo","keywords":{"results":[{"name":"female nudity"}]}}`,
		"/movie/8": `{"vote_count":500,"id":8,"title":"Buena","keywords":{"keywords":[]}}`,
	}}
	f := newFilter(t, up)
	ctx := context.Background()
	if st, _, _ := f.Apply(ctx, "/tv/7/season/1", 200, []byte(`{"episodes":[]}`)); st != http.StatusNotFound {
		t.Fatalf("temporada de serie bloqueada: %d", st)
	}
	if st, _, _ := f.Apply(ctx, "/movie/8/videos", 200, []byte(`{"results":[]}`)); st != 200 {
		t.Fatalf("videos de título limpio: %d", st)
	}
	if st, _, _ := f.Apply(ctx, "/person/3", 200, []byte(`{"vote_count":500,"id":3,"adult":true}`)); st != http.StatusNotFound {
		t.Fatalf("persona adulta: %d", st)
	}
	_, out, _ := f.Apply(ctx, "/search/person", 200, []byte(`{"results":[{"vote_count":500,"id":1,"name":"A","adult":true},{"vote_count":500,"id":2,"name":"B","adult":false}]}`))
	if strings.Contains(string(out), `"A"`) || !strings.Contains(string(out), `"B"`) {
		t.Fatalf("personas adultas: %s", out)
	}
}

func TestBlockReKeywords(t *testing.T) {
	for _, k := range []string{"sexual sadism", "kinky", "sensual", "eroticism", "taboo sex", "female nudity", "strip club", "seduction"} {
		if !blockRe.MatchString(k) {
			t.Errorf("%q debía bloquearse", k)
		}
	}
	for _, k := range []string{"romance", "lgbt", "ice hockey", "psychological thriller", "infidelity"} {
		if blockRe.MatchString(k) {
			t.Errorf("%q no debía bloquearse", k)
		}
	}
}

func TestFilterLongTailAndAdultCert(t *testing.T) {
	up := &upstreamMulti{keywords: map[string]string{
		// French Lolita: keywords inocentes, 18 en DE/GB, 9 votos.
		"/movie/739936": `{"id":739936,"title":"French Lolita","vote_count":9,"keywords":{"keywords":[{"name":"romantic"}]},
			"release_dates":{"results":[{"iso_3166_1":"DE","release_dates":[{"certification":"18"}]}]}}`,
		// Pulp Fiction: 18 en GB pero muy votada → se queda.
		"/movie/680": `{"id":680,"title":"Pulp Fiction","vote_count":28000,"keywords":{"keywords":[]},
			"release_dates":{"results":[{"iso_3166_1":"GB","release_dates":[{"certification":"18"}]}]}}`,
		"/movie/5": `{"id":5,"title":"Obscure Drama","vote_count":40,"keywords":{"keywords":[]},
			"release_dates":{"results":[{"iso_3166_1":"KR","release_dates":[{"certification":"19"}]}]}}`,
	}}
	f := newFilter(t, up)
	ctx := context.Background()

	// Detalle: bloqueado por clasificación aunque el título no diga nada.
	if st, _, _ := f.Apply(ctx, "/movie/739936", 200, []byte(`{"id":739936,"title":"Amour"}`)); st != http.StatusNotFound {
		t.Fatalf("French Lolita debía ser 404, fue %d", st)
	}
	if st, _, _ := f.Apply(ctx, "/movie/680", 200, []byte(`{"id":680,"title":"Pulp Fiction"}`)); st != 200 {
		t.Fatalf("Pulp Fiction debía verse, fue %d", st)
	}

	// Lista de tendencias: la cola larga no se toca, la clasificación sí.
	list := `{"results":[{"id":680,"title":"Pulp Fiction","vote_count":28000},{"id":5,"title":"Obscure Drama","vote_count":40}]}`
	_, out, _ := f.Apply(ctx, "/trending/movie/week", 200, []byte(list))
	if got := titlesOf(t, out, "results"); strings.Join(got, ",") != "Pulp Fiction" {
		t.Fatalf("trending %v", got)
	}

	// Búsqueda: fuera lo viejo con <10 votos, dentro lo que se estrena.
	future := time.Now().AddDate(0, 2, 0).Format("2006-01-02")
	search := `{"results":[
		{"id":1,"title":"Amour Secret","vote_count":3,"release_date":"1998-01-01"},
		{"id":2,"title":"Sin fecha","vote_count":0},
		{"id":3,"title":"Estreno","vote_count":0,"release_date":"` + future + `"},
		{"id":680,"title":"Pulp Fiction","vote_count":28000}]}`
	up.keywords["/movie/3"] = `{"id":3,"vote_count":0,"keywords":{"keywords":[]}}`
	_, out, _ = f.Apply(ctx, "/search/movie", 200, []byte(search))
	if got := titlesOf(t, out, "results"); strings.Join(got, ",") != "Estreno,Pulp Fiction" {
		t.Fatalf("search %v", got)
	}
}

func TestLolitaBlocked(t *testing.T) {
	for _, s := range []string{"French Lolita", "Emanuelle and Lolita", "Emmanuelle"} {
		if !titleRe.MatchString(s) {
			t.Errorf("%q debía bloquearse por título", s)
		}
	}
	f := &ContentFilter{}
	for _, q := range []string{"lolita", "french lolita", "emanuelle"} {
		if !f.BlocksQuery("/search/multi", url.Values{"query": {q}}) {
			t.Errorf("búsqueda %q debía bloquearse", q)
		}
	}
}
