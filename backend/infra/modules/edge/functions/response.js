// The site's security headers. The free plan has no custom response headers policies.
var CSP = [
  "default-src 'self'",
  "script-src 'self' https://accounts.google.com/gsi/client",
  "style-src 'self' https://accounts.google.com/gsi/style",
  'frame-src https://accounts.google.com/gsi/',
  "connect-src 'self' https://accounts.google.com/gsi/",
  "img-src 'self' data:",
  "font-src 'self'",
  "object-src 'none'",
  "base-uri 'none'",
  "form-action 'self'",
  "frame-ancestors 'none'"
].join('; ');

function handler(event) {
  var response = event.response;
  response.headers['strict-transport-security'] = { value: 'max-age=31536000' };
  response.headers['x-content-type-options'] = { value: 'nosniff' };
  response.headers['referrer-policy'] = { value: 'no-referrer' };
  response.headers['content-security-policy'] = { value: CSP };
  return response;
}
