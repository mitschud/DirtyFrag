package df.root;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.PowerManager;
import android.util.Log;

/**
 * Auto-root on boot. Safety rules learned in the field:
 *  - A failed run disables the receiver; the user re-enables it in the app.
 *  - A run that dies mid-way leaves an attempt marker behind; three unresolved
 *    attempts inside five minutes pause autorun until the user resumes it from
 *    the Autorun card (#235). A boot that confirms su clears the marker, so
 *    healthy auto-soft-reboot cycles never trip the pause.
 *  - Soft reboot at boot only ever happens when the user explicitly opted in
 *    on the Autorun card (same as pre-3.2 behaviour).
 *
 * Since upstream 3.2 the exploit binary no longer takes a soft-reboot flag:
 * the LKM execs "bootstrap", which reads soft_reboot / su_manager /
 * disable_modules directly out of the device-encrypted prefs at
 * /data/user_de/0/df.root/shared_prefs/dfroot.xml. BootReceiver therefore
 * mirrors the user's choice into that key before starting the run.
 */
public class BootReceiver extends BroadcastReceiver implements IReporter {
    private static final String TAG = "dfroot";

    // Crash-loop pause (#235): PAUSE_AFTER unresolved attempts inside PAUSE_WINDOW_MS stop
    // autorun until the user resumes it from the Autorun card. A boot whose run ends with su
    // confirmed clears the counter, so only boots where the run died - or the device rebooted
    // out from under it - count.
    private static final int PAUSE_AFTER = 3;
    private static final long PAUSE_WINDOW_MS = 5 * 60 * 1000L;
    private static final String PREF_AUTORUN_ATTEMPTS  = "autorun_attempts";
    private static final String PREF_AUTORUN_WINDOW    = "autorun_window_start";
    private static final String PREF_AUTORUN_PAUSED    = "autorun_paused";
    private static final String PREF_AUTORUN_PAUSED_AT = "autorun_paused_at";

    @Override
    public void report(String msg) {
        Log.i(TAG, msg.trim());
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        // Nothing can take the shellcode's /dev/df mutex a second time (see RootState), so a run
        // started here would only hold a wakelock while it polls nodes that cannot move. Saying
        // "already hooked, skipping" hides the one case a user needs in logcat: a boot that was
        // hooked and never got a root.
        if (RootState.hooked()) {
            Log.i(TAG, "boot: /dev/df present, "
                    + (D2Writer.suPresent() ? "su present - already rooted this boot"
                                           : "no su appeared - hooked this boot without root")
                    + "; skipping, the hook cannot run twice in one boot");
            return;
        }
        Log.i(TAG, "boot: " + intent.getAction());
        final Context deCtx = context.createDeviceProtectedStorageContext();
        boolean expert = deCtx.getSharedPreferences("dfroot", Context.MODE_PRIVATE)
                .getBoolean("expert_mode", false);
        if (!expert) {
            Log.i(TAG, "boot: expert mode off - autorun skipped");
            return;
        }
        // The pause check has to sit ahead of the run: once the counter hits PAUSE_AFTER the
        // receiver is disabled below, but the pref is the authority - a boot that reaches here
        // with the pause set skips without running, whatever the component state says.
        final SharedPreferences bootSp = deCtx.getSharedPreferences("dfroot", Context.MODE_PRIVATE);
        if (bootSp.getBoolean(PREF_AUTORUN_PAUSED, false)) {
            Log.i(TAG, "boot: autorun paused after repeated crash reboots - skipping, "
                    + "resume from the Autorun card");
            return;
        }
        int attempts = recordAttempt(bootSp);
        if (attempts >= PAUSE_AFTER) {
            // Last-chance run: the component goes off so the next boot cannot start another.
            Log.i(TAG, "boot: pausing autorun - disabling the receiver until the user resumes");
            context.getPackageManager().setComponentEnabledSetting(
                    new ComponentName(context, BootReceiver.class),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP);
        }
        boolean autoSoftReboot = bootSp.getBoolean("auto_soft_reboot", false);
        // auto_soft_reboot=true: on success, ksud triggers its OWN soft reboot
        // after late-load completes - so Zygisk/LSPosed modules (which need a
        // fresh Zygote with the module loaded) become active in the same power
        // session. With it off, the exploit still roots the device but nothing
        // reboots. bootstrap reads this from the pref, not from argv.
        deCtx.getSharedPreferences("dfroot", Context.MODE_PRIVATE)
                .edit().putBoolean("soft_reboot", autoSoftReboot).apply();

        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dfroot:boot");
        wl.acquire();
        new Thread(() -> {
            boolean ok = false;
            try {
                int rc = ExploitRunner.run(deCtx, this);
                Log.i(TAG, "boot: exploit rc=" + rc);
                ok = rc == 0;
            } catch (Exception e) {
                Log.e(TAG, "boot: exploit exception", e);
            } finally {
                wl.release();
            }
            // The download-mode byte is per boot, and the only thing that can write it is the su
            // this run just put back, so re-arming belongs here and nowhere earlier.
            if (ok) armD2Vault(deCtx);
            if (ok && resolved()) {
                // Resolved: su confirmed after a rc==0 run, so this attempt stops counting. A
                // boot that dies before this point leaves the marker behind on purpose - that
                // is the attempt the pause exists for.
                clearAttempts(bootSp);
                Log.i(TAG, "boot: attempt resolved - su present, crash counter cleared");
            }
            if (!ok) {
                // The interlock disables the receiver anyway; the counter is cleared with it
                // so a later re-enable starts from a clean slate instead of inheriting stale
                // attempts. A rc==0 run with no su stays counted - that boot is unresolved.
                Log.i(TAG, "boot: failed - disabling autorun interlock");
                clearAttempts(bootSp);
                context.getPackageManager().setComponentEnabledSetting(
                        new ComponentName(context, BootReceiver.class),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            }
        }, "dfroot-boot").start();
    }

    /**
     * Records one autorun attempt before the run starts and arms the pause once the counter
     * reaches {@link #PAUSE_AFTER} unresolved attempts inside {@link #PAUSE_WINDOW_MS}. The
     * marker is written before ExploitRunner.run so a boot that dies mid-run is counted; the
     * run thread clears it again once su is confirmed (see {@link #resolved()}). Returns the
     * attempt count after recording.
     */
    private int recordAttempt(SharedPreferences sp) {
        long now = System.currentTimeMillis();
        int attempts = sp.getInt(PREF_AUTORUN_ATTEMPTS, 0);
        long windowStart = sp.getLong(PREF_AUTORUN_WINDOW, 0);
        if (attempts <= 0 || now - windowStart > PAUSE_WINDOW_MS) {
            attempts = 1;
            windowStart = now;
        } else {
            attempts++;
        }
        sp.edit()
                .putInt(PREF_AUTORUN_ATTEMPTS, attempts)
                .putLong(PREF_AUTORUN_WINDOW, windowStart)
                .apply();
        Log.i(TAG, "boot: autorun attempt " + attempts + "/" + PAUSE_AFTER + " recorded");
        if (attempts >= PAUSE_AFTER) {
            sp.edit()
                    .putBoolean(PREF_AUTORUN_PAUSED, true)
                    .putLong(PREF_AUTORUN_PAUSED_AT, now)
                    .apply();
            Log.i(TAG, "boot: " + attempts + " unresolved attempts inside the window - "
                    + "pausing autorun until the user resumes it");
        }
        return attempts;
    }

    /** Drops the attempt counter without touching the pause flag: lifting the pause is the
     *  user's gesture from the Autorun card, not something the boot path does on its own. */
    private void clearAttempts(SharedPreferences sp) {
        sp.edit()
                .putInt(PREF_AUTORUN_ATTEMPTS, 0)
                .putLong(PREF_AUTORUN_WINDOW, 0)
                .apply();
    }

    /**
     * The reading that tells a resolved attempt from one that returned 0 and then died with
     * the device: su has to be present where KernelSU binds it, within a short grace window
     * after the run. Presence is not permission (see {@link RootState#state()}), but it is
     * the only reading available here and the one the rest of the boot path acts on.
     */
    private boolean resolved() {
        for (int i = 0; i < 10 && !D2Writer.suPresent(); i++) {
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return D2Writer.suPresent();
    }

    /**
     * Re-arm the vault's download-mode byte, for owners who opted in with the "Autorun Writer"
     * row of the recovery card (d2_auto in this same device-protected prefs file, written by
     * MainActivity.PREF_D2_AUTO).
     *
     * <p>Both halves of this are per boot, which is why the automation exists. The vendor clears
     * the byte at the end of every boot, and DirtyFrag's root is a page-cache patch that a reboot
     * erases - four minutes into a rebooted S25 there is no su anywhere on the path at all, so a
     * boot-time writer that ran before ExploitRunner would simply have nothing to write with.
     *
     * <p>The vault is read before it is written: on a device where the byte is already what the
     * owner wants this costs one round trip, and a boot that cannot reach the vault (no su, the
     * service refused) is logged and left alone rather than hammered - a TEE does not become
     * cooperative by asking it twice in a row, and this runs unattended.
     */
    private void armD2Vault(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences("dfroot", Context.MODE_PRIVATE);
        if (!sp.getBoolean("d2_auto", false)) return;
        // The switch that sets this flag is inert on firmware that never gates download mode, but
        // the flag outlives that reading: it is the one setting in this prefs file meant to survive
        // a reboot, and the security patch that decides support is only a proxy for the firmware
        // generation. So the gate is checked here as well, not trusted from the UI - this runs
        // unattended, and the alternative is an su prompt nobody is awake to answer on a device
        // that has no vaultkeeper service to answer it to.
        if (!D2Status.read(ctx).supported) {
            Log.i(TAG, "boot: d2 re-arm skipped - this firmware does not gate download mode");
            return;
        }
        try {
            // This run started ksud; give it a moment to bind su into the path before asking.
            for (int i = 0; i < 10 && !D2Writer.suPresent(); i++) Thread.sleep(3000L);
            D2Writer.Vault v = D2Writer.status(ctx);
            if (!v.ok) {
                Log.i(TAG, "boot: d2 re-arm skipped, vault unreadable: " + v.state);
                return;
            }
            if (v.atCommand == 1) {
                Log.i(TAG, "boot: d2 already authorised, nothing to write");
                return;
            }
            v = D2Writer.authorize(ctx);
            Log.i(TAG, "boot: d2 re-arm " + v.state
                    + (v.ok ? " at_command=" + v.atCommand : " - " + v.detail));
        } catch (Exception e) {
            Log.e(TAG, "boot: d2 re-arm threw", e);
        }
    }
}