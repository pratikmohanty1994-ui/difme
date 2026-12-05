package wire

import (
	"bytes"
	"testing"

	"github.com/moov-io/iso8583"
)

// Field 70 (network management code) and the whole PIN block (field 52) survive the frame.
func TestNetworkManagementCodeRoundTrip(t *testing.T) {
	m := iso8583.NewMessage(Spec)
	m.MTI("0800")
	_ = m.Field(11, "000001")
	_ = m.Field(52, "0412AC89ABCDEF67")
	if err := m.Field(70, "161"); err != nil {
		t.Fatal(err)
	}
	var b bytes.Buffer
	if err := Write(&b, m); err != nil {
		t.Fatal(err)
	}
	r, err := Read(&b)
	if err != nil || Get(r, 70) != "161" || Get(r, 11) != "000001" || Get(r, 52) != "0412AC89ABCDEF67" {
		t.Fatalf("field 70 %q, err %v", Get(r, 70), err)
	}
}
