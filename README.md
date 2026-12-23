# v2rayNG-LAN

A portfolio-grade fork of [2dust/v2rayNG](https://github.com/2dust/v2rayNG) engineered for **zero-configuration LAN & Mobile Hotspot proxy sharing (Host + Client)** on modern Android (Android 13–16+). Share any Xray/WireGuard/VLESS/VMess tunnel from your phone to tablets, secondary phones, iOS, macOS, and Windows without root and without ever manually retyping randomized Hotspot IP addresses.

## The Problem

Sharing a VPN or proxy from an Android phone over Mobile Hotspot has three persistent pain points on modern Android:
1. **Randomized Hotspot Subnets:** Android randomizes the hotspot bridge IP (e.g., `10.164.238.9` -> `10.92.114.41`) every time the hotspot toggles, breaking static client configs.
2. **Android `mdnsd` Port Collision & Multicast Filtering:** Android's built-in `mdnsd` owns UDP `5353` for unicast traffic, and many OEM hotspot bridges (`ap_br_swlan0`) filter or drop multicast replies (`224.0.0.251:5353`).
3. **Extra Client Apps & Race Conditions:** Users previously needed a separate third-party proxy client app on secondary Android devices and had to manually start devices in strict order.

## Engineering Architecture

### 1. Dual-Channel Host Responder (`LanMdnsManager`)
When **Allow connections from the LAN** and **Broadcast LAN hostname (mDNS)** are enabled on the Host device:
- **Standard RFC 6762 mDNS (`224.0.0.251:5353`)**: Answers `.local` A-record queries for `v2ray-lan.local` (customizable) across active local interfaces (`ap_br_swlan*`, `swlan*`, `wlan*`, `eth*`) for native cross-platform compatibility (iOS/macOS Bonjour, Windows, Linux). Automatically joins newly brought-up hotspot interfaces if the hotspot is toggled on after the VPN starts.
- **Conflict-Free Unicast Discovery (`UDP 10853`)**: Runs alongside `:5353` so Android-to-Android hotspot discovery never collides with Android's system `mdnsd` daemon and never depends on hotspot multicast forwarding.
- **Subnet-Aware IPv4 Selection**: Dynamically matches the requester's `/24` subnet when multiple local interfaces are active, prioritizing hotspot bridges over Wi-Fi.

### 2. Race-Free `.local` Client Resolver (`CoreOutboundBuilder`)
Point any outbound profile (e.g., a standard `SOCKS` profile) on a Client device to **`v2ray-lan.local:10808`**:
- Executes on a dedicated worker thread bound to the physical Wi-Fi/Ethernet `Network` (`bindSocket`) to prevent `NetworkOnMainThreadException` and VPN routing loops.
- Simultaneously queries `<gateway>:10853`, `<gateway>:5353`, and `224.0.0.251:5353` for sub-100ms resolution.
- **Graceful Gateway Fallback**: If the Client connects to the Hotspot *before* the Host starts `v2rayNG-LAN`, the resolver falls back to the active private Wi-Fi/Hotspot default gateway IP so traffic begins flowing the exact moment the Host starts — with zero manual reconnect required.

### 3. Zero-Permission Wi-Fi Auto-Connect (`LanAutoConnectManager`)
- Optional **Auto-connect to LAN host** toggle in Settings (for Client devices).
- Uses `ConnectivityManager.NetworkCallback` (no Location permission required): whenever Wi-Fi connects and the selected profile targets a `.local` host, it probes for the Host on UDP `10853`/`5353` and automatically starts the VPN tunnel when detected — and cleanly stops it when leaving the Hotspot.

## Setup Guide

### Host Device (Phone sharing VPN over Hotspot/Wi-Fi)
1. Import your VPN/proxy profile (e.g., WireGuard, VLESS, VMess) in **v2rayNG-LAN**.
2. Open **Settings**:
   - Enable **Allow connections from the LAN**.
   - Keep **Broadcast LAN hostname (mDNS)** enabled (default: `v2ray-lan.local`).
   - Keep **SOCKS5 UDP** enabled.
   - Recommended for lowest latency inside WireGuard tunnels: set **Remote DNS** to `1.1.1.1` (avoids nested DoH TLS handshakes) and disable **Enable sniffing** / **IPv6** if unused.
3. Turn on Mobile Hotspot and tap Connect.

### Client Device (Android Tablet / Secondary Phone)
1. In **v2rayNG-LAN**, add a **SOCKS** profile:
   - **Address:** `v2ray-lan.local`
   - **Port:** `10808`
2. *(Optional)* In **Settings**, enable **Auto-connect to LAN host** and set **Remote DNS** to `1.1.1.1`.
3. Connect to the Host's Hotspot — **v2rayNG-LAN** discovers the Host automatically and routes traffic through the tunnel.

### Other Platforms (iOS, macOS, Windows)
Set the Wi-Fi / System proxy for the Hotspot network once to **`v2ray-lan.local`** on port **`10808`** (supports both SOCKS5 and HTTP).

## Releases & Upstream

- Pre-built signed `arm64-v8a` APKs are published under [Releases](https://github.com/Bish-Mikh/v2rayNG-LAN/releases) using upstream-aligned tags (`<upstream-version>-lan.<rev>`, e.g., `2.4.8-lan.1`).
- Based on [2dust/v2rayNG](https://github.com/2dust/v2rayNG) (GPL-3.0). All upstream Xray-core protocols and features remain intact.
