package transport

import (
	"context"
	"net"
	"net/netip"
	"testing"
	"time"

	"github.com/sagernet/sing-box/option"
	mDNS "github.com/miekg/dns"
)

func TestGoatVPNGroupRejectsEmptyMembers(t *testing.T) {
	_, err := NewGroup(context.Background(), nil, "group", option.GroupDNSServerOptions{})
	if err == nil {
		t.Fatal("expected an empty group to be rejected")
	}
}

func TestGoatVPNGroupRejectsUnknownMode(t *testing.T) {
	_, err := NewGroup(context.Background(), nil, "group", option.GroupDNSServerOptions{
		Servers: []string{"cloudflare"},
		Mode: "round-robin",
	})
	if err == nil {
		t.Fatal("expected an unknown mode to be rejected")
	}
}

func TestGoatVPNGroupFiltersPoisonedAddressWithoutMutatingSource(t *testing.T) {
	group := &GroupTransport{
		ignoreRanges: []netip.Prefix{netip.MustParsePrefix("203.0.113.0/24")},
	}
	message := new(mDNS.Msg)
	message.Answer = []mDNS.RR{
		&mDNS.A{
			Hdr: mDNS.RR_Header{Name: "example.com.", Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
			A: net.ParseIP("203.0.113.8"),
		},
		&mDNS.A{
			Hdr: mDNS.RR_Header{Name: "example.com.", Rrtype: mDNS.TypeA, Class: mDNS.ClassINET, Ttl: 60},
			A: net.ParseIP("198.51.100.7"),
		},
	}

	filtered, changed := group.filterIgnored(message)
	if !changed {
		t.Fatal("expected the poisoned answer to be filtered")
	}
	if len(filtered.Answer) != 1 {
		t.Fatalf("expected one safe answer, got %d", len(filtered.Answer))
	}
	if len(message.Answer) != 2 {
		t.Fatal("filtering mutated the original DNS response")
	}
}

func TestGoatVPNGroupTreatsNoDataAsFallback(t *testing.T) {
	response := new(mDNS.Msg)
	response.Rcode = mDNS.RcodeSuccess
	response.Question = []mDNS.Question{{Name: "example.com.", Qtype: mDNS.TypeA, Qclass: mDNS.ClassINET}}
	collector := &groupCollector{transport: &GroupTransport{}}
	_, outcome := collector.classify(groupResult{tag: "first", response: response})
	if outcome != groupFallback {
		t.Fatalf("expected NODATA to be a fallback candidate, got %v", outcome)
	}
	fallback, err := collector.finish()
	if err != nil || fallback == nil || fallback.Rcode != mDNS.RcodeSuccess {
		t.Fatalf("expected the NODATA response to be returned only after all members, got response=%v err=%v", fallback, err)
	}
}

func TestGoatVPNGroupTreatsNXDOMAINAsFallback(t *testing.T) {
	response := new(mDNS.Msg)
	response.Rcode = mDNS.RcodeNameError
	response.Question = []mDNS.Question{{Name: "example.com.", Qtype: mDNS.TypeA, Qclass: mDNS.ClassINET}}
	collector := &groupCollector{transport: &GroupTransport{}}
	_, outcome := collector.classify(groupResult{tag: "first", response: response})
	if outcome != groupFallback {
		t.Fatalf("expected NXDOMAIN to be a fallback candidate, got %v", outcome)
	}
}

func TestGoatVPNGroupTreatsOtherNonSuccessRcodesAsFailure(t *testing.T) {
	response := new(mDNS.Msg)
	response.Rcode = mDNS.RcodeFormatError
	collector := &groupCollector{transport: &GroupTransport{}}
	_, outcome := collector.classify(groupResult{tag: "first", response: response})
	if outcome != groupFailed {
		t.Fatalf("expected FORMERR to be a failed member, got %v", outcome)
	}
}

func TestGoatVPNGroupDoesNotAcceptCnameOnlyForAddressQuery(t *testing.T) {
	message := new(mDNS.Msg)
	message.Question = []mDNS.Question{{Name: "example.com.", Qtype: mDNS.TypeA, Qclass: mDNS.ClassINET}}
	message.Answer = []mDNS.RR{
		&mDNS.CNAME{
			Hdr: mDNS.RR_Header{Name: "example.com.", Rrtype: mDNS.TypeCNAME, Class: mDNS.ClassINET, Ttl: 60},
			Target: "edge.example.net.",
		},
	}
	if hasGroupAnswer(message) {
		t.Fatal("CNAME-only response must not satisfy an A query")
	}

func TestGoatVPNSequentialGroupRemembersSuccessfulResolverFirst(t *testing.T) {
	group := &GroupTransport{
		serverTags: []string{"google", "rethink", "cloudflare"},
		mode: C.DNSGroupModeSequential,
		failedUntil: make(map[string]time.Time),
		winTTL: 10 * time.Minute,
	}
	group.recordSuccess("rethink", false)
	healthy, failed := group.orderedMembers()
	if len(failed) != 0 {
		t.Fatalf("expected no failed members, got %v", failed)
	}
	if len(healthy) != 3 || healthy[0] != "rethink" ||
		healthy[1] != "google" || healthy[2] != "cloudflare" {
		t.Fatalf("expected last successful resolver first with all fallbacks preserved, got %v", healthy)
	}
}

func TestGoatVPNSequentialGroupExpiresSuccessfulResolverPreference(t *testing.T) {
	group := &GroupTransport{
		serverTags: []string{"google", "rethink", "cloudflare"},
		mode: C.DNSGroupModeSequential,
		current: "rethink",
		currentUntil: time.Now().Add(-time.Second),
		failedUntil: make(map[string]time.Time),
	}
	healthy, _ := group.orderedMembers()
	if len(healthy) != 3 || healthy[0] != "google" {
		t.Fatalf("expected original order after preference expiry, got %v", healthy)
	}
	if group.current != "" {
		t.Fatal("expected expired preferred resolver to be cleared")
	}
}
}
