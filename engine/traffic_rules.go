package main

import (
	"errors"
	"strconv"
	"strings"
	"time"
)

type trafficCondition struct {
	TrafficMetric  string `json:"trafficMetric,omitempty"`
	TrafficLimit   string `json:"trafficLimit,omitempty"`
	TrafficWindow  string `json:"trafficWindow,omitempty"`
	TrafficNetwork string `json:"trafficNetwork,omitempty"`
	BudgetID       string `json:"budgetId,omitempty"`
	threshold      int64
}

func (c trafficCondition) present() bool { return c.BudgetID != "" || c.TrafficMetric != "" }

func validTrafficNetwork(network string) bool {
	return network == "" || network == "wifi" || network == "mobile" || network == "metered"
}

func matchesTrafficNetwork(scope string, n network) bool {
	return scope == "" || scope == n.Network || scope == "metered" && n.Metered != nil && *n.Metered
}

func (c *trafficCondition) validateTraffic() error {
	if c.TrafficMetric == "" && c.TrafficLimit == "" && c.TrafficWindow == "" && c.TrafficNetwork == "" {
		return nil
	}
	switch c.TrafficMetric {
	case "connections", "upload", "download", "bytes":
	default:
		return errors.New("Choose what to count for this rule")
	}
	limit, err := strconv.ParseInt(c.TrafficLimit, 10, 64)
	if err != nil || limit <= 0 || !validTrafficNetwork(c.TrafficNetwork) || windowDuration(c.TrafficWindow) == 0 {
		return errors.New("Choose a valid traffic threshold, network and time period")
	}
	c.threshold = limit
	return nil
}

type dataBudget struct {
	ID, Name, Apps, AppGroup, Network, Route, Period, Reset string
	Day, Warn                                               int
	Limit                                                   int64
	Block, Enabled                                          bool
	apps                                                    map[string]bool
}

func (b *dataBudget) matchesApp(app string) bool {
	return len(b.apps) == 0 || b.apps[app] || app == "" && b.apps["?"]
}

func (b *dataBudget) matchesRoute(c connection) bool {
	return c.matchesTrafficRoute(b.Route)
}

func (pr *profile) compileBudgets() error {
	pr.budgetIndex = nil
	pr.watches = nil
	if len(pr.Budgets) == 0 {
		return nil
	}
	pr.budgetIndex = make(map[string]*dataBudget)
	for i := range pr.Budgets {
		b := &pr.Budgets[i]
		if !validID.MatchString(b.ID) || pr.budgetIndex[b.ID] != nil || strings.TrimSpace(b.Name) == "" ||
			b.Reset != "" && !validID.MatchString(b.Reset) || b.Limit <= 0 || b.Warn < 0 || b.Warn > 99 || !validTrafficNetwork(b.Network) ||
			!validTrafficRoute(b.Route) {
			return errors.New("Invalid data budget")
		}
		if !(b.Period == "day" || b.Period == "week" && b.Day >= 1 && b.Day <= 7 || b.Period == "month" && b.Day >= 1 && b.Day <= 31) {
			return errors.New("Choose a valid budget reset date")
		}
		b.apps = nil
		if b.AppGroup != "" {
			b.apps = pr.shared.apps[b.AppGroup]
			if b.Apps != "" || b.apps == nil {
				return errors.New("Choose an existing budget app group")
			}
		} else if b.Apps != "" {
			b.apps = make(map[string]bool)
			for _, app := range pieces(b.Apps) {
				b.apps[app] = true
			}
			if len(b.apps) == 0 {
				return errors.New("Choose apps for the budget")
			}
		}
		pr.budgetIndex[b.ID] = b
	}
	return nil
}

type usageWindow struct{ Window, Network string }

func (c trafficCondition) window() usageWindow { return usageWindow{c.TrafficWindow, c.TrafficNetwork} }

// Only collect the requested windows and app scopes. Rules sharing a window
// read the same observations even when their destinations or actions differ.
func (pr *profile) watchTraffic(r *rule) {
	if r.TrafficMetric == "" {
		return
	}
	if pr.watches == nil {
		pr.watches = make(map[usageWindow]map[string]bool)
	}
	key := r.trafficCondition.window()
	apps, exists := pr.watches[key]
	if exists && apps == nil {
		return
	}
	if r.MatchAnyTarget || len(r.apps) == 0 {
		pr.watches[key] = nil
		return
	}
	if apps == nil {
		apps = make(map[string]bool)
		pr.watches[key] = apps
	}
	for app := range r.apps {
		apps[app] = true
	}
}

type trafficSample struct {
	restricted bool
	profile    string
	values     map[usageWindow]usageBucket
	budgets    map[string]budgetFact
}

type budgetFact struct {
	name           string
	used, limit    int64
	spent, blocked bool
}

func (f budgetFact) write(out map[string]any) {
	out["budgetName"], out["budgetUsed"], out["budgetLimit"], out["budgetSpent"] = eventLabel(f.name), f.used, f.limit, f.spent
	if f.blocked {
		out["budgetBlocked"] = true
	}
}

type trafficEvidence struct {
	rule, metric, network, window string
	value, limit                  int64
	budget                        budgetFact
}

func (e *trafficEvidence) write(out map[string]any) {
	if e == nil {
		return
	}
	if e.metric != "" {
		out["trafficRule"], out["trafficMetric"], out["trafficNetwork"], out["trafficWindow"] = eventLabel(e.rule), e.metric, e.network, e.window
		out["trafficValue"], out["trafficLimit"] = e.value, e.limit
	}
	if e.budget.name != "" {
		e.budget.write(out)
	}
}

func (p *packet) trafficReading(c trafficCondition) (int64, bool) {
	override := p.TrafficValue
	if c.TrafficMetric == "connections" {
		override = p.TrafficConnections
	}
	if override != "" {
		v, err := strconv.ParseInt(override, 10, 64)
		return v, err == nil && v >= 0
	}
	if p.usage == nil || p.App == "" {
		return 0, false
	}
	v, ok := p.usage.values[c.window()]
	switch c.TrafficMetric {
	case "upload":
		return v.up, ok
	case "download":
		return v.down, ok
	case "connections":
		return v.opens, ok
	default:
		return addBytes(v.up, v.down), ok
	}
}

func (p *packet) budgetReading(id string) (budgetFact, bool) {
	var fact budgetFact
	var ok bool
	if p.usage != nil {
		fact, ok = p.usage.budgets[id]
	}
	if p.BudgetSpent != nil && !ok {
		fact.spent = *p.BudgetSpent
		return fact, true
	}
	return fact, ok
}

func (c trafficCondition) matchesTraffic(p *packet) bool {
	if c.TrafficMetric != "" {
		if v, ok := p.trafficReading(c); ok && v < c.threshold {
			return false
		}
	}
	if c.BudgetID != "" {
		if b, ok := p.budgetReading(c.BudgetID); ok && !b.spent {
			return false
		}
	}
	return true
}

func (c trafficCondition) missingTraffic(p *packet) string {
	if c.TrafficMetric != "" {
		if _, ok := p.trafficReading(c); !ok {
			return "App traffic unavailable"
		}
	}
	if c.BudgetID != "" {
		if _, ok := p.budgetReading(c.BudgetID); !ok {
			return "Data budget unavailable"
		}
	}
	return ""
}

func (l *ruleLog) noteTraffic(r *rule, p *packet) {
	if !r.present() {
		return
	}
	if l.usage == nil {
		l.usage = new(trafficEvidence)
	}
	e := l.usage
	if r.TrafficMetric != "" && e.metric == "" {
		e.rule, e.metric, e.window, e.network, e.limit = r.Name, r.TrafficMetric, r.TrafficWindow, r.TrafficNetwork, r.threshold
		e.value, _ = p.trafficReading(r.trafficCondition)
	}
	if r.BudgetID != "" && e.budget.name == "" {
		e.budget, _ = p.budgetReading(r.BudgetID)
		e.budget.blocked = false
	}
}

func windowDuration(window string) time.Duration {
	switch window {
	case "minute":
		return time.Second
	case "hour":
		return time.Minute
	case "day":
		return 15 * time.Minute
	case "today":
		return 24 * time.Hour
	default:
		return 0
	}
}
