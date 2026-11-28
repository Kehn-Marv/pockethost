# PocketHost relay tunnel protocol, version 1

This document specifies the protocol that the PocketHost app on a phone uses to share services through a relay. It covers the WebSocket transport, the frame format, stream multiplexing, flow control, and how the relay maps public HTTP requests to streams. It is meant to be precise enough to write a compatible relay or client in another language.

Everything here is derived from the reference implementation:

| Part | Source |
|---|---|
| Frame codec, multiplexer and flow control (used by both sides) | `core/src/main/kotlin/dev/pockethost/core/tunnel/Tunnel.kt` |
| Phone side: connection, handshake, reconnection, public URL check | `core/src/main/kotlin/dev/pockethost/core/tunnel/TunnelClient.kt` |
| Relay side: authentication, routing, limits | `relay/src/main/kotlin/dev/pockethost/relay/Relay.kt` |
| Relay command line and devices file | `relay/src/main/kotlin/dev/pockethost/relay/Main.kt` |
| Relay WebSocket server (subset of RFC 6455) | `relay/src/main/kotlin/dev/pockethost/relay/WebSocket.kt` |
| Gateway on the phone that serves each stream | `core/src/main/kotlin/dev/pockethost/core/gateway/Gateway.kt`, `GatewayPolicy.kt`, `HttpHead.kt` |
| Relay URL validation and service names in the app | `app/src/main/kotlin/dev/pockethost/network/NetworkManager.kt` |

"The reference relay" and "the reference client" mean that code. MUST, MUST NOT and SHOULD mark what a peer has to do to work with the reference implementations. Each of these requirements follows from a check in that code or from an assumption it makes.

How to run the reference relay is described in [RELAY.md](RELAY.md). Related documents: [ARCHITECTURE.md](ARCHITECTURE.md), [THREAT_MODEL.md](THREAT_MODEL.md), [TESTING.md](TESTING.md), [../SECURITY.md](../SECURITY.md).

## 1. Roles

- **Phone (client).** The PocketHost app while Hosting Mode is on. It opens one outbound WebSocket connection to the relay, authenticates with its device token, and announces the services it shares. A service is a project whose Sharing is set to Public. The service name is the project name.
- **Relay (server).** A server that the user runs. It accepts tunnel connections from phones and HTTP connections from the internet. For each public connection it finds the phone and the service, opens a stream on that phone's tunnel, and copies bytes in both directions. It does not run code.
- **Public client.** Any HTTP client on the internet.

Authentication is split between the two hops:

- The device token authenticates the phone to the relay. TLS (`wss://`) authenticates the relay to the phone.
- The project's access token authenticates a public client to the phone. The gateway on the phone checks it on every request. The relay does not check access tokens, but they pass through it.

```
public client --HTTP/1.1--> relay ==WebSocket over TLS==> phone: gateway --HTTP--> service on 127.0.0.1
```

One WebSocket connection is a **session**. Inside a session the relay opens **streams**. Each stream carries the bytes of one public TCP connection. Only the relay opens streams.

## 2. Transport

### 2.1 Endpoint

The tunnel endpoint is the path `/v1/tunnel` on the relay, for example `wss://relay.example.com/v1/tunnel`.

- The reference relay compares the request path (the request target without its query string) with `/v1/tunnel` exactly. Any other path, including `/v1/tunnel/`, is handled as a public request and usually gets `404`.
- With `--host-suffix`, a request whose `Host` header is a host route (section 11.2) goes to that service, even when its path is `/v1/tunnel`. Phones must connect through a host name that is not a host route, such as the relay's own name.
- The app parses the relay URL (`NetworkManager.validateRelayUrl`). It accepts the scheme `wss`, or `ws` only with the host `127.0.0.1` or `localhost`. The URL must have a host, must not contain a user name or password, must have a path that ends with `/v1/tunnel`, and must not have a query or fragment.
- The app's network security configuration (`app/src/main/res/xml/network_security_config.xml`) allows cleartext traffic only to `127.0.0.1` and `localhost`, and trusts only the system CA store. The policy applies to the app's own Kotlin networking, including the tunnel client, but not to workload processes. A relay therefore needs a certificate that chains to a public CA, unless it is reached on the phone's loopback address for testing.

### 2.2 Upgrade request

The phone performs a standard RFC 6455 opening handshake (WebSocket version 13) over HTTP/1.1 and adds these headers:

| Header | Value | Required by the reference relay |
|---|---|---|
| `Authorization` | `Bearer <device token>` | Yes. The scheme is matched case-insensitively. Whitespace around the token is removed. |
| `X-PocketHost-Protocol` | `1` | No. The reference client sends it. The reference relay does not read it. |

The reference relay handles a request for `/v1/tunnel` in this order:

1. It reads the request head (limits in section 8). A malformed head gets `400 Bad Request` with the body `Malformed request`.
2. It applies the per-address rate limit and lockout that cover every request (section 11.1). Over the rate limit, the answer is `429 Too Many Requests` with the body `Slow down` and `Retry-After: 1`. A locked-out address gets `429` with the body `Too many failed device sign-ins; try again later` and `Retry-After: 300`.
3. It authenticates the device token (section 2.3). If the `Authorization` header is missing, does not use the `Bearer` scheme, or carries an unknown token, the relay records an authentication failure for the client address, logs a warning that names the address but not the token, answers `401 Unauthorized` with the body `Unknown device token`, and closes the connection. Ten failures from one address within 60 seconds lock that address out for 5 minutes. A valid token clears the address's failure count. This check happens before any check of the upgrade headers.
4. It checks the upgrade: `Sec-WebSocket-Key` is present, `Upgrade` is `websocket` (case-insensitive), the `Connection` header contains the token `upgrade`, and `Sec-WebSocket-Version` is exactly `13`. If a check fails, it answers `400 Bad Request` with the body `Expected a WebSocket upgrade`.
5. It answers `101 Switching Protocols` with `Upgrade: websocket`, `Connection: Upgrade` and `Sec-WebSocket-Accept`.

The reference relay does not check the request method or the `Origin` header, and it negotiates no subprotocol and no extension.

The reference client treats `401` or `403` in answer to the upgrade as an authentication failure and stops reconnecting. It retries after any other response that is not `101` (section 10.4).

### 2.3 Device token and what the relay stores

- The relay knows each device by a **device ID** and the SHA-256 hash of its device token. It holds the hash as 64 lowercase hexadecimal characters. The hash is computed over the UTF-8 bytes of the token string exactly as the phone sends it.
- A device ID has 1 to 32 characters: lowercase letters and digits in groups joined by single hyphens (`Relay.DEVICE_ID`, `^(?=.{1,32}$)[a-z0-9]+(-[a-z0-9]+)*$`). It never contains `--` or an uppercase letter, so it survives host-based routing unchanged (section 11.2). `new-device` and the devices-file parser reject any other ID.
- To authenticate a connection, the relay hashes the presented token and compares the result with each stored hash using `MessageDigest.isEqual`. The first match gives the device ID.
- The reference CLI (`pockethost-relay new-device`) creates a token from 32 bytes of `SecureRandom` output, written as 64 lowercase hexadecimal characters. The stored hash is the SHA-256 of that 64-character string, not of the 32 raw bytes.
- The relay never stores or logs the token. It reads the device IDs and hashes from its devices file at startup and keeps them in memory. The file format is described in [RELAY.md](RELAY.md#devices-file).
- The app stores the token as an encrypted system secret named `relay.token` (AES-256-GCM, with a key wrapped by the Android Keystore; see `app/src/main/kotlin/dev/pockethost/security/SystemSecrets.kt`). It removes surrounding whitespace before saving it.

### 2.4 WebSocket rules

- Every WebSocket message MUST be a binary message that carries exactly one frame (section 3).
- Text messages are a protocol violation. The reference client closes with code 1003 when it receives one. The reference relay ends the session.
- The reference relay sends every message as one unfragmented WebSocket frame. It accepts fragmented binary messages from the phone and reassembles them.
- The reference relay ends the session if a WebSocket frame from the phone is unmasked, has reserved bits set or uses an unknown opcode, or if it is a control frame (close, ping or pong) without the FIN bit or with a payload longer than 125 bytes. It also ends the session if a single WebSocket frame or a reassembled message is longer than 262 144 bytes.
- WebSocket ping and pong control frames carry liveness (section 9). They are separate from the tunnel PING and PONG frames in section 4.8.

## 3. Frame format

Each WebSocket binary message is one frame:

| Offset | Size | Field | Encoding |
|---|---|---|---|
| 0 | 1 byte | type | unsigned 8-bit integer |
| 1 | 4 bytes | stream ID | unsigned 32-bit integer, big-endian |
| 5 | rest of the message | payload | depends on the type |

- The header is 5 bytes long. A message shorter than 5 bytes is a protocol violation.
- There is no length field. The end of the WebSocket message ends the payload.
- Stream ID 0 identifies session-level frames (HELLO, READY, PING, PONG, ERROR). Stream frames (OPEN, DATA, END, RESET, WINDOW) use a non-zero stream ID.
- The frame codec sets no maximum payload size. The reference relay rejects WebSocket messages longer than 262 144 bytes, so a frame sent by the phone MUST NOT be longer than 262 144 bytes including the header. Senders split stream data into DATA frames of at most 32 768 payload bytes (section 7). PocketHost code sets no size limit on messages that the phone receives.

A receiver dispatches each frame as follows (`TunnelMux.receive`):

- **Stream ID 0.** The frame goes to the session handler, whatever its type. The reference client acts on READY, PING and ERROR and ignores every other type. The reference relay acts on PING and ignores every other type. It reads HELLO only as the first message of the session (section 5).
- **Non-zero stream ID.** OPEN, DATA, END, RESET and WINDOW are handled. Any other type is a protocol violation.
- DATA, END, RESET and WINDOW for a stream ID that is not open are ignored. This covers frames that were already in flight when the stream was reset or finished.

Examples of complete frames:

| Frame | Bytes (hexadecimal) |
|---|---|
| END on stream 1 | `12 00 00 00 01` |
| WINDOW on stream 1, granting 16 384 bytes | `14 00 00 00 01 00 00 40 00` |
| RESET on stream 2 with the reason `unknown service` | `13 00 00 00 02` followed by the 15 UTF-8 bytes of `unknown service` |
| HELLO | `01 00 00 00 00` followed by the UTF-8 JSON payload |

## 4. Frame types

| Value | Name | Direction | Stream ID | Payload |
|---|---|---|---|---|
| `0x01` | HELLO | phone to relay | 0 | UTF-8 JSON (4.1) |
| `0x02` | READY | relay to phone | 0 | UTF-8 JSON (4.2) |
| `0x10` | OPEN | relay to phone | the new stream | UTF-8 JSON (4.3) |
| `0x11` | DATA | both | the stream | raw bytes (4.4) |
| `0x12` | END | both | the stream | empty (4.5) |
| `0x13` | RESET | both | the stream | UTF-8 reason, may be empty (4.6) |
| `0x14` | WINDOW | both | the stream | unsigned 32-bit credit, big-endian (4.7) |
| `0x20` | PING | both | 0 | opaque bytes; the source comment specifies an 8-byte nonce (4.8) |
| `0x21` | PONG | both | 0 | the payload of the PING it answers (4.8) |
| `0x30` | ERROR | relay to phone | 0 | UTF-8 JSON (4.9) |

JSON payloads are UTF-8 encoded JSON objects. Both reference implementations write every field, including fields that have a default value, and ignore unknown fields when they read (kotlinx.serialization with `encodeDefaults = true` and `ignoreUnknownKeys = true`).

### 4.1 HELLO (0x01)

The phone sends HELLO as the first message of the session.

```json
{"version":1,"services":["api","web"],"client":"pockethost-android"}
```

| Field | Type | Meaning |
|---|---|---|
| `version` | integer | Protocol version. MUST be `1`. If the field is missing, the reference relay's decoder uses `1`. |
| `services` | array of strings | Names of the services the phone shares. Required. The app sends the names of its Public projects that have an active deployment, sorted, and reads that list again for every connection attempt. |
| `client` | string | Client identifier. The app sends `pockethost-android`. The reference relay does not use it. |

The reference relay accepts a service name only if it matches `^[a-z0-9][a-z0-9-]{0,38}[a-z0-9]?$`: 1 to 40 characters from `a-z`, `0-9` and `-`, not starting with `-`. It lists every other name in the READY field `rejected`. App project names follow the stricter rule `^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$` (`ProjectManager.kt`), so the relay accepts every valid project name.

### 4.2 READY (0x02)

The relay answers HELLO with READY.

```json
{"deviceId":"phone1","publicUrls":{"api":"https://relay.example.com/d/phone1/api/"},"rejected":[]}
```

| Field | Type | Meaning |
|---|---|---|
| `deviceId` | string | The device ID that the device token belongs to. Required. |
| `publicUrls` | object | Maps each accepted service name to its public base URL (section 11.3). Default `{}`. |
| `rejected` | array of strings | Names from HELLO that the relay did not accept. Default `[]`. |

The reference client shows a public URL only if READY contains it. It never builds one itself. If READY cannot be decoded, the reference client treats it as a protocol violation. If `rejected` is not empty, the client reports `Relay did not accept: <names>`.

### 4.3 OPEN (0x10)

The relay opens a stream. The stream ID in the frame header is the ID of the new stream.

```json
{"service":"api","client":"203.0.113.7"}
```

| Field | Type | Meaning |
|---|---|---|
| `service` | string | The service that the public request was routed to. Required. |
| `client` | string | The IP address of the public client, without a port. Default `unknown`. |

- The reference relay numbers the streams of a session 1, 2, 3 and so on, and does not reuse an ID.
- An OPEN for a stream ID that is currently open is a protocol violation. The reference client does not remember the IDs of streams that have finished.
- If 64 streams are already open, the phone answers with RESET `too many concurrent streams`. The session continues.
- If the JSON cannot be decoded, or the service is not one that the phone announced, the phone answers with RESET `unknown service`.
- The gateway on the phone uses `client` as the key for its rate limit and its sign-in lockout, and as `X-Forwarded-For` if the request carries none (section 11.5).
- Only the relay may send OPEN. The reference relay treats an OPEN from the phone as a protocol violation (`unexpected OPEN`).

### 4.4 DATA (0x11)

DATA carries stream bytes in either direction. The sender MUST stay within its flow-control credit (section 7). The first bytes that the relay sends on a stream are the rewritten HTTP request head (section 11.4). An empty DATA payload is accepted and has no effect. DATA on a stream after the sender's END is a protocol violation.

### 4.5 END (0x12)

END means that the sender will send no more DATA on the stream. It closes one direction only: the sender can still receive. The payload is empty, and receivers ignore any payload.

### 4.6 RESET (0x13)

RESET aborts the stream in both directions. The payload is a UTF-8 reason. An empty payload is reported as `reset by peer`. After a RESET, reads and writes on the stream fail with the reason, and both sides drop the stream. The receiver does not answer a RESET.

Reasons sent by the reference code:

| Reason | Sent by | When |
|---|---|---|
| `unknown service` | phone | OPEN names a service that the phone did not announce, or the OPEN JSON is invalid. |
| `too many concurrent streams` | phone | OPEN arrives while 64 streams are open. |
| `public client went away` | relay | Writing the request to the stream, reading the response from it, or copying the response to the public client failed, for example because the public client closed its connection. No RESET is sent if the stream was already reset. |
| `public client connection failed` | relay | Reading from the public client failed with an error other than a read timeout, or writing those bytes to the stream failed. This also ends most exchanges: the relay closes the public connection after the phone's END, and its pending read then fails (section 6.2). |
| `tunnel connection lost` | either | Sending a DATA frame failed because the WebSocket is gone. |

### 4.7 WINDOW (0x14)

WINDOW grants flow-control credit (section 7). The payload is a 4-byte big-endian credit. Bytes after the first four are ignored. The reference implementations decode the credit as a signed 32-bit integer, so for an open stream these are protocol violations: a payload shorter than 4 bytes, a credit of 0, and a credit of `0x80000000` or more.

### 4.8 PING (0x20) and PONG (0x21)

A peer that receives PING on stream 0 answers with PONG on stream 0 carrying the same payload. The source comment specifies an 8-byte nonce, but neither side checks the payload length. Neither reference implementation sends PING, and both ignore PONG. Liveness uses WebSocket ping frames instead (section 9).

### 4.9 ERROR (0x30)

ERROR reports a session-level error from the relay. The relay closes the WebSocket after sending it.

```json
{"code":"version","message":"unsupported protocol version"}
```

| Field | Type | Meaning |
|---|---|---|
| `code` | string | Machine-readable error code. |
| `message` | string | Text for people. |

The reference relay sends exactly one ERROR: code `version` with the message `unsupported protocol version`. It sends it when the first frame is a HELLO whose JSON cannot be decoded or whose `version` is not 1, and then closes with code 1002 and the reason `unsupported version`. The reference client stores `message` as its status detail and does not close the connection itself. An ERROR payload that cannot be decoded is reported as `relay error`.

## 5. Session setup

1. The phone connects to the relay URL and sends the upgrade request (section 2.2).
2. The relay applies its rate limit and lockout, authenticates the device token, and answers `101`, or `429`, `401` or `400`.
3. Directly after the `101`, the phone sends HELLO.
4. The relay reads the first message:
   - The socket keeps the 10 000 ms read timeout of the request head until this message has arrived. The relay sets the timeout to 0 only after it. If the read times out or fails, or the connection closes before a message arrives, the relay closes with 1002 `no hello`.
   - If the message is not a HELLO frame, the relay closes with 1002 `expected HELLO`.
   - If the HELLO JSON cannot be decoded or `version` is not 1, the relay sends ERROR and closes with 1002 `unsupported version`.
5. The relay splits the announced names into accepted and rejected names (section 4.1) and registers the session under the device ID. If the device already has a session, the relay closes the old one with 1000 `replaced by a new connection`, and the old session's streams fail.
6. The relay sends READY.
7. The phone reports itself as connected. If `publicUrls` is not empty, it starts the public URL checks, one per service (section 12).

Rules and observed behaviour:

- A device has at most one session. The newest connection replaces the older one.
- The reference relay registers the session before it sends READY. A public request that arrives in between can make the relay send OPEN before READY. A client MUST accept OPEN at any time after it has sent HELLO. The reference client does.
- HELLO uses stream ID 0. The reference relay checks only the type of the first frame, not its stream ID.
- The relay waits for HELLO for at most 10 000 ms, enforced as the socket read timeout (`RelayConfig.headerTimeoutMillis`). The reference client has no timeout for READY.
- The relay reads HELLO only once. A later HELLO is ignored. To change its list of services, the reference client closes the WebSocket with 1000 `services changed` and connects again. The app does this only when the set of Public projects with an active deployment changes, and each new connection announces the set that is current at that moment.

## 6. Stream lifecycle

### 6.1 States

| Event | Effect |
|---|---|
| The relay sends OPEN | Both sides create the stream with a send credit of 131 072 bytes and an empty receive buffer. |
| A side sends DATA | Allowed until that side sends END or the stream is reset, within the side's credit. |
| A side sends END | That direction is finished. The other direction stays open. |
| Both sides have sent END | The stream is finished. Both sides drop its ID. |
| Either side sends RESET | The stream is aborted in both directions. Both sides drop its ID. |
| The WebSocket closes or fails | Each side fails all of its open streams locally. No frames are sent. |

A reader sees the end of the stream after it has consumed all data that arrived before the peer's END.

### 6.2 How the reference implementations use streams

The relay:

- opens one stream per public TCP connection;
- sends END when the public client stops sending (end of file);
- keeps the stream open while the public client sends nothing: a read timeout on the public connection does not end the stream;
- sends RESET `public client connection failed` when reading from the public client fails with any other error, so a broken upload never looks complete;
- closes the public connection when the phone sends END;
- sends RESET `public client went away` when copying to the public client fails.

Closing the public connection after the phone's END makes the relay's pending read from the public client fail. Most exchanges therefore end with RESET `public client connection failed` from the relay, not with END. The relay sends END instead only if the public client had closed its side first. The RESET arrives after the phone has sent its whole response, so it does not cut the response short.

The phone (the gateway in `Gateway.kt`):

- reads one HTTP request head from the stream, checks it, and connects to the service on 127.0.0.1;
- sends the request to the service with `Connection: close`, or `Connection: Upgrade` for an upgrade request;
- copies further stream data to the service. At END it half-closes its connection to the service. On RESET or any other read error it resets that connection (SO_LINGER 0, then close), so the service never sees a truncated body as complete;
- sends END after the service has finished its response or has sent nothing for 300 000 ms (5 minutes), or after the gateway has answered the request itself (for example with `401`).

Apart from WebSocket upgrades, each stream therefore carries one HTTP request and one response. A WebSocket upgrade keeps the stream open until one side ends it.

### 6.3 Example

A public client sends `GET /d/phone1/api/hello?x=1` to a relay started with `--public-base https://relay.example.com`. The phone shares one service, `api`.

| # | Direction | Frame | Header (hexadecimal) | Payload |
|---|---|---|---|---|
| 1 | phone to relay | HELLO | `01 00 00 00 00` | `{"version":1,"services":["api"],"client":"pockethost-android"}` |
| 2 | relay to phone | READY | `02 00 00 00 00` | `{"deviceId":"phone1","publicUrls":{"api":"https://relay.example.com/d/phone1/api/"},"rejected":[]}` |
| 3 | relay to phone | OPEN | `10 00 00 00 01` | `{"service":"api","client":"203.0.113.7"}` |
| 4 | relay to phone | DATA | `11 00 00 00 01` | the rewritten request head shown below |
| 5 | phone to relay | WINDOW | `14 00 00 00 01` | 4-byte credit: the number of bytes the gateway has read |
| 6 | phone to relay | DATA | `11 00 00 00 01` | `HTTP/1.1 200 OK` and the rest of the service's response |
| 7 | phone to relay | END | `12 00 00 00 01` | empty |
| 8 | relay to phone | RESET | `13 00 00 00 01` | `public client connection failed` |

Payload of frame 4 (every line ends with CRLF, and the head ends with an empty line):

```
GET /hello?x=1 HTTP/1.1
Host: relay.example.com
User-Agent: curl/8.5.0
Accept: */*
X-Forwarded-For: 203.0.113.7
X-Forwarded-Proto: https
X-Forwarded-Host: relay.example.com
X-Forwarded-Prefix: /d/phone1/api

```

Notes on the example:

- The phone sends frame 5 when its receive buffer for the stream becomes empty (section 7).
- After frame 7 the relay closes the public connection. Its pending read from the public client then fails, and the relay sends frame 8. If the public client had already closed its side, frame 8 is END (`12 00 00 00 01`) instead.
- The relay may also send WINDOW frames for response bytes that it consumed before frame 7 arrived.
- Other streams can run at the same time with other IDs, and their frames can interleave with these.

If the public client disconnects while the response is being copied, the relay sends the following, unless its reading side has already reset the stream with `public client connection failed`:

| Direction | Frame | Header (hexadecimal) | Payload |
|---|---|---|---|
| relay to phone | RESET | `13 00 00 00 01` | `public client went away` |

## 7. Flow control

Flow control is based on credit, per stream and per direction. There is no window for the session as a whole.

- **Initial credit.** When a stream is created, each side may send 131 072 bytes on it before it receives any WINDOW. The window size is not negotiated. Both peers MUST use 131 072 bytes.
- **Sending.** The sender subtracts the length of each DATA payload from its credit. It MUST NOT send more DATA than its remaining credit. The reference sender writes at most `min(remaining bytes, credit, 32 768)` bytes per DATA frame.
- **Granting.** The receiver returns credit with WINDOW as its application reads data. The value is the number of bytes read since the receiver's previous WINDOW on that stream. The reference receiver sends WINDOW when it has read at least 32 768 bytes (a quarter of the window) since its last WINDOW, or when a read empties its receive buffer. It sends no WINDOW on a stream after it has received END on that stream.
- **Adding credit.** The sender adds each WINDOW value to its credit. The reference implementation caps the credit at 2 147 483 647.
- **Violation.** The receiver checks each DATA frame against its buffer of received bytes that the application has not read yet. If the frame would make that buffer larger than 131 072 bytes, the receiver treats it as a protocol violation and the whole session ends (section 10.1).
- **Stall.** A writer without credit waits. If it waits 60 seconds without any frame arriving for that stream, the reference write fails with `stream <id> stalled: peer granted no credit for 60s`. The phone's gateway then ends the stream with END. The reference relay ends it with RESET.

Each stream is bounded and a session has at most 64 streams, so at most 64 × 131 072 bytes (8 MiB) of stream data can be unacknowledged in each direction of a session.

## 8. Limits

None of these limits is negotiated in version 1. All of them are constants in the code; the relay's command line does not change them.

| Limit | Value | Enforced by | When exceeded |
|---|---|---|---|
| Frame header | 5 bytes | both | A shorter message is a protocol violation. |
| WebSocket message from the phone | 262 144 bytes | relay | The session ends. |
| DATA payload per frame | 32 768 bytes | senders | Senders split the data. |
| Flow-control window per stream and direction | 131 072 bytes | receivers | Protocol violation; the session ends. |
| Wait for credit | 60 s | senders | The write fails. The phone ends the stream with END, the relay with RESET. |
| Concurrent streams per session | 64 | both | Relay: the public request gets `503`. Phone: the OPEN gets RESET `too many concurrent streams`. |
| Sessions per device | 1 | relay | The older session is closed with 1000 `replaced by a new connection`. |
| Service name | 1 to 40 characters, `^[a-z0-9][a-z0-9-]{0,38}[a-z0-9]?$` | relay | The name is listed in READY `rejected`. |
| Device ID | 1 to 32 characters, `^(?=.{1,32}$)[a-z0-9]+(-[a-z0-9]+)*$` | relay CLI | `new-device` and `serve` refuse the ID. |
| Device ID in path routes | 1 to 64 characters from `A-Z`, `a-z`, `0-9`, `_`, `-` | relay | No route (`404`). A path that matches but names no registered device gets `502`. |
| WebSocket ping interval, relay | 20 s | relay | |
| Silence before the relay drops a session | more than 90 000 ms, checked every 20 s | relay | Close 1000 `timeout`. |
| WebSocket ping interval, phone | 20 s | phone (OkHttp) | The connection fails if a pong is missing (section 9). |
| Connect timeout, phone | 15 s | phone | The attempt fails and is retried. |
| Public URL check | 20 000 ms | phone | The URL is not marked as verified. |
| Reconnect wait | random, 0 to min(1 000 × 2^(n-1), 60 000) ms | phone | Section 10.4. |
| Open connections, tunnels and public requests together | 512 | relay | The new connection is closed without a response. |
| Request head size | 32 768 bytes and 100 header lines | relay and gateway | `400` |
| Request head timeout | 10 000 ms | relay | `400` `Malformed request` |
| Wait for HELLO after the upgrade | 10 000 ms (socket read timeout) | relay | Close 1002 `no hello`. |
| Silence from the service while a stream is open | 300 000 ms | phone (gateway) | The gateway closes its connection to the service and sends END. The relay ignores read timeouts on the public connection. |
| Requests per client address, tunnel upgrades included | 50 per second, burst of 100 | relay | `429` `Slow down` |
| Unknown or missing device tokens per client address | 10 within 60 s | relay | The address is locked out for 300 s. Every request from it gets `429`. |

## 9. Liveness

- The relay runs a timer every 20 seconds, first 20 seconds after it starts. For each session it checks the time since it last received any WebSocket frame from the phone. If that time is more than 90 000 ms, it drops the session with close code 1000 and the reason `timeout`. Otherwise it sends a WebSocket ping with an empty payload. The timer thread hands both actions to the relay's worker pool, so a phone that stops reading cannot delay the checks for other phones. A ping is skipped if another write to the same WebSocket holds its write lock at that moment.
- The relay answers every WebSocket ping from the phone with a pong that carries the same payload.
- The phone's OkHttp client is configured with `pingInterval(20, TimeUnit.SECONDS)`, so it sends a WebSocket ping every 20 seconds. If the pong for the previous ping has not arrived when the next ping is due, OkHttp fails the connection (OkHttp library behaviour). OkHttp also answers the relay's pings.
- Neither side has a read timeout on an established tunnel. The relay sets the socket timeout to 0 once HELLO has arrived (section 5), and the phone's OkHttp read timeout is 0.
- The tunnel frames PING and PONG (section 4.8) play no part in liveness in the reference implementations.

Requirements that follow:

- A relay MUST answer WebSocket pings within 20 seconds, or the reference client disconnects.
- A client MUST send at least one WebSocket frame every 90 seconds, or the reference relay drops the session. A WebSocket ping every 20 seconds, as the reference client sends, is enough.

## 10. Errors

### 10.1 Protocol violations

The reference implementations treat these as protocol violations:

- a message shorter than 5 bytes;
- a frame type other than OPEN, DATA, END, RESET or WINDOW on a non-zero stream, including session-level types sent with a non-zero stream ID;
- an OPEN sent by the phone;
- an OPEN for a stream ID that is currently open;
- DATA on a stream after the sender's END;
- DATA that exceeds the flow-control window;
- WINDOW for an open stream with a payload shorter than 4 bytes, or with a credit of 0 or of `0x80000000` or more;
- a text WebSocket message;
- on the phone: a READY payload that cannot be decoded;
- on the relay: a WebSocket framing error (section 2.4).

A protocol violation ends the whole session, and every stream in it fails:

- The phone closes the WebSocket with 1002 `protocol error` and reconnects after a wait.
- The relay closes the WebSocket with 1000 `tunnel closed`. It sends no ERROR frame.

Problems with a single stream that are not violations (an unknown service, too many streams) are answered with RESET (section 4.6).

### 10.2 HTTP responses to the upgrade request

| Status | Body | Cause |
|---|---|---|
| `101` | | Accepted. |
| `400` | `Malformed request` | The request head could not be parsed, was too large, or did not arrive within 10 000 ms. |
| `429` | `Slow down` | The client address is over the rate limit (50 requests per second, burst of 100, public requests included). `Retry-After: 1`. |
| `429` | `Too many failed device sign-ins; try again later` | The client address sent 10 unknown or missing device tokens within 60 seconds and is locked out for 5 minutes. `Retry-After: 300`. |
| `401` | `Unknown device token` | No `Authorization: Bearer` header, or an unknown token. The attempt counts towards the lockout. |
| `400` | `Expected a WebSocket upgrade` | The token is valid, but the upgrade headers are not. |
| no response | | 512 connections are already open. The relay closes the new connection. |

With `--host-suffix`, an upgrade request whose `Host` header is a host route is not treated as a tunnel. The relay forwards it to that service like any public request.

### 10.3 WebSocket close codes

| Code | Reason | Sent by | When |
|---|---|---|---|
| 1000 | `stopped` | phone | The tunnel was stopped: Hosting Mode was turned off, the relay was removed, no Public project is left, or the relay URL or device token changed and the app is building a new client. |
| 1000 | `services changed` | phone | The set of Public projects changed, and the tunnel reconnects to announce the new set. |
| 1000 | empty | phone | Reply to a close frame from the relay. |
| 1002 | `protocol error` | phone | A protocol violation. |
| 1003 | `text frames are not part of the protocol` | phone | A text message arrived. |
| 1000 | `tunnel closed` | relay | The session ended because of an I/O error, a protocol violation, or the end of the connection without a close frame. |
| 1000 | `timeout` | relay | No frame from the phone for more than 90 000 ms. |
| 1000 | `replaced by a new connection` | relay | The same device connected again. |
| 1000 | `relay shutting down` | relay | The relay process is stopping. |
| 1002 | `no hello` | relay | The first message did not arrive within 10 000 ms, or the connection ended before it. |
| 1002 | `expected HELLO` | relay | The first frame was not HELLO. |
| 1002 | `unsupported version` | relay | Sent after ERROR `version`. |

When the relay receives a close frame, it sends the same close payload back. The reference relay cuts close reasons to 120 bytes. When it closes a session, it waits up to 2 seconds for the WebSocket's write lock to send its close frame, and then closes the TCP connection in every case, also when the phone closed first.

### 10.4 Reconnection in the reference client

- After any close or failure, except `401` or `403` in answer to the upgrade, the client connects again after a wait.
- The wait is a random time from 0 to min(1 000 × 2^(n-1), 60 000) milliseconds, where n is the number of failed attempts in a row, counted up to 30. A session that reached READY resets n to 1, so the first reconnect after a working session waits at most 1 second.
- The wait ends early when Android reports that the default network changed.
- After `401` or `403` the client stays in the phase `AUTH_FAILED` and does not retry. The app creates a new client, which tries again, when the relay URL or the device token saved in Settings changes, or when Hosting Mode starts again.
- The status phases are `DISABLED`, `CONNECTING`, `CONNECTED`, `RECONNECTING` and `AUTH_FAILED`.

## 11. Public HTTP requests

### 11.1 Request handling in the reference relay

The relay listens on one port for both tunnel connections and public HTTP requests. For each new connection it does the following:

1. If 512 connections are already open, it closes the new one without a response.
2. It reads the request head within 10 000 ms. The head must use HTTP/1.x, a method of 3 to 10 uppercase letters, at most 32 768 bytes and at most 100 header lines. A head with both `Content-Length` and `Transfer-Encoding`, or with conflicting `Content-Length` values, is rejected. Any failure gets `400` with the body `Malformed request`.
3. It applies the per-address rate limit and lockout to every request, tunnel upgrades included. The rate limit is a bucket of 100 requests that refills at 50 requests per second. Over the limit, it answers `429` with the body `Slow down` and `Retry-After: 1`. An address that sent 10 unknown or missing device tokens within 60 seconds (section 2.2) is locked out for 300 seconds. During the lockout every request from that address, public or tunnel, gets `429` with the body `Too many failed device sign-ins; try again later` and `Retry-After: 300`.
4. With `--host-suffix`, if the `Host` header is a host route (section 11.2), the request goes to that service (step 8) whatever its path, including `/`, `/healthz` and `/v1/tunnel`.
5. Otherwise, if the path is `/v1/tunnel`, it continues as described in section 2.2.
6. Otherwise, if the path is `/` or `/healthz`, it answers `200` with the body `PocketHost relay. <n> device(s) connected.`
7. Otherwise it tries path-based routing (section 11.2). If there is no route, it answers `404` with the body `No such PocketHost service`.
8. If the device has no session, or its session did not accept the service, it answers `502` with the body `The phone hosting this service is offline or not sharing it` and `Retry-After: 10`.
9. It opens a stream. If that fails (64 streams are open, or the tunnel has just closed), it answers `503` with the body `The phone is busy; try again` and `Retry-After: 2`.
10. It forwards the request (section 11.4).

Responses that the relay generates itself have `Content-Type: text/plain; charset=utf-8`, `Content-Length` and `Connection: close`, and each body ends with a newline. The relay closes the connection after sending them.

The **client address** is the IP address of the TCP peer. With `--trust-forwarded-for true`, it is the last comma-separated entry of the last `X-Forwarded-For` header line, if that entry is not empty. Only that entry was added by the trusted proxy; earlier entries and lines may come from the client.

### 11.2 Routing

The relay tries host-based routing first and path-based routing second.

**Host-based routing** is active only when the relay runs with `--host-suffix <suffix>`. The relay takes the `Host` header, removes any `:port`, and lowercases the rest. If the result ends with `.<suffix>`, the part before `.<suffix>` is split at the last `--`: the service is the text before it, and the device ID is the text after it. Device IDs never contain `--` (section 2.3), so a service name that contains `--` is split correctly. If both parts are non-empty, the request is routed with its target unchanged and without a prefix, whatever its path. Otherwise the relay continues with step 5 of section 11.1.

**Path-based routing** matches the full request target (path and query) against:

```
^/d/([A-Za-z0-9_-]{1,64})/([a-z0-9-]{1,40})(/[^#]*|\?[^#]*)?$
```

Group 1 is the device ID and group 2 is the service. The target forwarded to the phone is group 3, or `/` if group 3 is empty. If group 3 starts with `?`, a `/` is put in front of it. The prefix is `/d/<device>/<service>`.

| Public request | Device | Service | Target sent to the phone | `X-Forwarded-Prefix` |
|---|---|---|---|---|
| `GET /d/phone1/api/hello?x=1` | `phone1` | `api` | `/hello?x=1` | `/d/phone1/api` |
| `GET /d/phone1/api/` | `phone1` | `api` | `/` | `/d/phone1/api` |
| `GET /d/phone1/api` | `phone1` | `api` | `/` | `/d/phone1/api` |
| `GET /d/phone1/api?x=1` | `phone1` | `api` | `/?x=1` | `/d/phone1/api` |
| `GET /hello` with `Host: api--phone1.relay.example.com` and suffix `relay.example.com` | `phone1` | `api` | `/hello` | not sent |
| `GET /` with `Host: my--api--phone1.relay.example.com` and suffix `relay.example.com` | `phone1` | `my--api` | `/` | not sent |

The relay looks up device IDs exactly. Registered IDs contain only lowercase letters, digits and single hyphens (section 2.3), so host-based routing, which lowercases the host name, reaches every registered device. The path pattern also accepts uppercase letters and `_` in the device part. Such a path names no registered device and gets `502`.

### 11.3 Public URLs

The relay reports one public base URL per accepted service in READY:

| Relay configuration | Public URL |
|---|---|
| without `--host-suffix` | `<public-base without trailing "/">/d/<device>/<service>/` |
| with `--host-suffix <suffix>` | `<scheme of public-base>://<service>--<device>.<suffix>/`, with `:<port>` after the suffix if `--public-base` has a port |

The relay announces the path-based form even with `--host-suffix` when `<service>--<device>` is longer than 63 characters (the DNS limit for one label) or when the device ID does not match `DEVICE_ID`. Registered device IDs always match it. Path-based URLs keep working when `--host-suffix` is set.

### 11.4 Forwarding

The relay writes the request to the stream as DATA:

1. The request line, with the target from section 11.2 and the original method and HTTP version.
2. The original header lines in their original order and with their original names, written as `Name: value`. The relay removes every header whose name starts with `X-Forwarded-` (case-insensitive).
3. These headers, added after the original ones:

   | Header | Value |
   |---|---|
   | `X-Forwarded-For` | The client address (section 11.1). |
   | `X-Forwarded-Proto` | `https` if `--public-base` starts with `https`, otherwise `http`. |
   | `X-Forwarded-Host` | The value of the request's `Host` header, if there is one. |
   | `X-Forwarded-Prefix` | `/d/<device>/<service>`, for path-based routes only. |

4. An empty line, then any body bytes that arrived together with the head, then every further byte from the public connection, unchanged.

The relay parses and rewrites only the first request head on a public connection. It copies the phone's response bytes to the public client unchanged and adds no response headers.

### 11.5 What the phone does with a stream

For each OPEN, the phone runs the gateway of the named service on the stream (`GatewayHandler.handle` with `trustForwarded = true`):

1. It reads the request head, with the same size limits as the relay and no timeout.
2. It applies a rate limit and a lockout, keyed by the OPEN field `client`. The rate limit is a bucket of 40 requests that refills at 20 per second; over the limit, the answer is `429` `Rate limit exceeded` with `Retry-After: 1`. After 10 failed access-token checks within 60 seconds, the address is locked out for 300 seconds, and the answer is `429` `Too many failed sign-ins; try again later` with `Retry-After: 300`. The app uses one such limiter for all its services, on the LAN and on the tunnel.
3. It answers public URL checks (section 12). This happens before authentication.
4. It checks the access token. Accepted forms, in this order: `X-PocketHost-Token: <token>`; `Authorization: Bearer <token>`; `Authorization: Basic` with the token as the password and any user name. A missing token gets `401` `This PocketHost service requires an access token`, and a wrong one gets `401` `Invalid access token`. Both responses carry `WWW-Authenticate: Basic realm="PocketHost: <service>"`. The app shares one handler per project between its LAN listeners and its tunnel streams. `NetworkManager.rotateToken` replaces the token in that handler (`TokenAuthenticator.replace`), so the old token is refused from the next request on.
5. If the project's workload is not running or declares no port, it answers `503` `<service> is not running` with `Retry-After: 5`. If it cannot connect to the service, it answers `502` `<service> is not accepting connections`.
6. It forwards the request to the service on 127.0.0.1. It keeps the relay's `X-Forwarded-*` headers and adds `X-Forwarded-For` from the OPEN field `client` only if the request has none. It removes the header that carried the access token and the hop-by-hop headers (`Connection`, `Keep-Alive`, `Proxy-Connection`, `Proxy-Authenticate`, `Proxy-Authorization`, `TE`, `Trailer`, and `Upgrade` unless the request is an upgrade), and it sets `Connection: close`, or `Connection: Upgrade` for an upgrade.

A compatible relay therefore:

- MUST remove the `X-Forwarded-*` headers that the public client sent and set its own, because the phone trusts these headers on tunnel streams;
- SHOULD send the real IP address of the public client, without a port, in the OPEN field `client`, because the phone's rate limit and lockout are keyed by it;
- MUST remove the `/d/<device>/<service>` prefix on path-based routes, so that the phone sees paths such as `/.well-known/pockethost-probe/<nonce>` (section 12).

## 12. Public URL check

The phone reports a public URL as verified only after a request sent to that URL has reached the phone through the tunnel and the answer has come back.

1. After a READY with a non-empty `publicUrls`, the phone checks every entry (a service and its base URL), one after the other, because each service has its own route on the relay.
2. For each entry it creates a nonce from 16 bytes of `SecureRandom` output, written as 32 lowercase hexadecimal characters, and records it as pending.
3. It sends `GET <base URL without trailing "/">/.well-known/pockethost-probe/<nonce>` with `Cache-Control: no-store`, over the internet, with a time limit of 20 000 ms.
4. The relay routes the request like any other. With a path-based URL, the phone receives the path `/.well-known/pockethost-probe/<nonce>`.
5. The gateway on the phone answers a pending nonce before it checks the access token:

   ```
   HTTP/1.1 200 OK
   Content-Type: text/plain
   Content-Length: 32
   Cache-Control: no-store
   Connection: close

   <nonce>
   ```

6. The check succeeds if the status is 2xx and the body equals the nonce. After each check, passed or not, the phone removes the nonce. A request with an unknown or expired nonce gets normal handling, which requires the access token.

Details:

- The checks run once per session, after READY.
- The status is updated after each check. `Status.verifiedServices` lists the services whose check passed in this session, and `Status.verified` is true only when every accepted service passed. The app shows a Public project as verified only if its name is in `verifiedServices`.
- A check that finishes after its session has ended, or after a newer session has started, does not change the status.
- The rate limits of the relay and of the phone apply to the checks.
- A check fails if the request times out, raises an error, or gets a wrong answer. The status detail then lists every service that has failed so far: `Connected to the relay, but the public URL for '<service>', '<service>' did not reach this phone`.
- `TunnelClient` has an option to skip the check, for relays that the phone cannot reach itself. The app does not use it.

## 13. Versioning and compatibility

- Version 1 is identified in three places: the path `/v1/tunnel`, the HELLO field `version` with the value 1, and the header `X-PocketHost-Protocol: 1`. The reference relay checks only the HELLO field.
- The reference relay rejects any other version with ERROR `version` and close code 1002. The reference client has no fallback to another version. It keeps reconnecting after a wait.
- These changes stay compatible with the reference implementations of version 1:
  - adding JSON fields, because both sides ignore unknown fields;
  - adding session-level frame types on stream 0, because both sides ignore unknown types there.
- These changes break compatibility and need a new version:
  - new frame types on non-zero streams, which a reference peer treats as a protocol violation;
  - a different initial window or a different frame layout;
  - streams opened by the phone;
  - removing a field that has no default: HELLO `services`, READY `deviceId`, OPEN `service`.
- The limits in section 8 are not negotiated.

## 14. Security considerations

- **TLS to the relay.** The app requires `wss://`, except for `ws://` to `127.0.0.1` or `localhost`, and trusts only system CAs. TLS is the only thing that authenticates the relay to the phone. The phone trusts the `X-Forwarded-*` headers on tunnel streams because it reached the relay URL that the user configured.
- **The relay sees plaintext.** TLS from public clients ends at the relay or at a proxy in front of it, and the relay parses every request head to route it. The relay can therefore read every forwarded request and response, including access tokens in `Authorization` and `X-PocketHost-Token` headers, cookies and bodies. The relay cannot pass a public client's TLS connection through to the phone. Only content that the service itself encrypts inside HTTP is hidden from the relay.
- **Device token.** Whoever holds a device token can open a session as that device. A new session replaces the old one, so the holder receives that device's public traffic, including the access tokens that visitors send. The relay stores only SHA-256 hashes and compares them with `MessageDigest.isEqual`. Tokens from the CLI contain 256 random bits. The tunnel endpoint shares the per-address rate limit and lockout with public requests, so 10 unknown or missing tokens within 60 seconds lock the address out for 5 minutes. The relay logs each refused tunnel connection as a warning with the client address, never with the token. Behind a proxy without `--trust-forwarded-for true`, every client has the proxy's address, so failed attempts from anyone also lock out the phones.
- **Forwarding headers.** The relay removes client-supplied `X-Forwarded-*` headers from the first request head of a connection. It does not remove `Forwarded` or `X-Real-IP`. Services should take the client address from `X-Forwarded-For`. With `--trust-forwarded-for true` the relay believes the last entry of the last `X-Forwarded-For` header line that its TCP peer sends. This is safe only when that peer is a proxy that appends the address it saw.
- **Information exposure.** `/` and `/healthz` tell anyone how many devices are connected. Device IDs and service names appear in public URLs.
- **Public URL check.** A nonce contains 128 random bits and is pending for at most 20 seconds. Only pending nonces are answered without the access token.
- **Resource bounds.** The relay allows 512 connections in total, 10 seconds for a request head, 10 seconds for HELLO after the upgrade, and 50 requests per second (burst of 100) per client address. Each session has at most 64 streams with a window of 131 072 bytes per stream and direction. The per-address limit counts requests, not open connections.

## 15. Checklist for other implementations

A relay that works with the reference client:

- accepts the upgrade at `/v1/tunnel`, authenticates `Authorization: Bearer <token>` against stored SHA-256 hashes, and answers `401` for an unknown token;
- reads HELLO as the first message and answers with READY containing `deviceId`, `publicUrls` and `rejected`, or with ERROR `version` and close code 1002;
- keeps one session per device;
- opens streams with new non-zero IDs, at most 64 at a time;
- starts each stream with a credit of 131 072 bytes, sends DATA within its credit, and returns credit with WINDOW as it consumes data;
- answers WebSocket pings within 20 seconds and tunnel PING frames with PONG;
- removes client-supplied `X-Forwarded-*` headers, adds its own (section 11.4), and removes the path prefix;
- does not cache responses to `/.well-known/pockethost-probe/<nonce>`.

A client that works with the reference relay:

- sends `Authorization: Bearer <device token>`, and may send `X-PocketHost-Protocol: 1`;
- sends HELLO on stream 0 as its first message, within 10 seconds of the upgrade;
- accepts OPEN at any time after HELLO, including before READY;
- accepts a RESET on a stream after it has sent END on that stream, because the reference relay usually ends streams this way (section 6.2);
- sends binary messages of at most 262 144 bytes;
- starts each stream with a credit of 131 072 bytes, sends DATA within its credit, and returns credit with WINDOW as it consumes data;
- sends a WebSocket frame at least every 90 seconds and answers tunnel PING frames with PONG;
- ignores session-level frames of types it does not know.

## 16. Tests

- `core/src/test/kotlin/dev/pockethost/core/tunnel/TunnelMuxTest.kt`: 6 JVM tests, passed. They join two multiplexers through in-memory queues and cover: encoding and decoding a frame; rejecting a truncated frame; an echo of 300 000 bytes over a 16 384-byte window; a RESET reaching the reader with its reason; closing a session failing every open stream; DATA larger than the window being a protocol violation.
- `relay/src/test/kotlin/dev/pockethost/relay/RelayIntegrationTest.kt`: 10 JVM tests, passed on 2026-11-27. Each test runs the relay, the OkHttp-based `TunnelClient`, a gateway and a small HTTP service in one process over loopback, with a `ws://127.0.0.1` relay URL. They cover: a public request reaching the service with the access token enforced on the phone (`401` without it), prefix removal, `X-Forwarded-Prefix` and the shape of the public URL; the public URL check; a 900 000-byte upload and a 1 500 000-byte download under flow control; `502` for an offline device and `404` for an unknown route; a wrong device token leading to `AUTH_FAILED` with `401`; reconnection after the relay restarts; 12 concurrent requests; host-based routing, where `/` and `/v1/tunnel` under a host route reach the service, a service name contains `--`, and the announced URL keeps the port; `--trust-forwarded-for`, where only the last entry of the last `X-Forwarded-For` line is used; and an authenticated tunnel that never sends HELLO being closed with 1002.
- `relay/src/test/kotlin/dev/pockethost/relay/RelayCliTest.kt`: 2 JVM tests, passed on 2026-11-27. They cover the `serve` option checks (unknown, value-less and repeated options, `--port`, `--trust-forwarded-for`, `--public-base`) and the devices-file checks (bad IDs, bad hashes, duplicate IDs).
- Not covered by automated tests: TLS in the relay, the `429` responses and the device-token lockout, the `503` response, a version mismatch, the liveness timeout, session replacement, WebSocket upgrades through the tunnel, a failing public URL check, and public URL checks for more than one service.
- Not executed: a relay on a real public server, traffic over the internet, a TLS certificate from a CA, and a tunnel from the Android emulator to a relay.

See [TESTING.md](TESTING.md) for how the tests are run.
