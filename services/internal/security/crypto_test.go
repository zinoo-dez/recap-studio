package security

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"testing"
	"time"

	"github.com/google/uuid"

	"github.com/recap-studio/backend/internal/domain"
)

func TestPIICryptoRoundtripAndBlindIndex(t *testing.T) {
	aeadKey := bytes.Repeat([]byte{0x42}, 32)
	hmacKey := bytes.Repeat([]byte{0x99}, 32)

	c, err := NewPIICrypto(aeadKey, hmacKey)
	if err != nil {
		t.Fatalf("NewPIICrypto failed: %v", err)
	}

	ct1, err := c.Encrypt("creator@recap.studio")
	if err != nil {
		t.Fatalf("Encrypt failed: %v", err)
	}
	ct2, err := c.Encrypt("creator@recap.studio")
	if err != nil {
		t.Fatalf("Encrypt 2 failed: %v", err)
	}
	if bytes.Equal(ct1, ct2) {
		t.Fatal("AEAD ciphertexts must use unique random nonces")
	}

	plain, err := c.Decrypt(ct1)
	if err != nil || plain != "creator@recap.studio" {
		t.Fatalf("Decrypt mismatch: got=%q err=%v", plain, err)
	}

	// Tampered ciphertext must fail authentication tag
	ct1[len(ct1)-1] ^= 0xFF
	if _, err := c.Decrypt(ct1); err == nil {
		t.Fatal("expected tampered ciphertext to fail AEAD verification")
	}

	// Blind index is case-insensitive & deterministic
	b1 := c.BlindIndex("Creator@Recap.Studio ")
	b2 := c.BlindIndex("creator@recap.studio")
	if !bytes.Equal(b1, b2) {
		t.Fatal("blind index mismatch for normalized email")
	}
}

func TestJWTManagerSignAndVerify(t *testing.T) {
	secret := bytes.Repeat([]byte("s"), 32)
	mgr, err := NewJWTManager(secret, 15*time.Minute)
	if err != nil {
		t.Fatalf("NewJWTManager: %v", err)
	}

	in := domain.Principal{
		UserID:          uuid.New(),
		TenantID:        uuid.New(),
		Role:            domain.RoleOwner,
		IsPlatformAdmin: false,
	}
	tok, err := mgr.Sign(in)
	if err != nil {
		t.Fatalf("Sign: %v", err)
	}
	out, err := mgr.Verify(tok)
	if err != nil {
		t.Fatalf("Verify: %v", err)
	}
	if out.UserID != in.UserID || out.TenantID != in.TenantID || out.Role != in.Role {
		t.Fatalf("principal mismatch: got=%+v want=%+v", out, in)
	}

	// Tampered token must fail
	if _, err := mgr.Verify(tok + "tampered"); err == nil {
		t.Fatal("expected tampered token to be rejected")
	}
}

func TestArgon2PasswordAndStripeSignature(t *testing.T) {
	hash, err := HashPassword("Sup3rS3cret!")
	if err != nil {
		t.Fatalf("HashPassword: %v", err)
	}
	if !VerifyPassword("Sup3rS3cret!", hash) {
		t.Fatal("expected valid password to verify")
	}
	if VerifyPassword("WrongPassword", hash) {
		t.Fatal("expected wrong password to fail")
	}

	now := time.Now().UTC()
	payload := []byte(`{"id":"evt_1","type":"invoice.paid"}`)
	secret := "whsec_test_secret_123"
	ts := now.Unix()
	mac := hmac.New(sha256.New, []byte(secret))
	mac.Write([]byte(fmt.Sprintf("%d.", ts)))
	mac.Write(payload)
	sigHeader := fmt.Sprintf("t=%d,v1=%s", ts, hex.EncodeToString(mac.Sum(nil)))

	if !VerifyStripeSignature(payload, sigHeader, secret, now) {
		t.Fatal("expected valid stripe signature to verify")
	}
	// Replay older than 5 minutes must fail
	if VerifyStripeSignature(payload, sigHeader, secret, now.Add(6*time.Minute)) {
		t.Fatal("expected expired stripe timestamp to fail")
	}
	// Forged signature must fail
	if VerifyStripeSignature(payload, fmt.Sprintf("t=%d,v1=deadbeef", ts), secret, now) {
		t.Fatal("expected forged stripe signature to fail")
	}
}
