package transport

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"time"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
)

const (
	defaultGroupErrorTTL = time.Minute
	defaultGroupWinTTL = 10 * time.Minute
	defaultGroupMemberFloor = 2 * time.Second
	defaultGroupQueryTimeout = 5 * time.Second
)

var _ adapter.DNSTransport = (*GroupTransport)(nil)

func RegisterGroup(registry *dns.TransportRegistry) {
	dns.RegisterTransport[option.GroupDNSServerOptions](registry, C.DNSTypeGroup, NewGroup)
}

type GroupTransport struct {
	dns.TransportAdapter
	ctx context.Context
	logger log.ContextLogger
	serverTags []string
	mode string
	ignoreRanges []netip.Prefix
	errorTTL time.Duration
	winTTL time.Duration
	memberTimeout time.Duration

	access sync.Mutex
	failedUntil map[string]time.Time
	current string
	currentUntil time.Time
}

func NewGroup(ctx context.Context, logger log.ContextLogger, tag string, options option.GroupDNSServerOptions) (adapter.DNSTransport, error) {
	if len(options.Servers) == 0 {
		return nil, E.New("DNS group requires at least one server")
	}
	mode := options.Mode
	if mode == "" {
		mode = C.DNSGroupModeParallel
	}
	switch mode {
	case C.DNSGroupModeParallel, C.DNSGroupModeSequential, C.DNSGroupModeStable, C.DNSGroupModeFastest:
	default:
		return nil, E.New("unknown DNS group mode: ", mode)
	}
	ignoreRanges := make([]netip.Prefix, 0, len(options.IgnoreRanges))
	for _, prefix := range options.IgnoreRanges {
		value := netip.Prefix(prefix)
		if !value.IsValid() {
			return nil, E.New("invalid DNS group ignore range")
		}
		ignoreRanges = append(ignoreRanges, value.Masked())
	}
	errorTTL := time.Duration(options.ErrorTTL)
	if errorTTL <= 0 {
		errorTTL = defaultGroupErrorTTL
	}
	winTTL := time.Duration(options.WinTTL)
	if winTTL <= 0 {
		winTTL = defaultGroupWinTTL
	}
	return &GroupTransport{
		TransportAdapter: dns.NewTransportAdapter(C.DNSTypeGroup, tag, options.Servers),
		ctx: ctx,
		logger: logger,
		serverTags: append([]string(nil), options.Servers...),
		mode: mode,
		ignoreRanges: ignoreRanges,
		errorTTL: errorTTL,
		winTTL: winTTL,
		memberTimeout: time.Duration(options.MemberTimeout),
		failedUntil: make(map[string]time.Time),
	}, nil
}

func (t *GroupTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if stage == adapter.StartStateInitialize {
		scope.Add(t.Close)
		return nil
	}
	if stage != adapter.StartStateStart {
		return nil
	}
	manager := service.FromContext[adapter.DNSTransportManager](t.ctx)
	if manager == nil {
		return E.New("missing DNS transport manager")
	}
	for _, tag := range t.serverTags {
		member, loaded := manager.Transport(tag)
		if !loaded {
			return E.New("DNS group member not found: ", tag)
		}
		if member.Type() == C.DNSTypeGroup || member.Type() == C.DNSTypeFakeIP {
			return E.New("DNS group cannot contain ", member.Type(), " server: ", tag)
		}
	}
	return nil
}

func (t *GroupTransport) Close() error { return nil }

func (t *GroupTransport) Reset() {
	t.access.Lock()
	clear(t.failedUntil)
	t.current = ""
	t.currentUntil = time.Time{}
	t.access.Unlock()
	if t.logger != nil {
		t.logger.DebugContext(t.ctx, "DNS group[", t.Tag(), "] network state reset")
	}
}

func (t *GroupTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	done := make(chan struct{})
	var response *mDNS.Msg
	var exchangeErr error
	t.ExchangeAsync(ctx, message, func(result *mDNS.Msg, err error) {
		response, exchangeErr = result, err
		close(done)
	})
	select {
	case <-done:
		return response, exchangeErr
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

type groupResult struct {
	tag string
	response *mDNS.Msg
	err error
}

type groupOutcome uint8

const (
	groupAccepted groupOutcome = iota
	groupFallback
	groupFailed
)

type groupCollector struct {
	transport *GroupTransport
	fallback *mDNS.Msg
	firstErr error
}

func (c *groupCollector) classify(result groupResult) (*mDNS.Msg, groupOutcome) {
	if result.err != nil {
		if c.firstErr == nil {
			c.firstErr = result.err
		}
		return nil, groupFailed
	}
	if result.response == nil {
		if c.firstErr == nil {
			c.firstErr = E.New("empty DNS response from ", result.tag)
		}
		return nil, groupFailed
	}
	if result.response.Rcode == mDNS.RcodeNameError {
		if c.fallback == nil {
			c.fallback = result.response
		}
		return nil, groupFallback
	}
	if result.response.Rcode != mDNS.RcodeSuccess {
		if c.firstErr == nil {
			c.firstErr = E.New(mDNS.RcodeToString[result.response.Rcode], " from ", result.tag)
		}
		return nil, groupFailed
	}
	filtered, changed := c.transport.filterIgnored(result.response)
	if hasGroupAnswer(filtered) {
		return filtered, groupAccepted
	}
	if changed {
		if c.firstErr == nil {
			c.firstErr = E.New("DNS answer from ", result.tag, " contained only ignored addresses")
		}
		return nil, groupFailed
	}
	if c.fallback == nil {
		c.fallback = filtered
	}
	return nil, groupFallback
}

func (c *groupCollector) finish() (*mDNS.Msg, error) {
	if c.fallback != nil {
		return c.fallback, nil
	}
	if c.firstErr != nil {
		return nil, c.firstErr
	}
	return nil, E.New("all DNS group members failed")
}

func hasGroupAnswer(response *mDNS.Msg) bool {
	if response == nil || len(response.Answer) == 0 {
		return false
	}
	if len(response.Question) == 0 {
		return true
	}
	switch response.Question[0].Qtype {
	case mDNS.TypeA, mDNS.TypeAAAA:
		for _, record := range response.Answer {
			switch record.(type) {
			case *mDNS.A, *mDNS.AAAA:
				return true
			}
		}
		return false
	default:
		return true
	}
}

func (t *GroupTransport) filterIgnored(message *mDNS.Msg) (*mDNS.Msg, bool) {
	if message == nil || len(t.ignoreRanges) == 0 || len(message.Answer) == 0 {
		return message, false
	}
	answers := make([]mDNS.RR, 0, len(message.Answer))
	for _, record := range message.Answer {
		ignored := false
		switch answer := record.(type) {
		case *mDNS.A:
			ignored = t.isIgnored(answer.A)
		case *mDNS.AAAA:
			ignored = t.isIgnored(answer.AAAA)
		}
		if !ignored {
			answers = append(answers, record)
		}
	}
	if len(answers) == len(message.Answer) {
		return message, false
	}
	filtered := message.Copy()
	filtered.Answer = answers
	return filtered, true
}

func (t *GroupTransport) isIgnored(ip net.IP) bool {
	address, ok := netip.AddrFromSlice(ip)
	if !ok {
		return true
	}
	address = address.Unmap()
	for _, prefix := range t.ignoreRanges {
		if prefix.Contains(address) {
			return true
		}
	}
	return false
}

func (t *GroupTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	manager := service.FromContext[adapter.DNSTransportManager](t.ctx)
	if manager == nil {
		callback(nil, E.New("missing DNS transport manager"))
		return
	}
	switch t.mode {
	case C.DNSGroupModeSequential:
		go t.exchangeSequential(ctx, manager, message, callback)
	case C.DNSGroupModeStable, C.DNSGroupModeFastest:
		go t.exchangeAdaptive(ctx, manager, message, callback)
	default:
		t.exchangeParallel(ctx, manager, message, callback)
	}
}

func (t *GroupTransport) exchangeOne(ctx context.Context, manager adapter.DNSTransportManager, tag string, message *mDNS.Msg) groupResult {
	member, loaded := manager.Transport(tag)
	if !loaded {
		return groupResult{tag: tag, err: E.New("DNS server not found: ", tag)}
	}
	resultChannel := make(chan groupResult, 1)
	member.ExchangeAsync(adapter.OverrideContext(ctx), message.Copy(), func(response *mDNS.Msg, err error) {
		resultChannel <- groupResult{tag: tag, response: response, err: err}
	})
	select {
	case result := <-resultChannel:
		return result
	case <-ctx.Done():
		return groupResult{tag: tag, err: ctx.Err()}
	}
}

func (t *GroupTransport) exchangeSequential(ctx context.Context, manager adapter.DNSTransportManager, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	healthy, recentlyFailed := t.orderedMembers()
	order := append(healthy, recentlyFailed...)
	collector := &groupCollector{transport: t}
	for index, tag := range order {
		if ctx.Err() != nil {
			break
		}
		timeout := t.memberTimeout
		if timeout <= 0 {
			remaining := defaultGroupQueryTimeout
			if deadline, ok := ctx.Deadline(); ok {
				remaining = time.Until(deadline)
			}
			left := len(order) - index
			timeout = max(remaining/time.Duration(max(left, 1)), defaultGroupMemberFloor)
		}
		remaining := defaultGroupQueryTimeout
		if deadline, ok := ctx.Deadline(); ok {
			remaining = time.Until(deadline)
		}
		timeout = min(timeout, remaining)
		if timeout <= 0 {
			break
		}
		memberContext, cancel := context.WithTimeout(ctx, timeout)
		result := t.exchangeOne(memberContext, manager, tag, message)
		cancel()
		response, outcome := collector.classify(result)
		switch outcome {
		case groupAccepted:
			t.recordSuccess(tag, false)
			callback(response, nil)
			return
		case groupFailed:
			if ctx.Err() == nil {
				t.recordFailure(tag)
			}
		}
	}
	if ctx.Err() != nil && collector.fallback == nil {
		callback(nil, ctx.Err())
		return
	}
	callback(collector.finish())
}

func (t *GroupTransport) exchangeParallel(ctx context.Context, manager adapter.DNSTransportManager, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	t.raceWithCollector(ctx, manager, message, t.serverTags, &groupCollector{transport: t}, callback, false)
}

func (t *GroupTransport) exchangeAdaptive(ctx context.Context, manager adapter.DNSTransportManager, message *mDNS.Msg, callback func(*mDNS.Msg, error)) {
	preferred, shouldTryFirst := t.preferredMember()
	var collector groupCollector
	collector.transport = t
	if shouldTryFirst {
		remaining := defaultGroupQueryTimeout
		if deadline, ok := ctx.Deadline(); ok {
			remaining = time.Until(deadline)
		}
		firstTimeout := remaining / 2
		if firstTimeout > 0 {
			firstContext, cancel := context.WithTimeout(ctx, firstTimeout)
			result := t.exchangeOne(firstContext, manager, preferred, message)
			cancel()
			response, outcome := collector.classify(result)
			if outcome == groupAccepted {
				t.recordSuccess(preferred, t.mode == C.DNSGroupModeFastest)
				callback(response, nil)
				return
			}
			if outcome == groupFailed && ctx.Err() == nil {
				t.recordFailure(preferred)
			}
		}
	}
	candidates := t.healthyMembers(preferred)
	if len(candidates) == 0 {
		candidates = t.serverTags
	}
	if len(candidates) == 0 {
		callback(collector.finish())
		return
	}
	t.raceWithCollector(ctx, manager, message, candidates, &collector, callback, true)
}

func (t *GroupTransport) raceWithCollector(ctx context.Context, manager adapter.DNSTransportManager, message *mDNS.Msg, tags []string, collector *groupCollector, callback func(*mDNS.Msg, error), electWinner bool) {
	if len(tags) == 0 {
		callback(collector.finish())
		return
	}
	raceContext, cancel := context.WithCancel(ctx)
	results := make(chan groupResult, len(tags))
	for _, tag := range tags {
		go func(memberTag string) {
			results <- t.exchangeOne(raceContext, manager, memberTag, message)
		}(tag)
	}
	for range tags {
		select {
		case <-ctx.Done():
			cancel()
			if collector.fallback != nil {
				callback(collector.fallback, nil)
			} else {
				callback(nil, ctx.Err())
			}
			return
		case result := <-results:
			response, outcome := collector.classify(result)
			switch outcome {
			case groupAccepted:
				cancel()
				t.recordSuccess(result.tag, electWinner || t.mode == C.DNSGroupModeFastest)
				callback(response, nil)
				return
			case groupFailed:
				if ctx.Err() == nil {
					t.recordFailure(result.tag)
				}
			}
		}
	}
	cancel()
	callback(collector.finish())
}

func (t *GroupTransport) orderedMembers() ([]string, []string) {
	t.access.Lock()
	defer t.access.Unlock()
	now := time.Now()
	var healthy, failed []string
	for _, tag := range t.serverTags {
		if until := t.failedUntil[tag]; now.Before(until) {
			failed = append(failed, tag)
		} else {
			delete(t.failedUntil, tag)
			healthy = append(healthy, tag)
		}
	}
	// Hiddify's sequential remote group remembers the resolver that answered
	// and moves it to the front, while still retaining every other member as
	// a fallback. Expire that preference after the same win TTL as the group.
	if t.current != "" && now.Before(t.currentUntil) {
		for index, tag := range healthy {
			if tag == t.current {
				healthy = append([]string{tag}, append(healthy[:index], healthy[index+1:]...)...)
				break
			}
		}
	} else if t.current != "" {
		t.current = ""
		t.currentUntil = time.Time{}
	}
	if len(healthy) == 0 {
		return append([]string(nil), t.serverTags...), nil
	}
	return healthy, failed
}

func (t *GroupTransport) healthyMembers(exclude string) []string {
	t.access.Lock()
	defer t.access.Unlock()
	now := time.Now()
	var healthy []string
	for _, tag := range t.serverTags {
		if tag == exclude {
			continue
		}
		if until := t.failedUntil[tag]; !now.Before(until) {
			delete(t.failedUntil, tag)
			healthy = append(healthy, tag)
		}
	}
	return healthy
}

func (t *GroupTransport) preferredMember() (string, bool) {
	t.access.Lock()
	defer t.access.Unlock()
	if t.current == "" {
		return "", false
	}
	now := time.Now()
	if until := t.failedUntil[t.current]; now.Before(until) {
		t.current = ""
		t.currentUntil = time.Time{}
		return "", false
	}
	if t.mode == C.DNSGroupModeFastest && !now.Before(t.currentUntil) {
		return "", false
	}
	return t.current, true
}

func (t *GroupTransport) recordSuccess(tag string, elect bool) {
	t.access.Lock()
	delete(t.failedUntil, tag)
	if elect {
		t.current = tag
		t.currentUntil = time.Now().Add(t.winTTL)
	} else if t.mode == C.DNSGroupModeStable || t.mode == C.DNSGroupModeSequential {
		t.current = tag
		t.currentUntil = time.Now().Add(t.winTTL)
	}
	t.access.Unlock()
	if t.logger != nil {
		t.logger.DebugContext(t.ctx, "DNS group[", t.Tag(), "] selected resolver ", tag, " mode=", t.mode)
	}
}

func (t *GroupTransport) recordFailure(tag string) {
	t.access.Lock()
	t.failedUntil[tag] = time.Now().Add(t.errorTTL)
	if t.current == tag {
		t.current = ""
		t.currentUntil = time.Time{}
	}
	t.access.Unlock()
	if t.logger != nil {
		t.logger.DebugContext(t.ctx, "DNS group[", t.Tag(), "] resolver ", tag, " failed or returned an unusable answer; skip for ", t.errorTTL)
	}
}
