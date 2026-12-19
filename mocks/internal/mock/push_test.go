package mock

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestPassportAndMiPushFlow(t *testing.T) {
	state, err := NewState(DefaultScenario())
	if err != nil {
		t.Fatalf("new state: %v", err)
	}
	hub := NewPushHub(state)
	pushAddr, err := hub.Listen("127.0.0.1:0")
	if err != nil {
		t.Fatalf("push listen: %v", err)
	}
	defer hub.Close()

	httpSrv := httptest.NewServer(NewServerWithPush(state, "", hub))
	defer httpSrv.Close()

	// 1. Passport step 1: GET /pass/serviceLogin?sid=micloud&_json=true
	req1, _ := http.NewRequest("GET", httpSrv.URL+"/pass/serviceLogin?_locale=zh_CN&_snsNone=true&sid=micloud&_json=true", nil)
	req1.Header.Set("Cookie", "userId=mock-user; passToken=mock-pass-token; deviceId=wb_test-device-1")
	resp1, err := http.DefaultClient.Do(req1)
	if err != nil {
		t.Fatalf("step1: %v", err)
	}
	raw1, _ := io.ReadAll(resp1.Body)
	resp1.Body.Close()
	if !strings.HasPrefix(string(raw1), passportJSONStart) {
		t.Fatalf("expected passport prefix, got: %s", string(raw1))
	}
	var step1 struct {
		Code      int    `json:"code"`
		Location  string `json:"location"`
		Ssecurity string `json:"ssecurity"`
		Nonce     int64  `json:"nonce"`
	}
	if err := json.Unmarshal([]byte(strings.TrimPrefix(string(raw1), passportJSONStart)), &step1); err != nil {
		t.Fatalf("decode step1: %v", err)
	}
	if step1.Code != 0 || step1.Ssecurity == "" || step1.Location == "" {
		t.Fatalf("unexpected step1 response: %+v", step1)
	}

	// 2. Passport step 2: GET location + clientSign
	sign := sha1Base64("nonce=" + "1700000000000" + "&" + step1.Ssecurity)
	resp2, err := http.Get(step1.Location + "&clientSign=" + url.QueryEscape(sign))
	if err != nil {
		t.Fatalf("step2: %v", err)
	}
	resp2.Body.Close()
	var pushToken string
	for _, c := range resp2.Cookies() {
		if c.Name == "serviceToken" {
			pushToken = c.Value
		}
	}
	if pushToken == "" {
		t.Fatalf("missing serviceToken cookie from step2")
	}

	// 3. TCP CBIND + initial snapshot + live mutation SECMSG
	conn, err := net.DialTimeout("tcp", pushAddr, 2*time.Second)
	if err != nil {
		t.Fatalf("dial push: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))

	resource := "MiClaw-Shared-wb_test-device-1"
	pktID := "test_pkt_0"
	sig := computeCBindSig("mock-user", resource, pktID, pushToken, step1.Ssecurity)
	var header []byte
	header = appendPBVarint(header, 1, miPushChannelID)
	header = appendPBVarint(header, 2, 0)
	header = appendPBString(header, 3, miPushServer)
	header = appendPBString(header, 4, resource)
	header = appendPBString(header, 5, "CBIND")
	header = appendPBString(header, 7, pktID)
	header = appendPBVarint(header, 8, 2)
	header = appendPBVarint(header, 9, 0)

	var payload []byte
	payload = appendPBString(payload, 4, "wb_test-device-1")
	payload = appendPBString(payload, 11, pushToken)
	payload = appendPBString(payload, 16, sig)

	if _, err := conn.Write(encodePushFrame(header, payload)); err != nil {
		t.Fatalf("write cbind: %v", err)
	}

	// Expect CBIND ok
	rh, rp, err := readPushFrame(conn)
	if err != nil {
		t.Fatalf("read cbind resp: %v", err)
	}
	dh, _ := decodePushHeader(rh)
	if dh.cmd != "CBIND" || len(rp) == 0 {
		t.Fatalf("expected CBIND response, got cmd=%q", dh.cmd)
	}

	// Expect initial snapshot SECMSG
	rh, rp, err = readPushFrame(conn)
	if err != nil {
		t.Fatalf("read snapshot secmsg: %v", err)
	}
	dh, _ = decodePushHeader(rh)
	if dh.cmd != "SECMSG" || !strings.Contains(string(rp), `type="result"`) || !strings.Contains(string(rp), "micloud.gallery.sync") {
		t.Fatalf("unexpected snapshot SECMSG: cmd=%q body=%s", dh.cmd, string(rp))
	}

	// Trigger gallery mutation -> expect live SECMSG (type="set")
	mutBody := `{"operations":[{"op":"addAssets","userId":"mock-user","albumId":1,"count":1,"template":{"type":"image","fileName":"pushed.jpg","dateTaken":1714564900000,"size":28}}]}`
	mutResp, err := http.Post(httpSrv.URL+"/_control/v1/mutations", "application/json", strings.NewReader(mutBody))
	if err != nil {
		t.Fatalf("mutate: %v", err)
	}
	mutResp.Body.Close()
	if mutResp.StatusCode != http.StatusOK {
		t.Fatalf("mutate status=%d", mutResp.StatusCode)
	}

	rh, rp, err = readPushFrame(conn)
	if err != nil {
		t.Fatalf("read live secmsg: %v", err)
	}
	dh, _ = decodePushHeader(rh)
	if dh.cmd != "SECMSG" || !strings.Contains(string(rp), `type="set"`) || !strings.Contains(string(rp), "micloud.gallery.sync") {
		t.Fatalf("unexpected live SECMSG: cmd=%q body=%s", dh.cmd, string(rp))
	}
}
