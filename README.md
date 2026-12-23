# v2rayNG-LAN

A fork of [2dust/v2rayNG](https://github.com/2dust/v2rayNG) adding **zero-configuration mDNS LAN & Hotspot proxy discovery (Host + Client)** so Android devices can share a VPN/proxy tunnel over Mobile Hotspot or Wi-Fi LAN without ever manually updating randomized IP addresses.

## The Problem

Modern Android versions randomize the Mobile Hotspot subnet and gateway IP (e.g., `10.164.238.9` -> `10.92.114.41`) every time the hotspot restarts. When sharing a `v2rayNG` proxy from a phone to a tablet, laptop, or secondary phone:
1. Clients break every time the hotspot toggles and require manually checking and retyping the new IP.
2. Many Android hotspot bridges filter or drop standard multicast replies, breaking naive mDNS implementations.
3. Users previously needed a separate third-party proxy client app just to connect a secondary Android device.

## What v2rayNG-LAN Adds

- **Built-in RFC 6762 mDNS Host Responder (`LanMdnsManager`)**:
  - When **Allow connections from the LAN** and **Broadcast LAN hostname (mDNS)** are enabled, `v2rayNG-LAN` listens on UDP `5353` across active local interfaces (`ap_br_swlan*`, `swlan*`, `wlan*`, `eth*`) and automatically joins newly activated hotspot interfaces.
  - Dynamically responds to queries for `v2ray-lan.local` (customizable in Settings) with the host's live Hotspot/LAN IPv4 address (matching the requester's `/24` subnet when multiple interfaces are active).
  - Replies both via **direct unicast** to the requester and standard **multicast** (`224.0.0.251:5353`), ensuring compatibility across Android, Windows, macOS, and Linux.
- **Built-in Zero-Config `.local` Client Resolver (`CoreOutboundBuilder`)**:
  - Point any outbound profile (e.g., a standard `SOCKS` profile) on a client device to **`v2ray-lan.local:10808`**.
  - Before starting the Xray core, `v2rayNG-LAN` resolves `.local` hostnames via **both mDNS multicast (`224.0.0.251:5353`) and direct unicast to the active Wi-Fi default gateway (`:5353`)**, bypassing hotspot multicast filtering and VPN routing loops (`bindSocket` to the physical Wi-Fi network).
  - Eliminates the need for any separate proxy client app: **one tap on Host, one tap on Client**.

## Quick Setup

### 1. Host Device (Phone sharing VPN over Hotspot/Wi-Fi)
1. Import your VPN/proxy profile (e.g., WireGuard, VLESS, VMess) in **v2rayNG-LAN**.
2. Open **Settings**:
   - Enable **Allow connections from the LAN**.
   - Keep **Broadcast LAN hostname (mDNS)** enabled (default hostname: `v2ray-lan.local`).
3. Start your Hotspot and tap Connect in **v2rayNG-LAN**.

### 2. Client Device (Tablet / Secondary Phone)
1. Connect to the Host's Hotspot or Wi-Fi network.
2. In **v2rayNG-LAN**, add a **SOCKS** profile:
   - **Address**: `v2ray-lan.local`
   - **Port**: `10808`
3. Tap Connect — `v2rayNG-LAN` automatically discovers the Host's current IP and routes all traffic through the Host's tunnel.

## Upstream

Based on [2dust/v2rayNG](https://github.com/2dust/v2rayNG) (GPL-3.0). All upstream Xray-core protocols and features remain intact.
