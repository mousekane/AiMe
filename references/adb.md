# ADB channel (owner opt-in)

`adb.*` runs in the same `run` as `phone.*` (`target:"phone"` or `"both"`; never in a browser-only run). It reaches the phone through adbd on the device itself, so it works where the accessibility path is refused: the lock screen and sensitive apps. It is off until the owner switches it on and authorizes AiMe's key in AiMe settings on the phone, and it needs TCP debugging on port 5555, which the owner opens themselves and which does not survive a reboot. Pause and owner takeover still apply.

## Check before you rely on it

`return adb.status()` reports `state`: `disabled`, `no_key`, `port_closed`, `unauthorized` or `ready`, plus `enabled`, `has_key`, `pin_set`, `connected`, `port_open`, `ime_enabled` and `ime_current`. It only probes the port; it never triggers Android's authorization prompt. Only the owner's tap in AiMe settings does that, so on `adb_disabled`, `adb_unavailable` or `adb_unauthorized` tell the owner what to switch on or authorize instead of retrying.

## Unlock first, in one run

On a locked phone, call `adb.unlock()` before anything else; do not ask the owner to unlock locally and never ask for the PIN in chat. It wakes the phone, swipes the PIN pad up and enters the PIN stored on the phone exactly once, pressing ENTER only if the phone is still locked. It takes no arguments. A failure throws catchable `unlock_failed` and is never retried for you: do not loop it, because wrong PINs count toward Android's lockout. Attempts cool down for at least 10 seconds (`adb_cooldown`). With no PIN stored it only wakes and swipes, which opens a swipe-only lock screen.

```ts
try { return adb.unlock() } catch (e: any) { return e?.code }
```

## Drive what phone.* cannot touch

- `adb.tap({x, y})`, `adb.swipe({x1, y1, x2, y2, duration_ms})`, `adb.key("back")` and `adb.input("keyevent 66")` send raw input in real display pixels. No tree comes back; verify with a screenshot or by returning to `phone.read()` once a readable screen is up.
- `adb.type("Hello")` types printable ASCII, including into password fields and sensitive apps. Non-ASCII is refused with `invalid_args`.
- `adb.imeType("你好")` types any text, Chinese included, through the built-in AiMe keyboard: AiMe switches to its keyboard through adbd, commits the text to the focused field, and switches back to the owner's keyboard. Tap the field first (`adb.tap` in a sensitive app). The owner enables the AiMe keyboard once (setup optional step 6); without that it throws `ime_not_enabled` and nothing is typed. No focused field throws `ime_no_input`. The result carries `length` and `ime_restored`; when `ime_restored` is false, follow `restore_hint` instead of retyping. The text is never logged. `adb.status()` also reports `ime_enabled` and `ime_current`.
- `adb.shell("getprop ro.product.model")` runs a full shell command. Output is capped at 64 KiB (`truncated` says so) and a nonzero `exit_code` is returned, not thrown. `timeout_ms` defaults to 10000, at most 30000. Never put a PIN or password in a command; commands are not written to the activity log, but they are still yours to keep clean.

Prefer `phone.*` whenever it can do the job: it sees the screen, returns the settled tree and respects Sensitive App Guard. Switch to `adb.*` on `device_locked`, `blocked_app`, `protected_ui`, `ime_password` or `sensitive_field`, and switch back as soon as the screen is readable again.
