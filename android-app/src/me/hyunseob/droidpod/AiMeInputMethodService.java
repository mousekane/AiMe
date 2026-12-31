package me.hyunseob.droidpod;

import android.content.Context;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AiMe's built-in keyboard: the text path for what {@code adb.type} cannot
 * carry (Chinese and other non-ASCII, sensitive apps). It is not a keyboard
 * for the owner to type on; the view only says so. {@link AdbService} switches
 * to it through adbd, hands the text over in this same process, and this
 * service commits it to the focused editor with
 * {@link InputConnection#commitText}. The text is never logged, journaled or
 * stored: it lives in the one pending commit and is dropped with it.
 *
 * <p>Pause is not bypassed: a commit refuses while AiMe is paused, on top of
 * the dispatcher's pause and owner-takeover gates. The owner enables this
 * keyboard once in Android's input-method settings (the setup wizard's
 * optional step 6); nothing here can enable or select itself.
 */
public final class AiMeInputMethodService extends InputMethodService {
    /** How a pending commit ended. */
    enum CommitResult { OK, NO_INPUT, FAILED, UNKNOWN }

    private static volatile AiMeInputMethodService instance;
    /** True between onStartInput and onFinishInput: an editor is bound. */
    private volatile boolean inputStarted;

    /** The input-method id Android knows this service by, for {@code ime set}. */
    static String imeId(Context ctx) {
        return ctx.getPackageName() + "/" + AiMeInputMethodService.class.getName();
    }

    /** Whether the owner has enabled this keyboard in system settings. */
    static boolean isEnabled(Context ctx) {
        String id = imeId(ctx);
        InputMethodManager imm =
                (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
                if (id.equals(info.getId())) return true;
            }
        }
        // The settings string is the fallback the wizard's check is specified
        // against; entries may carry a subtype suffix after ';'.
        String enabled = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.ENABLED_INPUT_METHODS);
        if (enabled == null) return false;
        for (String entry : enabled.split(":")) {
            if (entry.equals(id) || entry.startsWith(id + ";")) return true;
        }
        return false;
    }

    /** The keyboard Android currently has selected, or "" when none is recorded. */
    static String currentImeId(Context ctx) {
        String current = Settings.Secure.getString(
                ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        return current == null ? "" : current;
    }

    static boolean isCurrent(Context ctx) {
        return imeId(ctx).equals(currentImeId(ctx));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        inputStarted = false;
        super.onDestroy();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        inputStarted = true;
    }

    @Override
    public void onFinishInput() {
        inputStarted = false;
        super.onFinishInput();
    }

    @Override
    public View onCreateInputView() {
        // Deliberately not a typing keyboard: a label, so an owner who lands
        // here by hand knows to switch back, and nothing to tap by accident.
        TextView label = new TextView(this);
        label.setText(R.string.ime_keyboard_label);
        label.setTextSize(14);
        label.setPadding(48, 32, 48, 32);
        return label;
    }

    /**
     * Commits text to the focused editor, waiting up to {@code timeoutMs} for
     * this service to be bound to one (the switch through adbd takes a
     * moment). Called from {@link AdbService}'s thread; the commit itself runs
     * on the main thread, where input connections live.
     */
    static CommitResult commitPending(Context ctx, String text, long timeoutMs) {
        long deadline = SystemClock.uptimeMillis() + Math.max(0, timeoutMs);
        AiMeInputMethodService service = null;
        while (SystemClock.uptimeMillis() < deadline) {
            if (Prefs.isPaused(ctx) || InputPauseGuard.blocked(ctx)) {
                return CommitResult.FAILED;
            }
            service = instance;
            if (service != null && service.inputStarted
                    && service.getCurrentInputConnection() != null) {
                break;
            }
            service = null;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return CommitResult.FAILED;
            }
        }
        if (service == null) return CommitResult.NO_INPUT;
        final AiMeInputMethodService target = service;
        AtomicReference<CommitResult> result = new AtomicReference<>(CommitResult.UNKNOWN);
        CountDownLatch done = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (Prefs.isPaused(ctx) || InputPauseGuard.blocked(ctx)) {
                    result.set(CommitResult.FAILED);
                    return;
                }
                InputConnection connection = target.getCurrentInputConnection();
                if (connection == null) {
                    result.set(CommitResult.NO_INPUT);
                    return;
                }
                // Length is all anything may ever record about this text.
                result.set(connection.commitText(text, 1)
                        ? CommitResult.OK : CommitResult.FAILED);
            } finally {
                done.countDown();
            }
        });
        long waitMs = Math.max(0, deadline - SystemClock.uptimeMillis());
        try {
            if (!done.await(waitMs, TimeUnit.MILLISECONDS)) {
                // The commit may still land; the caller must not retry blind.
                return CommitResult.UNKNOWN;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CommitResult.UNKNOWN;
        }
        return result.get();
    }
}
