// The site's Content-Security-Policy, copied word for word from docs/backend-api.md section 5b (contract v0.3).
// One source of truth for the e2e server and tests; change it only with the contract.
export const CSP =
  "default-src 'self'; script-src 'self' https://accounts.google.com/gsi/client; " +
  "style-src 'self' https://accounts.google.com/gsi/style; frame-src https://accounts.google.com/gsi/; " +
  "connect-src 'self' https://accounts.google.com/gsi/; img-src 'self' data:; font-src 'self'; " +
  "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";

/** The other security headers of section 5b, minus HSTS (the e2e server is plain http on localhost). */
export const SECURITY_HEADERS: Record<string, string> = {
  "Content-Security-Policy": CSP,
  "Referrer-Policy": "no-referrer",
  "X-Content-Type-Options": "nosniff",
};
