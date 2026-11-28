# Running the PocketHost relay

To share a service publicly, the PocketHost app connects out to a relay that you run. The relay accepts HTTP requests from the internet and forwards them to the phone through that outbound connection, the tunnel. This guide describes the reference relay in the `:relay` module: how to build it, register devices, run it with TLS, and connect a phone.

The wire protocol is specified in [RELAY_PROTOCOL.md](RELAY_PROTOCOL.md). Related documents: [ARCHITECTURE.md](ARCHITECTURE.md), [THREAT_MODEL.md](THREAT_MODEL.md), [TESTING.md](TESTING.md), [FEASIBILITY.md](FEASIBILITY.md), [../SECURITY.md](../SECURITY.md) and [../README.md](../README.md).

## What the relay does and does not do

The relay:

- accepts one tunnel per device at `/v1/tunnel`, authenticated with a device token;
- routes public requests to a device and a service by URL path (`/d/<device>/<service>/`) and, if you enable it, by host name;
- forwards bytes in both directions and does not change responses;
- limits open connections and the request rate per client address, and locks out an address that presents too many unknown device tokens.

The relay does not:

- run code. It has no way to start processes. Projects run only on the phone, while Hosting Mode is on.
- check access tokens. The gateway on the phone checks the project's access token on every request.
- write files. It reads the devices file and the optional TLS keystore at startup and writes log lines to standard error.
- log public requests.
- obtain or renew TLS certificates.

The relay can see the traffic it forwards. TLS from visitors ends at the relay or at the proxy in front of it, and the relay reads each request head to route it. Whoever controls the relay machine can therefore read requests and responses, including the access tokens that visitors send, cookies and bodies. Run the relay on a machine you control, and treat it as part of your trust boundary (see [THREAT_MODEL.md](THREAT_MODEL.md)).

## Requirements

- JDK 17 or newer. The relay is compiled for Java 17 (`relay/build.gradle.kts`).
- A server that phones and visitors can reach, with a DNS name.
- A TLS certificate for that name from a public CA. The app trusts only Android's system CA store (`app/src/main/res/xml/network_security_config.xml`), so a self-signed certificate or a private CA does not work. Serve the full certificate chain.
- For host-based routing: a wildcard DNS record and a wildcard certificate (see [Routing and DNS](#routing-and-dns)).

## Build

Run from the repository root:

```sh
./gradlew :relay:installDist        # Linux, macOS
gradlew.bat :relay:installDist      # Windows
```

This creates `relay/build/install/pockethost-relay/`, with the start script `bin/pockethost-relay` (`bin/pockethost-relay.bat` on Windows) and the libraries in `lib/`. To build a zip archive instead, run `./gradlew :relay:distZip` (or `gradlew.bat :relay:distZip`). The archive is written to `relay/build/distributions/`.

> Note: these paths follow the defaults of Gradle's `application` plugin, with `applicationName = "pockethost-relay"` and the main class `dev.pockethost.relay.MainKt`. They were not checked by running the build for this guide. The generated start script uses `JAVA_HOME` if it is set, and otherwise `java` from the `PATH`.

The Gradle build also contains the Android app (`:app`), and Gradle configures every module (`org.gradle.configureondemand=false` in `gradle.properties`). A relay build on a machine without the Android SDK has not been tested.

The examples below call the start script `pockethost-relay`. Use its full path, for example `relay/build/install/pockethost-relay/bin/pockethost-relay`.

To run the relay's tests: `./gradlew :relay:test`.

## Register a device

Each phone needs its own device entry: a device ID and the hash of a device token.

```sh
pockethost-relay new-device phone1
```

The command prints:

```
Device token (enter this in PocketHost, then discard it):
  <64 hexadecimal characters>
Add this line to your devices file:
  phone1 <64 hexadecimal characters>
```

- The first value is the device token: 32 random bytes, written as 64 lowercase hexadecimal characters. Enter it on the phone, then discard it. The relay cannot show it again, because it keeps only the hash.
- The second line is the entry for the devices file: the device ID and the SHA-256 of the token.
- `new-device` only prints. It does not change any file and does not contact a running relay.
- A device ID has 1 to 32 characters: lowercase letters and digits, in groups joined by single hyphens, such as `phone1` or `pixel-8`. It cannot start or end with a hyphen or contain `--`. Any other ID stops the command with `error: invalid device id '<id>' (1-32 lowercase letters or digits, single hyphens between them)`, followed by the usage text, and exit status 2. The same rule applies in the devices file, so every device can also be reached by host-based routing.
- The device ID appears in public URLs.
- Without an ID, or with more than one, the command prints `error: new-device takes exactly one device id` and the usage text, and exits with status 2.

### Devices file

The devices file has one device per line:

```
# PocketHost relay devices
phone1 <SHA-256 of phone1's token, 64 lowercase hexadecimal characters>
tablet <SHA-256 of tablet's token, 64 lowercase hexadecimal characters>
```

- Each line holds exactly two fields, a device ID and a hash, separated by whitespace.
- Empty lines and lines that start with `#` are ignored. A comment after an entry on the same line is an error.
- `serve` checks every line. The device ID must follow the rule in [Register a device](#register-a-device), the hash must be exactly 64 lowercase hexadecimal characters, and each device ID may appear only once. At the first problem, `serve` prints an error that names the line, such as `error: devices file line 3: device 'phone1' is listed twice`, followed by the usage text, and exits with status 2.
- If the file does not exist, `serve` prints `error: devices file '<path>' does not exist` and the usage text, and exits with status 2.
- `serve` reads the file only at startup. Restart the relay after every change.
- The file contains no usable credential: the relay hashes whatever token a phone presents, so presenting a hash does not work. The file does list your device IDs.

### Revoke or replace a device token

- To revoke a device, delete its line and restart the relay. The phone then gets `401` and shows "auth failed".
- To replace a token, run `new-device` with the same ID, replace the old line with the new one, restart the relay, and enter the new token on the phone (see [Connect the phone](#connect-the-phone)). The app reconnects with the new token at once.

## Start the relay

```
pockethost-relay serve --devices <file> --public-base <url> [options]
```

| Flag | Default | Meaning |
|---|---|---|
| `--devices <file>` | required | Path of the devices file. |
| `--public-base <url>` | required | The URL at which visitors reach the relay, such as `https://relay.example.com`. The relay builds the public URLs from it. It also sets `X-Forwarded-Proto` to `https` if the value starts with `https`, and to `http` otherwise. With `--host-suffix`, only its scheme and port are used. Give the scheme and host, plus the port if it is not the default, and no path. The relay checks only that the value starts with `https://` or `http://`. |
| `--bind <address>` | `127.0.0.1` | Address to listen on. With the default, only the same machine can connect. Use `0.0.0.0` or a specific address to accept connections from the network. |
| `--port <port>` | `8080` | TCP port, from 1 to 65535. One port carries both tunnels and public requests. |
| `--host-suffix <domain>` | not set | Turns on host-based routing for `<service>--<device>.<domain>`. Phones then receive URLs in that form. |
| `--trust-forwarded-for <true or false>` | `false` | With `true`, takes the client address from the last entry of the last `X-Forwarded-For` header line. Any value other than `true` or `false` is an error. Use `true` only behind a reverse proxy. |
| `--tls-keystore <file>` | not set | Serves TLS with this PKCS#12 keystore. Without it, the relay speaks plain HTTP. |
| `--tls-password-env <name>` | `RELAY_TLS_PASSWORD` | Name of the environment variable that holds the keystore password. Used only with `--tls-keystore`. |

How `serve` reads its options:

- Every option takes a value. An unknown option, an option at the end without a value, and an option given twice are errors.
- `--port` must be a number from 1 to 65535, `--trust-forwarded-for` must be `true` or `false`, and `--public-base` must start with `https://` or `http://`.
- Without `--devices` or `--public-base`, `serve` reports `--devices is required` or `--public-base is required`.
- Each of these mistakes prints `error: <message>` and the usage text, and `serve` exits with status 2, without a stack trace. Other startup failures, such as a keystore that cannot be opened or a port that is already in use, end with a Java exception.

When it is ready, `serve` prints a line such as:

```
PocketHost relay on 127.0.0.1:8080 with 2 device(s)
```

It runs until it is stopped. On shutdown, for example on SIGTERM, it closes every tunnel with the reason `relay shutting down`, and the phones start reconnecting.

Running `pockethost-relay` without a command, or with an unknown command, prints the usage text and exits with status 2.

## TLS

The phone connects only over TLS (`wss://`). The one exception, `ws://` to `127.0.0.1` or `localhost`, is for testing with a relay that the phone reaches on its own loopback address. Visitors send access tokens in their requests, so serve them over HTTPS as well.

There are two ways to provide TLS.

### Option 1: a reverse proxy in front of the relay

A TLS-terminating proxy such as Caddy or nginx accepts connections on port 443 and forwards them to the relay on the same machine. A proxy can renew certificates automatically; the relay cannot.

Start the relay on loopback and let it trust the proxy's `X-Forwarded-For`:

```sh
pockethost-relay serve --devices /etc/pockethost-relay/devices.txt \
  --public-base https://relay.example.com \
  --bind 127.0.0.1 --port 8080 --trust-forwarded-for true
```

The proxy must:

1. forward WebSocket upgrades for `/v1/tunnel`, with the path unchanged;
2. forward the `Authorization` header unchanged;
3. forward the original `Host` header, which the relay copies to `X-Forwarded-Host` and uses for host-based routing;
4. put the address it received the connection from at the end of the `X-Forwarded-For` header, by appending to the existing header, by adding its own line after it, or by replacing it. The relay uses only the last entry of the last `X-Forwarded-For` line, so anything a visitor puts in the header is ignored;
5. talk HTTP/1.1 to the relay, which parses only HTTP/1.x.

Use `--trust-forwarded-for true` with a proxy. Without it, every client, visitors and phones alike, appears with the proxy's address, for example `127.0.0.1`. All visitors then share one rate limit on the relay (50 requests per second, burst of 100) and one on the phone (20 per second, burst of 40). In addition, 10 failed access-token attempts from anyone within 60 seconds lock every visitor out for 5 minutes, and 10 unknown device tokens from anyone within 60 seconds lock every client of the relay out for 5 minutes, phones included.

Do not use `--trust-forwarded-for true` when visitors can reach the relay directly. Any visitor could then set `X-Forwarded-For` and choose the address that the relay and the phone use for rate limiting and lockout.

Example Caddyfile. Caddy obtains the certificate and forwards WebSocket upgrades. This example has not been tested with PocketHost.

```
relay.example.com {
	reverse_proxy 127.0.0.1:8080
}
```

Example nginx server block. The certificate paths are placeholders. This example has not been tested with PocketHost.

```nginx
server {
    listen 443 ssl;
    server_name relay.example.com;
    ssl_certificate     /etc/letsencrypt/live/relay.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/relay.example.com/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
    }
}
```

### Option 2: TLS in the relay

The relay can terminate TLS itself with a PKCS#12 keystore:

```sh
export RELAY_TLS_PASSWORD='<keystore password>'
pockethost-relay serve --devices /etc/pockethost-relay/devices.txt \
  --public-base https://relay.example.com \
  --bind 0.0.0.0 --port 443 \
  --tls-keystore /etc/pockethost-relay/relay.p12
```

- The relay reads the keystore password from the environment variable named by `--tls-password-env` (default `RELAY_TLS_PASSWORD`), so the password does not appear on the command line. If the variable is not set, `serve` prints `error: environment variable <name> (keystore password) is not set` and the usage text, and exits with status 2.
- The same password must open the keystore and the private key in it.
- The relay reads the keystore once, at startup. After a certificate renewal, rebuild the keystore and restart the relay.
- Listening on port 443 usually needs extra privileges. The systemd example below grants only the capability to bind low ports.
- Do not use `--trust-forwarded-for` in this setup.

You can build the keystore from PEM files with OpenSSL. This is an example; the command asks for the export password:

```sh
openssl pkcs12 -export -in fullchain.pem -inkey privkey.pem -out relay.p12
```

## Routing and DNS

### Path-based routing (default)

- DNS: one A or AAAA record for the relay's name.
- Public URL of a service: `https://relay.example.com/d/<device>/<service>/`.
- The relay removes `/d/<device>/<service>` from the path before it forwards a request, and sends it in `X-Forwarded-Prefix`. For `https://relay.example.com/d/phone1/api/hello?x=1`, the service receives `/hello?x=1`. `RelayIntegrationTest` covers this case.
- A service that writes absolute links, such as `/static/app.css`, must build them from `X-Forwarded-Prefix`. Otherwise the browser requests `https://relay.example.com/static/app.css`, which the relay answers with `404`.

### Host-based routing (`--host-suffix`)

- DNS: a wildcard record, for example `*.relay.example.com`, that points to the relay.
- Certificate: one that covers `*.relay.example.com`, and `relay.example.com` for the tunnel URL, in the proxy or in the keystore.
- Start the relay with `--host-suffix relay.example.com`. Write the suffix in lowercase: the relay lowercases the `Host` header but not the suffix.
- Public URL of a service: `https://<service>--<device>.relay.example.com/`. The relay forwards paths unchanged and sends no `X-Forwarded-Prefix`.
- The URL takes its scheme and port from `--public-base`. With `--public-base https://relay.example.com:8443`, for example, the phone shows `https://api--phone1.relay.example.com:8443/`.
- Path-based URLs keep working. The phone shows the host-based URL, except for a service whose `<service>--<device>` is longer than 63 characters, the DNS limit for one label. For such a service the relay announces the path-based URL.
- A request whose host name is a host route always goes to the service, also for `/`, `/healthz` and `/v1/tunnel`. The relay's status page and the tunnel endpoint stay available on host names that are not host routes, so phones must use a tunnel URL such as `wss://relay.example.com/v1/tunnel`.

The relay splits the host label at the last `--`. Device IDs cannot contain `--` or uppercase letters, so service names that contain `--` are routed correctly, and the relay's lowercasing of the host name does not affect device IDs. `RelayIntegrationTest` covers the root page, `/v1/tunnel` under a host route, a service name with `--`, and a URL with a port.

## Connect the phone

1. On the relay machine, register the device, add its line to the devices file, and restart the relay.
2. In PocketHost, open Settings. Under "Relay (public access)", tap "Set up relay".
3. In the "Relay URL" dialog, enter the tunnel URL, for example `wss://relay.example.com/v1/tunnel`, and tap "Next". The app parses the URL and accepts `wss://`, or `ws://` only to `127.0.0.1` or `localhost` ("Use a wss:// URL (TLS is required for the relay)"). The path must end with `/v1/tunnel` ("The URL should end in /v1/tunnel"), and the URL must not contain a user name or password, a query or a fragment. The relay accepts the tunnel only at exactly `/v1/tunnel`, so a path in front of it works only if a proxy removes it.
4. In the "Device token" dialog, paste the token from `new-device` and tap "Save". The card then shows "Device token: Saved (encrypted)". The app stores the token encrypted with AES-256-GCM, under a key protected by the Android Keystore.
5. Open the project and, in the "Sharing" card, choose "Public". If no relay is set up, the app answers "Set up a relay in Settings first". The card offers sharing only for projects that declare a port. A project is announced to the relay only when it has an active deployment.
6. Turn on Hosting Mode. The tunnel runs only while Hosting Mode is on and at least one Public project has an active deployment. Relay and Sharing settings changed while Hosting Mode is off take effect when it starts.

The "Sharing" card then shows the state of the public URL:

| What the card shows | Meaning |
|---|---|
| "Connecting to the relay…" | First connection attempt. |
| The URL and "Connected to the relay; verifying the public URL…", or the URL and the reason a check failed | The relay has assigned the URL, but this project's public URL check has not passed. |
| The URL and "Reachable from the internet (verified end to end)" | A request from the phone to this project's public URL came back through the tunnel. |
| "Reconnecting to the relay: <detail>" | The connection failed, and the app is retrying. |
| A detail such as "The relay rejected this device's token (HTTP 401)" | Authentication failed. The app tries again only after the relay URL or device token changes, or after Hosting Mode restarts. |

The app checks the public URL of each Public project separately and shows a project as verified only when its own check passed. It shows a public URL only after the relay has assigned it, and never builds one itself. If a check fails, the URL stays visible with the reason instead of "verified". The "Status" line in Settings shows the tunnel state: "Connected and verified" (every Public project passed its check), "Connected", "connecting", "reconnecting", "auth failed", or "Not in use (no public projects, or hosting is off)". Each can be followed by a detail.

Visitors must present the project's access token in one of these ways:

- `Authorization: Bearer <access token>`;
- `X-PocketHost-Token: <access token>`;
- as the password at the browser's sign-in prompt, with any user name.

The project's "Sharing" card shows the access token ("Show") and copies it ("Copy"). Example request:

```sh
curl -H "Authorization: Bearer <access token>" https://relay.example.com/d/phone1/api/
```

### Changing settings while Hosting Mode is on

- Saving a different relay URL or device token in Settings ("Change") rebuilds the tunnel at once, also after an authentication failure. Saving the same values again does not reconnect.
- Switching a project that has an active deployment to or from Public makes the tunnel reconnect and announce the new set of services.
- "Rotate" in the "Sharing" card replaces the access token at once. The running LAN listeners and the tunnel refuse the old token from the next request on. An exchange that was authenticated before the rotation, such as an open WebSocket, is not cut off.
- A deploy alone does not re-announce services. A Public project that gets its first active deployment while Hosting Mode is on is announced only after the next Sharing or relay change, a change of the phone's Wi-Fi or VPN address, or a restart of Hosting Mode. See [KNOWN_ISSUES.md](KNOWN_ISSUES.md).

## Example systemd unit

This unit is an example. It has not been tested.

```ini
# /etc/systemd/system/pockethost-relay.service
[Unit]
Description=PocketHost relay
After=network-online.target
Wants=network-online.target

[Service]
User=pockethost-relay
Group=pockethost-relay
# The start script uses JAVA_HOME, or java from the PATH. Adjust the path.
Environment=JAVA_HOME=/usr/lib/jvm/java-17
ExecStart=/opt/pockethost-relay/bin/pockethost-relay serve \
    --devices /etc/pockethost-relay/devices.txt \
    --public-base https://relay.example.com \
    --bind 127.0.0.1 --port 8080 \
    --trust-forwarded-for true
Restart=on-failure
RestartSec=5
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

The relay code writes no files, so a read-only file system (`ProtectSystem=strict`) does not get in its way. For TLS in the relay (option 2), change the flags in `ExecStart` as shown in that section, remove `--trust-forwarded-for true`, and add:

```ini
# A file readable only by root, containing the line RELAY_TLS_PASSWORD=<keystore password>
EnvironmentFile=/etc/pockethost-relay/tls.env
AmbientCapabilities=CAP_NET_BIND_SERVICE
```

To install, copy the contents of `relay/build/install/pockethost-relay/` to `/opt/pockethost-relay/`, create the `pockethost-relay` user, and run `systemctl daemon-reload` and `systemctl enable --now pockethost-relay`. The relay's output goes to the journal: `journalctl -u pockethost-relay`.

## Security hardening checklist

- [ ] Phones and visitors reach the relay only over TLS, with a certificate from a public CA and the full chain.
- [ ] The relay is not reachable over plain HTTP from the internet: it is bound to `127.0.0.1` behind a proxy, or it uses `--tls-keystore`.
- [ ] `--trust-forwarded-for true` is set only when the relay listens on loopback behind a proxy that sets `X-Forwarded-For`.
- [ ] Each phone has its own device entry. Device tokens are entered on the phone and then discarded.
- [ ] Unused devices are deleted from the devices file, and the relay was restarted afterwards.
- [ ] The relay runs as an unprivileged user, with a read-only file system where possible.
- [ ] The keystore password is in an environment file readable only by root, not in the unit file or on the command line.
- [ ] The keystore and the devices file are readable only by root and the relay user.
- [ ] The firewall opens only the port of the TLS endpoint.
- [ ] If the number of connected devices should stay private, the proxy blocks `/` and `/healthz` on the relay's own host name.
- [ ] The logs are checked for frequent `device <id> reconnected; closing its previous session` lines. Repeated replacements can mean that two phones, or someone else, use the same device token.
- [ ] The logs are checked for `tunnel connection from <address> refused` warnings. Many of them can mean that someone is guessing device tokens.
- [ ] The JDK and the proxy receive security updates.
- [ ] The people who use your public services know that the relay operator can read their traffic.

## Troubleshooting

### Status on the phone

| Status or detail | Likely cause | What to do |
|---|---|---|
| "auth failed · The relay rejected this device's token (HTTP 401)" | The token's hash is not in the devices file, the relay was not restarted after an edit, or the token was mistyped. | Check the line and restart the relay. If the token was wrong, save the correct one in Settings, and the app reconnects at once. If only the relay side changed, turn Hosting Mode off and on. |
| "auth failed · ... (HTTP 403)" | A proxy in front of the relay refused the request. The reference relay never sends `403`. | Check the proxy configuration. |
| "reconnecting · relay refused the connection (HTTP 429)" | The phone's address is over the relay's rate limit, or it is locked out for 5 minutes after 10 unknown device tokens within 60 seconds from that address. Behind a proxy without `--trust-forwarded-for true`, every client shares the proxy's address. | Wait for the lockout to end, fix the device that sends a wrong token, and set `--trust-forwarded-for true` behind a proxy. |
| "reconnecting · relay refused the connection (HTTP 404)" | The URL path is not exactly `/v1/tunnel` when it reaches the relay, for example because of a path prefix that no proxy removes, or a proxy changed the path. | Fix the relay URL or the proxy. |
| "reconnecting · relay refused the connection (HTTP 400)" | A proxy does not forward the WebSocket upgrade headers. | Configure the proxy for WebSocket upgrades. |
| "reconnecting · relay refused the connection (HTTP 502)" or another proxy error | The proxy cannot reach the relay. With `--host-suffix`, a tunnel URL whose host name has the form `<service>--<device>.<suffix>` also gets `502`, because the relay routes that name to a service. | Check that the relay runs and that the proxy points to its `--bind` address and `--port`. Use the relay's own host name in the tunnel URL. |
| "reconnecting · SSLHandshakeException: ..." | Android does not trust the certificate: it is self-signed, from a private CA, expired, for another name, or served without its intermediate certificates. | Use a certificate from a public CA with the full chain. |
| "reconnecting · UnknownHostException: ..." or "ConnectException: ..." | Wrong host name, DNS, firewall, or the relay listens only on `127.0.0.1` without a proxy. | Check DNS, the firewall, `--bind` and `--port`. |
| "reconnecting · SocketTimeoutException: sent ping but didn't receive pong ..." | The relay did not answer a WebSocket ping within 20 seconds, for example after a network change. | None if it is rare. The app reconnects by itself. |
| "reconnecting · relay closed the connection (1000: replaced by a new connection)" | Another connection with the same device token replaced this one. If it repeats, two phones use one token. | Give each phone its own device. |
| "reconnecting · relay closed the connection (1000: relay shutting down)" | The relay was stopped or restarted. | None. The phone reconnects when the relay is back. |
| "reconnecting · relay closed the connection (1000: timeout)" | The relay received nothing from the phone for 90 seconds. | Check the phone's network. The app reconnects by itself. |
| "reconnecting · relay closed the connection (1002: unsupported version)" | The phone and the relay use different protocol versions. The app keeps retrying. | Update the relay or the app. |
| "reconnecting · relay closed the connection (1002: no hello)" | The relay received no message within 10 seconds after the upgrade. The app sends HELLO at once, so something between them held it back. | Check the proxy and the network between the phone and the relay. |
| "reconnecting · protocol error: ..." | One side broke the protocol (see [RELAY_PROTOCOL.md](RELAY_PROTOCOL.md#101-protocol-violations)). | Report it with the detail text. |
| "Connected · Connected to the relay, but the public URL for '<service>' did not reach this phone" | The tunnel works, but a request to the public URL of each listed service did not arrive back within 20 seconds, got a wrong answer, or failed with an error such as a TLS or DNS error. Typical causes: a wrong `--public-base`, DNS, a proxy, or a network that does not let the phone reach its own public URL. | Open the public URL from another network. The app has no setting to skip this check. |
| "Connected · Relay did not accept: <names>" | The relay rejected these service names. Valid project names are always accepted by the reference relay. | Check that the relay is the reference relay. |
| "Set up a relay in Settings to share services publicly" | A project is Public, but no relay URL or device token is saved. | Set up the relay. |

The wait between reconnection attempts is random and grows with each failure: up to 1 second after the first failure, then up to 2, 4, 8, 16 and 32 seconds, and then up to 60 seconds. After a working connection drops, the first wait is again at most 1 second. When Android reports a change of the default network, for example from Wi-Fi to mobile data, the app ends the wait and connects at once. After `401` or `403` the app does not retry by itself. It connects again when you save a different relay URL or device token, or when Hosting Mode is turned off and on.

### Responses that visitors see

The relay and the gateway on the phone both generate responses. The body text tells them apart.

| Status | Body | From | Meaning |
|---|---|---|---|
| `200` | `PocketHost relay. <n> device(s) connected.` | relay | Request for `/` or `/healthz` on a host name that is not a host route. |
| `400` | `Malformed request` | relay | The request head was invalid, larger than 32 768 bytes, had more than 100 headers, or did not arrive within 10 seconds. |
| `404` | `No such PocketHost service` | relay | The path does not have the form `/d/<device>/<service>/...` and no host-based route matched. |
| `429` | `Slow down` | relay | More than 50 requests per second (burst of 100) from one address, tunnel connections included. `Retry-After: 1`. |
| `429` | `Too many failed device sign-ins; try again later` | relay | The address sent 10 unknown or missing device tokens to `/v1/tunnel` within 60 seconds and is locked out for 5 minutes, for public requests too. `Retry-After: 300`. |
| `502` | `The phone hosting this service is offline or not sharing it` | relay | The device has no tunnel, or it did not announce this service. `Retry-After: 10`. |
| `503` | `The phone is busy; try again` | relay | The tunnel already carries 64 streams, or it has just closed. `Retry-After: 2`. |
| no response | | relay | 512 connections are open, or the phone reset the stream before it answered. |
| `400` | `Malformed request: <reason>` | phone | The gateway could not parse the request head. |
| `401` | `This PocketHost service requires an access token` | phone | No access token was sent. |
| `401` | `Invalid access token` | phone | A wrong access token was sent. |
| `429` | `Rate limit exceeded` | phone | More than 20 requests per second (burst of 40) from one address. `Retry-After: 1`. |
| `429` | `Too many failed sign-ins; try again later` | phone | 10 wrong access tokens within 60 seconds. The address is locked out for 5 minutes. `Retry-After: 300`. |
| `502` | `<service> is not accepting connections` | phone | The workload runs, but nothing accepts connections on its port. |
| `503` | `<service> is not running` | phone | The workload is not running, or its manifest declares no port. `Retry-After: 5`. |

Neither the relay nor the gateway sends `403`.

### Relay log lines

The relay logs at levels INFO and WARNING through `java.util.logging`:

| Line | Meaning |
|---|---|
| `relay listening on <address>:<port>, public base <url>` | The relay has started. |
| `tunnel connection from <address> refused: no device token` or `... unknown device token` | WARNING. A tunnel request had no `Bearer` token or a token that matches no device. The token itself is never logged. |
| `device <id> connected with services [<names>]` | A phone connected and announced these services. |
| `device <id> reconnected; closing its previous session` | A new tunnel for the same device replaced the old one. |
| `device <id>: no traffic for 90s, dropping` | The liveness check closed a silent tunnel. |
| `device <id> session ended: <message>` | A tunnel ended because of an error. |

The relay does not log public requests.

## Limits

None of these values can be changed from the command line.

| Limit | Value |
|---|---|
| Open connections, tunnels and public requests together | 512. Further connections are closed without a response. |
| Time to receive a request head | 10 000 ms |
| Time to receive HELLO after a tunnel upgrade | 10 000 ms. Otherwise the relay closes the tunnel with 1002 `no hello`. |
| Request head size | 32 768 bytes and 100 header lines |
| Idle forwarded connection | Not limited by the relay: a read timeout on the public connection is ignored. The gateway on the phone ends the exchange when the service sends nothing for 5 minutes. |
| Requests per client address, tunnel connections included | 50 per second, burst of 100 |
| Unknown or missing device tokens per client address | 10 within 60 seconds, then a 5-minute lockout for every request from that address |
| Client addresses tracked by the rate limiter | 4 096. When there are more, the relay clears all of them. The same bound applies to the failure counts. |
| Tunnels per device | 1. A new tunnel replaces the old one. |
| Concurrent streams per tunnel | 64 |
| Flow-control window per stream and direction | 131 072 bytes |
| WebSocket message from a phone | 262 144 bytes |
| Relay ping interval | 20 seconds |
| Silence before the relay drops a tunnel | more than 90 seconds, checked every 20 seconds |
| Service name | 1 to 40 characters from `a-z`, `0-9` and `-` |
| Device ID | 1 to 32 characters: lowercase letters and digits, single hyphens between groups |
| Threads | one per open connection, plus one more per forwarded public connection |

## What has been tested

- `RelayIntegrationTest` (10 tests) and `RelayCliTest` (2 tests) passed on 2026-11-27. The integration tests run the relay, the phone's tunnel client, a gateway and a small HTTP service in one process over loopback, with a `ws://127.0.0.1` relay URL. They cover a public request with the access token enforced on the phone, prefix removal, the public URL check, a 900 000-byte upload and a 1 500 000-byte download, `502` for an offline device, `404` for an unknown route, a wrong device token, reconnection after a relay restart, 12 concurrent requests, host-based routing (the root page, `/v1/tunnel` under a host route, a service name with `--`, a URL with a port), `--trust-forwarded-for` with repeated `X-Forwarded-For` lines, and a tunnel that never sends HELLO. `RelayCliTest` covers the `serve` option checks and the devices-file checks.
- `TunnelMuxTest`: 6 JVM tests passed. They cover the frame format, flow control and stream resets.
- Not executed: a relay on a real public server, traffic over the internet, a TLS certificate from a CA, and a tunnel from the Android emulator to a relay. TLS in the relay, reverse proxies, the device-token lockout and the systemd unit have no tests. Host-based routing and `--trust-forwarded-for` are tested only in one process, without real DNS or a real proxy.

Details are in [TESTING.md](TESTING.md).
