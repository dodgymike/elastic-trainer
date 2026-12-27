package auth

import "context"

// Verify gives the external tests the unexported ID token check; it is not part of the package API.
func (v *GoogleVerifier) Verify(ctx context.Context, idToken string) (subject, nonce string, err error) {
	return v.verify(ctx, idToken)
}

// GoogleKey exposes the store key derivation, to test sub bounds that SignIn's token check would hide.
var GoogleKey = googleKey
