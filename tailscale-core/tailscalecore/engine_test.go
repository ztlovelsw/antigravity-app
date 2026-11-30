package tailscalecore

import (
	"os"
	"path/filepath"
	"testing"

	"tailscale.com/logpolicy"
	"tailscale.com/types/logger"
)

func TestEnsureAndroidLogsDirSetsExistingDirAndSupportsRestart(t *testing.T) {
	t.Setenv("TS_LOGS_DIR", "")

	stateDir := filepath.Join(t.TempDir(), "tsnet_state")
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatalf("mkdir stateDir: %v", err)
	}

	// Non-Android platforms must not alter TS_LOGS_DIR.
	if err := ensureAndroidLogsDir("linux", stateDir); err != nil {
		t.Fatalf("ensureAndroidLogsDir(linux) failed: %v", err)
	}
	if got := os.Getenv("TS_LOGS_DIR"); got != "" {
		t.Fatalf("expected TS_LOGS_DIR to remain empty on non-android, got %q", got)
	}

	// Android initializes TS_LOGS_DIR under the writable stateDir.
	if err := ensureAndroidLogsDir("android", stateDir); err != nil {
		t.Fatalf("ensureAndroidLogsDir(android) failed: %v", err)
	}
	wantLogsDir := filepath.Join(stateDir, "logs")
	if got := os.Getenv("TS_LOGS_DIR"); got != wantLogsDir {
		t.Fatalf("expected TS_LOGS_DIR=%q, got %q", wantLogsDir, got)
	}
	if fi, err := os.Stat(wantLogsDir); err != nil || !fi.IsDir() {
		t.Fatalf("expected %q to be an existing directory, err=%v", wantLogsDir, err)
	}
	if got := logpolicy.LogsDir(logger.Discard); got != wantLogsDir {
		t.Fatalf("expected logpolicy.LogsDir=%q, got %q", wantLogsDir, got)
	}

	// Simulate Logout deleting stateDir recursively followed by Start in the same process.
	if err := os.RemoveAll(stateDir); err != nil {
		t.Fatalf("remove stateDir: %v", err)
	}
	if err := os.MkdirAll(stateDir, 0o700); err != nil {
		t.Fatalf("recreate stateDir: %v", err)
	}
	if err := ensureAndroidLogsDir("android", stateDir); err != nil {
		t.Fatalf("ensureAndroidLogsDir(android) on restart failed: %v", err)
	}
	if fi, err := os.Stat(wantLogsDir); err != nil || !fi.IsDir() {
		t.Fatalf("expected recreated logs dir %q, err=%v", wantLogsDir, err)
	}
	if got := logpolicy.LogsDir(logger.Discard); got != wantLogsDir {
		t.Fatalf("expected logpolicy.LogsDir=%q after restart, got %q", wantLogsDir, got)
	}

	// Simulate starting with a new stateDir in the same process.
	stateDir2 := filepath.Join(t.TempDir(), "tsnet_state_2")
	if err := os.MkdirAll(stateDir2, 0o700); err != nil {
		t.Fatalf("mkdir stateDir2: %v", err)
	}
	if err := ensureAndroidLogsDir("android", stateDir2); err != nil {
		t.Fatalf("ensureAndroidLogsDir(android) for stateDir2 failed: %v", err)
	}
	wantLogsDir2 := filepath.Join(stateDir2, "logs")
	if got := logpolicy.LogsDir(logger.Discard); got != wantLogsDir2 {
		t.Fatalf("expected logpolicy.LogsDir=%q for stateDir2, got %q", wantLogsDir2, got)
	}
}

func TestEnsureAndroidLogsDirReturnsErrorWhenUnwritable(t *testing.T) {
	t.Setenv("TS_LOGS_DIR", "")

	blockingFile := filepath.Join(t.TempDir(), "not_a_dir")
	if err := os.WriteFile(blockingFile, []byte("x"), 0o600); err != nil {
		t.Fatalf("write blocking file: %v", err)
	}

	if err := ensureAndroidLogsDir("android", blockingFile); err == nil {
		t.Fatalf("expected error when stateDir is a file, got nil")
	}
}
