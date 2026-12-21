# Kita — earnings AppPilot Admin

The Admin page connects to the Firebase Realtime Database at the project configured in `index.html`. AppPilot device registration does not use the original vitRemote PIN or local HTTPS pairing. The original vitRemote controller remains available separately through its local HTTPS/PIN server.

## Features

- Feature 1: per-device package target, website URL override, ON/OFF switch.
- Feature 2: per-device automation target, ON/OFF switch, typed command sequence and command results.
- Feature 3: per-device OPEN/CLOSE target and ON/OFF switch.
- Feature 4: per-device physical touch-block target and ON/OFF switch.
- Feature 5: per-device accessible form target, ON/OFF switch, field detection and reviewed JSON bulk fill.
- Feature 7: per-device task editor for one app-active or accessibility-text trigger, URL, delay, enable state, CRUD, and execution history. It is an incremental implementation and still needs device/background-launch testing.
- Kiosk: separate ON/OFF request and device-reported status. Requires Android to have already authorized the app as Device Owner.
- Remote input: Back, Home, Recents, normalized tap, long press, and directional swipes over Firebase. These commands temporarily release and restore the Feature 4 touch shield.

## Feature 7 task editor

Feature 7 tasks are saved under the per-device revisioned configuration. Each task currently supports one trigger type (`APP_ACTIVE` or `ACCESSIBILITY_TEXT`), one optional text match, a delay, and an HTTP(S) URL. The Android task engine uses accessible non-editable text only. Multiple trigger-condition groups are not yet supported.

## Typed command examples

One command per line:

```text
OPEN WhatsApp
WAIT FOR 1s
TAP Camera
SCROLL UP
SWIPE LEFT
FIND Search
```

`OPEN app name` is a Feature 2 command and searches installed app labels/packages. Subsequent FIND/TAP/TYPE/SCROLL/SCRAPE commands require the active package to match the selected Feature 2 target. `CLOSE` returns Home; it does not force-stop another app.

## Screen preview boundary

The original controller preview embedded in this Admin page still uses the phone's local HTTPS/PIN controller and requires network reachability to that endpoint. Firebase is used for AppPilot commands/settings, not continuous video. A WebRTC cloud-video panel is included in the Admin page. It uses Firebase signalling and supports configurable TURN server entries; direct STUN may not traverse every NAT. See `WEBRTC-CLOUD-CAPTURE-UPDATE-2026-12-17.md` for configuration and verification limits.

## Device status

The Android app publishes a stable Android ID-derived device key and a 20-second heartbeat. Admin marks a device ONLINE only when `online=true` and `lastSeen` is under 90 seconds old, RECONNECTING when the server-side online flag remains set but the heartbeat is 90–180 seconds old, and OFFLINE otherwise. Older random-ID records from previous installs can remain as stale OFFLINE records and may need manual cleanup in Firebase.

## Security warning — no login

This project deliberately has no Firebase Authentication, anonymous sign-in, PIN, or pairing for AppPilot. If Firebase rules allow unauthenticated read/write access, anyone who can reach the database may read device metadata and issue commands. Do not expose public rules for sensitive or unattended devices. A password check in browser JavaScript is not server-side protection.

## Limits

- Accessibility can only inspect and interact with content exposed by an app's accessibility tree.
- Feature 5 excludes password, OTP, and payment fields and never submits a form.
- Websites may block WebView sign-in or embedded browsing; HTTPS is preferred. HTTP cleartext is allowed for user-selected URLs but is not encrypted.
- Ordinary AccessibilityService key filtering cannot reliably block all Home/Recents system gestures or the physical power key.
- Kiosk has an independent package selector and ON/OFF control. It uses Accessibility window monitoring and best-effort Home/Recents key filtering; Back remains available. It does not use Device Owner or Lock Task. Android may block background relaunch.
