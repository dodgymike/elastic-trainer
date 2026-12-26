package auth

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"errors"
	"math/big"
	"strings"

	"github.com/aws/aws-sdk-go-v2/service/kms"
	"github.com/aws/aws-sdk-go-v2/service/kms/types"
)

// KMSClient is the part of *kms.Client used here.
type KMSClient interface {
	Sign(ctx context.Context, in *kms.SignInput, opts ...func(*kms.Options)) (*kms.SignOutput, error)
	GetPublicKey(ctx context.Context, in *kms.GetPublicKeyInput, opts ...func(*kms.Options)) (*kms.GetPublicKeyOutput, error)
	GenerateMac(ctx context.Context, in *kms.GenerateMacInput, opts ...func(*kms.Options)) (*kms.GenerateMacOutput, error)
}

// KMSSigner is a Signer backed by a KMS ECC_NIST_P256 key.
type KMSSigner struct {
	client KMSClient
	keyID  string
	pub    *ecdsa.PublicKey
	kid    string
}

// NewKMSSigner fetches and checks the public key of keyID.
func NewKMSSigner(ctx context.Context, client KMSClient, keyID string) (*KMSSigner, error) {
	pub, resolved, err := loadKMSKey(ctx, client, keyID)
	if err != nil {
		return nil, err
	}
	kid, err := Thumbprint(pub)
	if err != nil {
		return nil, err
	}
	return &KMSSigner{client: client, keyID: resolved, pub: pub, kid: kid}, nil
}

// LoadKMSPublicKey loads only the public key, to keep accepting an older signing key.
func LoadKMSPublicKey(ctx context.Context, client KMSClient, keyID string) (*ecdsa.PublicKey, error) {
	pub, _, err := loadKMSKey(ctx, client, keyID)
	return pub, err
}

// loadKMSKey also returns the key KMS resolved keyID to, so a moved alias cannot change the signer.
func loadKMSKey(ctx context.Context, client KMSClient, keyID string) (*ecdsa.PublicKey, string, error) {
	if client == nil {
		return nil, "", nilDependency("KMS client")
	}
	if keyID == "" {
		return nil, "", nilDependency("signing key id")
	}
	out, err := client.GetPublicKey(ctx, &kms.GetPublicKeyInput{KeyId: &keyID})
	if err != nil {
		return nil, "", unavailable("get public key failed", err)
	}
	if out.KeySpec != types.KeySpecEccNistP256 || out.KeyUsage != types.KeyUsageTypeSignVerify {
		return nil, "", errors.New("auth: signing key must be ECC_NIST_P256 for SIGN_VERIFY")
	}
	parsed, err := x509.ParsePKIXPublicKey(out.PublicKey)
	if err != nil {
		return nil, "", errors.New("auth: unreadable public key")
	}
	pub, ok := parsed.(*ecdsa.PublicKey)
	if !ok || pub.Curve != elliptic.P256() {
		return nil, "", errors.New("auth: not a P-256 public key")
	}
	if out.KeyId != nil && *out.KeyId != "" {
		keyID = *out.KeyId
	}
	return pub, keyID, nil
}

// KeyID is the public key thumbprint.
func (s *KMSSigner) KeyID() string { return s.kid }

// PublicKey is the key that verifies this signer.
func (s *KMSSigner) PublicKey() *ecdsa.PublicKey { return s.pub }

// SignDigest signs a SHA-256 digest and returns r||s.
func (s *KMSSigner) SignDigest(ctx context.Context, digest []byte) ([]byte, error) {
	if len(digest) != sha256.Size {
		return nil, unavailable("digest has the wrong length", nil)
	}
	out, err := s.client.Sign(ctx, &kms.SignInput{
		KeyId:            &s.keyID,
		Message:          digest,
		MessageType:      types.MessageTypeDigest,
		SigningAlgorithm: types.SigningAlgorithmSpecEcdsaSha256,
	})
	if err != nil {
		return nil, unavailable("sign failed", err)
	}
	return joseSignature(out.Signature)
}

// joseSignature converts a DER ECDSA signature to the 64-byte JWT form.
func joseSignature(der []byte) ([]byte, error) {
	var sig struct{ R, S *big.Int }
	bad := unavailable("unreadable signature", nil)
	if rest, err := asn1.Unmarshal(der, &sig); err != nil || len(rest) != 0 {
		return nil, bad
	}
	// Unmarshal tolerates extra sequence elements, so require the canonical encoding.
	if again, err := asn1.Marshal(sig); err != nil || !bytes.Equal(again, der) {
		return nil, bad
	}
	n := elliptic.P256().Params().N
	for _, v := range []*big.Int{sig.R, sig.S} {
		if v.Sign() <= 0 || v.Cmp(n) >= 0 {
			return nil, bad
		}
	}
	out := make([]byte, 64)
	sig.R.FillBytes(out[:32])
	sig.S.FillBytes(out[32:])
	return out, nil
}

// KMSMAC is a MAC backed by a KMS HMAC_256 key. It verifies by recomputing, so needs no VerifyMac.
type KMSMAC struct {
	client KMSClient
	keyID  string
	label  string
}

// NewKMSMAC takes a key id or key ARN. Aliases are refused: their key can change under the same label.
func NewKMSMAC(client KMSClient, keyID string) (*KMSMAC, error) {
	if client == nil {
		return nil, nilDependency("KMS client")
	}
	bare := keyID
	if strings.HasPrefix(bare, "arn:") {
		_, id, found := strings.Cut(bare, ":key/")
		if !found {
			return nil, errors.New("auth: MAC key must be a key id or key ARN")
		}
		bare = id
	}
	if bare == "" || strings.ContainsAny(bare, ":/") {
		return nil, errors.New("auth: MAC key must be a key id or key ARN")
	}
	digest := sha256.Sum256([]byte(bare))
	return &KMSMAC{client: client, keyID: keyID, label: encodeSegment(digest[:12])}, nil
}

// KeyID is a short label derived from the KMS key id.
func (m *KMSMAC) KeyID() string { return m.label }

// MAC returns HMAC-SHA-256 of msg.
func (m *KMSMAC) MAC(ctx context.Context, msg []byte) ([]byte, error) {
	out, err := m.client.GenerateMac(ctx, &kms.GenerateMacInput{
		KeyId:        &m.keyID,
		Message:      msg,
		MacAlgorithm: types.MacAlgorithmSpecHmacSha256,
	})
	if err != nil {
		return nil, unavailable("generate MAC failed", err)
	}
	if len(out.Mac) != sha256.Size {
		return nil, unavailable("MAC has the wrong length", nil)
	}
	return out.Mac, nil
}
