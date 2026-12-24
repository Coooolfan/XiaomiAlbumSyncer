package mock

import (
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"math/big"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

type oidcUser struct {
	Sub          string `json:"sub"`
	Email        string `json:"email"`
	Username     string `json:"username"`
	Name         string `json:"name"`
	ClientSecret string `json:"clientSecret"`
}

type oidcAuthCode struct {
	ClientID      string
	RedirectURI   string
	Nonce         string
	CodeChallenge string
	User          oidcUser
	ExpiresAt     time.Time
}

type oidcProvider struct {
	mu          sync.Mutex
	base        func(*http.Request) string
	privateKey  *rsa.PrivateKey
	kid         string
	currentUser oidcUser
	codes       map[string]oidcAuthCode
	seq         int
}

func newOidcProvider(base func(*http.Request) string) *oidcProvider {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		panic(fmt.Sprintf("generate mock oidc rsa key: %v", err))
	}
	p := &oidcProvider{
		base:       base,
		privateKey: key,
		kid:        "mock-rsa-1",
	}
	p.reset()
	return p
}

func (p *oidcProvider) reset() {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.currentUser = oidcUser{
		Sub:      "mock-oidc-admin",
		Email:    "admin@example.com",
		Username: "mockadmin",
		Name:     "Mock OIDC Admin",
	}
	p.codes = make(map[string]oidcAuthCode)
	p.seq = 0
}

func (p *oidcProvider) register(mux *http.ServeMux) {
	mux.HandleFunc("GET /oidc/.well-known/openid-configuration", p.discovery)
	mux.HandleFunc("GET /oidc/authorize", p.authorize)
	mux.HandleFunc("POST /oidc/token", p.token)
	mux.HandleFunc("GET /oidc/jwks", p.jwks)
	mux.HandleFunc("POST /_control/v1/oidc/user", p.setUser)
}

func (p *oidcProvider) issuer(r *http.Request) string {
	return p.base(r) + "/oidc"
}

func (p *oidcProvider) discovery(w http.ResponseWriter, r *http.Request) {
	iss := p.issuer(r)
	writeJSON(w, http.StatusOK, map[string]any{
		"issuer":                                iss,
		"authorization_endpoint":                iss + "/authorize",
		"token_endpoint":                        iss + "/token",
		"jwks_uri":                              iss + "/jwks",
		"response_types_supported":              []string{"code"},
		"subject_types_supported":               []string{"public"},
		"id_token_signing_alg_values_supported": []string{"RS256"},
		"token_endpoint_auth_methods_supported": []string{"client_secret_basic", "client_secret_post", "none"},
		"code_challenge_methods_supported":      []string{"S256"},
	})
}

func (p *oidcProvider) setUser(w http.ResponseWriter, r *http.Request) {
	var next oidcUser
	if err := json.NewDecoder(r.Body).Decode(&next); err != nil {
		writeError(w, http.StatusBadRequest, 40000, "invalid oidc user payload")
		return
	}
	p.mu.Lock()
	p.currentUser = next
	p.mu.Unlock()
	writeJSON(w, http.StatusOK, next)
}

func (p *oidcProvider) authorize(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	redirectURI := q.Get("redirect_uri")
	state := q.Get("state")
	clientID := q.Get("client_id")
	nonce := q.Get("nonce")
	challenge := q.Get("code_challenge")
	challengeMethod := q.Get("code_challenge_method")

	if redirectURI == "" || clientID == "" || state == "" || q.Get("response_type") != "code" {
		writeError(w, http.StatusBadRequest, 40001, "invalid authorize parameters")
		return
	}
	if challenge == "" || challengeMethod != "S256" {
		writeError(w, http.StatusBadRequest, 40002, "pkce S256 required")
		return
	}

	target, err := url.Parse(redirectURI)
	if err != nil {
		writeError(w, http.StatusBadRequest, 40003, "invalid redirect_uri")
		return
	}

	p.mu.Lock()
	p.seq++
	code := fmt.Sprintf("mock-code-%d", p.seq)
	p.codes[code] = oidcAuthCode{
		ClientID:      clientID,
		RedirectURI:   redirectURI,
		Nonce:         nonce,
		CodeChallenge: challenge,
		User:          p.currentUser,
		ExpiresAt:     time.Now().Add(5 * time.Minute),
	}
	p.mu.Unlock()

	params := target.Query()
	params.Set("state", state)
	params.Set("code", code)
	target.RawQuery = params.Encode()

	w.Header().Set("Location", target.String())
	w.WriteHeader(http.StatusFound)
}

func (p *oidcProvider) token(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseForm(); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_request"})
		return
	}
	if r.FormValue("grant_type") != "authorization_code" {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "unsupported_grant_type"})
		return
	}

	code := r.FormValue("code")
	redirectURI := r.FormValue("redirect_uri")
	verifier := r.FormValue("code_verifier")

	clientID, clientSecret, ok := extractClientCredentials(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "invalid_client"})
		return
	}

	p.mu.Lock()
	entry, exists := p.codes[code]
	delete(p.codes, code)
	p.mu.Unlock()

	if !exists || time.Now().After(entry.ExpiresAt) {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant", "error_description": "code invalid or expired"})
		return
	}
	if entry.ClientID != clientID || entry.RedirectURI != redirectURI {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant", "error_description": "client or redirect_uri mismatch"})
		return
	}
	if entry.User.ClientSecret != "" && entry.User.ClientSecret != clientSecret {
		writeJSON(w, http.StatusUnauthorized, map[string]any{"error": "invalid_client", "error_description": "client_secret mismatch"})
		return
	}

	sum := sha256.Sum256([]byte(verifier))
	if base64.RawURLEncoding.EncodeToString(sum[:]) != entry.CodeChallenge {
		writeJSON(w, http.StatusBadRequest, map[string]any{"error": "invalid_grant", "error_description": "pkce verification failed"})
		return
	}

	now := time.Now().Unix()
	claims := map[string]any{
		"iss":   p.issuer(r),
		"sub":   entry.User.Sub,
		"aud":   clientID,
		"exp":   now + 300,
		"iat":   now,
		"nonce": entry.Nonce,
	}
	if entry.User.Email != "" {
		claims["email"] = entry.User.Email
	}
	if entry.User.Username != "" {
		claims["preferred_username"] = entry.User.Username
	}
	if entry.User.Name != "" {
		claims["name"] = entry.User.Name
	}

	idToken, err := p.signRS256(claims)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]any{"error": "server_error"})
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"token_type":   "Bearer",
		"expires_in":   300,
		"access_token": "mock-access",
		"id_token":     idToken,
	})
}

func (p *oidcProvider) jwks(w http.ResponseWriter, _ *http.Request) {
	pub := p.privateKey.PublicKey
	writeJSON(w, http.StatusOK, map[string]any{
		"keys": []map[string]any{
			{
				"kty": "RSA",
				"kid": p.kid,
				"use": "sig",
				"alg": "RS256",
				"n":   base64.RawURLEncoding.EncodeToString(pub.N.Bytes()),
				"e":   base64.RawURLEncoding.EncodeToString(big.NewInt(int64(pub.E)).Bytes()),
			},
		},
	})
}

func (p *oidcProvider) signRS256(claims map[string]any) (string, error) {
	headerBytes, err := json.Marshal(map[string]any{
		"alg": "RS256",
		"typ": "JWT",
		"kid": p.kid,
	})
	if err != nil {
		return "", err
	}
	payloadBytes, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	signingInput := base64.RawURLEncoding.EncodeToString(headerBytes) + "." +
		base64.RawURLEncoding.EncodeToString(payloadBytes)
	digest := sha256.Sum256([]byte(signingInput))
	sig, err := rsa.SignPKCS1v15(rand.Reader, p.privateKey, crypto.SHA256, digest[:])
	if err != nil {
		return "", err
	}
	return signingInput + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func extractClientCredentials(r *http.Request) (string, string, bool) {
	if strings.HasPrefix(r.Header.Get("Authorization"), "Basic ") {
		rawID, rawSecret, ok := r.BasicAuth()
		if !ok {
			return "", "", false
		}
		id, err1 := url.QueryUnescape(rawID)
		secret, err2 := url.QueryUnescape(rawSecret)
		if err1 != nil || err2 != nil || id == "" {
			return "", "", false
		}
		return id, secret, true
	}
	id := r.FormValue("client_id")
	return id, r.FormValue("client_secret"), id != ""
}
