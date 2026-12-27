package auth_test

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/asn1"
	"encoding/base64"
	"errors"
	"math/big"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/kms"
	"github.com/aws/aws-sdk-go-v2/service/kms/types"
	"github.com/aws/smithy-go"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

var _ auth.KMSClient = (*kms.Client)(nil)

type kmsStub struct {
	pub       []byte
	spec      types.KeySpec
	usage     types.KeyUsageType
	resolved  *string
	signature []byte
	mac       []byte
	err       error

	signs []*kms.SignInput
	macs  []*kms.GenerateMacInput
	gets  []string
}

func newKMSStub(pub any) *kmsStub {
	return &kmsStub{pub: must(x509.MarshalPKIXPublicKey(pub)), spec: types.KeySpecEccNistP256, usage: types.KeyUsageTypeSignVerify}
}

func p256() *ecdsa.PrivateKey { return must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader)) }

func (k *kmsStub) GetPublicKey(_ context.Context, in *kms.GetPublicKeyInput, _ ...func(*kms.Options)) (*kms.GetPublicKeyOutput, error) {
	k.gets = append(k.gets, *in.KeyId)
	if k.err != nil {
		return nil, k.err
	}
	return &kms.GetPublicKeyOutput{PublicKey: k.pub, KeySpec: k.spec, KeyUsage: k.usage, KeyId: k.resolved}, nil
}

func (k *kmsStub) Sign(_ context.Context, in *kms.SignInput, _ ...func(*kms.Options)) (*kms.SignOutput, error) {
	k.signs = append(k.signs, in)
	if k.err != nil {
		return nil, k.err
	}
	return &kms.SignOutput{Signature: k.signature}, nil
}

func (k *kmsStub) GenerateMac(_ context.Context, in *kms.GenerateMacInput, _ ...func(*kms.Options)) (*kms.GenerateMacOutput, error) {
	k.macs = append(k.macs, in)
	if k.err != nil {
		return nil, k.err
	}
	return &kms.GenerateMacOutput{Mac: k.mac}, nil
}

// fakeARN is assembled at run time so that no account-like number is in the source.
func fakeARN(id string) string {
	return strings.Join([]string{"arn", "aws", "kms", "eu-west-1", strings.Repeat("9", 12), "key/" + id}, ":")
}

func der(values ...*big.Int) []byte {
	if len(values) == 2 {
		return must(asn1.Marshal(struct{ R, S *big.Int }{values[0], values[1]}))
	}
	return must(asn1.Marshal(struct{ R, S, T *big.Int }{values[0], values[1], values[2]}))
}

func TestKMSSignerRequestsAndKeyID(t *testing.T) {
	ctx := context.Background()
	for _, c := range []struct{ name, given, resolved, signsWith string }{
		{"resolved by KMS", "given-id", fakeARN("resolved-id"), fakeARN("resolved-id")},
		{"not reported", "given-id", "", "given-id"},
	} {
		t.Run(c.name, func(t *testing.T) {
			key := p256()
			stub := newKMSStub(&key.PublicKey)
			if c.resolved != "" {
				stub.resolved = &c.resolved
			}
			signer, err := auth.NewKMSSigner(ctx, stub, c.given)
			if err != nil {
				t.Fatal(err)
			}
			digest := sha256.Sum256([]byte("message"))
			stub.signature = der(big.NewInt(1), big.NewInt(2))
			if _, err := signer.SignDigest(ctx, digest[:]); err != nil {
				t.Fatal(err)
			}
			in := stub.signs[0]
			if *in.KeyId != c.signsWith || !bytes.Equal(in.Message, digest[:]) || in.MessageType != types.MessageTypeDigest ||
				in.SigningAlgorithm != types.SigningAlgorithmSpecEcdsaSha256 || stub.gets[0] != c.given {
				t.Fatalf("sign request %+v", in)
			}
			want := must(auth.Thumbprint(&key.PublicKey))
			if signer.KeyID() != want || !signer.PublicKey().Equal(&key.PublicKey) {
				t.Fatal("key id is not the thumbprint")
			}
			for _, leaked := range []string{c.given, "resolved-id", strings.Repeat("9", 12), "arn"} {
				if strings.Contains(signer.KeyID(), leaked) {
					t.Fatal("key id reveals the KMS id")
				}
			}
		})
	}
}

func TestKMSSignerWithRealSignatures(t *testing.T) {
	ctx, key := context.Background(), p256()
	stub := newKMSStub(&key.PublicKey)
	signer := must(auth.NewKMSSigner(ctx, stub, "test-key"))
	issuer := newIssuer(signer, time.Now)
	verifier := newVerifier(time.Now, signer.PublicKey())
	for range 20 {
		digest := sha256.Sum256([]byte("x"))
		stub.signature = must(ecdsa.SignASN1(rand.Reader, key, digest[:]))
		out, err := signer.SignDigest(ctx, digest[:])
		if err != nil || len(out) != 64 ||
			!ecdsa.Verify(&key.PublicKey, digest[:], new(big.Int).SetBytes(out[:32]), new(big.Int).SetBytes(out[32:])) {
			t.Fatal("converted signature does not verify", err)
		}
	}
	// A signature over something else is passed on by the signer and refused by the verifier.
	stub.signature = der(big.NewInt(1), big.NewInt(2))
	token, _, err := issuer.Mint(ctx, "u", "f", 1)
	if err != nil {
		t.Fatal(err)
	}
	_, err = verifier.Verify(token)
	checkErr(t, err, auth.ErrBadToken, token)
}

func TestKMSSignatureConversion(t *testing.T) {
	n := elliptic.P256().Params().N
	one, two := big.NewInt(1), big.NewInt(2)
	high := new(big.Int).Add(new(big.Int).Lsh(one, 255), two)
	short := new(big.Int).Lsh(one, 100)
	top := new(big.Int).Sub(n, one)
	key := p256()
	stub := newKMSStub(&key.PublicKey)
	signer := must(auth.NewKMSSigner(context.Background(), stub, "test-key"))
	sign := func(sig []byte) ([]byte, error) {
		stub.signature = sig
		return signer.SignDigest(context.Background(), make([]byte, 32))
	}
	for name, c := range map[string]struct{ r, s *big.Int }{
		"short r":  {short, top},
		"short s":  {top, short},
		"one byte": {one, two},
		"high bit": {high, high},
		"largest":  {top, top},
	} {
		t.Run(name, func(t *testing.T) {
			out, err := sign(der(c.r, c.s))
			want := append(c.r.FillBytes(make([]byte, 32)), c.s.FillBytes(make([]byte, 32))...)
			if err != nil || !bytes.Equal(out, want) {
				t.Fatalf("got %x, %v", out, err)
			}
		})
	}
	good := der(one, two)
	for name, bad := range map[string][]byte{
		"r zero":         der(new(big.Int), two),
		"s zero":         der(one, new(big.Int)),
		"r is N":         der(n, two),
		"s is N":         der(one, n),
		"r above N":      der(new(big.Int).Add(n, one), two),
		"r 33 bytes":     der(new(big.Int).Lsh(one, 256), two),
		"r negative":     der(big.NewInt(-1), two),
		"s negative":     der(one, big.NewInt(-2)),
		"trailing data":  append(append([]byte(nil), good...), 0),
		"extra element":  der(one, two, one),
		"one element":    {0x30, 0x03, 0x02, 0x01, 0x01},
		"truncated":      good[:len(good)-1],
		"padded integer": {0x30, 0x07, 0x02, 0x02, 0x00, 0x01, 0x02, 0x01, 0x02},
		"long length":    {0x30, 0x81, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x02},
		"empty":          nil,
		"not DER":        []byte("junk"),
		"raw 64 bytes":   make([]byte, 64),
	} {
		t.Run(name, func(t *testing.T) {
			out, err := sign(bad)
			checkErr(t, err, auth.ErrUnavailable)
			if out != nil {
				t.Fatal("signature returned with an error")
			}
		})
	}
	t.Run("wrong digest length", func(t *testing.T) {
		before := len(stub.signs)
		_, err := signer.SignDigest(context.Background(), make([]byte, 31))
		checkErr(t, err, auth.ErrUnavailable)
		if len(stub.signs) != before {
			t.Fatal("KMS called")
		}
	})
}

func TestKMSKeyRefused(t *testing.T) {
	key := p256()
	p384 := must(ecdsa.GenerateKey(elliptic.P384(), rand.Reader))
	for name, change := range map[string]func(*kmsStub){
		"wrong spec":       func(k *kmsStub) { k.spec = types.KeySpecEccNistP384 },
		"HMAC spec":        func(k *kmsStub) { k.spec = types.KeySpecHmac256 },
		"wrong usage":      func(k *kmsStub) { k.usage = types.KeyUsageTypeEncryptDecrypt },
		"P-384 public key": func(k *kmsStub) { k.pub = must(x509.MarshalPKIXPublicKey(&p384.PublicKey)) },
		"RSA public key":   func(k *kmsStub) { k.pub = must(x509.MarshalPKIXPublicKey(&rsaKeys()[0].PublicKey)) },
		"junk public key":  func(k *kmsStub) { k.pub = []byte("junk") },
		"no public key":    func(k *kmsStub) { k.pub = nil },
		"KMS error":        func(k *kmsStub) { k.err = errors.New("boom") },
	} {
		t.Run(name, func(t *testing.T) {
			stub := newKMSStub(&key.PublicKey)
			change(stub)
			signer, err := auth.NewKMSSigner(context.Background(), stub, "test-key")
			pub, err2 := auth.LoadKMSPublicKey(context.Background(), stub, "test-key")
			if err == nil || err2 == nil || signer != nil || pub != nil {
				t.Fatal("accepted", err, err2)
			}
		})
	}
	t.Run("nil client or id", func(t *testing.T) {
		ctx := context.Background()
		if _, err := auth.NewKMSSigner(ctx, nil, "id"); err == nil {
			t.Fatal("nil client")
		}
		if _, err := auth.NewKMSSigner(ctx, newKMSStub(&key.PublicKey), ""); err == nil {
			t.Fatal("empty id")
		}
		if _, err := auth.NewKMSMAC(nil, "id"); err == nil {
			t.Fatal("nil MAC client")
		}
	})
	t.Run("older key loads", func(t *testing.T) {
		pub, err := auth.LoadKMSPublicKey(context.Background(), newKMSStub(&key.PublicKey), "old-key")
		if err != nil || !pub.Equal(&key.PublicKey) {
			t.Fatal(err)
		}
	})
}

func TestKMSErrorsAreScrubbed(t *testing.T) {
	ctx, key := context.Background(), p256()
	arn := fakeARN("secretive-id")
	apiErr := &smithy.GenericAPIError{Code: "AccessDeniedException", Message: "not allowed on " + arn}
	stub := newKMSStub(&key.PublicKey)
	signer := must(auth.NewKMSSigner(ctx, stub, arn))
	mac := must(auth.NewKMSMAC(stub, arn))
	stub.err = &smithy.OperationError{ServiceID: "KMS", OperationName: "Any " + arn, Err: apiErr}
	for name, call := range map[string]func() error{
		"get public key": func() error { _, err := auth.NewKMSSigner(ctx, stub, arn); return err },
		"sign":           func() error { _, err := signer.SignDigest(ctx, make([]byte, 32)); return err },
		"mac":            func() error { _, err := mac.MAC(ctx, []byte("m")); return err },
		"mint":           func() error { _, _, err := newIssuer(signer, time.Now).Mint(ctx, "u", "f", 1); return err },
		"nonce":          func() error { _, _, err := newNonces(keysOf(mac), time.Now).Issue(ctx); return err },
	} {
		t.Run(name, func(t *testing.T) {
			err := call()
			checkErr(t, err, auth.ErrUnavailable, arn)
			text := err.Error()
			for _, leaked := range []string{"arn:", "secretive-id", strings.Repeat("9", 12), "not allowed"} {
				if strings.Contains(text, leaked) {
					t.Fatalf("error holds %q", leaked)
				}
			}
			if !strings.Contains(text, "AccessDeniedException") {
				t.Fatalf("AWS error code missing: %q", text)
			}
		})
	}
}

func TestKMSMAC(t *testing.T) {
	ctx := context.Background()
	id := "11111111-2222-3333-4444-" + "abcdefabcdef"
	stub := &kmsStub{mac: bytes.Repeat([]byte{7}, 32)}
	byID := must(auth.NewKMSMAC(stub, id))
	byARN := must(auth.NewKMSMAC(stub, fakeARN(id)))
	sum := sha256.Sum256([]byte(id))
	label := base64.RawURLEncoding.EncodeToString(sum[:12])
	if byID.KeyID() != label || byARN.KeyID() != label {
		t.Fatalf("labels %q %q, want %q", byID.KeyID(), byARN.KeyID(), label)
	}
	out, err := byARN.MAC(ctx, []byte("message"))
	if err != nil || !bytes.Equal(out, stub.mac) {
		t.Fatal(err)
	}
	in := stub.macs[0]
	if *in.KeyId != fakeARN(id) || string(in.Message) != "message" || in.MacAlgorithm != types.MacAlgorithmSpecHmacSha256 {
		t.Fatalf("MAC request %+v", in)
	}
	for _, size := range []int{0, 31, 33, 64} {
		stub.mac = make([]byte, size)
		out, err := byID.MAC(ctx, []byte("message"))
		checkErr(t, err, auth.ErrUnavailable)
		if out != nil {
			t.Fatalf("returned a %d byte MAC", size)
		}
	}
	for name, ref := range map[string]string{
		"empty":     "",
		"alias":     "alias/name",
		"alias ARN": strings.Replace(fakeARN("x"), "key/x", "alias/name", 1),
		"empty ARN": fakeARN(""),
		"nested":    fakeARN("alias/name"),
		"path":      "key/" + id,
		"colon":     "a:b",
	} {
		t.Run(name, func(t *testing.T) {
			if m, err := auth.NewKMSMAC(stub, ref); err == nil || m != nil {
				t.Fatal("accepted")
			}
		})
	}
}

type fakeKMS struct {
	auth.KMSClient
	key *ecdsa.PrivateKey
}

func (f fakeKMS) GetPublicKey(context.Context, *kms.GetPublicKeyInput, ...func(*kms.Options)) (*kms.GetPublicKeyOutput, error) {
	return &kms.GetPublicKeyOutput{
		KeySpec: types.KeySpecEccNistP256, KeyUsage: types.KeyUsageTypeSignVerify,
		PublicKey: must(x509.MarshalPKIXPublicKey(&f.key.PublicKey)),
	}, nil
}

func (f fakeKMS) Sign(_ context.Context, in *kms.SignInput, _ ...func(*kms.Options)) (*kms.SignOutput, error) {
	return &kms.SignOutput{Signature: must(ecdsa.SignASN1(rand.Reader, f.key, in.Message))}, nil
}

func TestKMSSignerSmoke(t *testing.T) {
	ctx := context.Background()
	fake := fakeKMS{key: must(ecdsa.GenerateKey(elliptic.P256(), rand.Reader))}
	signer := must(auth.NewKMSSigner(ctx, fake, "test-key"))
	issuer := must(auth.NewAccessTokenIssuer(signer, "i", "a", time.Now))
	token, _, err := issuer.Mint(ctx, "u", "f", 1)
	if err != nil {
		t.Fatal(err)
	}
	verifier := must(auth.NewAccessTokenVerifier("i", "a", time.Now, signer.PublicKey()))
	if _, err := verifier.Verify(token); err != nil {
		t.Fatal(err)
	}
}
