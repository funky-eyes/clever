package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"golang.org/x/net/http2"
)

func TestTransportDiagnostics(t *testing.T) {
	cases := []struct {
		err  error
		want string
	}{
		{fmt.Errorf("secret: %w", context.DeadlineExceeded), "timeout"},
		{context.Canceled, "canceled"},
		{&net.OpError{Op: "read", Err: syscall.ECONNRESET}, "connection_reset"},
		{http2.StreamError{StreamID: 3, Code: http2.ErrCodeCancel}, "http2_stream_error"},
		{http2.GoAwayError{ErrCode: http2.ErrCodeNo}, "http2_goaway"},
		{io.ErrUnexpectedEOF, "unexpected_eof"},
	}
	for _, c := range cases {
		if got := transportClass(c.err); got != c.want {
			t.Errorf("got %q, want %q", got, c.want)
		}
	}
	w := newWindow()
	w.addResult("transport", "timeout", time.Millisecond, false, fmt.Errorf("secret: %w", context.DeadlineExceeded))
	_, _, _, _, _, _, _, types, _ := w.snapshot()
	const key = "timeout | *fmt.wrapError -> context.deadlineExceededError"
	if len(types) != 1 || types[key] != 1 {
		t.Fatalf("unexpected transport diagnostic: %v", types)
	}
}

func TestCorrelatedMCPErrorClassification(t *testing.T) {
	body := []byte(`{"jsonrpc":"2.0","id":42,"error":{"code":-32603,"message":"private details"}}`)
	if got := responseFailure(200, body, 42); got != "mcp_internal_error" {
		t.Fatalf("matched MCP error: got %q", got)
	}
	if got := responseFailure(200, body, 43); got != "invalid_mcp_response" {
		t.Fatalf("wrong reply ID: got %q", got)
	}
	if got := responseFailure(502, body, 42); got != "http_status" {
		t.Fatalf("failed HTTP transport status: got %q", got)
	}
}

func TestWarmupCountsProbeAndStopsOnRejectedCredentials(t *testing.T) {
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.Header.Get("Authorization") != "Bearer test-token" {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		var request mcpRequest
		if err := json.NewDecoder(r.Body).Decode(&request); err != nil {
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"jsonrpc":"2.0","id":%d,"result":{"resultType":"complete","tools":[{"name":"immediate"}]}}`, request.ID)
	}))
	defer server.Close()
	clients := []*http.Client{server.Client()}
	if result, ok := warmup(clients, server.URL, "test-token", "tools/list", "immediate", 17, time.Second); !ok ||
		result.completed != 17 || calls.Load() != 17 {
		t.Fatalf("warmup requests=%d result=%d valid=%d", calls.Load(), result.completed, result.valid)
	}
	calls.Store(0)
	if result, ok := warmup(clients, server.URL, "expired", "tools/list", "immediate", 17, time.Second); ok ||
		result.statuses["401"] != 1 || calls.Load() != 1 {
		t.Fatalf("expired session requests=%d statuses=%v", calls.Load(), result.statuses)
	}
}

func TestRejectsToolResultWithoutResultType(t *testing.T) {
	body := []byte(`{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"immediate"}]}}`)
	if validResponse(200, "application/json", body, 1, "tools/list", "immediate") {
		t.Fatal("result without resultType was counted as successful")
	}
}
