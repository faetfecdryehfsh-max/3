MASTER PROJECT PROMPT — vitRemote + AppPilot
Baseline: successful GitHub build 6 source archive (6-main.zip), updated 2026-12-14.

PURPOSE
Maintain and upgrade the existing Android vitRemote application and its AppPilot Admin website. Preserve the working application architecture and all existing features. Make changes in-place; do not replace working code with mockups or remove functionality to make a new feature easier.

NON-NEGOTIABLE PRESERVATION
1. Keep the original vitRemote local HTTPS remote-control server and its existing PIN/code-confirmation pairing flow.
2. Keep the original MediaProjection permission prompt and existing screen-capture behavior. Do not remove, suppress, delay, or bypass the prompt that occurs in the established Accessibility-enabled flow.
3. Keep the original local controller, remote pointer/touch, tap, swipe, scroll, keyboard/text input, navigation controls, and local preview.
4. Keep Firebase AppPilot separate from the original local HTTPS/PIN connection. AppPilot uses the Firebase Realtime Database channel; do not make the old vitRemote controller depend on Firebase.
5. Keep the five original AppPilot features, Feature 6, the cloud video pipeline, kiosk controls, and launcher recovery behavior. Do not regress any existing feature.
6. Never claim a feature is fully working unless its source, successful CI build, and relevant physical-device behavior have actually been checked. Report platform limitations honestly.

FIREBASE / ADMIN
- Firebase project: waw24444-80291
- Realtime Database: https://waw24444-80291-default-rtdb.firebaseio.com/
- Device records: /apppilot/devices
- Commands: /apppilot/commands/{deviceId}
- Results: /apppilot/results/{deviceId}
- Existing design intentionally uses no Firebase sign-in and no anonymous authentication. Explain that unauthenticated/public database rules can expose devices and commands; do not silently change the authentication design.
- Device registration begins after the app's Accessibility service is enabled. Keep stable device identity, heartbeat/lastSeen, online state, package inventory, feature targets, and per-device settings.
- Every feature package selector must list all installed launchable/queriable packages, including vitRemote itself. Do not filter out context.packageName. Respect Android package-visibility rules and the existing QUERY_ALL_PACKAGES declaration.
- Admin must support selecting a device and configuring each feature's own target package and ON/OFF setting.

OFFLINE / STALE DEVICE COMMAND QUEUE
- Admin must still write a command to Firebase even when the displayed device status is OFFLINE or stale. Do not block command submission based only on the status badge.
- A device with internet and an active Firebase command listener can receive the queued command even if Admin's displayed online/lastSeen state is stale.
- If the device has no internet, the command cannot execute immediately. It remains in Firebase and can be delivered when the app/service reconnects and its listener resumes.
- Keep a bounded expiry (24 hours) so very old actions are not unexpectedly executed. Expired commands must return a clear failure result and be removed.
- Show clear Admin feedback: saved/queued, waiting for execution, device recently checked in, or offline/stale and will execute after reconnection. Do not falsely report execution before a device result arrives.
- Avoid duplicate execution when listeners reconnect; preserve command IDs and result handling. Keep command history/results understandable.
- Do not assume “OFFLINE” means the phone has no internet; it may simply mean heartbeat/status has not refreshed. Conversely, do not promise delivery if the Firebase listener is not running or connectivity is absent.

ORIGINAL APPILOT FEATURES
Feature 1 — App detection / website WebView
- Independent selected package and enable switch.
- Admin-configurable website URL and interactive full-screen immersive WebView.
- Website changes from Admin/Firebase must synchronize to the phone.
- Support normal website interactions such as scrolling, tapping, and form interactions within Android WebView.
- Configurable protected keyword list per device. Inspect only exposed, non-editable accessibility text while the Feature 1 WebView is visible. If a protected keyword matches, close the WebView and return to the normal app/selected package as implemented.
- Never inspect or upload passwords, OTPs, payment details, editable field contents, or other private values. Do not transmit page text or matched values.

Feature 2 — Typed automation
- Admin-configurable typed command sequences; no voice requirement.
- Preserve supported command types such as OPEN, CLOSE, FIND, TAP, TYPE, WAIT, SCROLL, SWIPE, LONG PRESS, BACK, HOME, RECENTS, notifications, quick settings, and accessible-text SCRAPE where supported.
- Show command results and history. Scraping is limited to text exposed by Accessibility; do not extract private editable values.

Feature 3 — App open/close
- Independent selected package and enable switch.
- Keep the existing open and close behavior. CLOSE may return Home; do not claim Android can force-stop arbitrary third-party apps without privileged access.
- Preserve best-effort Recents dismissal only where the UI is exposed to Accessibility.

Feature 4 — Physical touchscreen shield
- Independent selected package and enable switch.
- Preserve touch blocking and remote release/restore behavior.
- Keep the local emergency release combination (Volume Up + Volume Down).
- Do not trap the device owner or prevent normal recovery.

Feature 5 — Smart form detection/fill
- Independent selected package and enable switch.
- Detect accessible form fields and expose useful field names/labels for review.
- Allow user-reviewed JSON/bulk field fill. Do not auto-submit forms.
- Exclude password, OTP, payment, and other sensitive fields. Do not upload entered values.

Feature 6 — Accessibility Remote Control and Node Preview
- Separate Admin page/section, independent from MediaProjection and cloud video.
- Own device selector, package selector, connection status, ON/OFF switch, refresh-node-tree action, expandable accessibility node hierarchy, selected-node details, remote tap, long-press, scroll, swipe, and text entry where supported.
- Display command history and action results.
- This feature must not request or depend on MediaProjection screen-capture permission.
- Accessibility can only see/control nodes exposed by the foreground app. Custom-rendered, protected, secure, or inaccessible UI may not expose usable nodes. Refresh the tree before acting on stale node paths.

ACCESSIBILITY ONBOARDING
- When Accessibility is disabled, show a clear explanation/disclosure and a direct Open Accessibility Settings action. The user must explicitly enable the service in Android Settings.
- If already enabled, do not unnecessarily show the onboarding again.
- Keep the existing user-approved exit/continue behavior from the current baseline.
- Preserve the established MediaProjection prompt transition exactly; Accessibility onboarding is not a replacement for screen-capture consent.

CLOUD VIDEO / FULL-SCREEN REMOTE CONTROL
- Keep the cloud WebRTC video pipeline and Firebase offer/answer/ICE signalling.
- Admin full-screen must expand the entire cloud panel, not just the video: video, status, and remote navigation controls (Back, Home, Recents, Swipe Up) remain available.
- Keep pointer display and video-coordinate-mapped tap/drag/swipe commands.
- Keep browser local preview controls separate from cloud video.
- Android continuous screen capture still requires explicit MediaProjection consent. WebRTC is transport and does not bypass Android permission.
- If only STUN is configured, direct WebRTC may fail on restrictive networks; do not claim universal connectivity or TURN fallback unless actually implemented and tested.

KIOSK / APP PROTECTION
- Keep independent selected package and ON/OFF control in Admin.
- Existing implementation is Accessibility-based and best-effort, not Device Owner/Lock Task. Do not claim it can guarantee system-wide Home/Recents blocking.
- Preserve Back availability as currently specified; do not silently intercept all system navigation.
- Android background-launch and OEM restrictions may prevent relaunching a selected app. Report actual result.

LAUNCHER ICON HIDE / SHOW
- Optional only, with clear on-device disclosure and explicit device-owner confirmation before hiding.
- Require and verify a persistent recovery notification/action before disabling the launcher alias. If notification permission/recovery is unavailable, leave the icon visible.
- Admin must be able to request Show/Restore. Preserve a reliable local recovery path.
- Never hide silently, never disguise the app, and never prevent the owner from disabling Accessibility or uninstalling the app.

ADMIN UI
- Maintain six feature selectors plus the independent kiosk target.
- Include device list, online/last-seen state, feature enable switches, package selectors, Feature 1 URL/keyword configuration, typed command console/sequence runner, Feature 3 controls, Feature 4 controls, Feature 5 review/fill, Feature 6 node preview/control, cloud video, remote pointer/touch controls, command results/history, and launcher icon recovery controls.
- The cloud panel full-screen mode must include its controls and allow exiting fullscreen.
- Clearly distinguish queued commands from commands actually executed and completed.

BUILD / DELIVERY / TESTING
- Use the successful build 6 source as the baseline supplied by the project owner.
- Keep Gradle, Android Gradle Plugin, Kotlin, compileSdk, dependencies, manifest declarations, package names, Firebase configuration, and signing setup compatible with the current repository unless a verified build requirement demands a change.
- Run the repository's GitHub Actions debug and release builds after edits. Fix compiler errors without deleting features.
- Check XML parsing, Admin JavaScript syntax, ZIP integrity, and source diffs.
- On the target Android phone, test: original local PIN pairing; MediaProjection prompt and local video; cloud video connect/reconnect; all six feature selectors including vitRemote; each feature's ON/OFF and package target; commands while device status is stale but internet/Firebase listener is active; command delivery after real offline-to-online reconnection; expiry; Feature 6 tree/actions without MediaProjection; kiosk limitations; icon hide confirmation and restore.
- Provide exact files changed, build run links/results, and device test results. Clearly mark anything not tested. Do not promise “all features working” based only on static source inspection.

DELIVERY
Return a complete updated project ZIP with all original source files retained, plus this master prompt in both Markdown and plain text. Include an update changelog and an honest verification report. Do not provide a partial project or a mockup in place of source code.


## FINAL ADDITION — TRANSPARENT AUTOMATIC LAUNCHER-ICON HIDING
- This is an optional, device-owner-controlled preference. It is OFF by default.
- Before Accessibility is enabled, the on-device Accessibility guide explains that enabling this option hides only the launcher entry, not the app from Android Settings > Apps, Accessibility settings, package inventory, or system records.
- The device owner must explicitly choose “I understand — enable”. No remote Admin command may silently grant this consent.
- After consent is stored and Android reports the Accessibility service enabled, MainActivity automatically disables only the exported launcher activity-alias. Do not disable the application, Accessibility service, Firebase bridge, foreground services, or other components.
- Hiding is fail-safe: first create and verify the persistent recovery notification with a “Restore icon” action. If notifications are denied/disabled or the channel is blocked, leave the launcher icon visible.
- Provide a persistent in-app launcher settings control to disable automatic hiding and restore the launcher icon.
- Admin ICON_SHOW_REQUEST and the notification Restore icon action restore the launcher alias and turn automatic hiding OFF. ICON_HIDE_REQUEST must continue to require an on-device confirmation; remote Admin alone cannot silently hide it.
- Keep the app identifiable in Android Settings and Accessibility settings. The device owner must always be able to disable Accessibility and uninstall the app.
- Do not describe this as making the app invisible or undetectable. Android/OEM launchers may cache icons; refresh/reboot may be needed on some devices.
- Preserve the existing MediaProjection prompt and every prior feature exactly. Automatic launcher handling must not intercept, suppress, delay, or replace the MediaProjection consent flow.
- Test on Android 10 / Infinix X657C and at least one newer Android version: consent OFF, consent ON, notification permission denied, hide after Accessibility enable, restore from notification, restore from Admin, opt-out from app settings, service restart, reboot, and MediaProjection prompt regression.
