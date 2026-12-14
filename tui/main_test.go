package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestFetchJSONSendsBearerAndBridgeToken(t *testing.T) {
	var gotAuth, gotBridgeToken string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotAuth = r.Header.Get("Authorization")
		gotBridgeToken = r.Header.Get("X-Bridge-Token")
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(healthResp{
			Status:          "UP",
			AppName:         "Local Hardware Bridge",
			Version:         "2.4.0",
			ProtocolVersion: "2.0",
			MockMode:        true,
		})
	}))
	defer srv.Close()

	resp := &healthResp{}
	err := fetchJSON(context.Background(), http.MethodGet, srv.URL+"/health", "secret-123", nil, resp)
	if err != nil {
		t.Fatalf("fetchJSON returned error: %v", err)
	}
	if gotAuth != "Bearer secret-123" {
		t.Errorf("Authorization header = %q, want %q", gotAuth, "Bearer secret-123")
	}
	if gotBridgeToken != "secret-123" {
		t.Errorf("X-Bridge-Token header = %q, want %q", gotBridgeToken, "secret-123")
	}
	if resp.Status != "UP" || resp.ProtocolVersion != "2.0" || !resp.MockMode {
		t.Errorf("unexpected health response: %+v", resp)
	}
}

func TestRestartCmdSendsConfirmParamAndHeader(t *testing.T) {
	var gotPath, gotQueryConfirm, gotHeaderConfirm, gotBridgeToken, gotAuth string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		gotQueryConfirm = r.URL.Query().Get("confirm")
		gotHeaderConfirm = r.Header.Get("X-Confirm")
		gotBridgeToken = r.Header.Get("X-Bridge-Token")
		gotAuth = r.Header.Get("Authorization")
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"status":"restarting"}`))
	}))
	defer srv.Close()

	cmd := restartCmd(srv.URL, "restart-tok")
	msg := cmd()
	action, ok := msg.(actionMsg)
	if !ok {
		t.Fatalf("expected actionMsg, got %T (%+v)", msg, msg)
	}
	if action.msg != "Server restart requested" {
		t.Errorf("action.msg = %q, want %q", action.msg, "Server restart requested")
	}
	if gotPath != "/system/restart.json" {
		t.Errorf("path = %q, want /system/restart.json", gotPath)
	}
	if gotQueryConfirm != "true" {
		t.Errorf("query confirm = %q, want true", gotQueryConfirm)
	}
	if gotHeaderConfirm != "true" {
		t.Errorf("X-Confirm header = %q, want true", gotHeaderConfirm)
	}
	if gotBridgeToken != "restart-tok" {
		t.Errorf("X-Bridge-Token = %q, want restart-tok", gotBridgeToken)
	}
	if gotAuth != "Bearer restart-tok" {
		t.Errorf("Authorization = %q, want Bearer restart-tok", gotAuth)
	}
}
