package main

import (
	"log"
	"net/http"
	"net/http/httputil"
	"net/url"
	"strings"
	"time"
)

// Headers Mika trusts only from this process. Whatever a caller sends under these names is dropped.
const (
	headerSecret = "X-Mika-Tailscale"
	headerCaller = "X-Mika-Caller"
)

// newProxy forwards every request unchanged to Mika's loopback endpoint, adding the shared secret and
// the real caller address. Responses stream back as they come (no buffering), so SSE works.
func newProxy(upstream, secret string) http.Handler {
	target := &url.URL{Scheme: "http", Host: upstream}
	return &httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(target)
			r.Out.Host = r.In.Host
			for name := range r.Out.Header {
				if strings.HasPrefix(strings.ToLower(name), "x-mika-tailscale") || strings.EqualFold(name, headerCaller) {
					r.Out.Header.Del(name)
				}
			}
			r.Out.Header.Set(headerSecret, secret)
			if c := caller(r.In); c != "" {
				r.Out.Header.Set(headerCaller, c)
			}
		},
		FlushInterval: -1,
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			// The caller giving up (its own timeout) also lands here; the reason tells it apart from Mika not answering.
			log.Printf("%s %s failed: %v", sanitizeLog(r.Method, 16), sanitizeLog(r.URL.Path, 200), err)
			http.Error(w, "Mika is not answering", http.StatusBadGateway)
		},
	}
}

func sanitizeLog(s string, max int) string {
	s = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f {
			return '?'
		}
		return r
	}, s)
	if len(s) > max {
		return s[:max] + "..."
	}
	return s
}

// logRequests writes one line per request to stderr (Mika keeps it in tailscale.log): method, path, status, time.
// No headers or bodies, so tokens never reach the log.
func logRequests(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w, status: http.StatusOK}
		next.ServeHTTP(sw, r)
		log.Printf("%s %s -> %d in %s", sanitizeLog(r.Method, 16), sanitizeLog(r.URL.Path, 200), sw.status, time.Since(start).Round(time.Millisecond))
	})
}

type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) { w.status = code; w.ResponseWriter.WriteHeader(code) }

// Flush keeps streamed MCP responses flowing through the wrapper.
func (w *statusWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}
