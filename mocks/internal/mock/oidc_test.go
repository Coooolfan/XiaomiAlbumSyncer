package mock

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
)

func TestOidcDiscoveryAuthorizeAndTokenFlow(t *testing.T) {
	scenario, err := LoadScenario("../../scenarios/default.json")
	if err != nil {
		t.Fatalf("load scenario: %v", err)
	}
	state, err := NewState(scenario)
	if err != nil {
		t.Fatalf("new state: %v", err)
	}
	srv := httptest.NewServer(NewServer(state, ""))
	defer srv.Close()

	// 1. Discovery
	resp, err := http.Get(srv.URL + "/oidc/.well-known/openid-configuration")
	if err != nil {
		t.Fatalf("discovery: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("unexpected discovery status: %d", resp.StatusCode)
	}
	var doc map[string]any
	if err := json.NewDecoder(resp.Body).Decode(&doc); err != nil {
		t.Fatalf("decode discovery: %v", err)
	}
	if doc["issuer"] != srv.URL+"/oidc" {
		t.Fatalf("unexpected issuer: %v", doc["issuer"])
	}

	// 2. 设置自定义用户
	userPayload := []byte(`{"sub":"alice-sub","email":"alice@example.com","username":"alice","name":"Alice","clientSecret":"sec-1"}`)
	setResp, err := http.Post(srv.URL+"/_control/v1/oidc/user", "application/json", bytes.NewReader(userPayload))
	if err != nil || setResp.StatusCode != http.StatusOK {
		t.Fatalf("set user failed: %v", err)
	}
	setResp.Body.Close()

	// 3. Authorize (不跟随重定向)
	verifier := "test-pkce-verifier-value"
	sum := sha256.Sum256([]byte(verifier))
	challenge := base64.RawURLEncoding.EncodeToString(sum[:])

	noRedirect := &http.Client{
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
	authURL := srv.URL + "/oidc/authorize?" + url.Values{
		"response_type":         {"code"},
		"client_id":             {"xas"},
		"redirect_uri":          {"http://localhost:8080/api/oidc/callback"},
		"state":                 {"st-1"},
		"nonce":                 {"nc-1"},
		"code_challenge":        {challenge},
		"code_challenge_method": {"S256"},
	}.Encode()
	authResp, err := noRedirect.Get(authURL)
	if err != nil {
		t.Fatalf("authorize: %v", err)
	}
	authResp.Body.Close()
	if authResp.StatusCode != http.StatusFound {
		t.Fatalf("expected 302, got %d", authResp.StatusCode)
	}
	loc, err := url.Parse(authResp.Header.Get("Location"))
	if err != nil {
		t.Fatalf("parse redirect: %v", err)
	}
	code := loc.Query().Get("code")
	if code == "" || loc.Query().Get("state") != "st-1" {
		t.Fatalf("unexpected redirect location: %s", loc.String())
	}

	// 4. Token Exchange (Basic Auth)
	form := url.Values{
		"grant_type":    {"authorization_code"},
		"code":          {code},
		"redirect_uri":  {"http://localhost:8080/api/oidc/callback"},
		"code_verifier": {verifier},
	}
	req, _ := http.NewRequest("POST", srv.URL+"/oidc/token", strings.NewReader(form.Encode()))
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	req.SetBasicAuth("xas", "sec-1")
	tokResp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatalf("token exchange: %v", err)
	}
	defer tokResp.Body.Close()
	if tokResp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 from token endpoint, got %d", tokResp.StatusCode)
	}
	var tokBody map[string]any
	if err := json.NewDecoder(tokResp.Body).Decode(&tokBody); err != nil {
		t.Fatalf("decode token: %v", err)
	}
	if _, ok := tokBody["id_token"].(string); !ok {
		t.Fatalf("missing id_token: %v", tokBody)
	}
}
