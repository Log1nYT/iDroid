// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Face unlock (Daily, off unless turned on): an opaque cover over iOS's screen that only the
 * phone's own unlock takes away. Android's BiometricPrompt asks for a weak biometric (the
 * camera's face unlock of Xiaomi's phones is one, where the phone offers it to apps) or the
 * phone's PIN, pattern or password; before Android 10 the phone's own screen for its PIN.
 * It locks when the app starts, when it comes back after the screen was off, and when it
 * comes back after being away for longer than the settings say (0, 1 or 5 minutes). A cancel
 * leaves it locked, with a button to ask again.
 *
 * With Face ID on iOS's lock screen (Daily.iosFaceId) the cover is clear: iOS's own lock
 * screen shows through it, no touch reaches iOS until the phone's unlock matches, a tap asks
 * again, and a match puts iOS's lock screen away (FaceIdLink). The phone's screen going off
 * locks iOS as well, and iOS locking by itself (its side button or auto-lock) brings the
 * cover back, which then asks at the first tap.
 *
 * Where a face is set up (in iOS Settings, Face ID & Passcode, through FaceLink), the clear cover looks with the
 * front camera (FaceScan) and puts iOS's lock screen away when the face matches, with an island
 * at the camera's hole while it looks (FaceIsland). A miss leaves the island saying so: a tap looks again, and
 * holding asks for the phone's own PIN or fingerprint, which always opens it.
 */
final class FaceLock extends LinearLayout {
    static final int REQUEST = 73;
    private final Activity activity;
    private final TextView message;
    private boolean locked, prompting, ever;
    private boolean screenOff;  // the screen went off while away
    private long awaySince;     // when the activity stopped (elapsed realtime), 0 while here
    private CancellationSignal cancel;
    private boolean ios;        // Face ID on iOS's lock screen: the clear cover
    private boolean here;       // the activity is resumed
    private final FaceIsland badge;  // what the camera look is doing, at the camera's hole
    private int misses;              // looks that missed since the cover came up
    private FaceScan scan;
    private boolean retried;    // the camera failed once and was opened again

    FaceLock(Activity a) {
        super(a);
        activity = a;
        float dp = a.getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER);
        setBackgroundColor(Color.BLACK);
        setClickable(true);  // every touch is the cover's: none reaches iOS under it
        setVisibility(GONE);
        ImageView icon = new ImageView(a);
        icon.setImageResource(R.drawable.ic_face_lock);
        addView(icon);
        TextView title = new TextView(a);
        title.setText(R.string.lock_title);
        title.setTextColor(0xFFF5F5F7);
        title.setTextSize(22);
        title.setPadding(0, (int) (20 * dp), 0, (int) (6 * dp));
        addView(title);
        message = new TextView(a);
        message.setTextColor(0xFF8E8E93);
        message.setTextSize(15);
        message.setGravity(Gravity.CENTER);
        message.setPadding((int) (32 * dp), 0, (int) (32 * dp), (int) (24 * dp));
        addView(message);
        TextView retry = new TextView(a);
        retry.setText(R.string.lock_unlock);
        retry.setTextColor(Color.BLACK);
        retry.setTextSize(17);
        retry.setPadding((int) (28 * dp), (int) (12 * dp), (int) (28 * dp), (int) (12 * dp));
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFFF5F5F7);
        pill.setCornerRadius(24 * dp);
        retry.setBackground(pill);
        retry.setOnClickListener(v -> ask());
        addView(retry);
        badge = new FaceIsland(a);
        setOnClickListener(v -> { if (ios) ask(); });
        // Holding asks for the phone's own unlock (PIN or fingerprint) in place of the camera.
        setOnLongClickListener(v -> {
            if (!ios || !locked || prompting && scan == null) return false;
            stopScan();
            pin();
            return true;
        });
        FaceIdLink.listen(iosLocked -> {
            if (!iosLocked || !ios || !here || locked) return;
            cover();
            PowerManager pm = activity.getSystemService(PowerManager.class);
            if (pm == null || pm.isInteractive()) post(this::ask);
        });
    }

    /** Locked: the cover up (clear over iOS's lock screen, or opaque), with nothing asked yet. */
    private void cover() {
        locked = true;
        message.setText(null);
        setBackgroundColor(ios ? Color.TRANSPARENT : Color.BLACK);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).setVisibility(ios ? INVISIBLE : VISIBLE);
        retried = false;
        misses = 0;
        badge(0);
        setAlpha(1);
        setVisibility(VISIBLE);
    }

    boolean locked() {
        return locked;
    }

    /** The activity stopped: away from now on, unless it is the phone's own screen for its PIN. */
    void away() {
        if (scan != null) {  // the camera is the app's only while it is on screen
            stopScan();
            badge(0);
        }
        if (prompting) return;  // the phone's own PIN screen over the app: not away
        here = false;
        if (awaySince == 0) awaySince = SystemClock.elapsedRealtime();
        PowerManager pm = activity.getSystemService(PowerManager.class);
        if (pm != null && !pm.isInteractive()) {
            screenOff = true;
            if (ios) FaceIdLink.lock();
        }
    }

    /** The activity resumed: locks if it is time to, and asks to unlock. */
    void back() {
        long away = awaySince == 0 ? 0 : SystemClock.elapsedRealtime() - awaySince;
        boolean wasAway = awaySince != 0, off = screenOff;
        awaySince = 0;
        screenOff = false;
        here = true;
        ios = Daily.iosFaceId(activity);
        if (!(Daily.faceLock(activity) || ios) || !secure(activity)) {
            if (locked) unlock();
            return;
        }
        if (!locked && (!ever || off || FaceIdLink.iosLocked() && ios
                || (wasAway && away >= Daily.faceLockDelay(activity) * 60_000L))) cover();
        if (locked && !prompting) post(this::ask);
    }

    /** Whether the phone has a screen lock (a PIN, pattern or password) to fall back on. */
    static boolean secure(android.content.Context c) {
        KeyguardManager km = c.getSystemService(KeyguardManager.class);
        return km != null && km.isDeviceSecure();
    }

    private void ask() {
        if (!locked || prompting || activity.isFinishing()) return;
        if (ios && here && cameraFace(activity)) {
            look();
            return;
        }
        if (ios && here && !FaceTemplates.enrolled(activity)
                && activity.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            badge(R.string.face_scan_not_set);  // no face yet: iOS Settings, Face ID & Passcode, sets it up
            return;
        }
        pin();
    }

    private void stopScan() {
        if (scan == null) return;
        scan.cancel();
        scan = null;
        prompting = false;
    }

    /**
     * The phone's own unlock: its PIN, pattern or password, or its fingerprint. Not its face
     * unlock, which most phones keep from apps and which then only says it is unavailable.
     */
    private void pin() {
        if (!locked || prompting || activity.isFinishing()) return;
        badge(0);
        message.setText(null);
        String title = activity.getString(R.string.lock_prompt);
        if (Build.VERSION.SDK_INT >= 29) {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(activity).setTitle(title)
                    .setSubtitle(activity.getString(R.string.lock_prompt_detail));
            if (Build.VERSION.SDK_INT >= 30)
                b.setAllowedAuthenticators((ios ? android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                        : android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK)
                        | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            else
                allowCredential(b);
            cancel = new CancellationSignal();
            prompting = true;
            try {
                b.build().authenticate(cancel, activity.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        prompting = false;
                        unlock();
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence why) {
                        prompting = false;
                        message.setText(why);
                    }
                });
            } catch (RuntimeException e) {
                prompting = false;
                message.setText(e.getMessage());
            }
            return;
        }
        // Before Android 10: the phone's own screen for its PIN, pattern or password.
        KeyguardManager km = activity.getSystemService(KeyguardManager.class);
        Intent i = km != null ? km.createConfirmDeviceCredentialIntent(title, null) : null;
        if (i == null) { unlock(); return; }
        prompting = true;
        activity.startActivityForResult(i, REQUEST);
    }

    /** Whether a face is set up and the camera may be used for it. */
    static boolean cameraFace(android.content.Context c) {
        return c.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && FaceTemplates.enrolled(c);
    }

    /** One look with the front camera; a miss leaves the badge saying so, and a tap looks again. */
    private void look() {
        prompting = true;
        badge(FaceIsland.LOOKING, 0);
        scan = FaceScan.start(activity, new FaceScan.Result() {
            @Override
            public void matched() {
                scan = null;
                prompting = false;
                misses = 0;
                badge(FaceIsland.MATCHED, 0);  // goes back into the hole by itself
                unlock();
            }

            @Override
            public void missed(boolean noFace, String why) {
                scan = null;
                prompting = false;
                boolean failed = why != null && !"time".equals(why);
                if (failed && !retried && locked && here) {  // a camera just let go by another app: once more
                    retried = true;
                    postDelayed(FaceLock.this::ask, 600);
                    return;
                }
                misses++;
                badge(FaceIsland.MISSED, failed ? R.string.face_scan_camera : misses >= 2 ? R.string.face_scan_hold
                        : noFace ? R.string.face_scan_no_face : R.string.face_scan_no_match);
            }
        });
    }

    /** The island at the camera's hole: a state of FaceIsland's, and its line (0: none). */
    private void badge(int state, int text) {
        if (badge.getParent() == null) {
            android.view.ViewGroup parent = (android.view.ViewGroup) getParent();
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            if (parent instanceof android.widget.FrameLayout) parent.addView(badge, lp);
            else return;
        }
        badge.bringToFront();
        badge.show(state, text == 0 ? null : activity.getString(text));
    }

    private void badge(int text) {
        badge(text == 0 ? FaceIsland.IDLE : FaceIsland.NOTE, text);
    }

    @SuppressWarnings("deprecation")
    @android.annotation.TargetApi(29)
    private static void allowCredential(BiometricPrompt.Builder b) {
        b.setDeviceCredentialAllowed(true);
    }

    /** The answer of the phone's own PIN screen (before Android 10), from the activity. */
    void result(boolean ok) {
        prompting = false;
        if (ok) unlock();
    }

    private void unlock() {
        locked = false;
        ever = true;
        retried = false;
        if (ios) FaceIdLink.unlock();
        animate().alpha(0).setDuration(220).withLayer().withEndAction(() -> {
            if (!locked) setVisibility(GONE);
        });
    }
}
