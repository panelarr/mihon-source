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
| `mem_limit`, `pids_limit` | Bound what a misbehaving extension can take. Start with 1 GB, see [Memory](#memory). |
| No Docker socket, no host network | Nothing in mihon-source needs them. |

### Memory

**Give the container 1 GB.** The Java heap may take half of the limit. The rest is for what lives outside it (extensions' classes, compiled code, threads, buffers, the JavaScript engine) and for files in a tmpfs `/tmp`, which count too. If the container keeps reaching its limit or swaps a lot, as it may with many extensions, give it 1.5 GB. Don't go below 768 MB, and lower `MIHON_CACHE_MAX_MB` there too: a full cache takes 40% of the heap at that size. These figures come from test extensions and an emulated limit, so take 1 GB as a starting point.

The image's JVM options keep the process small and give memory back after a burst of work, such as a host's check of thousands of series: some of it while it runs, the rest within about 10 minutes of quiet. Repeated checks of 3,000 series on three small test sources, with the options for a 1 GB limit, took:

| | Before | Now |
|---|---|---|
| Resident memory after checks 4 to 12 | 763 to 799 MB | 509 to 636 MB |
| After a quiet time | 793 MB (30 seconds) | 454 MB (10 minutes) |

About 175 MB of either is in use, most of it the result cache: its default `MIHON_CACHE_MAX_MB` of 64 counts results as they are sent, and they take about 150 MB in memory. Real extensions need more than the test ones, so expect higher numbers.

**Pages an extension works on.** Some sites cut their pages up, and the extension puts them back together in memory. That takes about 12 bytes for each pixel, 70 MB for a page of 2000 × 3000, so the service limits how much of the heap such pages take at once:

| Limit | Pages of 2000 × 3000 at once | Largest single page |
|---|---|---|
| 768 MB | 1 | about 12 million pixels |
| 1 GB | 2 | about 22 million pixels |
| 1.5 GB | 4 | about 42 million pixels |

- Other pages wait, and sources take turns. When the pages being worked on take longer than 10 seconds, another source's page gets in beside them if it fits, unless one of them is waiting for more memory. Waiting doesn't count towards a source's timeouts and holds no place in its concurrency limit. A page that waited a minute fails with `ABORTED` and can be retried. Pages that need no such work don't wait for memory themselves.
- A waiting page keeps one of the 16 requests for pages and images that can go to one host at a time. With 16 pages of one host in line, everything else on that host waits too, such as a search or a plain picture. Other hosts aren't affected.
- A page larger than that fails with `UNSUPPORTED` and says so; more memory helps. Its size is read from the file's header, so a small file of a huge picture does no harm.
- Long strips are where this shows. At 1 GB, a page of 800 × 20,000 that an extension puts back together passes, and one of 1600 × 15,000 is refused. An extension that makes a bitmap for each slice needs more, so for it 1200 × 15,000 is refused too. If that happens, give the container more memory, 1.5 GB for these sizes.
- At 1 GB, 6 and 12 such pages at once went through without a failure in repeated runs, also beside a check of hundreds of series. The service then took about 750 MB.

**What this doesn't cover:** work on threads an extension starts itself (only the size of each picture is checked there), pictures it keeps after the request, its own pixel arrays, and very large answers that aren't pictures. These can still fill the heap.

**When the heap is full the service ends** (`-XX:+ExitOnOutOfMemoryError`), so give the container a restart policy, as the example does. Calls under way then fail and can be retried. Without the option the error can hit a thread whose call then never ends, and its title stays locked while the health check still passes.

The options are in `JAVA_OPTS`. **Setting `JAVA_OPTS` yourself replaces all of them**, so start from the line in the [Dockerfile](../Dockerfile). To change only the heap's share, copy the whole line and change `-XX:MaxRAMPercentage`.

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

The address can also be set on that page, which needs no restart and then [overrides `MIHON_WEBVIEW_URL`](configuration.md#setting-the-browsers-address): after that, turn the browser off or change its address there (or use **Use MIHON_WEBVIEW_URL** to go back to the variable).

**What the browser can reach.** It runs pages and scripts that sites and extensions choose, and they have access to whatever its container can reach on the network: the internet, mihon-source and any proxy on its network, and probably the host and your local network too. A separate Docker network keeps it away from the containers on other networks only as long as nothing on its network forwards for it: a proxy that is also on another network does (see [With a VPN](#with-a-vpn)). Restrict it with a firewall if that matters.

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

### With a VPN

Use gluetun as a proxy ([some sources through a VPN](#some-sources-through-a-vpn-recommended); make the profile the default to cover every source). The browser connects to a source's proxy itself, so gluetun must be on both networks: give the service below `networks: [default, webview]`. The browser keeps a direct route of its own, so this is not a kill switch for it.

**This undoes the separation between the two networks.** gluetun's HTTP proxy connects to whatever gluetun can reach, so a page of a source that uses it can reach the containers on `default`, including the solver, which has no login, and gluetun's own control server (port 8000), which without the first file below lets anyone stop the VPN. Add both protections:

`auth-config.toml`, which closes every route of the control server:

```toml
[[roles]]
name = "closed"
auth = "none"
routes = []
```

`post-rules.txt`, which stops gluetun, and so its proxy, from opening connections to private IPv4 addresses outside the tunnel:

```
iptables -I OUTPUT -o eth+ -d 10.0.0.0/8 -m conntrack --ctstate NEW -j REJECT
iptables -I OUTPUT -o eth+ -d 172.16.0.0/12 -m conntrack --ctstate NEW -j REJECT
iptables -I OUTPUT -o eth+ -d 192.168.0.0/16 -m conntrack --ctstate NEW -j REJECT
```

```yaml
services:
  gluetun:
    # ... as below, plus:
    networks: [default, webview]
    volumes:
      - ./auth-config.toml:/gluetun/auth/config.toml:ro
      - ./post-rules.txt:/iptables/post-rules.txt:ro
```

The rules don't cover IPv6 or Docker networks outside those three ranges, and a VPN server with a private address stops working with them. If you already have gluetun files at those two paths, merge them. These two files were tried with `qmcgaw/gluetun:v3` in a similar stack, **not with this example**.

**Don't combine the browser with [everything through the VPN](#everything-through-the-vpn)** unless no other container is on any of gluetun's networks (the example's solver is on one). The browser then has to share gluetun's network (`network_mode: "service:gluetun"` instead of `networks:`, and `MIHON_WEBVIEW_URL=http://127.0.0.1:9222`), where port 9222 is open to every container on those networks; if there are any, you must block it there yourself. The rules above don't: they cover outgoing connections only. Pages also share loopback with gluetun's control server (so keep `auth-config.toml`) and with mihon-source's metrics port, if you set one. This setup is **untested**.

## VPNs

mihon-source doesn't run VPN tunnels itself. A tunnel needs `NET_ADMIN` and a `tun` device, which conflicts with the hardening above. Instead, run a VPN container that exposes a proxy, and point network profiles at it. [gluetun](https://github.com/qdm12/gluetun) does this for many providers, with OpenVPN or WireGuard, and has a built-in HTTP proxy (port 8888).

### Some sources through a VPN (recommended)

```yaml
services:
  gluetun:
    image: qmcgaw/gluetun:v3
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

Alternatively, attach mihon-source to gluetun's network namespace (if you run the browser for WebView sources, read [With a VPN](#with-a-vpn) first):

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
