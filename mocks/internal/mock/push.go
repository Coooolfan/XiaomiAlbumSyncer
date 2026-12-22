package mock

import (
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/adler32"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
)

const (
	miPushMagic       = 0xC2FE
	miPushVersion     = 6
	miPushFlags       = 2
	miPushMaxFrame    = 16 * 1024 * 1024
	miPushChannelID   = 2
	miPushServer      = "xiaomi.com"
	miPushAuthMethod  = "XIAOMI-PASS"
	passportJSONStart = "&&&START&&&"
)

// PushHub 模拟小米云 MiPush 长连接服务（app.chat.xiaomi.net:5170 协议）。
// 支持 CBIND 签名验证、首连水位快照、PING 心跳应答以及相册变更后的实时 SECMSG 推送。
type PushHub struct {
	state       *State
	mu          sync.Mutex
	listener    net.Listener
	closed      bool
	conns       map[string]map[*pushConn]struct{}
	seenDevices map[string]bool
	seq         atomic.Int64
	wg          sync.WaitGroup
}

type pushConn struct {
	conn     net.Conn
	writeMu  sync.Mutex
	userID   string
	resource string
}

func NewPushHub(state *State) *PushHub {
	return &PushHub{
		state:       state,
		conns:       map[string]map[*pushConn]struct{}{},
		seenDevices: map[string]bool{},
	}
}

func (h *PushHub) Listen(addr string) (string, error) {
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return "", err
	}
	h.mu.Lock()
	h.listener = ln
	h.mu.Unlock()

	h.wg.Add(1)
	go func() {
		defer h.wg.Done()
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			h.wg.Add(1)
			go func(c net.Conn) {
				defer h.wg.Done()
				h.serveConn(c)
			}(conn)
		}
	}()
	return ln.Addr().String(), nil
}

func (h *PushHub) Reset() {
	h.mu.Lock()
	h.seenDevices = map[string]bool{}
	var active []*pushConn
	for _, set := range h.conns {
		for pc := range set {
			active = append(active, pc)
		}
	}
	h.mu.Unlock()
	for _, pc := range active {
		_ = pc.conn.Close()
	}
}

func (h *PushHub) Close() error {
	h.mu.Lock()
	h.closed = true
	ln := h.listener
	var active []*pushConn
	for _, set := range h.conns {
		for pc := range set {
			active = append(active, pc)
		}
	}
	h.mu.Unlock()

	var err error
	if ln != nil {
		err = ln.Close()
	}
	for _, pc := range active {
		_ = pc.conn.Close()
	}
	h.wg.Wait()
	return err
}

// NotifyGallery 向指定账号的所有在线 MiPush 连接广播相册水位变更事件（<iq type="set">）。
func (h *PushHub) NotifyGallery(userID string, watermark int64) int {
	h.mu.Lock()
	targets := make([]*pushConn, 0, len(h.conns[userID]))
	for pc := range h.conns[userID] {
		targets = append(targets, pc)
	}
	h.mu.Unlock()

	sent := 0
	for _, pc := range targets {
		msgID := fmt.Sprintf("mock_push_%d", h.seq.Add(1))
		xml := fmt.Sprintf(
			`<iq type="set" from="%s@%s" to="%s@%s" id="%s" chid="%d"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">%d</item></watermark></iq>`,
			userID, miPushServer, userID, miPushServer, msgID, miPushChannelID, watermark,
		)
		if err := pc.sendSECMSG(xml); err == nil {
			h.state.stats.RecordPushEvent()
			sent++
		}
	}
	return sent
}

func (h *PushHub) serveConn(conn net.Conn) {
	pc := &pushConn{conn: conn}
	defer func() {
		h.unregister(pc)
		_ = conn.Close()
	}()

	for {
		headerBytes, payloadBytes, err := readPushFrame(conn)
		if err != nil {
			return
		}
		header, err := decodePushHeader(headerBytes)
		if err != nil {
			return
		}
		switch header.cmd {
		case "CBIND":
			ok := h.handleCBind(pc, header, payloadBytes)
			if !ok {
				return
			}
		case "", "PING":
			_ = pc.sendFrame(encodePushHeader(pushHeader{cmd: "PING"}), nil)
		}
	}
}

func (h *PushHub) handleCBind(pc *pushConn, header pushHeader, payloadBytes []byte) bool {
	req, err := decodeCBindRequest(payloadBytes)
	if err != nil {
		_ = pc.sendCBindResult(false, "", "auth", "invalid-request", err.Error())
		return false
	}

	userID := strings.TrimSuffix(header.server, "")
	_ = userID
	account, ok := h.state.findAccountByPushToken(req.token)
	if !ok {
		_ = pc.sendCBindResult(false, "", "auth", "invalid-token", "unknown push serviceToken")
		return false
	}

	expectedSig := computeCBindSig(account.UserID, header.resource, header.id, req.token, pushSsecurity(account))
	if req.sig != expectedSig {
		_ = pc.sendCBindResult(false, "", "auth", "invalid-sig", "signature mismatch")
		return false
	}

	pc.userID = account.UserID
	pc.resource = header.resource
	firstForDevice := h.register(pc, req.udid)
	h.state.stats.RecordPushCBind()

	if err := pc.sendCBindResult(true, "mock-node", "", "", ""); err != nil {
		return false
	}

	// 与真实小米云行为一致：新 deviceId 首次绑定时立即下发一次初始水位快照（type="result"）
	if firstForDevice {
		watermark := h.state.GalleryWatermark(account.UserID)
		msgID := fmt.Sprintf("mock_snap_%d", h.seq.Add(1))
		xml := fmt.Sprintf(
			`<iq type="result" from="%s@%s/%s" to="%s@%s/%s" id="%s" chid="%d"><watermark xmlns="xm:pns"><item name="micloud.gallery.sync">%d</item></watermark></iq>`,
			account.UserID, miPushServer, pc.resource,
			account.UserID, miPushServer, pc.resource,
			msgID, miPushChannelID, watermark,
		)
		if err := pc.sendSECMSG(xml); err == nil {
			h.state.stats.RecordPushEvent()
		}
	}
	return true
}

func (h *PushHub) register(pc *pushConn, deviceID string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.conns[pc.userID] == nil {
		h.conns[pc.userID] = map[*pushConn]struct{}{}
	}
	h.conns[pc.userID][pc] = struct{}{}
	h.state.stats.SetPushActiveConnections(h.activeCountLocked())
	deviceKey := pc.userID + ":" + deviceID
	first := !h.seenDevices[deviceKey]
	h.seenDevices[deviceKey] = true
	return first
}

func (h *PushHub) unregister(pc *pushConn) {
	if pc.userID == "" {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if set := h.conns[pc.userID]; set != nil {
		delete(set, pc)
		if len(set) == 0 {
			delete(h.conns, pc.userID)
		}
	}
	h.state.stats.SetPushActiveConnections(h.activeCountLocked())
}

func (h *PushHub) activeCountLocked() int64 {
	var total int64
	for _, set := range h.conns {
		total += int64(len(set))
	}
	return total
}

func (pc *pushConn) sendFrame(header, payload []byte) error {
	frame := encodePushFrame(header, payload)
	pc.writeMu.Lock()
	defer pc.writeMu.Unlock()
	_, err := pc.conn.Write(frame)
	return err
}

func (pc *pushConn) sendCBindResult(ok bool, host, errType, errReason, errDesc string) error {
	var payload []byte
	if host != "" {
		payload = appendPBString(payload, 2, host)
	}
	if ok {
		payload = appendPBVarint(payload, 4, 1)
	} else {
		payload = appendPBVarint(payload, 4, 0)
	}
	if errType != "" {
		payload = appendPBString(payload, 5, errType)
	}
	if errReason != "" {
		payload = appendPBString(payload, 6, errReason)
	}
	if errDesc != "" {
		payload = appendPBString(payload, 7, errDesc)
	}
	return pc.sendFrame(encodePushHeader(pushHeader{cmd: "CBIND"}), payload)
}

func (pc *pushConn) sendSECMSG(xml string) error {
	return pc.sendFrame(encodePushHeader(pushHeader{cmd: "SECMSG"}), []byte(xml))
}

// ---- Passport HTTP endpoints for sid=micloud ----

func (s *Server) passportServiceLogin(w http.ResponseWriter, r *http.Request) {
	if r.URL.Query().Get("sid") != "micloud" {
		writeError(w, http.StatusBadRequest, 40030, "unsupported sid")
		return
	}
	userID, passToken, deviceID := cookieValue(r, "userId"), cookieValue(r, "passToken"), cookieValue(r, "deviceId")
	account, ok := s.state.login(userID, passToken)
	if !ok || !strings.HasPrefix(deviceID, "wb_") {
		writePassportJSON(w, map[string]any{
			"code": 70016,
			"desc": "登录验证失败",
		})
		return
	}
	const nonce = int64(1700000000000)
	location := fmt.Sprintf("%s/mock/push-token?userId=%s&nonce=%d", s.baseURL(r), url.QueryEscape(userID), nonce)
	writePassportJSON(w, map[string]any{
		"code":      0,
		"location":  location,
		"ssecurity": pushSsecurity(account),
		"nonce":     nonce,
	})
}

func (s *Server) issuePushToken(w http.ResponseWriter, r *http.Request) {
	userID := r.URL.Query().Get("userId")
	nonce := r.URL.Query().Get("nonce")
	clientSign := r.URL.Query().Get("clientSign")
	account, ok := s.state.accountByUserID(userID)
	if !ok {
		writeError(w, http.StatusUnauthorized, 40101, "unknown account")
		return
	}
	expected := sha1Base64("nonce=" + nonce + "&" + pushSsecurity(account))
	if clientSign != expected {
		writeError(w, http.StatusUnauthorized, 40103, "invalid clientSign")
		return
	}
	http.SetCookie(w, &http.Cookie{
		Name:     "serviceToken",
		Value:    pushServiceToken(account),
		Path:     "/",
		HttpOnly: true,
	})
	writeJSON(w, http.StatusOK, map[string]any{"code": 0})
}

func writePassportJSON(w http.ResponseWriter, body map[string]any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write([]byte(passportJSONStart))
	payload := fmt.Sprintf(`{"code":%v`, body["code"])
	if desc, ok := body["desc"]; ok {
		payload += fmt.Sprintf(`,"desc":%q`, desc)
	}
	if loc, ok := body["location"]; ok {
		payload += fmt.Sprintf(`,"location":%q`, loc)
	}
	if ssec, ok := body["ssecurity"]; ok {
		payload += fmt.Sprintf(`,"ssecurity":%q`, ssec)
	}
	if nonce, ok := body["nonce"]; ok {
		payload += fmt.Sprintf(`,"nonce":%v`, nonce)
	}
	payload += "}"
	_, _ = w.Write([]byte(payload))
}

func pushSsecurity(account *Account) string {
	return sha1Base64("mock-ssecurity:" + account.UserID + ":" + account.PassToken)
}

func pushServiceToken(account *Account) string {
	return "push-" + account.ServiceToken
}

func sha1Base64(raw string) string {
	sum := sha1.Sum([]byte(raw))
	return base64.StdEncoding.EncodeToString(sum[:])
}

func computeCBindSig(userID, resource, packetID, token, ssecurity string) string {
	raw := fmt.Sprintf(
		"%s&chid=%d&client_attrs=&cloud_attrs=&from=%s@%s/%s&id=%s&kick=0&to=%s&token=%s&%s",
		miPushAuthMethod, miPushChannelID, userID, miPushServer, resource, packetID, miPushServer, token, ssecurity,
	)
	return sha1Base64(raw)
}

// ---- Minimal binary framing & Protobuf codec ----

type pushHeader struct {
	chid     uint64
	uuid     uint64
	server   string
	resource string
	cmd      string
	id       string
}

type cBindRequest struct {
	udid  string
	token string
	sig   string
}

func encodePushFrame(header, payload []byte) []byte {
	total := 12 + len(header) + len(payload) + 4
	buf := make([]byte, total)
	binary.BigEndian.PutUint16(buf[0:2], miPushMagic)
	binary.BigEndian.PutUint16(buf[2:4], miPushVersion)
	binary.BigEndian.PutUint16(buf[4:6], miPushFlags)
	binary.BigEndian.PutUint16(buf[6:8], uint16(len(header)))
	binary.BigEndian.PutUint32(buf[8:12], uint32(len(payload)))
	copy(buf[12:12+len(header)], header)
	copy(buf[12+len(header):12+len(header)+len(payload)], payload)
	crc := adler32.Checksum(buf[:total-4])
	binary.BigEndian.PutUint32(buf[total-4:], crc)
	return buf
}

func readPushFrame(r io.Reader) ([]byte, []byte, error) {
	prefix := make([]byte, 12)
	if _, err := io.ReadFull(r, prefix); err != nil {
		return nil, nil, err
	}
	magic := binary.BigEndian.Uint16(prefix[0:2])
	if magic != miPushMagic {
		return nil, nil, fmt.Errorf("invalid magic: 0x%x", magic)
	}
	headerLen := int(binary.BigEndian.Uint16(prefix[6:8]))
	payloadLen := int(binary.BigEndian.Uint32(prefix[8:12]))
	if payloadLen < 0 || 12+headerLen+payloadLen+4 > miPushMaxFrame {
		return nil, nil, errors.New("frame too large")
	}
	rest := make([]byte, headerLen+payloadLen+4)
	if _, err := io.ReadFull(r, rest); err != nil {
		return nil, nil, err
	}
	h := adler32.New()
	_, _ = h.Write(prefix)
	_, _ = h.Write(rest[:headerLen+payloadLen])
	expected := binary.BigEndian.Uint32(rest[headerLen+payloadLen:])
	if h.Sum32() != expected {
		return nil, nil, errors.New("crc mismatch")
	}
	return rest[:headerLen], rest[headerLen : headerLen+payloadLen], nil
}

func encodePushHeader(h pushHeader) []byte {
	var out []byte
	if h.cmd != "" {
		out = appendPBString(out, 5, h.cmd)
	}
	return out
}

func decodePushHeader(data []byte) (pushHeader, error) {
	fields, err := decodePBFields(data)
	if err != nil {
		return pushHeader{}, err
	}
	var h pushHeader
	for _, f := range fields {
		switch {
		case f.num == 1 && f.wire == 0:
			h.chid = f.varint
		case f.num == 2 && f.wire == 0:
			h.uuid = f.varint
		case f.num == 3 && f.wire == 2:
			h.server = string(f.bytes)
		case f.num == 4 && f.wire == 2:
			h.resource = string(f.bytes)
		case f.num == 5 && f.wire == 2:
			h.cmd = string(f.bytes)
		case f.num == 7 && f.wire == 2:
			h.id = string(f.bytes)
		}
	}
	return h, nil
}

func decodeCBindRequest(data []byte) (cBindRequest, error) {
	fields, err := decodePBFields(data)
	if err != nil {
		return cBindRequest{}, err
	}
	var req cBindRequest
	for _, f := range fields {
		if f.wire != 2 {
			continue
		}
		switch f.num {
		case 4:
			req.udid = string(f.bytes)
		case 11:
			req.token = string(f.bytes)
		case 16:
			req.sig = string(f.bytes)
		}
	}
	return req, nil
}

type pbField struct {
	num    uint64
	wire   uint64
	varint uint64
	bytes  []byte
}

func appendPBVarint(dst []byte, fieldNum uint64, val uint64) []byte {
	dst = binary.AppendUvarint(dst, (fieldNum<<3)|0)
	return binary.AppendUvarint(dst, val)
}

func appendPBString(dst []byte, fieldNum uint64, val string) []byte {
	dst = binary.AppendUvarint(dst, (fieldNum<<3)|2)
	dst = binary.AppendUvarint(dst, uint64(len(val)))
	return append(dst, val...)
}

func decodePBFields(data []byte) ([]pbField, error) {
	var fields []pbField
	for len(data) > 0 {
		tag, n := binary.Uvarint(data)
		if n <= 0 {
			return nil, errors.New("malformed varint tag")
		}
		data = data[n:]
		num, wire := tag>>3, tag&7
		switch wire {
		case 0:
			v, m := binary.Uvarint(data)
			if m <= 0 {
				return nil, errors.New("malformed varint value")
			}
			data = data[m:]
			fields = append(fields, pbField{num: num, wire: wire, varint: v})
		case 2:
			ln, m := binary.Uvarint(data)
			if m <= 0 || int(ln) > len(data[m:]) {
				return nil, errors.New("truncated bytes field")
			}
			data = data[m:]
			b := append([]byte(nil), data[:ln]...)
			data = data[ln:]
			fields = append(fields, pbField{num: num, wire: wire, bytes: b})
		case 1:
			if len(data) < 8 {
				return nil, errors.New("truncated fixed64")
			}
			data = data[8:]
		case 5:
			if len(data) < 4 {
				return nil, errors.New("truncated fixed32")
			}
			data = data[4:]
		default:
			return nil, errors.New("unsupported wire type: " + strconv.FormatUint(wire, 10))
		}
	}
	return fields, nil
}
