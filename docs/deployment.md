# Deployment and hardening

mihon-source runs third-party code: every extension you install executes inside the service's JVM. Its classloader hides the service's own classes, but it is **not a sandbox**: an extension can do anything the process can, including reading files the process can read and opening network connections. So treat the container as the security boundary and give it as little as possible.

[`compose.example.yaml`](../compose.example.yaml) puts all of this together.

## The container

| Setting | Why |
|---|---|
| `read_only: true` | Nothing outside `/data` can be changed, by the service or by an extension. Tested: the service runs and installs extensions with a read-only root. |
| `tmpfs: /tmp:rw,exec` (e.g. 128 MB) | The JVM and the JavaScript engine need a scratch directory, and it must allow running code (see below). |
| Volume on `/data` only | All state lives there ([configuration](configuration.md)). Nothing else needs to persist. |
| `cap_drop: [ALL]` and `no-new-privileges` | The service needs no Linux capabilities. |
| Non-root user | The image runs as uid 10001. Don't override it with root. |
| `mem_limit`, `pids_limit` | Bound what a misbehaving extension can take. About 1 GB is plenty for dozens of extensions. |
| No Docker socket, no host network | Nothing in mihon-source needs them. |

### Why `/tmp` needs `exec`

Extensions' HTTP clients decode zstd-compressed answers with a native library. It is unpacked into the JVM's temporary directory (`java.io.tmpdir`) and loaded from there, which a `noexec` mount forbids. Without it, every request to a site that answers with zstd fails (`UnsatisfiedLinkError … failed to map segment from shared object`, reported to hosts as a failed source), while other sites keep working.

So mount `/tmp` with `exec`, as in the example. The image also protects itself: its entrypoint checks whether code can run from `/tmp` and, if not, uses `/data/tmp` instead (emptied at every start), and says so on standard error. Set `MIHON_TMP_DIR` to choose the directory yourself. The service also logs a warning at startup when its temporary directory can't run code. A read-only root with a `noexec` `/tmp` therefore still works, as long as `/data` allows running code (Docker volumes do).

Outside the image, start the JVM with `-Djava.io.tmpdir=<a directory that allows running code>` (in `JAVA_OPTS`) if your `/tmp` is `noexec`.

The image has a health check: it turns healthy once the service is ready (installed extensions loaded, `GET /readyz` answers 200), so compose can wait for it with `depends_on: {mihon-source: {condition: service_healthy}}`. Starting with many extensions can take a while, hence the 60-second start period. The probe also runs by hand as `mihon-source healthcheck [URL]` and follows `MIHON_PORT`; set `MIHON_HEALTHCHECK_URL` if the service listens elsewhere.

Run it as its own container, separate from anything holding other data: an extension can read whatever this container can see.

## Secrets

- Set the admin token yourself with `MIHON_ADMIN_TOKEN_FILE`, pointing at a Docker secret, rather than an environment variable that shows up in `docker inspect`. Every `MIHON_*` variable also has a `_FILE` form.
- Back up `/data/secret.key`, or set `MIHON_SECRET_KEY`/`MIHON_SECRET_KEY_FILE`. Stored proxy passwords can't be decrypted without it.
- Tokens, API keys, cookies and proxy credentials are never logged. Logs are safe to ship to a log collector.

## Network

- **TLS:** mihon-source serves plain HTTP and gRPC. For anything beyond localhost or a private network, put a reverse proxy with TLS in front (it must allow HTTP/2 for gRPC clients). Give clients scoped API keys, not the admin token.
- **Metrics:** `/metrics` on the main port needs a token. `MIHON_METRICS_PORT` serves it without one, so only publish that port on an internal network.
- **Solvers:** run FlareSolverr/Byparr without publishing their ports. Only mihon-source needs to reach them.
- **Outbound access:** extensions need to reach their sites, so outbound HTTP(S) is required. Restricting it further (egress filtering, a proxy for everything) is possible with network profiles.

## The browser for WebView sources

Some sources need a WebView. They work only with a headless Chromium running beside mihon-source (see [configuration](configuration.md#the-browser-service-for-webview-sources)). It is optional and off by default. [`compose.example.yaml`](../compose.example.yaml) has it in the `webview` profile:

```sh
MIHON_WEBVIEW_URL=http://webview:9222 docker compose -f compose.example.yaml --profile webview up -d
```

Put `MIHON_WEBVIEW_URL` in an `.env` file to keep it across runs. To turn the browser off again, remove the variable, run `docker compose -f compose.example.yaml --profile webview rm -sf webview`, then `up -d` without the profile. To check it, use **Test** on the Integrations page of the admin UI.

**What the browser can reach.** It runs pages and scripts that sites and extensions choose, and they have access to whatever its container can reach on the network: the internet, mihon-source and any proxy on its network, and probably the host and your local network too. A separate Docker network keeps it away from the other containers' networks, not from those. Restrict it with a firewall if that matters.

| Setting | Why |
|---|---|
| Port 9222 never published, nor put behind a reverse proxy | DevTools has no login: whoever reaches it controls the browser and every source's cookies in it. Only mihon-source should reach it. |
| Its own network, with mihon-source and the proxies WebView sources use | It needs outbound internet access, but no databases or other services. |
| `--force-webrtc-ip-handling-policy=disable_non_proxied_udp` | Without it a page can use WebRTC to send UDP past the source's proxy. |
| Non-root `user` with `HOME=/tmp`, read-only root, tmpfs `/tmp` | The image runs as root by default. The entrypoint turns Chromium's sandbox off (`--no-sandbox`), so the container is the security boundary. |
| `cap_drop: [ALL]`, `no-new-privileges` | The browser needs no Linux capabilities. |
| `mem_limit` (1 GB), `pids_limit`, `shm_size` | It takes roughly 110 MB idle and can take several hundred with heavy pages open. |

It stores nothing: cookies live in mihon-source.

**Without compose**, run the same image with the settings above (the example file is the reference), then set `MIHON_WEBVIEW_URL=http://<browser host>:9222` on mihon-source and restart it. Check that port 9222 is closed to other containers and to your network.

**With a VPN.** The browser connects to a source's proxy itself, so the proxy must be reachable from its network: give the gluetun service below `networks: [default, webview]`. When [everything goes through the VPN](#everything-through-the-vpn), a browser in its own container does **not** use the tunnel. Give it `network_mode: "service:gluetun"` too, instead of `networks:`, and set `MIHON_WEBVIEW_URL=http://127.0.0.1:9222`.

## VPNs

mihon-source doesn't run VPN tunnels itself. A tunnel needs `NET_ADMIN` and a `tun` device, which conflicts with the hardening above. Instead, run a VPN container that exposes a proxy, and point network profiles at it. [gluetun](https://github.com/qdm12/gluetun) does this for many providers, with OpenVPN or WireGuard, and has a built-in HTTP proxy (port 8888).

### Some sources through a VPN (recommended)

```yaml
services:
  gluetun:
    image: qmcgaw/gluetun:latest
    cap_add: [NET_ADMIN]
    devices: [/dev/net/tun]
    environment:
      VPN_SERVICE_PROVIDER: <your provider>
      VPN_TYPE: wireguard            # or openvpn
      WIREGUARD_PRIVATE_KEY: <key>   # or OPENVPN_USER / OPENVPN_PASSWORD, see gluetun's docs
      SERVER_COUNTRIES: <country>
      HTTPPROXY: "on"                # the built-in HTTP proxy, on port 8888
    restart: unless-stopped
    # No published ports: only mihon-source talks to the proxy.

  mihon-source:
    # ... as in compose.example.yaml
```

Check gluetun's documentation for your provider's variables. Then, in the admin UI (Integrations) or with `PutProfile`:

1. Add a network profile `vpn` with the proxy URL `http://gluetun:8888`.
2. Assign it to the sources that should use the VPN, or make it the default profile so every source does.

Sources without the profile keep their direct connection, and you can have several VPN containers (one per country, say) as separate profiles. If gluetun's tunnel goes down, its proxy stops forwarding, so those sources fail instead of falling back to your own connection.

### Everything through the VPN

Alternatively, attach mihon-source to gluetun's network namespace:

```yaml
services:
  gluetun:
    # ... as above, plus:
    ports:
      - "8902:8902"   # mihon-source's port is published on gluetun now
  mihon-source:
    network_mode: "service:gluetun"
    # no "ports:" here, and no "networks:" (compose refuses both with network_mode)
```

All of mihon-source's traffic then goes through the VPN, and gluetun's kill switch blocks traffic when the tunnel is down. It's all or nothing, though: every source and every solver call uses the VPN, per-source choices aren't possible, and mihon-source is reachable only through gluetun's published ports.
