package r2

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Signer generates AWS SigV4 pre-signed URLs for Cloudflare R2 ephemeral media buckets.
type Signer struct {
	endpoint        string
	bucket          string
	accessKeyID     string
	secretAccessKey string
	region          string
}

func NewSigner(endpoint, bucket, accessKeyID, secretAccessKey string) (*Signer, error) {
	if endpoint == "" || bucket == "" || accessKeyID == "" || secretAccessKey == "" {
		return nil, errors.New("r2 signer requires endpoint, bucket, accessKeyID, and secretAccessKey")
	}
	return &Signer{
		endpoint:        strings.TrimRight(endpoint, "/"),
		bucket:          bucket,
		accessKeyID:     accessKeyID,
		secretAccessKey: secretAccessKey,
		region:          "auto",
	}, nil
}

func (s *Signer) PresignPut(_ context.Context, objectKey, _ string, ttl time.Duration) (string, error) {
	return s.presign("PUT", objectKey, ttl)
}

func (s *Signer) PresignGet(_ context.Context, objectKey string, ttl time.Duration) (string, error) {
	return s.presign("GET", objectKey, ttl)
}

func (s *Signer) PresignDelete(_ context.Context, objectKey string, ttl time.Duration) (string, error) {
	return s.presign("DELETE", objectKey, ttl)
}

// DeleteObject executes a signed AWS SigV4 HTTP DELETE against Cloudflare R2 (200/204/404 = success).
func (s *Signer) DeleteObject(ctx context.Context, objectKey string) error {
	delURL, err := s.PresignDelete(ctx, objectKey, 2*time.Minute)
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodDelete, delURL, nil)
	if err != nil {
		return err
	}
	client := &http.Client{Timeout: 15 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("r2 delete object: %w", err)
	}
	defer func() { _ = resp.Body.Close() }()
	if resp.StatusCode == http.StatusOK || resp.StatusCode == http.StatusNoContent || resp.StatusCode == http.StatusNotFound {
		return nil
	}
	return fmt.Errorf("r2 delete failed with status %d", resp.StatusCode)
}

func (s *Signer) presign(method, objectKey string, ttl time.Duration) (string, error) {
	if strings.Contains(objectKey, "..") {
		return "", errors.New("invalid object key")
	}
	u, err := url.Parse(s.endpoint)
	if err != nil {
		return "", err
	}
	now := time.Now().UTC()
	amzDate := now.Format("20060102T150405Z")
	dateStamp := now.Format("20060102")
	credentialScope := fmt.Sprintf("%s/%s/s3/aws4_request", dateStamp, s.region)

	canonicalURI := "/" + s.bucket + "/" + strings.TrimLeft(objectKey, "/")
	q := url.Values{}
	q.Set("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
	q.Set("X-Amz-Credential", s.accessKeyID+"/"+credentialScope)
	q.Set("X-Amz-Date", amzDate)
	q.Set("X-Amz-Expires", fmt.Sprintf("%d", int(ttl.Seconds())))
	q.Set("X-Amz-SignedHeaders", "host")
	canonicalQuery := q.Encode()

	canonicalHeaders := fmt.Sprintf("host:%s\n", u.Host)
	canonicalRequest := strings.Join([]string{
		method,
		canonicalURI,
		canonicalQuery,
		canonicalHeaders,
		"host",
		"UNSIGNED-PAYLOAD",
	}, "\n")

	reqHash := sha256.Sum256([]byte(canonicalRequest))
	stringToSign := strings.Join([]string{
		"AWS4-HMAC-SHA256",
		amzDate,
		credentialScope,
		hex.EncodeToString(reqHash[:]),
	}, "\n")

	sigKey := deriveSigningKey(s.secretAccessKey, dateStamp, s.region, "s3")
	signature := hex.EncodeToString(hmacSHA256(sigKey, stringToSign))

	return fmt.Sprintf("%s%s?%s&X-Amz-Signature=%s", s.endpoint, canonicalURI, canonicalQuery, signature), nil
}

func deriveSigningKey(secret, dateStamp, region, service string) []byte {
	kDate := hmacSHA256([]byte("AWS4"+secret), dateStamp)
	kRegion := hmacSHA256(kDate, region)
	kService := hmacSHA256(kRegion, service)
	return hmacSHA256(kService, "aws4_request")
}

func hmacSHA256(key []byte, data string) []byte {
	m := hmac.New(sha256.New, key)
	m.Write([]byte(data))
	return m.Sum(nil)
}
