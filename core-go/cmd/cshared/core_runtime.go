package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"sync"
	"time"

	"avtoshield-core/pkg/dpi"
	"avtoshield-core/pkg/engine"
	"avtoshield-core/pkg/probe"
	"avtoshield-core/pkg/protocol"
	"avtoshield-core/pkg/sharing"
	"avtoshield-core/pkg/tun"
	_ "avtoshield-core/pkg/xray"
)

const CoreVersion = "1.0.0"

// Runtime owns the live ProxyEngine, DPI StrategyStore, and TUN Stack.
type Runtime struct {
	mu       sync.Mutex
	eng      engine.ProxyEngine
	tunStack *tun.Stack
	proxy    *sharing.Proxy
	guests   [2]*sharing.Guest
	dpiStore *dpi.StrategyStore
	netID    string
}

func NewRuntime() *Runtime {
	return &Runtime{
		dpiStore: dpi.NewStrategyStore(),
		netID:    "default",
	}
}

func (rt *Runtime) Handle(rawCmd []byte) []byte {
	var cmd protocol.Command
	if err := json.Unmarshal(rawCmd, &cmd); err != nil {
		return marshalErr(fmt.Errorf("invalid command json: %w", err))
	}

	switch cmd.Cmd {
	case "version":
		return marshalOK(map[string]any{
			"version": CoreVersion,
			"engines": engine.RegisteredNames(),
		})

	case "start_engine":
		var p struct {
			Engine string `json:"engine"`
		}
		_ = json.Unmarshal(cmd.Payload, &p)
		if p.Engine == "" {
			p.Engine = "xray"
		}
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.eng != nil {
			_ = rt.eng.Stop()
		}
		eng, err := engine.Create(p.Engine)
		if err != nil {
			return marshalErr(err)
		}
		if err := eng.Start(); err != nil {
			return marshalErr(err)
		}
		rt.eng = eng
		return marshalOK(map[string]any{"engine": eng.Name()})

	case "stop_engine":
		rt.mu.Lock()
		for i, g := range rt.guests {
			g.Close()
			rt.guests[i] = nil
		}
		rt.proxy.Close()
		rt.proxy = nil
		st := rt.tunStack
		rt.tunStack = nil
		net.DefaultResolver = &net.Resolver{}
		eng := rt.eng
		rt.eng = nil
		rt.mu.Unlock()
		if st != nil {
			_ = st.Close()
		}
		if eng != nil {
			_ = eng.Stop()
		}
		return marshalOK(map[string]any{"stopped": true})

	case "upsert_server":
		var p struct {
			Key      string          `json:"key"`
			Outbound json.RawMessage `json:"outbound"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalErr(fmt.Errorf("engine not started"))
		}
		if err := eng.UpsertServer(p.Key, p.Outbound); err != nil {
			return marshalErr(err)
		}
		return marshalOK(map[string]any{"key": p.Key})

	case "remove_server":
		var p struct {
			Key string `json:"key"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalErr(fmt.Errorf("engine not started"))
		}
		if err := eng.RemoveServer(p.Key); err != nil {
			return marshalErr(err)
		}
		return marshalOK(map[string]any{"removed": p.Key})

	case "loaded_servers":
		rt.mu.Lock()
		eng := rt.eng
		rt.mu.Unlock()
		if eng == nil {
			return marshalOK([]string{})
		}
		return marshalOK(eng.LoadedServers())

	case "start_tun":
		var p struct {
			TunFD         int                  `json:"tunFd"`
			MTU           uint32               `json:"mtu"`
			LocalDNS      string               `json:"localDns"`
			RemoteDNS     string               `json:"remoteDns"`
			NetworkID     string               `json:"networkId"`
			SplitDNS      bool                 `json:"splitDns"`
			Mode          protocol.NetworkMode `json:"mode"`
			DefaultVpnKey string               `json:"defaultVpnKey"`
			HasIPv6       bool                 `json:"hasIpv6"`
			RootMode      bool                 `json:"rootMode"`
			OwnHosts      []string             `json:"ownHosts"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.tunStack != nil {
			_ = rt.tunStack.Close()
			rt.tunStack = nil
		}
		if p.NetworkID != "" {
			rt.netID = p.NetworkID
		}
		st, err := tun.NewStack(tun.Config{
			TunFD:       p.TunFD,
			MTU:         p.MTU,
			LocalDNS:    p.LocalDNS,
			RemoteDNS:   p.RemoteDNS,
			NetworkID:   rt.netID,
			NetworkMode: p.Mode,
			HasIPv6:     p.HasIPv6, SplitDNS: p.SplitDNS, DefaultKey: p.DefaultVpnKey,
			RootMode: p.RootMode, OwnHosts: p.OwnHosts,
		}, rt.eng, rt.dpiStore)
		if err != nil {
			return marshalErr(err)
		}
		rt.tunStack = st
		if p.RootMode {
			net.DefaultResolver = st.OwnResolver()
		}
		return marshalOK(map[string]any{"started": true})

	case "update_tun":
		var p struct {
			SplitDNS      bool                 `json:"splitDns"`
			Mode          protocol.NetworkMode `json:"mode"`
			NetworkID     string               `json:"networkId"`
			LocalDNS      string               `json:"localDns"`
			RemoteDNS     string               `json:"remoteDns"`
			DefaultVpnKey string               `json:"defaultVpnKey"`
			HasIPv6       *bool                `json:"hasIpv6"`
			Standby       []string             `json:"standby"`
			Dropped       []string             `json:"dropped"`
			OwnHosts      []string             `json:"ownHosts"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		if p.NetworkID != "" {
			rt.netID = p.NetworkID
		}
		st := rt.tunStack
		rt.mu.Unlock()
		if st != nil {
			st.SetOwnHosts(p.OwnHosts)
			st.UpdateConfig(p.Mode, p.NetworkID, p.LocalDNS, p.RemoteDNS, p.DefaultVpnKey, p.HasIPv6, p.SplitDNS, p.Standby, p.Dropped)
		}
		return marshalOK(map[string]any{"updated": true})

	case "open_ports":
		var p struct {
			Hosts     []string `json:"hosts"`
			Ports     []int    `json:"ports"`
			TimeoutMs int      `json:"timeoutMs"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil || len(p.Hosts) != len(p.Ports) {
			return marshalErr(fmt.Errorf("invalid addresses"))
		}
		return marshalOK(probe.OpenPorts(p.Hosts, p.Ports, time.Duration(p.TimeoutMs)*time.Millisecond))

	case "last_answer":
		var p struct {
			Key string `json:"key"`
		}
		_ = json.Unmarshal(cmd.Payload, &p)
		rt.mu.Lock()
		st := rt.tunStack
		rt.mu.Unlock()
		if st == nil {
			return marshalOK(-1)
		}
		return marshalOK(st.LastAnswerMs(p.Key))

	case "guest_stats":
		rt.mu.Lock()
		defer rt.mu.Unlock()
		stats := make([]map[string]uint64, 2)
		for i, g := range rt.guests {
			if g != nil {
				stats[i] = g.Stats()
			}
		}
		return marshalOK(stats)
	case "gateway":
		var cfg struct {
			Address string
			Keys    []string
			Seeds   [][]byte
		}
		if err := json.Unmarshal(cmd.Payload, &cfg); err != nil || len(cfg.Seeds) != 4 {
			return marshalErr(fmt.Errorf("invalid guest settings"))
		}
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.tunStack == nil {
			return marshalErr(fmt.Errorf("VPN is offline"))
		}
		rt.proxy.Close()
		rt.proxy = nil
		for i, g := range rt.guests {
			g.Close()
			rt.guests[i] = nil
		}
		for i := range rt.guests {
			guest, err := sharing.OpenGuest(cfg.Address, i, cfg.Seeds[i*2], cfg.Seeds[i*2+1], cfg.Keys, rt.eng)
			if err != nil {
				for j, g := range rt.guests {
					g.Close()
					rt.guests[j] = nil
				}
				return marshalErr(err)
			}
			rt.guests[i] = guest
		}
		return marshalOK([]string{rt.guests[0].Profile, rt.guests[1].Profile})
	case "share", "unshare":
		rt.mu.Lock()
		defer rt.mu.Unlock()
		for i, g := range rt.guests {
			g.Close()
			rt.guests[i] = nil
		}
		rt.proxy.Close()
		rt.proxy = nil
		if cmd.Cmd == "share" {
			var cfg sharing.Config
			if err := json.Unmarshal(cmd.Payload, &cfg); err != nil {
				return marshalErr(err)
			}
			if rt.tunStack == nil {
				return marshalErr(fmt.Errorf("VPN is offline"))
			}
			p, err := sharing.Start(cfg, rt.eng)
			if err != nil {
				return marshalErr(err)
			}
			rt.proxy = p
		}
		return marshalOK(nil)
	case "traffic":
		rt.mu.Lock()
		st := rt.tunStack
		rt.mu.Unlock()
		if st == nil {
			return marshalOK(nil)
		}
		return marshalOK(st.Traffic())
	case "stop_tun":
		rt.mu.Lock()
		for i, g := range rt.guests {
			g.Close()
			rt.guests[i] = nil
		}
		rt.proxy.Close()
		rt.proxy = nil
		st := rt.tunStack
		rt.tunStack = nil
		net.DefaultResolver = &net.Resolver{}
		rt.mu.Unlock()
		if st != nil {
			_ = st.Close()
		}
		return marshalOK(map[string]any{"stopped": true})

	case "probe_url":
		var req protocol.ProbeRequest
		if err := json.Unmarshal(cmd.Payload, &req); err != nil {
			return marshalErr(err)
		}
		rt.mu.Lock()
		eng := rt.eng
		netID := rt.netID
		rt.mu.Unlock()
		ctx, cancel := context.WithTimeout(context.Background(), time.Duration(req.TimeoutMs+2000)*time.Millisecond)
		defer cancel()
		res := probe.ProbeURL(ctx, eng, rt.dpiStore, netID, req)
		return marshalOK(res)

	case "autotune_dpi":
		var req protocol.AutoTuneRequest
		if err := json.Unmarshal(cmd.Payload, &req); err != nil {
			return marshalErr(err)
		}
		if req.NetworkID == "" {
			rt.mu.Lock()
			req.NetworkID = rt.netID
			rt.mu.Unlock()
		}
		ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
		defer cancel()
		res := dpi.AutoTuneDomain(ctx, rt.dpiStore, req)
		return marshalOK(res)

	case "set_dpi_strategy":
		var p struct {
			NetworkID string `json:"networkId"`
			Domain    string `json:"domain"`
			Strategy  string `json:"strategy"`
		}
		if err := json.Unmarshal(cmd.Payload, &p); err != nil {
			return marshalErr(err)
		}
		rt.dpiStore.Set(p.NetworkID, p.Domain, p.Strategy)
		return marshalOK(map[string]any{"saved": true})

	case "get_dpi_strategies":
		return marshalOK(rt.dpiStore.Snapshot())

	case "list_dpi_presets":
		names := make([]string, 0, len(dpi.DefaultStrategies))
		for _, s := range dpi.DefaultStrategies {
			names = append(names, s.Name)
		}
		return marshalOK(names)

	default:
		return marshalErr(fmt.Errorf("unknown cmd: %s", cmd.Cmd))
	}
}

func marshalOK(v any) []byte {
	data, _ := json.Marshal(v)
	resp, _ := json.Marshal(protocol.Response{OK: true, Data: data})
	return resp
}

func marshalErr(err error) []byte {
	resp, _ := json.Marshal(protocol.Response{OK: false, Error: err.Error()})
	return resp
}
