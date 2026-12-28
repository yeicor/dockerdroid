package main

import (
	"context"
	"fmt"
	"log"
	"os"
	"strings"
	"time"
)

const containerCIDR = "172.16.0.0/12"

func networkWatchdog(ctx context.Context) {
	last := ""
	ticker := time.NewTicker(4 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			table := activeUpstreamTable()
			if table != "" && table != last {
				if err := applyPolicyRules(table); err != nil {
					log.Printf("warning: update policy routing for %s: %v", table, err)
				} else {
					last = table
					log.Printf("policy routing uses upstream table %s", table)
				}
			}
		}
	}
}

func activeUpstreamTable() string {
	out, err := runCommand(4*time.Second, "ip", "route", "get", "1.1.1.1")
	if err != nil {
		return ""
	}
	fields := strings.Fields(out)
	var dev, table string
	for i := 0; i+1 < len(fields); i++ {
		switch fields[i] {
		case "dev":
			dev = fields[i+1]
		case "table":
			table = fields[i+1]
		}
	}
	if table == "" {
		table = dev
	}
	if table == "" {
		return "main"
	}
	return table
}

func deletePrefRules(pref string) {
	for i := 0; i < 32; i++ {
		if _, err := runCommand(3*time.Second, "ip", "rule", "del", "pref", pref); err != nil {
			return
		}
	}
}

func applyPolicyRules(table string) error {
	if table == "" {
		table = "main"
	}
	// Remove old DockerDroid rules (including a previous upstream interface)
	// before installing the current upstream table. Android's default rule at
	// priority 32000 drops unmarked forwarded traffic, so packets to/from the
	// container ranges need explicit lookups before it.
	deletePrefRules("8900")
	deletePrefRules("9000")
	if out, err := runCommand(3*time.Second, "ip", "rule", "add", "pref", "8900", "to", containerCIDR, "lookup", "main"); err != nil {
		return fmt.Errorf("ip rule add to: %v: %s", err, out)
	}
	if out, err := runCommand(3*time.Second, "ip", "rule", "add", "pref", "9000", "from", containerCIDR, "lookup", table); err != nil {
		return fmt.Errorf("ip rule add from: %v: %s", err, out)
	}
	return nil
}

func ensureIptablesRule(table, chain string, args ...string) {
	check := append([]string{"-t", table, "-C", chain}, args...)
	if _, err := runCommand(3*time.Second, "iptables", check...); err == nil {
		return
	}
	insert := append([]string{"-t", table, "-I", chain, "1"}, args...)
	if out, err := runCommand(3*time.Second, "iptables", insert...); err != nil {
		log.Printf("warning: iptables %s %s %v: %v (%s)", table, chain, args, err, out)
	}
}

func deleteIptablesRule(table string, args ...string) {
	del := append([]string{"-t", table, "-D"}, args...)
	if _, err := runCommand(3*time.Second, "iptables", del...); err != nil {
		// Try a few times in case duplicate rules were manually added while
		// debugging previous runs.
		for i := 0; i < 4; i++ {
			if _, err := runCommand(3*time.Second, "iptables", del...); err != nil {
				break
			}
		}
	}
}

func ensureIptables() {
	// Android's libnetd uses addrtype which this kernel's iptables lacks, so
	// dockerd runs with --iptables=false and DockerDroid installs the minimal
	// forwarding/NAT rules itself. Published ports use Docker's userland
	// docker-proxy listener, which needs no DNAT rule.
	ensureIptablesRule("nat", "POSTROUTING", "-s", containerCIDR, "!", "-d", containerCIDR, "-j", "MASQUERADE")
	ensureIptablesRule("filter", "FORWARD", "-s", containerCIDR, "-j", "ACCEPT")
	ensureIptablesRule("filter", "FORWARD", "-d", containerCIDR, "-j", "ACCEPT")
	ensureIptablesRule("nat", "PREROUTING", "-d", containerCIDR, "-j", "ACCEPT")
}

func cleanupIptables() {
	deleteIptablesRule("nat", "POSTROUTING", "-s", containerCIDR, "!", "-d", containerCIDR, "-j", "MASQUERADE")
	deleteIptablesRule("filter", "FORWARD", "-s", containerCIDR, "-j", "ACCEPT")
	deleteIptablesRule("filter", "FORWARD", "-d", containerCIDR, "-j", "ACCEPT")
	deleteIptablesRule("nat", "PREROUTING", "-d", containerCIDR, "-j", "ACCEPT")
}

func setupNetworkRules() error {
	_ = os.WriteFile("/proc/sys/net/ipv4/ip_forward", []byte("1\n"), 0o644)
	ensureIptables()
	table := activeUpstreamTable()
	if table == "" {
		table = "main"
	}
	if err := applyPolicyRules(table); err != nil {
		return err
	}
	log.Printf("network ready: bridge docker0, MASQUERADE, upstream table %s", table)
	return nil
}

func cleanupNetworkRules() {
	deletePrefRules("8900")
	deletePrefRules("9000")
	cleanupIptables()
	// dockerd with --iptables=false leaves the bridge device behind on exit;
	// remove it after all containers and the daemon have stopped so the host
	// network returns to its original state. A fresh start recreates docker0.
	if _, err := runCommand(3*time.Second, "ip", "link", "del", "docker0"); err != nil {
		log.Printf("warning: delete docker0: %v", err)
	}
}
