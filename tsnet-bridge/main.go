package main

import (
	"bufio"
	"context"
	"crypto/subtle"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/client/tailscale"
	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
	"tailscale.com/tsnet"
)

const (
	maxControlFrameBytes = 64 * 1024
	defaultDialTimeoutMs = 15000
)

type dnsConfig struct {
	mu      sync.RWMutex
	servers []string
}

var activeDNS = &dnsConfig{
	servers: []string{"1.1.1.1:53", "8.8.8.8:53", "9.9.9.9:53"},
}

func init() {
	configureAndroidCerts()
	updateDNSServers(os.Getenv("SIGILO_TS_DNS"))
	installCustomResolver()
	netns.SetEnabled(false)
	registerAndroidInterfaceGetter()
}

func registerAndroidInterfaceGetter() {
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		if ifs, err := net.Interfaces(); err == nil && len(ifs) > 0 {
			ret := make([]netmon.Interface, len(ifs))
			for i := range ifs {
				ret[i].Interface = &ifs[i]
			}
			return ret, nil
		}
		var res []netmon.Interface
		res = append(res, netmon.Interface{
			Interface: &net.Interface{
				Index: 1,
				MTU:   65536,
				Name:  "lo",
				Flags: net.FlagUp | net.FlagLoopback | net.FlagRunning,
			},
			AltAddrs: []net.Addr{
				&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)},
			},
		})
		var addrs []net.Addr
		if c, err := net.Dial("udp4", "8.8.8.8:53"); err == nil {
			if ua, ok := c.LocalAddr().(*net.UDPAddr); ok && ua.IP != nil {
				if ip4 := ua.IP.To4(); ip4 != nil {
					addrs = append(addrs, &net.IPNet{IP: ip4, Mask: net.CIDRMask(24, 32)})
				}
			}
			_ = c.Close()
		}
		if c, err := net.Dial("udp6", "[2001:4860:4860::8888]:53"); err == nil {
			if ua, ok := c.LocalAddr().(*net.UDPAddr); ok && ua.IP != nil {
				if ip6 := ua.IP.To16(); ip6 != nil && ip6.To4() == nil {
					addrs = append(addrs, &net.IPNet{IP: ip6, Mask: net.CIDRMask(64, 128)})
				}
			}
			_ = c.Close()
		}
		if len(addrs) > 0 {
			res = append(res, netmon.Interface{
				Interface: &net.Interface{
					Index: 2,
					MTU:   1500,
					Name:  "wlan0",
					Flags: net.FlagUp | net.FlagBroadcast | net.FlagMulticast | net.FlagRunning,
				},
				AltAddrs: addrs,
			})
		}
		return res, nil
	})
}

func configureAndroidCerts() {
	if os.Getenv("SSL_CERT_DIR") != "" {
		return
	}
	candidates := []string{
		"/apex/com.android.conscrypt/cacerts",
		"/system/etc/security/cacerts",
		"/etc/ssl/certs",
	}
	var existing []string
	for _, dir := range candidates {
		if info, err := os.Stat(dir); err == nil && info.IsDir() {
			existing = append(existing, dir)
		}
	}
	if len(existing) > 0 {
		_ = os.Setenv("SSL_CERT_DIR", strings.Join(existing, ":"))
	}
}

func updateDNSServers(raw string) {
	seen := make(map[string]bool)
	var list []string
	add := func(entry string) {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			return
		}
		if _, _, err := net.SplitHostPort(entry); err != nil {
			entry = net.JoinHostPort(entry, "53")
		}
		if !seen[entry] {
			seen[entry] = true
			list = append(list, entry)
		}
	}
	for _, part := range strings.Split(raw, ",") {
		add(part)
	}
	add("1.1.1.1:53")
	add("8.8.8.8:53")
	add("9.9.9.9:53")

	activeDNS.mu.Lock()
	activeDNS.servers = list
	activeDNS.mu.Unlock()
}

func installCustomResolver() {
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			activeDNS.mu.RLock()
			servers := append([]string(nil), activeDNS.servers...)
			activeDNS.mu.RUnlock()

			var lastErr error
			dialer := &net.Dialer{Timeout: 3 * time.Second}
			for _, srv := range servers {
				conn, err := dialer.DialContext(ctx, network, srv)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			if lastErr == nil {
				lastErr = errors.New("sin servidores DNS configurados")
			}
			return nil, lastErr
		},
	}
}

type peerInfo struct {
	Name    string `json:"name"`
	DNSName string `json:"dnsName"`
	IP      string `json:"ip"`
	Online  bool   `json:"online"`
	OS      string `json:"os"`
}

type statusPayload struct {
	OK          bool       `json:"ok"`
	State       string     `json:"state"`
	AuthURL     string     `json:"authUrl"`
	TailscaleIP string     `json:"tailscaleIp"`
	Hostname    string     `json:"hostname"`
	Tailnet     string     `json:"tailnet"`
	LastError   string     `json:"lastError"`
	ListenPort  int        `json:"listenPort"`
	ListenError string     `json:"listenError"`
	Peers       []peerInfo `json:"peers"`
}

type controlRequest struct {
	Op          string `json:"op"`
	Secret      string `json:"secret"`
	Hostname    string `json:"hostname"`
	AuthKey     string `json:"authKey"`
	DNS         string `json:"dns"`
	Force       bool   `json:"force"`
	Host        string `json:"host"`
	Port        int    `json:"port"`
	TimeoutMs   int    `json:"timeoutMs"`
	ListenPort  int    `json:"listenPort"`
	ForwardPort int    `json:"forwardPort"`
}

type bridgeManager struct {
	mu           sync.Mutex
	stateDir     string
	secret       string
	srv          *tsnet.Server
	lc           *tailscale.LocalClient
	watchCancel  context.CancelFunc
	hostname     string
	state        string
	authURL      string
	tailscaleIP  string
	tailnet      string
	lastError    string
	listenPort   int
	forwardPort  int
	tsListener   net.Listener
	listenCancel context.CancelFunc
	listenError  string
}

func newBridgeManager(stateDir, secret string) *bridgeManager {
	return &bridgeManager{
		stateDir: stateDir,
		secret:   secret,
		state:    "Stopped",
		hostname: "android-device",
	}
}

func (m *bridgeManager) verifySecret(provided string) bool {
	if m.secret == "" {
		return true
	}
	return subtle.ConstantTimeCompare([]byte(m.secret), []byte(provided)) == 1
}

func (m *bridgeManager) start(hostname, authKey, dns string, force bool, listenPort, forwardPort int) error {
	if strings.TrimSpace(dns) != "" {
		updateDNSServers(dns)
	}
	hostname = sanitizeHostname(hostname)
	authKey = strings.TrimSpace(authKey)
	if listenPort > 0 && forwardPort <= 0 {
		forwardPort = listenPort
	}

	m.mu.Lock()
	if !force && m.srv != nil && authKey == "" && m.hostname == hostname {
		if listenPort > 0 && (m.listenPort != listenPort || m.forwardPort != forwardPort || m.listenCancel == nil) {
			m.stopListenLocked()
			m.listenPort = listenPort
			m.forwardPort = forwardPort
			m.listenError = ""
			m.startListenLocked(m.srv, listenPort, forwardPort)
		}
		m.mu.Unlock()
		return nil
	}
	m.stopLocked()
	if listenPort > 0 {
		m.listenPort = listenPort
		m.forwardPort = forwardPort
	}

	if err := os.MkdirAll(m.stateDir, 0o700); err != nil {
		m.lastError = err.Error()
		m.mu.Unlock()
		return err
	}

	s := &tsnet.Server{
		Dir:       m.stateDir,
		Hostname:  hostname,
		AuthKey:   authKey,
		Ephemeral: false,
		Logf: func(format string, args ...any) {
			if os.Getenv("SIGILO_TS_DEBUG") == "1" {
				_, _ = fmt.Fprintf(os.Stderr, "[tsnet] "+format+"\n", args...)
			}
		},
		UserLogf: func(format string, args ...any) {
			msg := fmt.Sprintf(format, args...)
			if os.Getenv("SIGILO_TS_DEBUG") == "1" {
				_, _ = fmt.Fprintf(os.Stderr, "[tsnet-user] %s\n", msg)
			}
			if idx := strings.Index(msg, "https://login.tailscale.com/"); idx >= 0 {
				urlPart := strings.Fields(msg[idx:])[0]
				m.mu.Lock()
				if m.authURL == "" {
					m.authURL = strings.TrimSpace(urlPart)
				}
				m.mu.Unlock()
			}
		},
	}
	if err := s.Start(); err != nil {
		_ = s.Close()
		m.lastError = err.Error()
		m.state = "Stopped"
		m.mu.Unlock()
		return err
	}

	lc, err := s.LocalClient()
	if err != nil {
		_ = s.Close()
		m.lastError = err.Error()
		m.state = "Stopped"
		m.mu.Unlock()
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	m.srv = s
	m.lc = lc
	m.watchCancel = cancel
	m.hostname = hostname
	m.state = "Starting"
	m.authURL = ""
	m.lastError = ""
	m.listenError = ""
	if m.listenPort > 0 {
		fp := m.forwardPort
		if fp <= 0 {
			fp = m.listenPort
		}
		m.startListenLocked(s, m.listenPort, fp)
	}
	m.mu.Unlock()

	go m.watchBus(ctx, s, lc)
	return nil
}

func (m *bridgeManager) setListen(listenPort, forwardPort int) error {
	if listenPort < 0 || listenPort > 65535 {
		return errors.New("Puerto de escucha Tailscale inválido.")
	}
	if listenPort > 0 && forwardPort <= 0 {
		forwardPort = listenPort
	}
	if forwardPort < 0 || forwardPort > 65535 {
		return errors.New("Puerto de reenvío local inválido.")
	}

	m.mu.Lock()
	defer m.mu.Unlock()

	if listenPort == 0 {
		m.stopListenLocked()
		m.listenPort = 0
		m.forwardPort = 0
		m.listenError = ""
		return nil
	}

	if m.listenPort == listenPort && m.forwardPort == forwardPort && m.listenCancel != nil {
		return nil
	}

	m.stopListenLocked()
	m.listenPort = listenPort
	m.forwardPort = forwardPort
	m.listenError = ""
	if m.srv != nil {
		m.startListenLocked(m.srv, listenPort, forwardPort)
	}
	return nil
}

func (m *bridgeManager) stopListenLocked() {
	if m.listenCancel != nil {
		m.listenCancel()
		m.listenCancel = nil
	}
	if m.tsListener != nil {
		_ = m.tsListener.Close()
		m.tsListener = nil
	}
}

func (m *bridgeManager) startListenLocked(s *tsnet.Server, listenPort, forwardPort int) {
	lctx, lcancel := context.WithCancel(context.Background())
	m.listenCancel = lcancel
	go m.runListener(lctx, s, listenPort, forwardPort)
}

func (m *bridgeManager) runListener(ctx context.Context, s *tsnet.Server, listenPort, forwardPort int) {
	addr := fmt.Sprintf(":%d", listenPort)
	for {
		if ctx.Err() != nil {
			return
		}
		ln, err := s.Listen("tcp", addr)
		if err != nil {
			m.mu.Lock()
			if m.srv == s {
				m.listenError = err.Error()
			}
			m.mu.Unlock()
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
			}
			continue
		}

		m.mu.Lock()
		if m.srv != s || ctx.Err() != nil {
			m.mu.Unlock()
			_ = ln.Close()
			return
		}
		m.tsListener = ln
		m.listenError = ""
		m.mu.Unlock()

		stopWatch := make(chan struct{})
		go func() {
			select {
			case <-ctx.Done():
				_ = ln.Close()
			case <-stopWatch:
			}
		}()

		for {
			tsConn, err := ln.Accept()
			if err != nil {
				close(stopWatch)
				_ = ln.Close()
				if ctx.Err() != nil {
					return
				}
				break
			}
			go forwardIncomingConn(tsConn, forwardPort)
		}

		select {
		case <-ctx.Done():
			return
		case <-time.After(1 * time.Second):
		}
	}
}

func forwardIncomingConn(tsConn net.Conn, forwardPort int) {
	defer tsConn.Close()
	localConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", forwardPort), 5*time.Second)
	if err != nil {
		return
	}
	defer localConn.Close()
	if tc, ok := localConn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	spliceConns(tsConn, localConn)
}

func (m *bridgeManager) watchBus(ctx context.Context, s *tsnet.Server, lc *tailscale.LocalClient) {
	for {
		if ctx.Err() != nil {
			return
		}
		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState|ipn.NotifyInitialNetMap)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			m.mu.Lock()
			if m.srv == s {
				m.lastError = err.Error()
			}
			m.mu.Unlock()
			time.Sleep(1 * time.Second)
			continue
		}

		for {
			n, err := watcher.Next()
			if err != nil {
				_ = watcher.Close()
				break
			}
			m.mu.Lock()
			if m.srv != s {
				m.mu.Unlock()
				_ = watcher.Close()
				return
			}
			if n.State != nil {
				m.state = n.State.String()
				if *n.State == ipn.Running {
					m.authURL = ""
					m.lastError = ""
				}
			}
			if n.BrowseToURL != nil && *n.BrowseToURL != "" {
				m.authURL = *n.BrowseToURL
			}
			if n.ErrMessage != nil && *n.ErrMessage != "" {
				m.lastError = *n.ErrMessage
			}
			if n.NetMap != nil {
				if n.NetMap.SelfNode.Valid() {
					addrs := n.NetMap.SelfNode.Addresses()
					for i := 0; i < addrs.Len(); i++ {
						p := addrs.At(i)
						if p.Addr().Is4() {
							m.tailscaleIP = p.Addr().String()
							break
						}
					}
				}
				if n.NetMap.Domain != "" {
					m.tailnet = n.NetMap.Domain
				}
			}
			m.mu.Unlock()
		}
		time.Sleep(500 * time.Millisecond)
	}
}

func (m *bridgeManager) stopLocked() {
	m.stopListenLocked()
	if m.watchCancel != nil {
		m.watchCancel()
		m.watchCancel = nil
	}
	if m.srv != nil {
		_ = m.srv.Close()
		m.srv = nil
	}
	m.lc = nil
	m.state = "Stopped"
	m.authURL = ""
	m.tailscaleIP = ""
	m.tailnet = ""
	m.listenError = ""
}

func (m *bridgeManager) stop() {
	m.mu.Lock()
	m.stopLocked()
	m.mu.Unlock()
}

func (m *bridgeManager) logout() error {
	m.mu.Lock()
	lc := m.lc
	m.mu.Unlock()

	if lc != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		_ = lc.Logout(ctx)
		cancel()
	}

	m.mu.Lock()
	m.stopLocked()
	m.lastError = ""
	dir := m.stateDir
	m.mu.Unlock()

	if dir != "" {
		entries, _ := os.ReadDir(dir)
		for _, e := range entries {
			_ = os.RemoveAll(filepath.Join(dir, e.Name()))
		}
	}
	return nil
}

func (m *bridgeManager) status() statusPayload {
	m.mu.Lock()
	lc := m.lc
	resp := statusPayload{
		OK:          true,
		State:       m.state,
		AuthURL:     m.authURL,
		TailscaleIP: m.tailscaleIP,
		Hostname:    m.hostname,
		Tailnet:     m.tailnet,
		LastError:   m.lastError,
		ListenPort:  m.listenPort,
		ListenError: m.listenError,
		Peers:       []peerInfo{},
	}
	m.mu.Unlock()

	if lc == nil {
		return resp
	}

	ctx, cancel := context.WithTimeout(context.Background(), 2500*time.Millisecond)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return resp
	}

	if st.BackendState != "" {
		resp.State = st.BackendState
	}
	if st.AuthURL != "" {
		resp.AuthURL = st.AuthURL
	}
	if st.CurrentTailnet != nil && st.CurrentTailnet.Name != "" {
		resp.Tailnet = st.CurrentTailnet.Name
	}
	if st.Self != nil {
		for _, ip := range st.Self.TailscaleIPs {
			if ip.Is4() {
				resp.TailscaleIP = ip.String()
				break
			}
		}
		if st.Self.HostName != "" && st.Self.HostName != "localhost" {
			resp.Hostname = st.Self.HostName
		}
	}
	if resp.State == "Running" {
		resp.AuthURL = ""
	}

	peers := make([]peerInfo, 0)
	for _, p := range st.Peer {
		if p == nil {
			continue
		}
		var ip4 string
		for _, ip := range p.TailscaleIPs {
			if ip.Is4() {
				ip4 = ip.String()
				break
			}
		}
		if ip4 == "" {
			continue
		}
		name := strings.TrimSpace(p.HostName)
		if name == "" {
			name = strings.TrimSuffix(p.DNSName, ".")
		}
		peers = append(peers, peerInfo{
			Name:    name,
			DNSName: strings.TrimSuffix(p.DNSName, "."),
			IP:      ip4,
			Online:  p.Online,
			OS:      p.OS,
		})
	}
	sort.Slice(peers, func(i, j int) bool {
		if peers[i].Online != peers[j].Online {
			return peers[i].Online
		}
		return strings.ToLower(peers[i].Name) < strings.ToLower(peers[j].Name)
	})
	resp.Peers = peers

	m.mu.Lock()
	m.state = resp.State
	if resp.AuthURL != "" {
		m.authURL = resp.AuthURL
	} else if resp.State == "Running" {
		m.authURL = ""
	}
	if resp.TailscaleIP != "" {
		m.tailscaleIP = resp.TailscaleIP
	}
	if resp.Tailnet != "" {
		m.tailnet = resp.Tailnet
	}
	m.mu.Unlock()

	return resp
}

func (m *bridgeManager) dial(ctx context.Context, host string, port int) (net.Conn, error) {
	m.mu.Lock()
	s := m.srv
	state := m.state
	m.mu.Unlock()

	if s == nil {
		return nil, errors.New("Tailscale no está iniciado en Sigilo Cliente.")
	}
	if state != "Running" {
		st := m.status()
		if st.State != "Running" {
			return nil, fmt.Errorf("Tailscale no está conectado (estado: %s).", st.State)
		}
	}
	addr := net.JoinHostPort(strings.TrimSpace(host), strconv.Itoa(port))
	return s.Dial(ctx, "tcp", addr)
}

func sanitizeHostname(raw string) string {
	raw = strings.ToLower(strings.TrimSpace(raw))
	var b strings.Builder
	for _, r := range raw {
		if (r >= 'a' && r <= 'z') || (r >= '0' && r <= '9') || r == '-' {
			b.WriteRune(r)
		} else if r == ' ' || r == '_' || r == '.' {
			b.WriteByte('-')
		}
	}
	out := strings.Trim(b.String(), "-")
	if out == "" {
		return "android-device"
	}
	if len(out) > 48 {
		out = strings.TrimRight(out[:48], "-")
	}
	return out
}

func readFrame(r io.Reader) ([]byte, error) {
	var lenBuf [4]byte
	if _, err := io.ReadFull(r, lenBuf[:]); err != nil {
		return nil, err
	}
	n := binary.BigEndian.Uint32(lenBuf[:])
	if n == 0 || n > maxControlFrameBytes {
		return nil, fmt.Errorf("trama inválida (%d bytes)", n)
	}
	payload := make([]byte, n)
	if _, err := io.ReadFull(r, payload); err != nil {
		return nil, err
	}
	return payload, nil
}

func writeJSONFrame(w io.Writer, v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	var lenBuf [4]byte
	binary.BigEndian.PutUint32(lenBuf[:], uint32(len(b)))
	if _, err := w.Write(lenBuf[:]); err != nil {
		return err
	}
	_, err = w.Write(b)
	return err
}

func writeError(w io.Writer, msg string) {
	_ = writeJSONFrame(w, map[string]any{"ok": false, "error": msg})
}

func handleConn(mgr *bridgeManager, conn net.Conn) {
	defer conn.Close()
	if tc, ok := conn.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
	}
	_ = conn.SetDeadline(time.Now().Add(20 * time.Second))

	raw, err := readFrame(conn)
	if err != nil {
		return
	}
	var req controlRequest
	if err := json.Unmarshal(raw, &req); err != nil {
		writeError(conn, "JSON inválido")
		return
	}
	if !mgr.verifySecret(req.Secret) {
		writeError(conn, "Acceso denegado")
		return
	}

	switch req.Op {
	case "PING":
		_ = writeJSONFrame(conn, map[string]any{"ok": true, "op": "PONG"})
	case "START":
		if err := mgr.start(req.Hostname, req.AuthKey, req.DNS, req.Force, req.ListenPort, req.ForwardPort); err != nil {
			writeError(conn, err.Error())
			return
		}
		_ = writeJSONFrame(conn, mgr.status())
	case "LISTEN":
		if err := mgr.setListen(req.ListenPort, req.ForwardPort); err != nil {
			writeError(conn, err.Error())
			return
		}
		_ = writeJSONFrame(conn, mgr.status())
	case "STATUS":
		_ = writeJSONFrame(conn, mgr.status())
	case "STOP":
		mgr.stop()
		_ = writeJSONFrame(conn, mgr.status())
	case "LOGOUT":
		if err := mgr.logout(); err != nil {
			writeError(conn, err.Error())
			return
		}
		_ = writeJSONFrame(conn, mgr.status())
	case "DIAL":
		if strings.TrimSpace(req.Host) == "" || req.Port <= 0 || req.Port > 65535 {
			writeError(conn, "Destino Tailscale inválido.")
			return
		}
		timeoutMs := req.TimeoutMs
		if timeoutMs <= 0 {
			timeoutMs = defaultDialTimeoutMs
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
		remote, err := mgr.dial(ctx, req.Host, req.Port)
		cancel()
		if err != nil {
			writeError(conn, err.Error())
			return
		}
		defer remote.Close()

		if err := writeJSONFrame(conn, map[string]any{"ok": true}); err != nil {
			return
		}
		// Sin deadline: el socket queda entregado en crudo a ProtocoloWan / CriptoWan.
		_ = conn.SetDeadline(time.Time{})
		spliceConns(conn, remote)
	default:
		writeError(conn, "Operación no soportada.")
	}
}

func spliceConns(a, b net.Conn) {
	var wg sync.WaitGroup
	wg.Add(2)
	pipe := func(dst, src net.Conn) {
		defer wg.Done()
		buf := make([]byte, 32*1024)
		_, _ = io.CopyBuffer(dst, src, buf)
		if tc, ok := dst.(interface{ CloseWrite() error }); ok {
			_ = tc.CloseWrite()
		} else {
			_ = dst.Close()
		}
	}
	go pipe(b, a)
	go pipe(a, b)
	wg.Wait()
}

func main() {
	stateDir := strings.TrimSpace(os.Getenv("SIGILO_TS_DIR"))
	if stateDir == "" {
		stateDir = filepath.Join(os.TempDir(), "sigilo-tsnet")
	}
	secret := strings.TrimSpace(os.Getenv("SIGILO_TS_SECRET"))
	hostname := strings.TrimSpace(os.Getenv("SIGILO_TS_HOSTNAME"))
	authKey := strings.TrimSpace(os.Getenv("SIGILO_TS_AUTHKEY"))
	autoStart := strings.TrimSpace(os.Getenv("SIGILO_TS_AUTOSTART")) == "1"

	mgr := newBridgeManager(stateDir, secret)

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		_, _ = fmt.Fprintf(os.Stderr, "error listen: %v\n", err)
		os.Exit(1)
	}
	defer ln.Close()

	// Salir automáticamente si el proceso padre Android cierra stdin.
	go func() {
		r := bufio.NewReader(os.Stdin)
		for {
			if _, err := r.ReadByte(); err != nil {
				mgr.stop()
				_ = ln.Close()
				os.Exit(0)
			}
		}
	}()

	if autoStart {
		_ = mgr.start(hostname, authKey, "", false, 0, 0)
	}

	port := ln.Addr().(*net.TCPAddr).Port
	readyLine, _ := json.Marshal(map[string]any{
		"ready": true,
		"port":  port,
	})
	_, _ = fmt.Fprintln(os.Stdout, string(readyLine))

	for {
		conn, err := ln.Accept()
		if err != nil {
			break
		}
		go handleConn(mgr, conn)
	}
}
