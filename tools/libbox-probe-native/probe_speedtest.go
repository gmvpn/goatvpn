package libbox

import (
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

const (
	probeSpeedTestHost       = "speed.cloudflare.com"
	probeSpeedTestBaseTime   = 30 * time.Second
	probeSpeedTestSlowest    = int64(256 << 10)
	probeSpeedWarmupShare    = int64(4)
	probeSpeedWarmupDuration = time.Second
	probeSpeedReadBufferSize = 32 << 10
	probeSpeedMaxSize        = int64(50 << 20)
)

// ProbeSpeedTestResult is the bounded result returned to the Android Probe.
// SpeedBytesPerSecond excludes the Hiddify-compatible warm-up interval when
// enough post-warm-up data exists.
type ProbeSpeedTestResult struct {
	TargetBytes         int64
	BytesRead           int64
	WarmupBytes         int64
	CountedBytes        int64
	SpeedBytesPerSecond float64
	TTFBMillis          int64
	TransferMillis      int64
	TimeoutMillis       int64
	StatusCode          int32
	Complete            bool
	Error               string
}

// DownloadTest runs a Hiddify-compatible Cloudflare download through the
// requested sing-box Outbound itself. It intentionally bypasses the local
// SOCKS inbound and the router's rule-selection stage, matching Hiddify's
// Outbound.DialContext speed-test path.
func (s *CommandServer) DownloadTest(outboundTag string, size int64) (*ProbeSpeedTestResult, error) {
	if outboundTag == "" {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: selected outbound tag is empty")
	}
	if size <= 0 || size > probeSpeedMaxSize {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: invalid download size %d", size)
	}
	instance, err := s.StartedService.WaitStartedInstance(context.Background())
	if err != nil {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: sing-box service is not started: %w", err)
	}
	outboundManager := service.FromContext[adapter.OutboundManager](instance.Context())
	if outboundManager == nil {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: sing-box outbound manager is unavailable")
	}
	outbound, loaded := outboundManager.Outbound(outboundTag)
	if !loaded || outbound == nil {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: selected outbound not found: %s", outboundTag)
	}

	timeout := probeSpeedTestBaseTime +
		time.Duration(size/probeSpeedTestSlowest)*time.Second
	result := &ProbeSpeedTestResult{
		TargetBytes:   size,
		TimeoutMillis: timeout.Milliseconds(),
	}
	ctx, cancel := context.WithTimeout(instance.Context(), timeout)
	defer cancel()

	requestStarted := time.Now()
	var firstByteMu sync.Mutex
	var firstResponseByte time.Time
	trace := &httptrace.ClientTrace{
		GotFirstResponseByte: func() {
			firstByteMu.Lock()
			if firstResponseByte.IsZero() {
				firstResponseByte = time.Now()
			}
			firstByteMu.Unlock()
		},
	}

	transport := &http.Transport{
		DisableKeepAlives:  true,
		DisableCompression: true,
		TLSClientConfig:    &tls.Config{ServerName: probeSpeedTestHost},
		DialContext: func(dialCtx context.Context, network, _ string) (net.Conn, error) {
			return outbound.DialContext(
				dialCtx,
				N.NetworkTCP,
				M.ParseSocksaddr(probeSpeedTestHost+":443"),
			)
		},
	}
	defer transport.CloseIdleConnections()
	client := &http.Client{Transport: transport}

	url := fmt.Sprintf("https://%s/__down?bytes=%d", probeSpeedTestHost, size)
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, fmt.Errorf("NATIVE_SPEED_LOCAL_ERROR: create request: %w", err)
	}
	request = request.WithContext(httptrace.WithClientTrace(request.Context(), trace))

	response, err := client.Do(request)
	if err != nil {
		result.TTFBMillis = time.Since(requestStarted).Milliseconds()
		result.Error = err.Error()
		return result, nil
	}
	defer response.Body.Close()
	result.StatusCode = int32(response.StatusCode)
	firstByteMu.Lock()
	firstByteAt := firstResponseByte
	firstByteMu.Unlock()
	if firstByteAt.IsZero() {
		firstByteAt = time.Now()
	}
	result.TTFBMillis = firstByteAt.Sub(requestStarted).Milliseconds()
	if response.StatusCode != http.StatusOK {
		result.Error = fmt.Sprintf("HTTP %d", response.StatusCode)
		return result, nil
	}

	buffer := make([]byte, probeSpeedReadBufferSize)
	var moved int64
	var warmupBytes int64
	var warmupEndedAt time.Time
	for {
		count, readErr := response.Body.Read(buffer)
		if count > 0 {
			moved += int64(count)
			now := time.Now()
			if warmupEndedAt.IsZero() &&
				(moved >= size/probeSpeedWarmupShare ||
					now.Sub(firstByteAt) >= probeSpeedWarmupDuration) {
				warmupBytes = moved
				warmupEndedAt = now
			}
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			result.Error = readErr.Error()
			break
		}
	}

	finishedAt := time.Now()
	result.BytesRead = moved
	result.WarmupBytes = warmupBytes

	countedBytes := moved
	countedStartedAt := firstByteAt
	if !warmupEndedAt.IsZero() &&
		finishedAt.After(warmupEndedAt) &&
		moved-warmupBytes >= moved/2 {
		countedBytes = moved - warmupBytes
		countedStartedAt = warmupEndedAt
	}
	if countedStartedAt.IsZero() {
		countedStartedAt = requestStarted
	}
	elapsed := finishedAt.Sub(countedStartedAt)
	result.CountedBytes = countedBytes
	result.TransferMillis = elapsed.Milliseconds()
	if countedBytes > 0 && elapsed > 0 {
		// Hiddify returns an integer byte/second rate.
		result.SpeedBytesPerSecond = float64(int64(float64(countedBytes) / elapsed.Seconds()))
	}
	if moved == 0 && result.Error == "" {
		result.Error = "empty response body"
	} else if result.Error == "" && (countedBytes <= 0 || elapsed <= 0) {
		result.Error = "no timing"
	}
	result.Complete = result.Error == "" && moved > 0 && result.SpeedBytesPerSecond > 0
	return result, nil
}
