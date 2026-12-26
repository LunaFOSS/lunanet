# Interpreting captures

Start in **Activity → History**. A DNS event records a name lookup. A connection records a flow to an address and port. One lookup can supply addresses for several connections, and a cached answer can outlive the app that requested it.

## Which name did the app use?

| Evidence | Where to look | What it establishes |
| --- | --- | --- |
| DNS question and reply | DNS records | The requested name, returned addresses and record lifetimes when visible |
| ≈ beside a name | DNS match | A recent DNS reply associated the address with that name |
| HTTP Host | Protocol details or HTTP requests | The host requested in a readable HTTP message |
| TLS server name | Protocol details | The name exposed in the handshake, which can be an outer name when ClientHello is encrypted |
| QUIC server name | Connection overview | The visible name in the opening QUIC packets when Luna checks website rules |
| IP alone | Connection overview | The destination address. Many services can share it |

Suppose a browser looks up `news.example` and then `photos.example`. Both resolve to `192.0.2.17`. When the browser connects, History may show **≈ photos.example**. If the browser sends `news.example` in a readable Host header or TLS handshake, the connection shows that name and keeps the DNS evidence in the details.

Luna Net checks answers for the originating app before shared resolver answers. Associations expire at the DNS record’s lifetime or five minutes, whichever comes first. Conflicting answers can provide a display hint but cannot select a route.

**Routing and firewall → Name at rule check** shows a name Luna read before opening the outbound connection. **DNS name also checked** appears if Luna considered a separate DNS name alongside an outer TLS or QUIC name. A name learned after forwarding begins can still appear in the overview. See [website matching](PROTECTIONS.md#website-matching) for limits.

**DNS match** can open the original lookup when retained. **DNS and WHOIS** runs a separate check on request. A current DNS answer can differ from the original one. A reverse name can identify the hosting network even if many websites share the address.

## What happened to a DNS lookup?

Use **DNS response** in Activity filters to see the icon legend and select one or more outcomes. **Pending** can appear while a lookup is in progress. It updates in place when the reply arrives.

- **NOERROR** means the server reported no error. A valid answer can be something other than an IP address, such as a TXT record.
- **NODATA** means there was no record of the requested type. **NXDOMAIN** means the name did not exist. Older activity may only have the original response code, so an empty list of addresses alone never triggers **NODATA**.
- A **REFUSED** reply from a DNS server and a request blocked by Luna can look identical to the requesting app. Check **Status** and **DNS response** to see who refused it.
- **TIMEOUT** describes an unanswered request. If Luna sent **SERVFAIL** back to the app, the detail view shows that reply separately.

## Why did it connect or fail?

1. Check **Routing and firewall** for the profile, rule, filter list, requested route, actual route and any backup attempts.
2. Check **Timing and data** for time to connect and first data. A failed TCP attempt can exchange packets without transferring any application bytes.
3. Use **Packets → Inspect packets** for direction, timestamps, addresses, ports, TCP flags, sequence numbers and raw bytes. Packet totals include headers. Application totals exclude them.
4. Open **Related activity** to compare apps, destinations and lookups. **Create a rule** uses the selected record as a starting point.

Country and network owner information comes from offline [DB-IP](https://db-ip.com/) databases. [IP locations](GUIDE.md#ip-locations) covers country filters, the traffic map, separate DNS answers and optional City files.

## What can I read?

Use **Request and response data** to inspect sent and received bytes. Large captures are paged. **HTTP requests** can pair several HTTP/1 requests with responses on one connection and show readable headers, cookies, supported compressed or chunked bodies and WebSocket frames. **⋮ → Browse HTTP** searches across the current results.

In a hex view, search and selection apply to the current page. **#** accepts decimal offsets or hexadecimal with a `0x` prefix. Both endpoints are included. Copy uses the selection, or the whole page if nothing is selected. For large amounts of data, export the stream as BIN.

The capture point is the app side of the VPN. The outer WireGuard or Tailscale tunnel is absent from these bytes. HTTPS and other application encryption remain intact. A recognizable HTTP/2 preface or QUIC header does not make the enclosed messages readable.

## Which export should I use?

| Format | Contents | Use |
| --- | --- | --- |
| JSON | Activity metadata | Compare decisions or analyze multiple records |
| PCAP | Retained IP packets in time order | Inspect packet headers and timing in Wireshark |
| HAR | Captured HTTP/1 exchanges | Review readable requests and responses |
| BIN | Raw sent or received application bytes for one event | Inspect a binary protocol or encrypted stream |

Choose **⋮ → Export activity** to export current matches or **Export** inside a single record. Files can include credentials and private content. The chosen document provider receives an unencrypted file.

**Tools → Record live packets** streams packets crossing the entire Android VPN interface from that point onward. History filters and per-connection limits do not apply. Slow storage can drop packets. Check the missed count and use **Stop recording** to finish the file without stopping Luna Net.

A History export can omit bytes after the configured capture limit, late TCP packets, unmatched fragments or DNS messages split or combined on shared sockets. Neither capture sees traffic outside Luna Net’s VPN interface.

[Return to Activity](GUIDE.md#activity)
