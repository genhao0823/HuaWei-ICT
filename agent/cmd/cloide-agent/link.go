package main

import (
	"context"
	"encoding/json"

	"cloide/agent/internal/link"
)

// handleLinkCheck dials the frozen address and reports that outcome. A repeat
// of the same frame dials again; the control plane keeps the first terminal result.
func handleLinkCheck(ctx context.Context, payload []byte, send func(context.Context, string, any) error) error {
	var req struct {
		ID   string `json:"check_id"`
		Host string `json:"host"`
		Port int    `json:"port"`
	}
	if err := json.Unmarshal(payload, &req); err != nil {
		return err
	}
	if send != nil {
		if err := send(ctx, "link.accepted", map[string]string{"check_id": req.ID}); err != nil {
			return err
		}
	}
	reachable, detail := link.Probe(ctx, req.Host, req.Port)
	if send == nil {
		return nil
	}
	body := map[string]any{"check_id": req.ID, "reachable": reachable}
	if detail != "" {
		body["detail"] = detail
	}
	return send(ctx, "link.result", body)
}
