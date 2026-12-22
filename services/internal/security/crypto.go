package security

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"strconv"
	"strings"
	"time"

	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"
	"golang.org/x/crypto/argon2"

	"github.com/recap-studio/backend/internal/domain"
)

// PIICrypto provides AES-256-GCM AEAD encryption + keyed HMAC-SHA256 blind indexes.
type PIICrypto struct {
	aead    cipher.AEAD
	hmacKey []byte
}

func NewPIICrypto(aeadKey, hmacKey []byte) (*PIICrypto, error) {
	if len(aeadKey) != 32 {
		return nil, errors.New("aeadKey must be exactly 32 bytes")
	}
	if len(hmacKey) < 32 {
		return nil, errors.New("hmacKey must be at least 32 bytes")
	}
	block, err := aes.NewCipher(aeadKey)
	if err != nil {
		return nil, fmt.Errorf("aes cipher init: %w", err)
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, fmt.Errorf("gcm init: %w", err)
	}
	return &PIICrypto{
		aead:    gcm,
		hmacKey: append([]byte(nil), hmacKey...),
	}, nil
}

func (p *PIICrypto) Encrypt(plaintext string) ([]byte, error) {
	nonce := make([]byte, p.aead.NonceSize())
	if _, err := io.ReadFull(rand.Reader, nonce); err != nil {
		return nil, fmt.Errorf("nonce generation: %w", err)
	}
	return p.aead.Seal(nonce, nonce, []byte(plaintext), nil), nil
}

func (p *PIICrypto) Decrypt(ciphertext []byte) (string, error) {
	ns := p.aead.NonceSize()
	if len(ciphertext) < ns {
		return "", errors.New("ciphertext too short")
	}
	plain, err := p.aead.Open(nil, ciphertext[:ns], ciphertext[ns:], nil)
	if err != nil {
		return "", fmt.Errorf("aead decrypt: %w", err)
	}
	return string(plain), nil
}

func (p *PIICrypto) BlindIndex(value string) []byte {
	mac := hmac.New(sha256.New, p.hmacKey)
	mac.Write([]byte(strings.ToLower(strings.TrimSpace(value))))
	return mac.Sum(nil)
}

type Claims struct {
	TenantID        string      `json:"tid"`
	Role            domain.Role `json:"role"`
	IsPlatformAdmin bool        `json:"adm,omitempty"`
	jwt.RegisteredClaims
}

type JWTManager struct {
	secret []byte
	ttl    time.Duration
}

func NewJWTManager(secret []byte, ttl time.Duration) (*JWTManager, error) {
	if len(secret) < 32 {
		return nil, errors.New("jwt signing secret must be at least 32 bytes")
	}
	if ttl <= 0 {
		ttl = 15 * time.Minute
	}
	return &JWTManager{
		secret: append([]byte(nil), secret...),
		ttl:    ttl,
	}, nil
}

func (j *JWTManager) Sign(p domain.Principal) (string, error) {
	now := time.Now().UTC()
	claims := Claims{
		TenantID:        p.TenantID.String(),
		Role:            p.Role,
		IsPlatformAdmin: p.IsPlatformAdmin,
		RegisteredClaims: jwt.RegisteredClaims{
			Subject:   p.UserID.String(),
			IssuedAt:  jwt.NewNumericDate(now),
			ExpiresAt: jwt.NewNumericDate(now.Add(j.ttl)),
		},
	}
	tok := jwt.NewWithClaims(jwt.SigningMethodHS256, claims)
	return tok.SignedString(j.secret)
}

func (j *JWTManager) Verify(tokenString string) (domain.Principal, error) {
	tok, err := jwt.ParseWithClaims(tokenString, &Claims{}, func(t *jwt.Token) (any, error) {
		if _, ok := t.Method.(*jwt.SigningMethodHMAC); !ok {
			return nil, domain.ErrUnauthorized
		}
		return j.secret, nil
	})
	if err != nil || !tok.Valid {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	c, ok := tok.Claims.(*Claims)
	if !ok {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	uid, err := uuid.Parse(c.Subject)
	if err != nil {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	tid, err := uuid.Parse(c.TenantID)
	if err != nil {
		return domain.Principal{}, domain.ErrUnauthorized
	}
	return domain.Principal{
		UserID:          uid,
		TenantID:        tid,
		Role:            c.Role,
		IsPlatformAdmin: c.IsPlatformAdmin,
	}, nil
}

// HashPassword hashes a plaintext password with Argon2id and a 16-byte random salt.
func HashPassword(password string) (string, error) {
	if len(password) < 8 {
		return "", fmt.Errorf("%w: password must be at least 8 characters", domain.ErrInvalidInput)
	}
	salt := make([]byte, 16)
	if _, err := io.ReadFull(rand.Reader, salt); err != nil {
		return "", fmt.Errorf("salt generation: %w", err)
	}
	hash := argon2.IDKey([]byte(password), salt, 2, 64*1024, 2, 32)
	return fmt.Sprintf("argon2id$%s$%s",
		base64.RawStdEncoding.EncodeToString(salt),
		base64.RawStdEncoding.EncodeToString(hash),
	), nil
}

// VerifyPassword verifies a plaintext password against a stored Argon2id hash in constant time.
func VerifyPassword(password, encoded string) bool {
	parts := strings.Split(encoded, "$")
	if len(parts) != 3 || parts[0] != "argon2id" {
		return false
	}
	salt, err := base64.RawStdEncoding.DecodeString(parts[1])
	if err != nil {
		return false
	}
	expected, err := base64.RawStdEncoding.DecodeString(parts[2])
	if err != nil {
		return false
	}
	actual := argon2.IDKey([]byte(password), salt, 2, 64*1024, 2, uint32(len(expected)))
	return subtle.ConstantTimeCompare(actual, expected) == 1
}

// GenerateRefreshToken returns (rawToken, sha256Hash) for rotating session storage.
func GenerateRefreshToken() (string, []byte, error) {
	buf := make([]byte, 32)
	if _, err := io.ReadFull(rand.Reader, buf); err != nil {
		return "", nil, fmt.Errorf("refresh token generation: %w", err)
	}
	raw := base64.RawURLEncoding.EncodeToString(buf)
	sum := sha256.Sum256([]byte(raw))
	return raw, sum[:], nil
}

// HashRefreshToken hashes a presented raw refresh token for DB lookup.
func HashRefreshToken(raw string) []byte {
	sum := sha256.Sum256([]byte(raw))
	return sum[:]
}

// VerifyStripeSignature validates a Stripe-Signature header (`t=<unix>,v1=<hex>`) with 5m replay protection.
func VerifyStripeSignature(payload []byte, header, webhookSecret string, now time.Time) bool {
	if webhookSecret == "" || header == "" {
		return false
	}
	var timestampStr, sigHex string
	for _, part := range strings.Split(header, ",") {
		kv := strings.SplitN(strings.TrimSpace(part), "=", 2)
		if len(kv) != 2 {
			continue
		}
		switch kv[0] {
		case "t":
			timestampStr = kv[1]
		case "v1":
			if sigHex == "" {
				sigHex = kv[1]
			}
		}
	}
	if timestampStr == "" || sigHex == "" {
		return false
	}
	ts, err := strconv.ParseInt(timestampStr, 10, 64)
	if err != nil {
		return false
	}
	diff := now.UTC().Sub(time.Unix(ts, 0).UTC())
	if diff < -5*time.Minute || diff > 5*time.Minute {
		return false
	}
	mac := hmac.New(sha256.New, []byte(webhookSecret))
	mac.Write([]byte(timestampStr))
	mac.Write([]byte("."))
	mac.Write(payload)
	expected := mac.Sum(nil)
	got, err := hex.DecodeString(sigHex)
	if err != nil {
		return false
	}
	return subtle.ConstantTimeCompare(expected, got) == 1
}
