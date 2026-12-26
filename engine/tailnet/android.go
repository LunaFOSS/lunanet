//go:build android

package tailnet

// Android denies netlink interface enumeration to regular apps.
import _ "tailscale.com/feature/androidbin"
