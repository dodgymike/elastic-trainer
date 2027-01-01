package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json" // v1, as the Lambda library uses for these types
	"errors"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"

	"github.com/aws/aws-lambda-go/events"

	"github.com/dodgymike/elastic-trainer/backend/internal/httpapi"
)

type lambdaHandler func(context.Context, events.APIGatewayV2HTTPRequest) (events.APIGatewayV2HTTPResponse, error)

// adapt runs h for API Gateway events. It never returns an error, as Lambda would log it.
func adapt(h http.Handler) lambdaHandler {
	return func(ctx context.Context, event events.APIGatewayV2HTTPRequest) (events.APIGatewayV2HTTPResponse, error) {
		ctx, cancel := requestContext(ctx)
		defer cancel()
		w := &bufferWriter{header: http.Header{}, status: http.StatusOK}
		h.ServeHTTP(w, toRequest(ctx, event))

		// API Gateway takes cookies in a field of their own.
		cookies := w.header.Values("Set-Cookie")
		w.header.Del("Set-Cookie")
		headers := make(map[string]string, len(w.header))
		for name, values := range w.header {
			headers[name] = strings.Join(values, ",")
		}
		return events.APIGatewayV2HTTPResponse{StatusCode: w.status, Headers: headers, Body: w.body.String(), Cookies: cookies}, nil
	}
}

// replyMargin is kept back from Lambda's deadline, so that a slow request can still be answered and logged.
const replyMargin = 500 * time.Millisecond

func requestContext(ctx context.Context) (context.Context, context.CancelFunc) {
	if deadline, ok := ctx.Deadline(); ok {
		return context.WithDeadline(ctx, deadline.Add(-replyMargin))
	}
	return ctx, func() {}
}

// Invoke makes lambdaHandler a lambda.Handler, so the library never decodes the event: its
// decoding errors can quote client data. An event that does not decode is served as a zero event.
func (h lambdaHandler) Invoke(ctx context.Context, payload []byte) ([]byte, error) {
	var event events.APIGatewayV2HTTPRequest
	if err := json.Unmarshal(payload, &event); err != nil {
		event = events.APIGatewayV2HTTPRequest{} // drop anything partly decoded
	}
	res, err := h(ctx, event)
	if err != nil {
		return nil, err // adapt never returns one
	}
	return json.Marshal(res)
}

// sentCookie is overwritten by API Gateway in every request with cookies. Without cookies, it may be the caller's own.
const sentCookie = "X-Sent-Cookie"

// toRequest builds the request by hand: the parsing constructors fail with errors quoting client data.
func toRequest(ctx context.Context, event events.APIGatewayV2HTTPRequest) *http.Request {
	path, err := url.PathUnescape(event.RawPath)
	if err != nil {
		path = event.RawPath
	}
	header := http.Header{}
	for name, value := range event.Headers {
		header.Add(name, value)
	}
	// API Gateway tidies up the names in event.Cookies, which can turn another cookie into ours. So they show only that
	// there are cookies, and the header that infra/modules/service/api.tf copies has them as sent.
	sent := header.Values(sentCookie)
	header.Del(sentCookie)
	header.Del("Cookie")
	if len(event.Cookies) > 0 && len(sent) == 1 {
		header.Set("Cookie", sent[0])
	}
	body, length := requestBody(event)
	r := &http.Request{
		Method:        event.RequestContext.HTTP.Method,
		URL:           &url.URL{Path: path, RawPath: event.RawPath, RawQuery: event.RawQueryString},
		Header:        header,
		Body:          body,
		ContentLength: length,
	}
	return r.WithContext(httpapi.WithRequestID(ctx, event.RequestContext.RequestID))
}

// requestBody returns the body and its length, or -1 with a failing reader if it cannot be decoded.
func requestBody(event events.APIGatewayV2HTTPRequest) (io.ReadCloser, int64) {
	data := []byte(event.Body)
	if event.IsBase64Encoded {
		var err error
		if data, err = base64.StdEncoding.DecodeString(event.Body); err != nil {
			return io.NopCloser(badBody{}), -1
		}
	}
	return io.NopCloser(bytes.NewReader(data)), int64(len(data))
}

// badBody stands in for a body that could not be decoded.
type badBody struct{}

func (badBody) Read([]byte) (int, error) { return 0, errors.New("body is not valid base64") }

// bufferWriter collects a reply in memory.
type bufferWriter struct {
	header http.Header
	status int
	body   bytes.Buffer
}

func (w *bufferWriter) Header() http.Header         { return w.header }
func (w *bufferWriter) WriteHeader(status int)      { w.status = status }
func (w *bufferWriter) Write(p []byte) (int, error) { return w.body.Write(p) }
