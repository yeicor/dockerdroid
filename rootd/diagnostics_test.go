package main

import "testing"

func TestDiagnosticChecksUseWarningsForStockKernelLimitations(t *testing.T) {
	checks := diagnosticChecks("29.10.2", "1.52", "overlay2", "/data/docker", "127.0.0.1:2375", 42)
	seenWarnings := 0
	for _, check := range checks {
		severity, _ := check["severity"].(string)
		ok, _ := check["ok"].(bool)
		name, _ := check["name"].(string)
		switch severity {
		case "ok":
			if !ok {
				t.Fatalf("check %q has severity ok but ok=false", name)
			}
		case "warn":
			seenWarnings++
			if ok {
				t.Fatalf("check %q has severity warn but ok=true", name)
			}
			if detail, _ := check["detail"].(string); detail == "" {
				t.Fatalf("warning check %q is missing detail", name)
			}
		default:
			t.Fatalf("check %q has unexpected severity %q", name, severity)
		}
	}
	if seenWarnings < 2 {
		t.Fatalf("expected stock-kernel limitation warnings, got %d", seenWarnings)
	}
}
