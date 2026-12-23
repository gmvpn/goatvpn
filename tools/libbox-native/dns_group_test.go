package transport

import (
	"context"
	"net"
	"net/netip"
	"testing"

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
}
