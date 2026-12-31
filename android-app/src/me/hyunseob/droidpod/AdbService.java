package me.hyunseob.droidpod;

import android.content.Context;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/**
 * The owner's opt-in ADB channel: full shell and raw input through adbd on
 * this phone, for the screens the accessibility path cannot touch (the lock
 * screen, sensitive apps). It is off until the owner switches it on in
 * AiMe's settings, and only the owner's own tap there can offer the public
 * key that makes Android ask for authorization. An MCP call that finds the
 * channel off, closed or unauthorized fails at once with a code that says
 * which; it never prompts, never retries a PIN, and never logs a command,
 * typed text or the PIN.
 *
 * <p>Pause and owner takeover are not bypassed: the dispatcher checks both
 * before anything here runs, and every step of unlock checks pause again.
 * What is bypassed, deliberately and only while the owner keeps this on, is
 * the Sensitive App Guard and the lock-screen refusal.
 */
final class AdbService {
    static final String STATE_DISABLED = "disabled";
    static final String STATE_NO_KEY = "no_key";
    static final String STATE_PORT_CLOSED = "port_closed";
    static final String STATE_UNAUTHORIZED = "unauthorized";
    static final String STATE_READY = "ready";

    /** One ADB operation at a time; the dispatcher serializes inputs too. */
    private static final Object LOCK = new Object();
    private static volatile AdbClient client;
    private static volatile String cachedState = STATE_DISABLED;
    private static volatile long probeAtMs = -10_000;
    private static volatile boolean probeOpen;
    /** Uptime of the last PIN actually entered; unlock attempts cool down from it. */
    private static volatile long lastPinAtMs;
    private static final long UNLOCK_COOLDOWN_MS = 10_000;
    private static final long PROBE_CACHE_MS = 2_000;
    private static final long CONNECT_TIMEOUT_MS = 6_000;
    private static final long UI_CONNECT_TIMEOUT_MS = 90_000;
    private static final long STEP_TIMEOUT_MS = 5_000;

    private static final Map<String, Integer> KEY_CODES = new HashMap<>();
    static {
        KEY_CODES.put("back", 4);
        KEY_CODES.put("home", 3);
        KEY_CODES.put("enter", 66);
        KEY_CODES.put("escape", 111);
        KEY_CODES.put("tab", 61);
        KEY_CODES.put("space", 62);
        KEY_CODES.put("backspace", 67);
        KEY_CODES.put("delete", 112);
        KEY_CODES.put("menu", 82);
        KEY_CODES.put("app_switch", 187);
        KEY_CODES.put("volume_up", 24);
        KEY_CODES.put("volume_down", 25);
        KEY_CODES.put("power", 26);
        KEY_CODES.put("wake", 224);
        KEY_CODES.put("sleep", 223);
        KEY_CODES.put("dpad_up", 19);
        KEY_CODES.put("dpad_down", 20);
        KEY_CODES.put("dpad_left", 21);
        KEY_CODES.put("dpad_right", 22);
        KEY_CODES.put("dpad_center", 23);
    }

    private static final Set<String> INPUT_COMMANDS = new HashSet<>(Arrays.asList(
            "tap", "swipe", "keyevent", "text", "draganddrop", "roll", "motionevent", "press"));

    private AdbService() {}

    // ---- State ---------------------------------------------------------------

    /**
     * The channel state without ever prompting: disabled / no_key from the
     * owner's settings and files, ready from a live connection, otherwise a
     * bare TCP probe of 5555 (connect and hang up, no CNXN) telling
     * port_closed from unauthorized. The probe result is cached briefly so
     * status polls do not hammer adbd.
     */
    static String state(Context ctx) {
        if (!Prefs.adbEnabled(ctx)) {
            cachedState = STATE_DISABLED;
            return cachedState;
        }
        if (!AdbKeyStore.hasKey(ctx)) {
            cachedState = STATE_NO_KEY;
            return cachedState;
        }
        AdbClient c = client;
        if (c != null && !c.isClosed()) {
            cachedState = STATE_READY;
            return cachedState;
        }
        long now = SystemClock.uptimeMillis();
        if (now - probeAtMs > PROBE_CACHE_MS) {
            probeOpen = AdbClient.probePort(800);
            probeAtMs = now;
        }
        cachedState = probeOpen ? STATE_UNAUTHORIZED : STATE_PORT_CLOSED;
        return cachedState;
    }

    private static volatile long uiProbeAtMs = -10_000;
    private static volatile boolean uiProbeOpen;
    private static volatile boolean uiProbeRunning;

    /**
     * Whether 127.0.0.1:5555 listens, for the setup wizard's optional ADB
     * step and the settings checks. A bare TCP probe (connect and hang up,
     * no CNXN, so it can never trigger Android's authorization prompt),
     * refreshed off the UI thread at most every few seconds; the caller gets
     * the last answer at once.
     */
    static boolean portOpenForUi() {
        AdbClient c = client;
        if (c != null && !c.isClosed()) return true;
        long now = SystemClock.uptimeMillis();
        if (now - uiProbeAtMs > 3_000 && !uiProbeRunning) {
            uiProbeRunning = true;
            Thread probe = new Thread(() -> {
                uiProbeOpen = AdbClient.probePort(800);
                uiProbeAtMs = SystemClock.uptimeMillis();
                uiProbeRunning = false;
            }, "aime-adb-probe");
            probe.setDaemon(true);
            probe.start();
        }
        return uiProbeOpen;
    }

    /** The last computed state, for the settings screen; never probes. */
    static String cachedState(Context ctx) {
        if (!Prefs.adbEnabled(ctx)) return STATE_DISABLED;
        if (!AdbKeyStore.hasKey(ctx)) return STATE_NO_KEY;
        AdbClient c = client;
        if (c != null && !c.isClosed()) return STATE_READY;
        return cachedState;
    }

    /** Drops the live connection. Pause, service stop and switching off all call this. */
    static void disconnect() {
        AdbClient c = client;
        client = null;
        if (c != null) c.close();
        if (STATE_READY.equals(cachedState)) cachedState = STATE_UNAUTHORIZED;
        probeAtMs = -10_000;
    }

    /** The owner's switch, from the settings screen only. */
    static void setEnabled(Context ctx, boolean enabled) {
        Prefs.setAdbEnabled(ctx, enabled);
        if (!enabled) disconnect();
        probeAtMs = -10_000;
    }

    /**
     * The owner's "connect / authorize" tap: mint the key if needed and
     * offer the public key, so Android shows its authorization prompt.
     * Runs on a background thread; returns the state it reached.
     */
    static String connectFromUi(Context ctx) {
        synchronized (LOCK) {
            if (!Prefs.adbEnabled(ctx)) return STATE_DISABLED;
            try {
                KeyPair pair = AdbKeyStore.keyPair(ctx, true);
                AdbClient c = client;
                if (c != null && !c.isClosed()) {
                    cachedState = STATE_READY;
                    return cachedState;
                }
                client = AdbClient.connect(pair, true, UI_CONNECT_TIMEOUT_MS);
                cachedState = STATE_READY;
                probeAtMs = -10_000;
                return cachedState;
            } catch (AdbClient.AdbException e) {
                client = null;
                cachedState = e.kind == AdbClient.AdbException.Kind.PORT_CLOSED
                        ? STATE_PORT_CLOSED : STATE_UNAUTHORIZED;
                probeAtMs = -10_000;
                return cachedState;
            } catch (Exception e) {
                client = null;
                cachedState = STATE_UNAUTHORIZED;
                return cachedState;
            }
        }
    }

    // ---- Dispatch --------------------------------------------------------------

    static JSONObject dispatch(Context ctx, String action, JSONObject p, long deadline)
            throws Exception {
        if ("adb_status".equals(action)) {
            requireKeys(p, "adb.status");
            JSONObject out = new JSONObject();
            String state = state(ctx);
            out.put("state", state);
            out.put("enabled", Prefs.adbEnabled(ctx));
            out.put("has_key", AdbKeyStore.hasKey(ctx));
            out.put("pin_set", Prefs.adbPinSet(ctx));
            out.put("connected", STATE_READY.equals(state));
            out.put("ime_enabled", AiMeInputMethodService.isEnabled(ctx));
            out.put("ime_current", AiMeInputMethodService.isCurrent(ctx));
            // Disabled / no_key short-circuit the state probe; port_open
            // still answers the plain TCP question for setup guidance.
            boolean portOpen = STATE_READY.equals(state) || STATE_UNAUTHORIZED.equals(state)
                    || ((STATE_DISABLED.equals(state) || STATE_NO_KEY.equals(state))
                            && AdbClient.probePort(800));
            out.put("port_open", portOpen);
            return out;
        }
        synchronized (LOCK) {
            switch (action) {
                case "adb_shell": return shell(ctx, p, deadline);
                case "adb_unlock": return unlock(ctx, p, deadline);
                case "adb_input": return input(ctx, p, deadline);
                case "adb_type": return type(ctx, p, deadline);
                case "adb_ime_type": return imeType(ctx, p, deadline);
                case "adb_key": return key(ctx, p, deadline);
                case "adb_tap": return tap(ctx, p, deadline);
                case "adb_swipe": return swipe(ctx, p, deadline);
                default:
                    throw BridgeException.notSent("unknown_action", "Unknown action: " + action);
            }
        }
    }

    /**
     * The live connection, connecting first when needed. Never offers the
     * public key: an unknown key is adb_unauthorized at once, and only the
     * owner on the phone can change that.
     */
    private static AdbClient ensureConnected(Context ctx, long deadline) throws BridgeException {
        if (!Prefs.adbEnabled(ctx)) {
            throw BridgeException.guarded("adb_disabled",
                    "The ADB channel is off. The owner can switch it on in AiMe settings on the phone.");
        }
        AdbClient c = client;
        if (c != null && !c.isClosed()) return c;
        client = null;
        KeyPair pair;
        try {
            pair = AdbKeyStore.keyPair(ctx, false);
        } catch (Exception e) {
            throw BridgeException.notSent("adb_failed", "AiMe's ADB key could not be read.");
        }
        if (pair == null) {
            throw BridgeException.notSent("adb_unauthorized",
                    "AiMe has no ADB key yet. The owner connects it once in AiMe settings on the phone.");
        }
        long timeout = Math.min(CONNECT_TIMEOUT_MS, Math.max(500, deadline - SystemClock.uptimeMillis()));
        try {
            client = AdbClient.connect(pair, false, timeout);
            cachedState = STATE_READY;
            return client;
        } catch (AdbClient.AdbException e) {
            client = null;
            probeAtMs = -10_000;
            throw mapConnectError(e);
        }
    }

    private static BridgeException mapConnectError(AdbClient.AdbException e) {
        switch (e.kind) {
            case PORT_CLOSED:
                cachedState = STATE_PORT_CLOSED;
                return BridgeException.notSent("adb_unavailable",
                        "Nothing listens on 127.0.0.1:5555. The owner opens wireless debugging / "
                                + "TCP debugging on the phone (it does not survive a reboot).");
            case UNAUTHORIZED:
                cachedState = STATE_UNAUTHORIZED;
                return BridgeException.notSent("adb_unauthorized",
                        "adbd does not know AiMe's key yet. The owner authorizes it once from "
                                + "AiMe settings on the phone.");
            case TIMEOUT:
                return BridgeException.notSent("adb_timeout", "Connecting to adbd timed out.");
            default:
                return BridgeException.notSent("adb_failed", "The adbd connection failed.");
        }
    }

    private static BridgeException mapShellError(AdbClient.AdbException e) {
        switch (e.kind) {
            case TIMEOUT:
                return BridgeException.sent("adb_timeout",
                        "The shell command timed out and the ADB connection was closed.");
            case UNAUTHORIZED:
                return BridgeException.sent("adb_unauthorized",
                        "adbd closed the connection; the key may have been revoked on the phone.");
            case PORT_CLOSED:
                return BridgeException.sent("adb_unavailable", "adbd went away mid-command.");
            default:
                return BridgeException.sent("adb_failed", "The shell command failed on the phone.");
        }
    }

    /** Runs one shell command on the shared connection, invalidating it on any failure. */
    private static AdbClient.ShellResult runShell(Context ctx, String command,
            long timeoutMs, long deadline) throws BridgeException {
        AdbClient c = ensureConnected(ctx, deadline);
        long budget = Math.min(timeoutMs, Math.max(200, deadline - SystemClock.uptimeMillis()));
        try {
            return c.shell(command, budget);
        } catch (AdbClient.AdbException e) {
            if (client == c) client = null;
            c.close();
            probeAtMs = -10_000;
            throw mapShellError(e);
        }
    }

    private static JSONObject sent() throws Exception {
        return new JSONObject().put("outcome", BridgeException.SENT);
    }

    private static JSONObject shell(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.shell", "command", "timeout_ms");
        String command = requiredString(p, "command");
        if (command.trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args", "command is blank.");
        }
        if (command.length() > 8192) {
            throw BridgeException.notSent("invalid_args", "command is over 8192 characters.");
        }
        int timeoutMs = boundedInt(p, "timeout_ms", 10_000, 100, 30_000);
        long started = SystemClock.uptimeMillis();
        AdbClient.ShellResult r = runShell(ctx, command, timeoutMs, deadline);
        JSONObject out = sent();
        out.put("output", r.output);
        out.put("exit_code", r.exitCode);
        out.put("truncated", r.truncated);
        out.put("duration_ms", SystemClock.uptimeMillis() - started);
        return out;
    }

    private static JSONObject input(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.input", "args");
        String args = requiredString(p, "args").trim();
        if (args.isEmpty() || args.length() > 1024 || !args.matches("[A-Za-z0-9 _\\-.,:/=+%@#]+")) {
            throw BridgeException.notSent("invalid_args",
                    "args is one Android input command, such as \"tap 100 200\".");
        }
        String head = args.split("\\s+", 2)[0];
        if (!INPUT_COMMANDS.contains(head)) {
            throw BridgeException.notSent("invalid_args",
                    "args must start with tap, swipe, keyevent, text, draganddrop, roll, "
                            + "motionevent or press.");
        }
        return runInput(ctx, "input " + args, deadline);
    }

    private static JSONObject type(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.type", "text");
        String text = requiredString(p, "text");
        if (text.length() > 4096) {
            throw BridgeException.notSent("invalid_args", "text is over 4096 characters.");
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x20 || ch > 0x7e) {
                throw BridgeException.notSent("invalid_args",
                        "adb.type takes printable ASCII only; other text goes through "
                                + "adb.imeType (the built-in AiMe keyboard) or phone.type.");
            }
        }
        // Android's input text turns %s into a space, so a literal "%s" in
        // the text is sent as two calls split between the % and the s.
        int from = 0;
        while (true) {
            int at = text.indexOf("%s", from);
            String segment = at < 0 ? text.substring(from) : text.substring(from, at + 1);
            if (!segment.isEmpty()) {
                runInput(ctx, "input text " + shellQuote(segment.replace(" ", "%s")), deadline);
            }
            if (at < 0) break;
            from = at + 1;
        }
        return sent();
    }

    /**
     * Types any text (Chinese included) through AiMe's built-in keyboard:
     * record the current input method, switch to AiMe's through adbd
     * ({@code ime enable} + {@code ime set}), commit in-process, then switch
     * back. The text never goes through the shell and is never logged; only
     * its length is reported. Needs the owner to have enabled the AiMe
     * keyboard once (setup step 6) and the ADB channel authorized; each
     * missing piece fails with its own code instead of pretending.
     */
    private static JSONObject imeType(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.imeType", "text");
        String text = requiredString(p, "text");
        if (text.isEmpty()) {
            throw BridgeException.notSent("invalid_args", "text is empty.");
        }
        if (text.length() > 4096) {
            throw BridgeException.notSent("invalid_args", "text is over 4096 characters.");
        }
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if ((ch < 0x20 && ch != '\n' && ch != '\t') || ch == 0x7f) {
                throw BridgeException.notSent("invalid_args",
                        "text holds a control character adb.imeType will not commit.");
            }
        }
        if (!AiMeInputMethodService.isEnabled(ctx)) {
            throw BridgeException.notSent("ime_not_enabled",
                    "The AiMe keyboard is not enabled on the phone. The owner enables it once "
                            + "in AiMe's setup (optional step 6) or Android's input-method "
                            + "settings; adb.imeType cannot enable it itself.");
        }
        // Fail before touching the keyboard when the channel cannot run at all:
        // switching input methods is a shell operation and needs adbd.
        ensureConnected(ctx, deadline);
        step(ctx, deadline);
        String aimeId = AiMeInputMethodService.imeId(ctx);
        String previous = AiMeInputMethodService.currentImeId(ctx);
        boolean alreadyCurrent = aimeId.equals(previous);
        boolean switched = false;
        AiMeInputMethodService.CommitResult committed = AiMeInputMethodService.CommitResult.FAILED;
        try {
            if (!alreadyCurrent) {
                runImeShell(ctx, "ime enable " + aimeId, deadline);
                runImeShell(ctx, "ime set " + aimeId, deadline);
                switched = true;
                if (!waitForIme(ctx, aimeId, deadline, 3_000)) {
                    throw BridgeException.notSent("ime_failed",
                            "Android did not switch to the AiMe keyboard. Check that it is "
                                    + "enabled in input-method settings, then retry.");
                }
            }
            step(ctx, deadline);
            long commitBudget = Math.min(6_000,
                    Math.max(500, deadline - SystemClock.uptimeMillis() - 2_000));
            committed = AiMeInputMethodService.commitPending(ctx, text, commitBudget);
        } finally {
            // Always try to give the owner their keyboard back, commit or not.
            if (switched && !previous.isEmpty() && !aimeId.equals(previous)) {
                restoreIme(ctx, previous, deadline);
            }
        }
        boolean restored = alreadyCurrent
                || (!previous.isEmpty()
                        && previous.equals(AiMeInputMethodService.currentImeId(ctx)));
        switch (committed) {
            case OK: {
                JSONObject out = sent();
                out.put("length", text.length());
                out.put("ime_restored", restored);
                if (!restored) {
                    out.put("restore_hint",
                            "The text was committed, but switching back to the previous "
                                    + "keyboard" + (previous.isEmpty() ? "" : " (" + previous + ")")
                                    + " did not take. The owner can "
                                    + "switch back in Android's input-method settings, or an "
                                    + "agent can run adb.shell ime set with that id.");
                }
                return out;
            }
            case NO_INPUT:
                throw BridgeException.notSent("ime_no_input",
                                "No text field was focused when the AiMe keyboard came up, so "
                                        + "nothing was typed. Tap the field first, then retry.")
                        .put("ime_restored", restored);
            case UNKNOWN:
                throw BridgeException.unknown("ime_failed",
                                "The AiMe keyboard commit did not answer in time; the text may "
                                        + "have landed. Inspect the field before retrying.")
                        .put("ime_restored", restored);
            default:
                throw BridgeException.notSent("ime_failed",
                                "The AiMe keyboard could not commit the text (AiMe may be "
                                        + "paused, or the field refused it). Nothing was typed.")
                        .put("ime_restored", restored);
        }
    }

    /** One {@code ime} shell command; a nonzero exit is ime_failed, nothing typed yet. */
    private static void runImeShell(Context ctx, String command, long deadline)
            throws BridgeException {
        AdbClient.ShellResult r = runShell(ctx, command, STEP_TIMEOUT_MS, deadline);
        if (r.exitCode != 0) {
            throw BridgeException.notSent("ime_failed",
                    "Switching input methods failed on the phone (exit " + r.exitCode + ").");
        }
    }

    /** Best-effort switch back; the caller reports whether it took. Never throws. */
    private static void restoreIme(Context ctx, String previous, long deadline) {
        try {
            // The restore gets its own small budget even if the RPC deadline
            // is nearly spent: leaving the owner on the AiMe keyboard is worse.
            long restoreDeadline = Math.max(deadline, SystemClock.uptimeMillis() + 4_000);
            AdbClient.ShellResult r = runShell(ctx, "ime set " + previous,
                    STEP_TIMEOUT_MS, restoreDeadline);
            if (r.exitCode == 0) waitForIme(ctx, previous, restoreDeadline, 2_000);
        } catch (Exception ignored) {
            // Reported through ime_restored / restore_hint by the caller.
        }
    }

    private static boolean waitForIme(Context ctx, String imeId, long deadline, long ms) {
        long end = Math.min(deadline, SystemClock.uptimeMillis() + ms);
        while (SystemClock.uptimeMillis() < end) {
            if (imeId.equals(AiMeInputMethodService.currentImeId(ctx))) return true;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return imeId.equals(AiMeInputMethodService.currentImeId(ctx));
    }

    private static JSONObject key(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.key", "key", "repeat");
        String name = requiredString(p, "key");
        Integer code = KEY_CODES.get(name);
        if (code == null) {
            throw BridgeException.notSent("invalid_args", "Unknown adb key: " + name + ".");
        }
        int repeat = boundedInt(p, "repeat", 1, 1, 20);
        StringBuilder cmd = new StringBuilder("input keyevent");
        for (int i = 0; i < repeat; i++) cmd.append(' ').append(code.intValue());
        return runInput(ctx, cmd.toString(), deadline);
    }

    private static JSONObject tap(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.tap", "x", "y");
        int x = boundedInt(p, "x", -1, 0, Integer.MAX_VALUE);
        int y = boundedInt(p, "y", -1, 0, Integer.MAX_VALUE);
        if (x < 0 || y < 0) {
            throw BridgeException.notSent("invalid_args", "adb.tap needs x and y.");
        }
        return runInput(ctx, "input tap " + x + " " + y, deadline);
    }

    private static JSONObject swipe(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.swipe", "x1", "y1", "x2", "y2", "duration_ms");
        int x1 = boundedInt(p, "x1", -1, 0, Integer.MAX_VALUE);
        int y1 = boundedInt(p, "y1", -1, 0, Integer.MAX_VALUE);
        int x2 = boundedInt(p, "x2", -1, 0, Integer.MAX_VALUE);
        int y2 = boundedInt(p, "y2", -1, 0, Integer.MAX_VALUE);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            throw BridgeException.notSent("invalid_args", "adb.swipe needs x1, y1, x2 and y2.");
        }
        int duration = boundedInt(p, "duration_ms", 300, 50, 3000);
        return runInput(ctx, "input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration,
                deadline);
    }

    /** One input command; a nonzero exit is adb_failed, already sent. */
    private static JSONObject runInput(Context ctx, String command, long deadline) throws Exception {
        AdbClient.ShellResult r = runShell(ctx, command, STEP_TIMEOUT_MS, deadline);
        if (r.exitCode != 0) {
            throw BridgeException.sent("adb_failed",
                    "The input command failed on the phone (exit " + r.exitCode + ").");
        }
        return sent();
    }

    // ---- Unlock ------------------------------------------------------------------

    /**
     * Unlocks in one chain: check the lock, wake, swipe the PIN pad up,
     * enter the stored PIN exactly once, press ENTER only if still locked,
     * then poll to confirm. The PIN is never retried — a wrong guess counts
     * toward Android's lockout — and attempts that entered a PIN cool down
     * for at least ten seconds. With no PIN stored this only wakes and
     * swipes, which opens a swipe-only lock screen. Failure is
     * unlock_failed, catchable, never device_locked.
     */
    private static JSONObject unlock(Context ctx, JSONObject p, long deadline) throws Exception {
        requireKeys(p, "adb.unlock");
        // Fail before touching the screen when the channel cannot run at all.
        ensureConnected(ctx, deadline);
        boolean wasLocked = LockScreen.isShowing(ctx);
        step(ctx, deadline);
        runInput(ctx, "input keyevent 224", deadline);
        pauseStep(ctx, deadline, 700);
        if (!LockScreen.isShowing(ctx)) {
            return unlockResult(wasLocked, false);
        }
        DisplayMetrics metrics = ctx.getResources().getDisplayMetrics();
        int x = metrics.widthPixels / 2;
        int y1 = (int) (metrics.heightPixels * 0.85);
        int y2 = (int) (metrics.heightPixels * 0.35);
        step(ctx, deadline);
        runInput(ctx, "input swipe " + x + " " + y1 + " " + x + " " + y2 + " 300", deadline);
        pauseStep(ctx, deadline, 900);
        if (!LockScreen.isShowing(ctx)) {
            return unlockResult(true, false);
        }
        String pin = AdbKeyStore.pin(ctx);
        if (pin == null) {
            throw BridgeException.sent("unlock_failed",
                    "The phone is locked and no PIN is stored in AiMe. The owner can store one "
                            + "in AiMe settings on the phone, or unlock it locally.");
        }
        long now = SystemClock.uptimeMillis();
        long sincePin = now - lastPinAtMs;
        if (lastPinAtMs != 0 && sincePin < UNLOCK_COOLDOWN_MS) {
            throw BridgeException.notSent("adb_cooldown",
                    "A PIN was entered " + (sincePin / 1000) + "s ago; unlock attempts cool down "
                            + "for " + (UNLOCK_COOLDOWN_MS / 1000) + "s so a wrong PIN cannot "
                            + "run into Android's lockout.");
        }
        step(ctx, deadline);
        lastPinAtMs = SystemClock.uptimeMillis();
        // Digits only (enforced when stored), so nothing to escape; the
        // command itself is never logged anywhere.
        runInput(ctx, "input text " + pin, deadline);
        // Many phones submit a correct PIN by themselves; give that time
        // before deciding ENTER is needed.
        if (waitUnlocked(ctx, deadline, 1800)) {
            return unlockResult(true, true);
        }
        step(ctx, deadline);
        runInput(ctx, "input keyevent 66", deadline);
        if (waitUnlocked(ctx, deadline, 3000)) {
            return unlockResult(true, true);
        }
        throw BridgeException.sent("unlock_failed",
                "The phone is still locked after one PIN entry. It is not retried; check the "
                        + "stored PIN in AiMe settings on the phone, or unlock it locally.");
    }

    private static JSONObject unlockResult(boolean wasLocked, boolean pinEntered) throws Exception {
        JSONObject out = sent();
        out.put("unlocked", true);
        out.put("was_locked", wasLocked);
        out.put("pin_entered", pinEntered);
        return out;
    }

    /** Pause and the RPC deadline gate every step, PIN entry included. */
    private static void step(Context ctx, long deadline) throws BridgeException {
        if (InputPauseGuard.blocked(ctx) || Prefs.isPaused(ctx)) {
            throw BridgeException.guarded("paused", "AiMe is paused on the phone.");
        }
        if (SystemClock.uptimeMillis() > deadline) {
            throw BridgeException.sent("adb_timeout", "Unlock ran out of time.");
        }
    }

    private static void pauseStep(Context ctx, long deadline, long ms) throws BridgeException {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            step(ctx, deadline);
            try {
                Thread.sleep(Math.min(100, end - SystemClock.uptimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw BridgeException.sent("adb_failed", "Unlock was interrupted.");
            }
        }
        step(ctx, deadline);
    }

    private static boolean waitUnlocked(Context ctx, long deadline, long ms)
            throws BridgeException {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            if (!LockScreen.isShowing(ctx)) return true;
            pauseStep(ctx, deadline, 250);
        }
        return !LockScreen.isShowing(ctx);
    }

    // ---- Argument checks ------------------------------------------------------------

    private static void requireKeys(JSONObject p, String context, String... allowed)
            throws BridgeException {
        Set<String> ok = new HashSet<>(Arrays.asList(allowed));
        java.util.Iterator<String> it = p.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (RpcDispatcher.PARAM_CALLER_ID.equals(k)) continue;
            if (!ok.contains(k)) {
                throw BridgeException.notSent("invalid_args",
                        "Unknown argument for " + context + ": " + k + ".");
            }
        }
    }

    private static String requiredString(JSONObject p, String key) throws BridgeException {
        Object v = p.opt(key);
        if (!(v instanceof String)) {
            throw BridgeException.notSent("invalid_args", key + " is required.");
        }
        return (String) v;
    }

    private static int boundedInt(JSONObject p, String key, int def, int min, int max)
            throws BridgeException {
        if (!p.has(key) || p.isNull(key)) return def;
        Object v = p.opt(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= min && d <= max) return (int) d;
        }
        throw BridgeException.notSent("invalid_args",
                key + " must be an integer from " + min + " to " + max + ".");
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
