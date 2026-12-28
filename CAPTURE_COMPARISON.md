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

Luna Net checks answers for the originating app first. [Isolate DNS by app](GUIDE.md#dns-cache) disables the fallback to shared resolver answers. Associations expire at the DNS record’s lifetime or five minutes, whichever comes first. Conflicting answers can provide a display hint but cannot select a route.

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

## Reading capture files

[Tools → Capture files](GUIDE.md#capture-files) reads PCAP 2.4 and PCAPNG with raw IPv4 or IPv6, Ethernet (including VLAN tags), Linux cooked v1/v2 and BSD loopback frames. The packet viewer starts at the IP header. Timestamps use microsecond precision. Frames without a usable timestamp have no reliable offset. File details count skipped frames and truncated IP packets.

- Each file can contain up to 2 GiB, one million supported IP packets and 25,000 flows. Luna needs local space for encrypted packet pages. It skips non-IP and unsupported frames and keeps up to 65,535 bytes of each supported IP packet. An invalid file structure or exceeded limit stops the import.
- A flow groups traffic in both directions on the same capture interface. Luna uses TCP handshakes, DNS direction and recognizable service ports to identify the source. A recording that starts midstream can reverse the apparent direction. A new TCP opening can start another flow. UDP exchanges split after two minutes of inactivity. A file provides no reliable Android app, routing rule or VPN identity.
- DNS matching uses complete, single-question Internet-class messages on port 53. Multiple messages in a TCP segment or messages split across segments can be missed. The flow summary tracks the first complete transaction for TCP. Luna keeps up to 16 addresses per answer and 32,768 per file. Name hints apply to the same client and interface for up to the DNS lifetime or five minutes, whichever is shorter. Ambiguous names can remain unidentified.
- Flow names can also come from the first 32 KiB of contiguous HTTP or TLS opening data. The importer tracks up to 64 incomplete openings at once. The detailed protocol preview uses up to 64 packet pages and stops at a sequence gap in each direction. The packet timeline and TCP stream remain available beyond that preview.
- **Compare** groups the whole files independently of the browser filters. A group includes flows with a known value for that field. DNS questions have their own grouping. A lookup alone does not establish a connection to the name. **≈** indicates a DNS inference.
- Traffic totals count captured IP bytes, including headers and retransmissions. Compare similar recording periods to interpret volume changes. Mean duration uses flows with at least two packets and all times present. It measures the span in the file. **No reply seen** means a DNS question or TCP opening lacked a recorded reply. A capture can end early or include only one direction. A TCP reset or DNS error requires packet evidence.

## Packet fields and TCP analysis

In **Packets → Inspect packets**, open a packet and expand **Packet fields**. Choose a field to highlight the same bytes in hex and ASCII. Tap or drag in the viewer to identify the containing field. The arrows step between fields. Fields that share bits can highlight the same byte.

Luna decodes IPv4, IPv6, TCP, TCP options and UDP where the headers are complete. A single complete DNS message on port 53 can show its question and the first 32 resource records. A compressed name highlights its pointer. Fragmented or split messages may show only the bytes available in that packet.

**TCP analysis** reads saved pages on demand. Handshake timing measures the app’s connection to Luna. Use **Timing and data** for the time to open the upstream connection. Tap a finding for examples, then tap a packet to inspect it.

- **Likely retransmissions** identifies repeated sequence ranges among the last 1,024 ranges from each sender. It does not compare payloads. Reordering, missing packets and different segmentation can change the result.
- **Duplicate ACKs** looks for repeated acknowledgments with an unchanged window and outstanding data. Check the surrounding packets before inferring loss. **Zero-window events** show when a receiver signaled it had no room. **Resets** show TCP reset packets.
- Counts cover the packets scanned. Each category links up to 48 examples. The scan skips fragments it cannot analyze and stops at an unreadable page. A capture limit or cleanup can leave part of the exchange unavailable.

### Follow linked activity

**Linked activity** puts recorded steps in time order. A DNS match points to the lookup Luna associated with the address. A readable name in a handshake or HTTP request is stronger evidence about the connection itself. Even when the names agree, the app may have used another cached answer.

For other possible links, Luna checks the same app, network and recording segment within a minute of the start or a failed attempt. It checks names, answer addresses, ports and transports where applicable. An alternate address or a change from UDP to TCP can reflect a retry or a parallel request. These links do not affect rules.

Open a readable HTTP/1 request or response to locate its start line in the TCP stream. Luna checks the sequence offset against the captured start of that direction and verifies the bytes before highlighting them. Tap the segment for its source packet. Missing handshake packets, gaps or a short capture can leave readable application data without a matching packet.

### Follow a TCP stream

Choose **Follow TCP stream** in the packet list. Sent and received offsets each start at zero. Luna orders each direction by TCP sequence number, keeps the first captured copy of overlapping bytes and interleaves the directions by packet order. Tap a row for its original packet with the corresponding bytes selected. A repeated packet may have no separate row.

The reader checks up to four following packet pages to fill gaps. Later arrivals can leave a reported gap. If the opening SYN is missing, offsets start at the first available data for that direction. The viewer marks missing bytes and capture limits. Text uses UTF-8 and replaces unreadable characters. Switch to **Hex** for exact values.

### Search application data

**Search captured data** checks each direction of each matching event separately. A match can span storage pages. The search covers application bytes, including encrypted bytes, and excludes IP and transport headers. **Text** matches exact UTF-8 bytes. **Hex** accepts byte pairs such as `47 45 54`. Both include overlapping matches up to 8 KiB. **Regex** accepts up to 512 UTF-8 bytes in Go’s RE2 syntax, skips empty matches and reports non-overlapping results. Complex expressions can be rejected. Bounded lookahead can shorten or miss matches longer than 8 KiB.

Results open in pages of 100. Tap a hit to open its highlighted range. A jump into **Follow TCP stream** checks the opening SYN and the bytes at the same offset. Packet and application capture limits are independent, so a match can exist in only one copy. Use **Cancel search** to stop a scan. No search sends traffic or changes the capture limit.

### TLS handshake

Expand **Protocol details** on a TCP connection. Luna reads up to the first 512 KiB saved in each direction, joining handshake messages split across TLS records. The client offers versions, cipher suites and application protocols (ALPN). The server’s visible choices appear separately. After a retry, the offers shown come from the first ClientHello. An Encrypted ClientHello extension can be a placeholder. Its presence alone does not prove the name was encrypted.

Luna lists up to 128 offered cipher suites, 64 extensions per hello and eight visible certificates per direction, up to 128 KiB each. These details describe the captured exchange. Luna does no certificate validation or external lookup. TLS 1.3 encrypts certificates and the server’s ALPN choice. Short captures and resumed sessions can omit details too.

## What can I read?

Use **Request and response data** to inspect sent and received bytes. Large captures are paged. **HTTP requests** can pair several HTTP/1 requests with responses on one connection and show readable headers, cookies, supported compressed or chunked bodies and WebSocket frames. **⋮ → Browse HTTP** searches across the current results.

In a hex view, **Find on this page** searches the current page for text or hex. In a packet it includes the displayed headers. **#** accepts decimal offsets or hexadecimal with a `0x` prefix. Both endpoints are included. Copy uses the selection, or the whole page if nothing is selected. For large amounts of data, export the stream as BIN.

The capture point is the app side of the VPN. The outer WireGuard or Tailscale tunnel is absent from these bytes. HTTPS and other application encryption remain intact. A recognizable HTTP/2 preface or QUIC header does not make the enclosed messages readable.

## Which export should I use?

| Format | Contents | Use |
| --- | --- | --- |
| [Investigation ZIP](GUIDE.md#bookmarks-and-investigations) | Bookmarks, notes, tags and retained captures | Match each numbered folder to its event in `bookmarks.json` |
| JSON | Activity metadata | Compare decisions or analyze multiple records |
| PCAP | Retained IP packets in time order | Inspect packet headers and timing in Wireshark |
| HAR | Captured HTTP/1 exchanges | Review readable requests and responses |
| BIN | Raw sent or received application bytes for one event | Inspect a binary protocol or encrypted stream |

Choose **⋮ → Export activity** to export current matches or **Export** inside a single record. Files can include credentials and private content. The chosen document provider receives an unencrypted file.

**Tools → Record live packets** streams packets crossing the entire Android VPN interface from that point onward. History filters and per-connection limits do not apply. Slow storage can drop packets. Check the missed count and use **Stop recording** to finish the file without stopping Luna Net.

A History export can omit bytes after the configured capture limit, late TCP packets, unmatched fragments or DNS messages split or combined on shared sockets. Neither capture sees traffic outside Luna Net’s VPN interface.

[Return to Activity](GUIDE.md#activity)
