package r2

import (
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestR2PresignDeleteAndObjectDeletion(t *testing.T) {
	var seenMethod string
	var seenPath string
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seenMethod = r.Method
		seenPath = r.URL.Path
		if r.URL.Query().Get("X-Amz-Signature") == "" {
			w.WriteHeader(http.StatusForbidden)
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer ts.Close()

	signer, err := NewSigner(ts.URL, "recap-ephemeral", "ak_test", "sk_test")
	if err != nil {
		t.Fatalf("NewSigner: %v", err)
	}

	if _, err := signer.PresignDelete(context.Background(), "../escape.aac", time.Minute); err == nil {
		t.Fatal("expected error for path traversal object key")
	}

	if err := signer.DeleteObject(context.Background(), "tenants/t1/proxies/p.aac"); err != nil {
		t.Fatalf("DeleteObject failed: %v", err)
	}
	if seenMethod != http.MethodDelete || !strings.HasSuffix(seenPath, "/recap-ephemeral/tenants/t1/proxies/p.aac") {
		t.Fatalf("unexpected delete call: %s %s", seenMethod, seenPath)
	}
}
