# remote — working notes for Claude

Read this once at the start of a session in this repo. It captures the things that are not obvious from the code alone and that you will otherwise have to rediscover the hard way.

## What this app actually is

- Repo directory is `remote`, Kotlin package is `org.officialmesh.remote`, launcher title is `Meshbot Remote`, and the app identifies itself to the meshbot peer as `meshbot-remote`. These names all refer to the same thing — don't "fix" inconsistencies; the spelling differs by venue on purpose.
- It is a **TCP client**, not a server. The phone dials meshbot. The direction was inverted in `d50de57`; any comments or variable names that still imply "we listen" are stale and worth updating as you touch them.
- The single TCP link carries **three multiplexed concerns**: hook control, console mirroring, and (optionally) a tunnelled radio. They share one socket via portnum discrimination inside the peer frame. Changes to framing / the control-op vocabulary require matching changes on the meshbot side.

## Build before declaring done

Any Kotlin / resource / manifest / gradle change must be verified with a real build before you tell the user it's done. Reading the diff is not enough — the AGP + Kotlin + view-binding toolchain catches real errors (unresolved `R.` refs, view-binding class drift, missing imports, layout-ID renames) that look fine in the diff.

From the repo root:

```
./gradlew assembleDebug
```

- First run in a fresh shell can take ~1 minute; incremental runs are typically sub-second.
- The only thing that matters is the last line saying `BUILD SUCCESSFUL`. Errors show up as `e: file:line …` — fix and re-run.
- `./gradlew compileDebugKotlin` is a faster subset if you only touched Kotlin, but prefer the full `assembleDebug` before handing back, so resource / manifest issues are also caught.
- Do not rely on "looks trivial" as a substitute for building. Rename a view ID and the binding class silently changes shape; miss a layout-to-code rename and you'll only find out at runtime.
- Do not suppress warnings or delete failing test code to get green. Fix the root cause.

If the build fails for a reason unrelated to your change (Gradle daemon weirdness, SDK not found, etc.), surface it to the user — don't paper over it.

## How to actually test changes

This app is an Android foreground service that talks to remote services and physical radios. Unit-testable surface is small; most behaviour is integration.

- There is no emulator path for the BLE / USB transports or for a real meshbot — they need physical devices.
- To exercise a change end-to-end, the user runs `adb install -r app/build/outputs/apk/debug/app-debug.apk` on a real phone and watches `adb logcat`. Useful filters: `Remote/Link`, `Remote/Pump`, `Remote/BLE`.
- When you change UI, say so explicitly in your hand-back — you cannot verify it yourself. Don't claim "tested" for anything you only compiled.
- For logic that doesn't need Android, unit tests go under `app/src/test/java/` and run with `./gradlew test`.

## Commits

**Never commit unless the user asks.** "commit this", "make a commit", "push it up" — otherwise leave `git` alone. This repo's flow is: user reviews the diff, then tells you when to commit. Volunteering a commit is unwanted.

When the user does ask:

- Look at `git log` first and match the style. Current convention: short imperative subject, no Conventional-Commits prefix, no emoji, occasional short body. Example subjects from recent history:
  - `Migrate to tabbed UI: Connect / Hooks / Console`
  - `Add proto_version handshake on the meshbot link`
  - `Simplify UI: remove pre-start device picker, START always goes headless`
- Stage specific files by name rather than `git add -A` / `git add .` — avoids sweeping up `local.properties`, stray build output, or unrelated edits.
- Never `--amend` a pushed commit; create a new one.
- Never `--no-verify` / `--no-gpg-sign` unless the user explicitly asks. If a hook fails, fix the underlying issue.
- Never force-push without explicit permission, and never to `main`.
- Do not push after committing unless asked.
- If the working tree has unrelated changes, flag them and ask — do not bundle them in silently.

## Things to preserve (learned the hard way)

- **`MeshbotLink` retries on its own** with exponential backoff. Any code path that wants a "switch the target and reconnect" semantic must first `stop()` the existing link and null the reference — a plain `startLink` is a no-op if one already exists. (This is exactly the bug that manifested as "the IP I entered isn't the one it connects to" — a retry loop pinned to the stale host.)
- **Control-plane and data-plane share the socket.** The control plane is JSON on portnum 357; the data plane is raw `FromRadio` / `ToRadio` protobuf on portnum 359. Don't collapse these or reorder frames — meshbot disambiguates purely by portnum.
- **BLE ops must be serialised.** Android silently drops any GATT op issued while another is in flight. The single-token `bleGate` semaphore in `BleConnection` enforces this; preserve it if you refactor.
- **`AttachedDevicePump` uses the serial framing on the device side and strips/adds it at the peer-link boundary.** The peer frame already provides length prefixing, so double-framing the protobuf would break meshbot.
- **Hook/console listeners are multi-subscriber** via `CopyOnWriteArrayList` on `ProxyService` because both the Hooks tab and the Console tab observe the 357-stream. A single `var onHookReply` would clobber one of them.
- **`local.properties` is untracked and machine-specific.** Don't commit it, don't assume a path.

## Where to look for things

- Peer-frame parsing / serialisation: `ProtoReader.kt` (the `parsePeerFrame` and `buildPeerFrame` helpers).
- Control-op vocabulary (client → meshbot): grep for `"op":"` in the Kotlin source — `ProxyService`, `HooksMgr`, `ConsoleMgr`, `AttachedDevicePump`, `MeshbotLink`.
- Control-op vocabulary (meshbot → client): the `when (obj.optString("op"))` branches in `HooksMgr.onPacket`, `ConsoleMgr.onPacket`, `ProxyService.onHookReply`.
- SharedPreferences keys: defined as `private const val KEY_*` at the top of `ConnectFragment.kt` and `ProxyService.kt`. Prefs file name is `"remote"`. Renaming it again would orphan any stored prefs from prior installs — don't do it without a migration.

## Style

- Match the existing code — short files, `private const val TAG = "Remote/…"` at the top, `Log.i` / `Log.w` / `Log.d` directly, no timber / no logger wrappers.
- Don't introduce a new dependency for something the standard library already does. The project has no protobuf library on purpose (`ProtoReader.kt` is hand-rolled); keep it that way unless the user asks.
- Don't add comments that just re-state the code. Do add a short comment when there's a non-obvious invariant or a workaround for a specific firmware quirk — the existing "BLE operations must be serialized" and "FROMNUM notifications are gated" comments are the pattern to follow.
- UI strings live in `app/src/main/res/values/strings.xml`. Don't hard-code user-visible text in Kotlin if an existing string resource fits.
