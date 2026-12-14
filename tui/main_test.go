package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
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

func TestFetchJSONRefusesCrossHostRedirectAndDoesNotLeakToken(t *testing.T) {
	var targetHits atomic.Int32
	var leakedBridgeToken, leakedAuth string

	targetSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		targetHits.Add(1)
		leakedBridgeToken = r.Header.Get("X-Bridge-Token")
		leakedAuth = r.Header.Get("Authorization")
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"status":"UP"}`))
	}))
	defer targetSrv.Close()

	redirectSrv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, targetSrv.URL+"/steal", http.StatusFound)
	}))
	defer redirectSrv.Close()

	resp := &healthResp{}
	err := fetchJSON(context.Background(), http.MethodGet, redirectSrv.URL+"/health", "top-secret-token", nil, resp)
	if err == nil {
		t.Fatalf("expected error on cross-host redirect, got nil")
	}
	if !strings.Contains(err.Error(), "cross-host redirect") {
		t.Errorf("expected cross-host redirect error, got: %v", err)
	}
	if targetHits.Load() != 0 {
		t.Errorf("cross-host redirect target must not be contacted, got %d hit(s)", targetHits.Load())
	}
	if leakedBridgeToken != "" || leakedAuth != "" {
		t.Errorf("credentials leaked across hosts: X-Bridge-Token=%q, Authorization=%q", leakedBridgeToken, leakedAuth)
	}
}

func TestRenderDashboardDeterministicServiceOrdering(t *testing.T) {
	m := model{
		serverURL: "http://127.0.0.1:57212",
		loaded:    true,
		health: &healthResp{
			Status:  "UP",
			AppName: "Local Hardware Bridge",
			Version: "2.4.0",
			Services: map[string]bool{
				"ZetaService":  true,
				"AlphaService": true,
				"MidService":   false,
			},
			Connections: map[string]int{
				"/serial/SCALE": 2,
				"/printer":      1,
			},
		},
	}

	first := m.renderDashboard()
	for i := 0; i < 20; i++ {
		if got := m.renderDashboard(); got != first {
			t.Fatalf("renderDashboard output was non-deterministic on iteration %d", i)
		}
	}
	idxAlpha := strings.Index(first, "AlphaService")
	idxMid := strings.Index(first, "MidService")
	idxZeta := strings.Index(first, "ZetaService")
	if !(idxAlpha >= 0 && idxAlpha < idxMid && idxMid < idxZeta) {
		t.Errorf("services not sorted alphabetically: alpha=%d, mid=%d, zeta=%d", idxAlpha, idxMid, idxZeta)
	}
}
