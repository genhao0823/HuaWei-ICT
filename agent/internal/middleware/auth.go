package middleware

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode"
)

// AuthRequest asks a middleware node to verify the application account inside
// a registered instance directory. The node must use the instance's own
// credentials; the server never sends passwords or accepts caller results.
type AuthRequest struct {
	ID           string `json:"check_id"`
	Project      int64  `json:"project_id"`
	Kind         string `json:"kind"`
	InstancePath string `json:"instance_path"`
	Deadline     string `json:"deadline"`
}

type AuthResult struct {
	CheckID       string `json:"check_id"`
	Authenticated bool   `json:"authenticated"`
	Detail        string `json:"detail,omitempty"`
}

func (m *Manager) SetAuthExecutor(execute func(context.Context, AuthRequest) AuthResult) {
	m.mu.Lock()
	m.auth = execute
	m.mu.Unlock()
}

func validateAuthRequest(req AuthRequest) error {
	if !operationID.MatchString(req.ID) || req.Project <= 0 || !cleanAbs(req.InstancePath) {
		return errors.New("invalid middleware auth request")
	}
	switch req.Kind {
	case "postgres", "redis-persistent", "redis-cache", "rabbitmq":
	default:
		return errors.New("invalid middleware auth request")
	}
	if _, err := time.Parse(time.RFC3339, req.Deadline); err != nil {
		return fmt.Errorf("invalid middleware deadline: %w", err)
	}
	return nil
}

// AuthCheck accepts one authentication check without writing the durable
// backup/restore ledger. Results are idempotent and the server expires lost
// checks; a duplicate frame for a running check is ignored.
func (m *Manager) AuthCheck(req AuthRequest) error {
	if err := validateAuthRequest(req); err != nil {
		return err
	}
	deadline, err := time.Parse(time.RFC3339, req.Deadline)
	if err != nil {
		return fmt.Errorf("invalid middleware deadline: %w", err)
	}
	m.mu.Lock()
	if err := m.ctx.Err(); err != nil {
		m.mu.Unlock()
		return err
	}
	if m.auth == nil {
		m.mu.Unlock()
		return errors.New("middleware auth executor unavailable")
	}
	if _, running := m.authRunning[req.ID]; running {
		m.mu.Unlock()
		return nil
	}
	if m.authRunning == nil {
		m.authRunning = make(map[string]struct{})
	}
	m.authRunning[req.ID] = struct{}{}
	execute := m.auth
	m.mu.Unlock()

	ctx, cancel := context.WithDeadline(m.ctx, deadline)
	go func() {
		defer cancel()
		defer func() {
			m.mu.Lock()
			delete(m.authRunning, req.ID)
			m.mu.Unlock()
		}()
		if err := m.emit("middleware.auth_accepted", map[string]string{"check_id": req.ID}); err != nil {
			m.logger.Debug("middleware auth acceptance delivery deferred", "check_id", req.ID)
		}
		result := execute(ctx, req)
		result.CheckID = req.ID
		if result.Authenticated {
			result.Detail = ""
		} else if result.Detail == "" {
			result.Detail = "application authentication failed"
		} else {
			result.Detail = boundedAuthDetail(result.Detail)
		}
		if err := m.emit("middleware.auth_result", result); err != nil {
			m.logger.Debug("middleware auth result delivery deferred", "check_id", req.ID)
		}
	}()
	return nil
}

func boundedAuthDetail(note string) string {
	cleaned := strings.Map(func(r rune) rune {
		if unicode.IsControl(r) {
			return ' '
		}
		return r
	}, note)
	text := strings.Join(strings.Fields(cleaned), " ")
	if text == "" {
		return "application authentication failed"
	}
	runes := []rune(text)
	if len(runes) > 64 {
		return string(runes[:64])
	}
	return text
}
