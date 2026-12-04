package partneragent

import "testing"

// A sealed key opens only for its own partner (associated data).
func TestLocalVault(t *testing.T) {
	v := NewLocalVault()
	s, _ := v.Seal("1000006", []byte("agent-key"))
	if b, err := v.Open("1000006", s); err != nil || string(b) != "agent-key" {
		t.Fatalf("open: %q %v", b, err)
	}
	if _, err := v.Open("1000007", s); err == nil {
		t.Fatal("another partner opened the key")
	}
}
