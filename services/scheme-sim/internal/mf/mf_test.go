package mf

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

type fakeMandates struct {
	allow    bool
	calls    int
	released []string
}

func (f *fakeMandates) Release(_ context.Context, id, closed, reason, key string) error {
	f.released = append(f.released, id+"/"+closed+"/"+reason)
	return nil
}

func (f *fakeMandates) Closed(_ context.Context, id, jws, key string) (bool, []string, error) {
	f.calls++
	if !f.allow {
		return false, []string{"over_cumulative_cap"}, nil
	}
	return true, nil, nil
}

type fakeIssuer struct{ offered []string }

func (f *fakeIssuer) Offer(_ context.Context, config string, claims map[string]any, key string) (string, string, error) {
	f.offered = append(f.offered, config)
	return "openid-credential-offer://?credential_offer_uri=x", "123456", nil
}

// an investor ref the simulated KRA validates (not ON_HOLD)
func investor(t *testing.T) string {
	for _, r := range []string{"inv_aaaa0001", "inv_aaaa0002", "inv_aaaa0003", "inv_aaaa0004", "inv_aaaa0005"} {
		if KRAStatus(r) != "ON_HOLD" {
			return r
		}
	}
	t.Fatal("no KRA-valid investor")
	return ""
}

func bounds() Bounds {
	return Bounds{MandateID: "mandate-0001", AllowedCategories: []string{"Equity: Large Cap", "Other: Index Fund"}, MaxSEBIRiskometer: 6,
		MaxExpenseRatioBps: 100, MaxOrderMinor: 10_000_00, MonthlyCapMinor: 15_000_00, LockedNomineeHash: "nom-hash-1"}
}

func setup(t *testing.T, allow bool) (*Service, *Memory, *fakeMandates, *fakeIssuer) {
	led := &Memory{Balances: map[string]int64{}, Opening: 50_000_00}
	m, i := &fakeMandates{allow: allow}, &fakeIssuer{}
	s := New(led, m, i)
	s.Now = func() time.Time { return time.Date(2026, 12, 5, 10, 0, 0, 0, ist) }
	return s, led, m, i
}

func TestCheckNamesEveryBreach(t *testing.T) {
	sc, _ := Find("SIM-SC-01")
	b := bounds()
	b.MaxSEBIRiskometer = 5
	why := Check(b, sc, 12_000_00, 5_000_00, "other")
	for _, want := range []string{"category", "riskometer", "order", "monthly cap", "nominee"} {
		if !strings.Contains(strings.Join(why, "|"), want) {
			t.Errorf("missing %q in %v", want, why)
		}
	}
	lc, _ := Find("SIM-LC-01")
	if why := Check(bounds(), lc, 5_000_00, 0, "nom-hash-1"); len(why) != 0 {
		t.Errorf("within bounds refused: %v", why)
	}
}

func TestInvestorOrderPaysA2AAndOpensFolioWithCredential(t *testing.T) {
	s, led, _, iss := setup(t, true)
	inv := investor(t)
	o, err := s.Place(context.Background(), "investor", OrderRequest{OrderID: "ord-0001", InvestorRef: inv, InvestorAccount: "priya-savings",
		HolderName: "Priya S", SchemeCode: "SIM-LC-01", AmountMinor: 5_000_00, NomineeHash: "nom-hash-1"})
	if err != nil || o.Status != "allotted" {
		t.Fatalf("order: %v %+v", err, o)
	}
	if led.Balances["amc-sim-a-collection"] != 5_000_00 || led.Balances["priya-savings"] != 45_000_00 {
		t.Errorf("A2A into the collection account: %v", led.Balances)
	}
	// ₹5,000 at ₹523.4123 = 9.55269… units, rounded down
	if o.UnitsX4 != 95526 {
		t.Errorf("units x1e4 = %d", o.UnitsX4)
	}
	if o.CredentialOffer == nil || iss.offered[0] != "MutualFundFolioVC" {
		t.Errorf("folio credential not offered: %+v", o.CredentialOffer)
	}
	again, _ := s.Place(context.Background(), "investor", OrderRequest{OrderID: "ord-0001", InvestorRef: inv, InvestorAccount: "priya-savings",
		SchemeCode: "SIM-LC-01", AmountMinor: 5_000_00})
	if again.FolioRef != o.FolioRef || len(led.Paid) != 1 {
		t.Errorf("a repeated order paid twice: %v", led.Paid)
	}
	o2, _ := s.Place(context.Background(), "investor", OrderRequest{OrderID: "ord-0002", InvestorRef: inv, InvestorAccount: "priya-savings",
		SchemeCode: "SIM-IDX-01", AmountMinor: 1_000_00})
	if o2.FolioRef != o.FolioRef || len(iss.offered) != 1 {
		t.Errorf("same fund house, same folio, no second credential: %s %s %v", o2.FolioRef, o.FolioRef, iss.offered)
	}
}

func TestAgentOrdersNeedTheInvestorsBoundsAndTheMandate(t *testing.T) {
	s, led, m, _ := setup(t, true)
	inv := investor(t)
	req := OrderRequest{OrderID: "ag-0001", InvestorRef: inv, InvestorAccount: "priya-savings", SchemeCode: "SIM-LC-01",
		AmountMinor: 8_000_00, NomineeHash: "nom-hash-1", MandateID: "mandate-0001", SIDSHA256: sid("SIM-LC-01"), ClosedMandate: "jws"}
	if o, _ := s.Place(context.Background(), "agent", req); o.Status != "refused" || m.calls != 0 {
		t.Fatalf("no bounds yet: %+v", o)
	}
	if err := s.SetBounds(inv, "priya-savings", bounds()); err != nil {
		t.Fatal(err)
	}
	if err := s.SetBounds("inv_other_01", "other-savings", bounds()); err == nil {
		t.Error("another investor took over the mandate's bounds")
	}
	req.OrderID = "ag-0002"
	if o, _ := s.Place(context.Background(), "agent", req); o.Status != "allotted" {
		t.Fatalf("within bounds: %+v", o)
	}
	req.OrderID = "ag-0003" // 8k + 8k > 15k monthly cap
	if o, _ := s.Place(context.Background(), "agent", req); o.Status != "refused" || !strings.Contains(o.Reasons[0], "monthly cap") {
		t.Errorf("monthly cap: %+v", o)
	}
	req.OrderID, req.SchemeCode, req.AmountMinor, req.SIDSHA256 = "ag-0004", "SIM-SC-01", 1_000_00, sid("SIM-SC-01")
	if o, _ := s.Place(context.Background(), "agent", req); o.Status != "refused" {
		t.Errorf("small cap is not an allowed category: %+v", o)
	}
	m.allow = false
	req.OrderID, req.SchemeCode, req.SIDSHA256 = "ag-0005", "SIM-IDX-01", sid("SIM-IDX-01")
	if o, _ := s.Place(context.Background(), "agent", req); o.Status != "refused" || o.Reasons[1] != "over_cumulative_cap" {
		t.Errorf("closed mandate refused: %+v", o)
	}
	if len(led.Paid) != 1 {
		t.Errorf("only the allowed order paid: %v", led.Paid)
	}
}

func TestSIPDebitsNACHStyleOnceAMonthAndPausesAfterThreeReturns(t *testing.T) {
	s, led, _, iss := setup(t, true)
	inv := investor(t)
	o, _ := s.Place(context.Background(), "investor", OrderRequest{OrderID: "ord-0101", InvestorRef: inv, InvestorAccount: "priya-savings",
		HolderName: "Priya S", SchemeCode: "SIM-BAF-01", AmountMinor: 1_000_00})
	p, cred, err := s.RegisterSIP(context.Background(), inv, SIP{SIPRef: "sip-0001", FolioRef: o.FolioRef, SchemeCode: "SIM-BAF-01",
		AmountMinor: 2_000_00, DebitDay: 5, InvestorAcct: "priya-savings", MandateRef: "nach-umrn-0001"})
	if err != nil || p.Status != "active" || cred == nil || iss.offered[len(iss.offered)-1] != "SIPMandateVC" {
		t.Fatalf("sip: %v %+v %+v", err, p, cred)
	}
	day := time.Date(2026, 12, 5, 0, 0, 0, 0, ist)
	if r := s.RunNACH(context.Background(), day); len(r) != 1 || r[0].Status != "debited" {
		t.Fatalf("debit: %+v", r)
	}
	if r := s.RunNACH(context.Background(), day); len(r) != 0 {
		t.Errorf("presented twice in a month: %+v", r)
	}
	if f := s.Folio(o.FolioRef); f.UnitsX4["SIM-BAF-01"] <= o.UnitsX4 {
		t.Errorf("SIP units not allotted: %+v", f)
	}
	led.Balances["priya-savings"] = 0
	for m := 1; m <= 3; m++ {
		r := s.RunNACH(context.Background(), day.AddDate(0, m, 0))
		if len(r) != 1 || r[0].Status != "returned" {
			t.Fatalf("month %d: %+v", m, r)
		}
	}
	if r := s.RunNACH(context.Background(), day.AddDate(0, 4, 0)); len(r) != 0 {
		t.Errorf("a paused SIP was presented: %+v", r)
	}
}

func TestHTTPRefusesAadhaarLikeRefsAndServesCatalogue(t *testing.T) {
	s, _, _, _ := setup(t, true)
	h := s.Handler()
	w := httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", "/kra/v1/status/x2345-6789-0123x", nil))
	if w.Code != 400 {
		t.Errorf("aadhaar-like ref: %d", w.Code)
	}
	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("GET", "/mf/v1/schemes", nil))
	var cat []Scheme
	if json.NewDecoder(w.Body).Decode(&cat); len(cat) != len(Catalog) || !cat[0].Simulated {
		t.Errorf("catalogue: %d %+v", w.Code, cat)
	}
	w = httptest.NewRecorder()
	h.ServeHTTP(w, httptest.NewRequest("POST", "/aa/v1/signals", strings.NewReader(`{"investor_ref":"inv_aaaa0001","kind":"salary_credit","amount_minor":8000000}`)))
	if w.Code != http.StatusCreated {
		t.Errorf("signal: %d %s", w.Code, w.Body)
	}
}

func TestGatewayIdentityBindsInvestorAndAccount(t *testing.T) {
	s, led, _, _ := setup(t, true)
	s.RequireIdentity = true
	inv := investor(t)
	h := s.Handler()
	post := func(path, body string, hdr map[string]string) *httptest.ResponseRecorder {
		w := httptest.NewRecorder()
		r := httptest.NewRequest("POST", path, strings.NewReader(body))
		for k, v := range hdr {
			r.Header.Set(k, v)
		}
		h.ServeHTTP(w, r)
		return w
	}
	order := `{"order_id":"ord-gw01","scheme_code":"SIM-LC-01","amount_minor":10000,"investor_account":"%s"}`
	if w := post("/mf/v1/investor/orders", fmt.Sprintf(order, "priya-savings"), nil); w.Code != 401 {
		t.Errorf("no identity: %d", w.Code)
	}
	if w := post("/mf/v1/investor/orders", fmt.Sprintf(order, "priya-savings"), map[string]string{"X-Difme-Investor": inv}); w.Code != 401 {
		t.Errorf("investor without account claim: %d", w.Code)
	}
	me := map[string]string{"X-Difme-Investor": inv, "X-Difme-Account": "priya-savings"}
	if w := post("/mf/v1/investor/orders", fmt.Sprintf(order, "someone-else"), me); w.Code != 403 {
		t.Errorf("another account: %d", w.Code)
	}
	if w := post("/mf/v1/investor/orders", `{"order_id":"ord-gw02","scheme_code":"SIM-LC-01","amount_minor":10000}`, me); w.Code != 201 {
		t.Fatalf("own order: %d %s", w.Code, w.Body)
	}
	var o Order
	json.NewDecoder(post("/mf/v1/investor/orders", `{"order_id":"ord-gw02","scheme_code":"SIM-LC-01","amount_minor":10000}`, me).Body).Decode(&o)
	g := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "/rta/v1/folios/"+o.FolioRef, nil)
	req.Header.Set("X-Difme-Investor", "inv_other_01")
	h.ServeHTTP(g, req)
	if g.Code != 404 {
		t.Errorf("another investor read the folio: %d", g.Code)
	}
	if led.Balances["priya-savings"] != 49_900_00 {
		t.Errorf("debited: %v", led.Balances)
	}
}

func TestAFailedAgentPaymentReleasesTheMandateReservation(t *testing.T) {
	s, led, m, _ := setup(t, true)
	inv := investor(t)
	if err := s.SetBounds(inv, "priya-savings", bounds()); err != nil {
		t.Fatal(err)
	}
	led.Balances["priya-savings"] = 1_000_00 // less than the order
	closed := "eyJhbGciOiJFUzI1NiJ9." + base64.RawURLEncoding.EncodeToString([]byte(`{"mandate_id":"0193b9a2-0000-7000-8000-000000000001"}`)) + ".sig"
	o, err := s.Place(context.Background(), "agent", OrderRequest{OrderID: "ag-fail-01", InvestorRef: inv, InvestorAccount: "priya-savings",
		SchemeCode: "SIM-LC-01", AmountMinor: 8_000_00, NomineeHash: "nom-hash-1", MandateID: "mandate-0001", SIDSHA256: sid("SIM-LC-01"), ClosedMandate: closed})
	if err != nil || o.Status != "payment_failed" {
		t.Fatalf("order: %v %+v", err, o)
	}
	if len(m.released) != 1 || m.released[0] != "mandate-0001/0193b9a2-0000-7000-8000-000000000001/payment_failed" {
		t.Errorf("released: %v", m.released)
	}
	if !strings.Contains(strings.Join(o.Reasons, "|"), "mandate reservation released") {
		t.Errorf("reasons: %v", o.Reasons)
	}
}

// fakeCompletion answers each correlation id with its queued states, then the last one forever.
type fakeCompletion struct {
	mu     sync.Mutex
	states map[string][]string
}

func (f *fakeCompletion) Outcome(_ context.Context, corr string) (string, string, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	q := f.states[corr]
	if len(q) == 0 {
		return "", "", nil
	}
	st := q[0]
	if len(q) > 1 {
		f.states[corr] = q[1:]
	}
	return st, "detail", nil
}

func TestUnitsAreAllottedOnlyWhenTheTransferCompletes(t *testing.T) {
	s, _, m, _ := setup(t, true)
	fc := &fakeCompletion{states: map[string][]string{
		"mf-ord-c1": {"", "", "DONE"},                 // completes while the request waits
		"mf-ord-c2": {"REJECTED"},                     // the core banking system refused it
		"mf-ord-c3": {"", "", "", "", "", "", "DONE"}, // completes after the request returned
		"mf-ag-c4":  {"FAILED"},                       // an agent order: its reservation goes back
	}}
	s.Completion, s.PollEvery, s.SettleWait, s.SettleGiveUp = fc, time.Millisecond, 3*time.Millisecond, time.Second
	inv := investor(t)
	order := func(id string) *Order {
		o, err := s.Place(context.Background(), "investor", OrderRequest{OrderID: id, InvestorRef: inv, InvestorAccount: "priya-savings",
			SchemeCode: "SIM-LC-01", AmountMinor: 5_000_00})
		if err != nil {
			t.Fatal(err)
		}
		return o
	}
	if o := order("ord-c1"); o.Status != "allotted" || o.UnitsX4 == 0 {
		t.Errorf("completed: %+v", o)
	}
	if o := order("ord-c2"); o.Status != "payment_failed" || o.UnitsX4 != 0 {
		t.Errorf("rejected: %+v", o)
	}
	o3 := order("ord-c3")
	if o3.Status != "pending_settlement" || o3.UnitsX4 != 0 || o3.FolioRef != "" {
		t.Fatalf("pending: %+v", o3)
	}
	deadline := time.Now().Add(2 * time.Second)
	for s.Order("ord-c3").Status != "allotted" && time.Now().Before(deadline) {
		time.Sleep(2 * time.Millisecond)
	}
	if o := s.Order("ord-c3"); o.Status != "allotted" || o.UnitsX4 == 0 {
		t.Errorf("allotted after completion: %+v", o)
	}
	if err := s.SetBounds(inv, "priya-savings", bounds()); err != nil {
		t.Fatal(err)
	}
	closed := "e30." + base64.RawURLEncoding.EncodeToString([]byte(`{"mandate_id":"0193b9a2-0000-7000-8000-000000000004"}`)) + ".sig"
	o4, _ := s.Place(context.Background(), "agent", OrderRequest{OrderID: "ag-c4", InvestorRef: inv, InvestorAccount: "priya-savings",
		SchemeCode: "SIM-LC-01", AmountMinor: 8_000_00, NomineeHash: "nom-hash-1", MandateID: "mandate-0001", SIDSHA256: sid("SIM-LC-01"), ClosedMandate: closed})
	if o4.Status != "payment_failed" || len(m.released) != 1 {
		t.Errorf("failed agent order: %+v released %v", o4, m.released)
	}
	// the failed order no longer counts against the monthly bound: a full-size order still fits
	fc.states["mf-ag-c5"] = []string{"DONE"}
	if o5, _ := s.Place(context.Background(), "agent", OrderRequest{OrderID: "ag-c5", InvestorRef: inv, InvestorAccount: "priya-savings",
		SchemeCode: "SIM-LC-01", AmountMinor: 10_000_00, NomineeHash: "nom-hash-1", MandateID: "mandate-0001", SIDSHA256: sid("SIM-LC-01"), ClosedMandate: closed}); o5.Status != "allotted" {
		t.Errorf("after a released order: %+v", o5)
	}
}

func TestFluxnovaOutcomeReadsTheTransferEnd(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if u, p, _ := r.BasicAuth(); u != "admin" || p != "pw" {
			w.WriteHeader(401)
			return
		}
		q := r.URL.Query()
		switch r.URL.Path {
		case "/engine-rest/history/process-instance":
			if q.Get("processDefinitionKey") != "DifmeOnUsTransfer-default" {
				t.Errorf("definition %q", q.Get("processDefinitionKey"))
			}
			switch q.Get("variables") {
			case "clientCorrelationId_eq_mf-done":
				fmt.Fprint(w, `[{"id":"pi-1","state":"COMPLETED"}]`)
			case "clientCorrelationId_eq_mf-run":
				fmt.Fprint(w, `[{"id":"pi-2","state":"ACTIVE"}]`)
			case "clientCorrelationId_eq_mf-term":
				fmt.Fprint(w, `[{"id":"pi-3","state":"EXTERNALLY_TERMINATED"}]`)
			case "clientCorrelationId_eq_mf-refused":
				fmt.Fprint(w, `[{"id":"pi-4","state":"COMPLETED"}]`)
			default:
				fmt.Fprint(w, `[]`)
			}
		case "/engine-rest/history/activity-instance":
			end := map[string]string{"pi-1": "done", "pi-4": "failed"}[q.Get("processInstanceId")]
			fmt.Fprintf(w, `[{"activityId":%q}]`, end)
		}
	}))
	defer srv.Close()
	f := Fluxnova{EngineURL: srv.URL + "/engine-rest/", Basic: "admin:pw", Tenant: "default", HTTP: srv.Client()}
	for corr, want := range map[string]string{"mf-done": "DONE", "mf-run": "", "mf-term": "FAILED", "mf-refused": "REJECTED", "mf-none": ""} {
		if st, _, err := f.Outcome(context.Background(), corr); err != nil || st != want {
			t.Errorf("%s: %q %v, want %q", corr, st, err, want)
		}
	}
	if _, _, err := (Fluxnova{EngineURL: srv.URL + "/engine-rest", Basic: "admin:wrong", Tenant: "default", HTTP: srv.Client()}).Outcome(context.Background(), "mf-done"); err == nil {
		t.Error("a refused login read as an outcome")
	}
}

func sid(code string) string {
	sc, _ := Find(code)
	return sc.SIDSHA256
}

func TestSchemesCarryAValidISINAndTheirSIDHash(t *testing.T) {
	seen := map[string]bool{}
	for _, sc := range Catalog {
		if len(sc.ISIN) != 12 || !strings.HasPrefix(sc.ISIN, "INFSIM") || seen[sc.ISIN] {
			t.Errorf("%s: ISIN %q", sc.Code, sc.ISIN)
		}
		seen[sc.ISIN] = true
		if got := isinCheck(sc.ISIN[:11]); int(sc.ISIN[11]-'0') != got {
			t.Errorf("%s: check digit %c, want %d", sc.Code, sc.ISIN[11], got)
		}
		sum := sha256.Sum256([]byte(SID(sc)))
		if sc.SIDSHA256 != hex.EncodeToString(sum[:]) || !strings.Contains(SID(sc), "SIMULATED") {
			t.Errorf("%s: SID hash", sc.Code)
		}
	}
	// the ISO 6166 check digit of a published example ISIN (US0378331005)
	if isinCheck("US037833100") != 5 {
		t.Error("ISIN check digit algorithm")
	}
}

func TestAnOrderOnAnOutdatedSIDIsRefused(t *testing.T) {
	s, _, _, _ := setup(t, true)
	o, _ := s.Place(context.Background(), "investor", OrderRequest{OrderID: "ord-sid1", InvestorRef: investor(t), InvestorAccount: "priya-savings",
		SchemeCode: "SIM-LC-01", AmountMinor: 5_000_00, SIDSHA256: strings.Repeat("0", 64)})
	if o.Status != "refused" || !strings.Contains(o.Reasons[0], "scheme information document changed") {
		t.Errorf("%+v", o)
	}
}

func TestNAVDateFollowsTheSEBICutOffs(t *testing.T) {
	at := func(d, hm string) time.Time {
		v, err := time.ParseInLocation("2006-01-02 15:04", d+" "+hm, ist)
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
	lc, _ := Find("SIM-LC-01")
	liq, _ := Find("SIM-LIQ-01")
	for _, c := range []struct {
		sc             Scheme
		applied, funds time.Time
		want           string
	}{
		// 2026-12-07 is a Monday, 2026-12-11 a Friday
		{lc, at("2026-12-07", "10:00"), at("2026-12-07", "14:59"), "2026-12-07"},  // before 3 pm: that day
		{lc, at("2026-12-07", "10:00"), at("2026-12-07", "15:00"), "2026-12-08"},  // funds at 3 pm: next business day
		{lc, at("2026-12-11", "16:00"), at("2026-12-11", "16:00"), "2026-12-14"},  // Friday evening: Monday
		{lc, at("2026-12-07", "09:00"), at("2026-12-09", "11:00"), "2026-12-09"},  // funds later: the day they are available
		{liq, at("2026-12-08", "13:30"), at("2026-12-08", "13:30"), "2026-12-07"}, // liquid up to 1.30 pm: previous day
		{liq, at("2026-12-08", "13:31"), at("2026-12-08", "13:31"), "2026-12-08"}, // after: day before the next business day
		{liq, at("2026-12-11", "14:00"), at("2026-12-11", "14:00"), "2026-12-13"}, // Friday after cut-off: Sunday (day before Monday)
		{liq, at("2026-12-12", "10:00"), at("2026-12-12", "10:00"), "2026-12-13"}, // Saturday: day before Monday
	} {
		if got := NAVDate(c.sc, c.applied, c.funds).Format("2006-01-02"); got != c.want {
			t.Errorf("%s applied %s funds %s: %s, want %s", c.sc.Code, c.applied, c.funds, got, c.want)
		}
	}
}
