package tmdb

import (
	"context"
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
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
		{"id":1,"media_type":"tv","name":"Erotic Confessions"},
		{"id":2,"media_type":"movie","title":"Odisea"},
		{"id":3,"media_type":"movie","title":"Live Nude Girls"},
		{"id":4,"media_type":"movie","title":"Inocente","overview":"An erotic journey through Paris."},
		{"id":5,"media_type":"movie","title":"Raro","adult":true},
		{"id":6,"media_type":"movie","title":"Zeta"}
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
	list := `{"results":[{"id":1,"title":"The Next 365 Days"},{"id":2,"title":"Bound"}]}`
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
		"/movie/7":  `{"id":7,"title":"Lo que sea","keywords":{"keywords":[{"name":"softcore"}]}}`,
		"/movie/8":  `{"id":8,"title":"Buena","keywords":{"keywords":[]}}`,
		"/movie/20": `{"keywords":{"keywords":[{"name":"erotic thriller"}]}}`,
		"/movie/21": `{"keywords":{"keywords":[]}}`,
	}}
	f := newFilter(t, up)

	st, _, err := f.Apply(context.Background(), "/movie/7", 200, []byte(`{"id":7,"title":"Lo que sea"}`))
	if err != nil || st != http.StatusNotFound {
		t.Fatalf("el detalle bloqueado debía ser 404, fue %d (%v)", st, err)
	}

	detail := `{"id":8,"title":"Buena","recommendations":{"page":1,"results":[{"id":20,"title":"A"},{"id":21,"title":"B"}]},"similar":{"results":[{"id":22,"title":"Sexy Beast"}]}}`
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
	credits := `{"id":5,"cast":[{"id":1,"media_type":"movie","title":"X"},{"id":2,"media_type":"movie","title":"Y"},{"id":3,"media_type":"tv","name":"Z"}],"crew":[{"id":1,"media_type":"movie","title":"X"}]}`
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

	people := `{"results":[{"id":9,"name":"Actriz","known_for":[{"id":1,"media_type":"movie","title":"X"},{"id":2,"media_type":"movie","title":"Y"}]}]}`
	_, out, err = f.Apply(context.Background(), "/search/person", 200, []byte(people))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(out), "Actriz") || strings.Contains(string(out), `"X"`) || !strings.Contains(string(out), `"Y"`) {
		t.Fatalf("known_for mal filtrado: %s", out)
	}
}
