package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"math"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/http2"
)

const (
	protocolVersion = "2026-07-28"
	maxBodyBytes    = 1 << 20
	warmupWorkers   = 4
	warmupSettle    = 5 * time.Second
)

type Window struct {
	mu                 sync.Mutex
	scheduled          int
	submitted          int
	schedulerLagMillis []float64
	completed          int
	valid              int
	statuses           map[string]int
	errors             map[string]int
	transportTypes     map[string]int
	latencyMillis      []float64
}

func newWindow() *Window {
	return &Window{statuses: make(map[string]int), errors: make(map[string]int), transportTypes: make(map[string]int)}
}

func (w *Window) addScheduled(n int) {
	w.mu.Lock()
	w.scheduled += n
	w.mu.Unlock()
}

func (w *Window) addSchedule(lag time.Duration) {
	w.mu.Lock()
	w.schedulerLagMillis = append(w.schedulerLagMillis, float64(lag)/float64(time.Millisecond))
	w.mu.Unlock()
}

func (w *Window) addSubmitted() {
	w.mu.Lock()
	w.submitted++
	w.mu.Unlock()
}

func (w *Window) addResult(status, errorKind string, latency time.Duration, valid bool, cause ...error) {
	w.mu.Lock()
	w.completed++
	w.statuses[status]++
	w.latencyMillis = append(w.latencyMillis, float64(latency)/float64(time.Millisecond))
	if valid {
		w.valid++
	} else {
		w.errors[errorKind]++
		if len(cause) > 0 && cause[0] != nil {
			w.transportTypes[transportClass(cause[0])+" | "+typeChain(cause[0])]++
		}
	}
	w.mu.Unlock()
}

func (w *Window) snapshot() (int, int, []float64, int, int, map[string]int, map[string]int, map[string]int, []float64) {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.scheduled, w.submitted, append([]float64(nil), w.schedulerLagMillis...), w.completed, w.valid,
		cloneCounts(w.statuses), cloneCounts(w.errors), cloneCounts(w.transportTypes), append([]float64(nil), w.latencyMillis...)
}

func cloneCounts(source map[string]int) map[string]int {
	copy := make(map[string]int, len(source))
	for key, value := range source {
		copy[key] = value
	}
	return copy
}

func percentile(values []float64, p float64) any {
	if len(values) == 0 {
		return nil
	}
	sort.Float64s(values)
	index := int(math.Ceil(p*float64(len(values))/100)) - 1
	if index < 0 {
		index = 0
	}
	return math.Round(values[index]*1000) / 1000
}

func parseURL(raw, approvedHost string) (*url.URL, error) {
	parsed, err := url.Parse(raw)
	if err != nil || parsed == nil || parsed.Scheme != "http" || parsed.Hostname() == "" || parsed.Port() == "" ||
		parsed.User != nil || parsed.Path != "/mcp" || parsed.RawQuery != "" || parsed.Fragment != "" {
		return nil, errors.New("endpoint must be an explicit HTTP /mcp URL without credentials, query, or fragment")
	}
	if !isLoopback(parsed.Hostname()) && parsed.Hostname() != approvedHost {
		return nil, errors.New("endpoint host must be loopback or exactly the approved host")
	}
	return parsed, nil
}

func isLoopback(host string) bool {
	if host == "localhost" {
		return true
	}
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}

type mcpRequest struct {
	JSONRPC string         `json:"jsonrpc"`
	ID      int            `json:"id"`
	Method  string         `json:"method"`
	Params  map[string]any `json:"params"`
}

func requestPayload(method string, id int, tool string) mcpRequest {
	params := map[string]any{
		"_meta": map[string]any{
			"io.modelcontextprotocol/protocolVersion":    protocolVersion,
			"io.modelcontextprotocol/clientInfo":         map[string]string{"name": "clever-ha-soak", "version": "1"},
			"io.modelcontextprotocol/clientCapabilities": map[string]any{},
		},
	}
	if method == "tools/call" {
		params["name"] = tool
		params["arguments"] = map[string]any{}
	}
	return mcpRequest{JSONRPC: "2.0", ID: id, Method: method, Params: params}
}

type mcpEnvelope struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id"`
	Result  json.RawMessage `json:"result"`
	Error   json.RawMessage `json:"error"`
}

type toolItem struct {
	Name string `json:"name"`
}

type toolContent struct {
	Type string `json:"type"`
	Text string `json:"text"`
}

type toolResult struct {
	ResultType string        `json:"resultType"`
	Tools      []toolItem    `json:"tools"`
	IsError    bool          `json:"isError"`
	Content    []toolContent `json:"content"`
}

func validResponse(status int, contentType string, body []byte, requestID int, method, tool string) bool {
	if status != http.StatusOK || len(body) > maxBodyBytes {
		return false
	}
	mediaType := strings.ToLower(strings.TrimSpace(strings.SplitN(contentType, ";", 2)[0]))
	if mediaType != "application/json" {
		return false
	}
	var envelope mcpEnvelope
	if json.Unmarshal(body, &envelope) != nil || envelope.JSONRPC != "2.0" || len(envelope.Result) == 0 || len(envelope.Error) != 0 {
		return false
	}
	var gotID int
	if json.Unmarshal(envelope.ID, &gotID) != nil || gotID != requestID {
		return false
	}
	var result toolResult
	if json.Unmarshal(envelope.Result, &result) != nil || result.ResultType != "complete" {
		return false
	}
	if method == "tools/list" {
		for _, item := range result.Tools {
			if item.Name == tool {
				return true
			}
		}
		return false
	}
	if result.IsError {
		return false
	}
	for _, item := range result.Content {
		if item.Type == "text" && item.Text == "ok" {
			return true
		}
	}
	return false
}

// Retain only fixed categories and Go types; never record exception messages or credentials.
func transportClass(err error) string {
	var stream http2.StreamError
	var goaway http2.GoAwayError
	var dns *net.DNSError
	switch {
	case errors.Is(err, context.DeadlineExceeded):
		return "timeout"
	case errors.Is(err, context.Canceled):
		return "canceled"
	case errors.As(err, &stream):
		return "http2_stream_error"
	case errors.As(err, &goaway):
		return "http2_goaway"
	case errors.As(err, &dns):
		return "dns_error"
	case errors.Is(err, syscall.ECONNRESET):
		return "connection_reset"
	case errors.Is(err, syscall.ECONNREFUSED):
		return "connection_refused"
	case errors.Is(err, syscall.EPIPE):
		return "broken_pipe"
	case errors.Is(err, io.ErrUnexpectedEOF):
		return "unexpected_eof"
	case errors.Is(err, io.EOF):
		return "eof"
	default:
		return "other"
	}
}

func typeChain(err error) string {
	types := make([]string, 0, 8)
	for err != nil && len(types) < 8 {
		types = append(types, fmt.Sprintf("%T", err))
		err = errors.Unwrap(err)
	}
	return strings.Join(types, " -> ")
}

func requestOnce(client *http.Client, endpoint, token, method, tool string, requestID int, timeout time.Duration, window *Window) {
	started := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	encoded, err := json.Marshal(requestPayload(method, requestID, tool))
	if err != nil {
		window.addResult("transport", "request_encoding", time.Since(started), false)
		return
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(string(encoded)))
	if err != nil {
		window.addResult("transport", "request_creation", time.Since(started), false)
		return
	}
	request.Header.Set("Authorization", "Bearer "+token)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Accept", "application/json, text/event-stream")
	request.Header.Set("MCP-Protocol-Version", protocolVersion)
	request.Header.Set("MCP-Method", method)
	if method == "tools/call" {
		request.Header.Set("MCP-Name", tool)
	}
	response, err := client.Do(request)
	latency := time.Since(started)
	if err != nil {
		kind := "transport_error"
		if errors.Is(err, context.DeadlineExceeded) {
			kind = "timeout"
		} else if errors.Is(err, context.Canceled) {
			kind = "canceled"
		}
		window.addResult("transport", kind, latency, false, err)
		return
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, maxBodyBytes+1))
	if err != nil {
		window.addResult(fmt.Sprint(response.StatusCode), "response_read", time.Since(started), false, err)
		return
	}
	if len(body) > maxBodyBytes {
		window.addResult(fmt.Sprint(response.StatusCode), "oversized_response", time.Since(started), false)
		return
	}
	valid := validResponse(response.StatusCode, response.Header.Get("Content-Type"), body, requestID, method, tool)
	if valid {
		window.addResult(fmt.Sprint(response.StatusCode), "", time.Since(started), true)
		return
	}
	kind := responseFailure(response.StatusCode, body, requestID)
	window.addResult(fmt.Sprint(response.StatusCode), kind, time.Since(started), false)
}

func responseFailure(status int, body []byte, requestID int) string {
	if status != http.StatusOK {
		return "http_status"
	}
	var envelope struct {
		JSONRPC string `json:"jsonrpc"`
		ID      *int   `json:"id"`
		Error   *struct {
			Code *int `json:"code"`
		} `json:"error"`
	}
	if json.Unmarshal(body, &envelope) != nil || envelope.JSONRPC != "2.0" || envelope.ID == nil ||
		*envelope.ID != requestID || envelope.Error == nil || envelope.Error.Code == nil {
		return "invalid_mcp_response"
	}
	switch *envelope.Error.Code {
	case -32603:
		return "mcp_internal_error"
	case -32003:
		return "mcp_rejected"
	default:
		return "mcp_other_error"
	}
}

func warmup(clients []*http.Client, endpoint, token, method, tool string, count int, timeout time.Duration) (*Window, bool) {
	window := newWindow()
	requestOnce(clients[0], endpoint, token, method, tool, -1, timeout, window)
	if window.valid != 1 {
		return window, false
	}
	var workers sync.WaitGroup
	for worker := 0; worker < warmupWorkers && worker+1 < count; worker++ {
		worker := worker
		workers.Add(1)
		go func() {
			defer workers.Done()
			for index := worker + 1; index < count; index += warmupWorkers {
				requestOnce(clients[index%len(clients)], endpoint, token, method, tool, -1-index, timeout, window)
			}
		}()
	}
	workers.Wait()
	return window, window.valid == count
}

func spinUntil(due time.Time) {
	const finalSpin = 150 * time.Microsecond
	for {
		remaining := time.Until(due)
		if remaining <= 0 {
			return
		}
		if remaining > finalSpin {
			time.Sleep(remaining - finalSpin)
			continue
		}
		for time.Until(due) > 0 {
		}
		return
	}
}

func generate(clients []*http.Client, endpoint, token, method, tool string, qps, duration float64, start time.Time,
	windows []*Window, maxInFlight int, timeout time.Duration, requests *sync.WaitGroup) {
	if len(clients) == 0 {
		panic("at least one HTTP/2 client is required")
	}
	if delay := time.Until(start); delay > 3*time.Millisecond {
		time.Sleep(delay - 2*time.Millisecond)
	}
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	total := int(math.Ceil(qps * duration))
	semaphore := make(chan struct{}, maxInFlight)
	for id := 0; id < total; id++ {
		due := start.Add(time.Duration(float64(id) * float64(time.Second) / qps))
		spinUntil(due)
		windowIndex := int(due.Sub(start) / time.Minute)
		if windowIndex >= len(windows) {
			windowIndex = len(windows) - 1
		}
		window := windows[windowIndex]
		// Backpressure the scheduler when the in-flight bound is reached, but
		// never discard an arrival. The lag remains visible in scheduler metrics.
		semaphore <- struct{}{}
		lag := time.Since(due)
		if lag < 0 {
			lag = 0
		}
		window.addSchedule(lag)
		window.addSubmitted()
		requests.Add(1)
		go func(requestID int, resultWindow *Window) {
			defer requests.Done()
			defer func() { <-semaphore }()
			requestOnce(clients[requestID%len(clients)], endpoint, token, method, tool, requestID, timeout, resultWindow)
		}(id+1, window)
	}
}

func formatWindow(method string, index int, window *Window, duration float64, start time.Time, targetQPS float64) map[string]any {
	scheduled, submitted, schedulerLag, completed, valid, statuses, errs, transportTypes, latency := window.snapshot()
	seconds := math.Max(0.001, math.Min(60.0, duration-float64(index)*60.0))
	var lagP95, lagP99, lagP999 any
	if len(schedulerLag) > 0 {
		copyP95 := append([]float64(nil), schedulerLag...)
		copyP99 := append([]float64(nil), schedulerLag...)
		copyP999 := append([]float64(nil), schedulerLag...)
		lagP95 = percentile(copyP95, 95)
		lagP99 = percentile(copyP99, 99)
		lagP999 = percentile(copyP999, 99.9)
	}
	var latencyAvg, latencyP50, latencyP95, latencyP99, latencyP999 any
	var latencyMax any
	if len(latency) > 0 {
		var latencySum float64
		for _, value := range latency {
			latencySum += value
		}
		latencyAvg = math.Round(latencySum/float64(len(latency))*1000) / 1000
		copyP50 := append([]float64(nil), latency...)
		copyP95 := append([]float64(nil), latency...)
		copyP99 := append([]float64(nil), latency...)
		copyP999 := append([]float64(nil), latency...)
		latencyP50 = percentile(copyP50, 50)
		latencyP95 = percentile(copyP95, 95)
		latencyP99 = percentile(copyP99, 99)
		latencyP999 = percentile(copyP999, 99.9)
		latencyMax = math.Round(maxFloat(latency)*1000) / 1000
	}
	return map[string]any{
		"kind":                    "mcp_fixed_arrival_rate_window_v1",
		"method":                  method,
		"window":                  index,
		"window_start_utc":        start.Add(time.Duration(index) * time.Minute).UTC().Format(time.RFC3339Nano),
		"window_duration_seconds": seconds,
		"target_qps":              targetQPS,
		"scheduled":               scheduled,
		"submitted":               submitted,
		"scheduler_lag_ms_p95":    lagP95,
		"scheduler_lag_ms_p99":    lagP99,
		"scheduler_lag_ms_p999":   lagP999,
		"completed":               completed,
		"valid":                   valid,
		"errors":                  errs,
		"status_counts":           statuses,
		"transport_error_types":   transportTypes,
		"submitted_qps":           math.Round(float64(submitted)/seconds*1000) / 1000,
		"completed_qps":           math.Round(float64(completed)/seconds*1000) / 1000,
		"successful_qps":          math.Round(float64(valid)/seconds*1000) / 1000,
		"latency_ms":              map[string]any{"avg": latencyAvg, "p50": latencyP50, "p95": latencyP95, "p99": latencyP99, "p999": latencyP999, "max": latencyMax},
	}
}

func maxFloat(values []float64) float64 {
	maximum := values[0]
	for _, value := range values[1:] {
		if value > maximum {
			maximum = value
		}
	}
	return maximum
}

func writeJSON(writer io.Writer, value any) error {
	encoder := json.NewEncoder(writer)
	encoder.SetEscapeHTML(false)
	return encoder.Encode(value)
}

func run() int {
	endpointArg := flag.String("url", "", "loopback or explicitly approved MCP endpoint")
	approvedHost := flag.String("approved-host", "", "exact non-loopback host permitted for the endpoint")
	durationSeconds := flag.Float64("duration-seconds", 60, "soak duration, 60..86400")
	listQPS := flag.Float64("list-qps", 50, "target tools/list requests per second")
	callQPS := flag.Float64("call-qps", 50, "target tools/call requests per second")
	tool := flag.String("tool", "immediate", "tools/call target")
	maxInFlight := flag.Int("max-inflight-per-method", 8192, "bounded requests in flight per MCP method")
	connections := flag.Int("connections", 32, "independent HTTP/2 transports to the approved service endpoint")
	timeoutSeconds := flag.Float64("timeout-seconds", 10, "per request timeout in seconds")
	warmupRequests := flag.Int("warmup-per-method", 15000, "successful requests required per method before a five-second settle")
	outputPath := flag.String("output", "", "optional JSONL report path")
	flag.Parse()

	parsed, err := parseURL(*endpointArg, *approvedHost)
	if err != nil {
		fmt.Fprintln(os.Stderr, "MCP soak rejected:", err)
		return 2
	}
	token := os.Getenv("CLEVER_MCP_BENCH_TOKEN")
	if token == "" || strings.ContainsAny(token, "\r\n") || len(token) > 8192 {
		fmt.Fprintln(os.Stderr, "MCP soak rejected: missing or invalid benchmark token")
		return 2
	}
	if !finite(*durationSeconds) || *durationSeconds < 60 || *durationSeconds > 86400 ||
		!finite(*listQPS) || !finite(*callQPS) || *listQPS < 1 || *listQPS > 10000 || *callQPS < 1 || *callQPS > 10000 ||
		*maxInFlight < 100 || *maxInFlight > 50000 || *connections < 2 || *connections > 64 ||
		*warmupRequests < 1 || *warmupRequests > 100000 ||
		!finite(*timeoutSeconds) || *timeoutSeconds < 0.2 || *timeoutSeconds > 60 || *tool == "" {
		fmt.Fprintln(os.Stderr, "MCP soak rejected: invalid duration, QPS, in-flight, timeout, warmup, or tool parameter")
		return 2
	}

	clients := make([]*http.Client, 0, *connections)
	transports := make([]*http2.Transport, 0, *connections)
	for index := 0; index < *connections; index++ {
		transport := &http2.Transport{
			AllowHTTP: true,
			DialTLSContext: func(ctx context.Context, network, addr string, _ *tls.Config) (net.Conn, error) {
				return (&net.Dialer{Timeout: 5 * time.Second, KeepAlive: 30 * time.Second}).DialContext(ctx, network, addr)
			},
		}
		transports = append(transports, transport)
		clients = append(clients, &http.Client{
			Transport: transport,
			Timeout:   time.Duration(*timeoutSeconds * float64(time.Second)),
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		})
	}
	defer func() {
		for _, transport := range transports {
			transport.CloseIdleConnections()
		}
	}()

	duration := *durationSeconds
	totalWindows := int(math.Ceil(duration / 60.0))
	listWindows := make([]*Window, totalWindows)
	callWindows := make([]*Window, totalWindows)
	for index := 0; index < totalWindows; index++ {
		listWindows[index] = newWindow()
		callWindows[index] = newWindow()
	}
	precount := func(windows []*Window, qps float64) {
		for requestID := 0; requestID < int(math.Ceil(qps*duration)); requestID++ {
			index := int(float64(requestID) / qps / 60.0)
			if index >= len(windows) {
				index = len(windows) - 1
			}
			windows[index].addScheduled(1)
		}
	}
	precount(listWindows, *listQPS)
	precount(callWindows, *callQPS)

	var report io.Writer = os.Stdout
	var reportFile *os.File
	if *outputPath != "" {
		reportFile, err = os.OpenFile(*outputPath, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
		if err != nil {
			fmt.Fprintln(os.Stderr, "MCP soak rejected: cannot open report output")
			return 2
		}
		defer reportFile.Close()
		report = io.MultiWriter(os.Stdout, reportFile)
	}

	timeout := time.Duration(*timeoutSeconds * float64(time.Second))
	warmed := make(map[string]int, 2)
	for _, method := range []string{"tools/list", "tools/call"} {
		result, ok := warmup(clients, parsed.String(), token, method, *tool, *warmupRequests, timeout)
		fmt.Fprintf(os.Stderr, "MCP warmup: method=%s completed=%d valid=%d statuses=%v errors=%v transport_types=%v\n",
			method, result.completed, result.valid, result.statuses, result.errors, result.transportTypes)
		if !ok {
			return 2
		}
		warmed[method] = result.valid
	}
	warmupEnded := time.Now()
	time.Sleep(warmupSettle)
	start := time.Now()
	startUTC := start.UTC()
	if err := writeJSON(report, map[string]any{
		"kind": "mcp_fixed_arrival_rate_start_v1", "url": parsed.String(),
		"target_qps":       map[string]float64{"tools/list": *listQPS, "tools/call": *callQPS},
		"duration_seconds": duration, "tool": *tool, "measurement_start_utc": startUTC.Format(time.RFC3339Nano),
		"configured_h2_transports": *connections, "request_timeout_seconds": *timeoutSeconds,
		"max_inflight_per_method": *maxInFlight,
		"warmup_valid":            warmed, "warmup_completed_utc": warmupEnded.UTC().Format(time.RFC3339Nano),
		"warmup_settle_seconds": warmupSettle.Seconds(),
	}); err != nil {
		fmt.Fprintln(os.Stderr, "MCP soak rejected: cannot write report")
		return 2
	}

	var producers, requests sync.WaitGroup
	startProducer := func(method string, qps float64, windows []*Window) {
		producers.Add(1)
		go func() {
			defer producers.Done()
			generate(clients, parsed.String(), token, method, *tool, qps, duration, start, windows,
				*maxInFlight, timeout, &requests)
		}()
	}
	startProducer("tools/list", *listQPS, listWindows)
	startProducer("tools/call", *callQPS, callWindows)

	problems := false
	for index := 0; index < totalWindows; index++ {
		windowEnd := math.Min(duration, float64(index+1)*60.0)
		reportAt := start.Add(time.Duration((windowEnd + *timeoutSeconds) * float64(time.Second)))
		if sleep := time.Until(reportAt); sleep > 0 {
			time.Sleep(sleep)
		}
		for _, item := range []struct {
			method string
			window *Window
			qps    float64
		}{{"tools/list", listWindows[index], *listQPS}, {"tools/call", callWindows[index], *callQPS}} {
			row := formatWindow(item.method, index, item.window, duration, startUTC, item.qps)
			if err := writeJSON(report, row); err != nil {
				fmt.Fprintln(os.Stderr, "MCP soak report write failed")
				return 2
			}
			errs := row["errors"].(map[string]int)
			if len(errs) > 0 || row["scheduled"] != row["submitted"] || row["submitted"] != row["completed"] {
				fmt.Fprintf(os.Stderr, "MCP soak window failed: method=%s window=%d scheduled=%d submitted=%d completed=%d valid=%d\n",
					item.method, index, row["scheduled"], row["submitted"], row["completed"], row["valid"])
				problems = true
			}
		}
	}
	producers.Wait()
	requests.Wait()
	if problems {
		return 2
	}
	return 0
}

func finite(value float64) bool { return !math.IsNaN(value) && !math.IsInf(value, 0) }

func main() { os.Exit(run()) }
