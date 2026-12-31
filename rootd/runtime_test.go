package main

import (
	"reflect"
	"testing"
)

func TestNormalizeResolvServersDedupesAndTrims(t *testing.T) {
	got := normalizeResolvServers([]string{" 1.1.1.1 ", "", "1.1.1.1", "9.9.9.9"}, nil)
	want := []string{"1.1.1.1", "9.9.9.9"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeResolvServers() = %#v, want %#v", got, want)
	}
}

func TestNormalizeResolvServersFallsBackWhenEmpty(t *testing.T) {
	got := normalizeResolvServers([]string{"", "   "}, func() []string { return []string{"1.1.1.1", "8.8.8.8"} })
	want := []string{"1.1.1.1", "8.8.8.8"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("normalizeResolvServers() fallback = %#v, want %#v", got, want)
	}
}
