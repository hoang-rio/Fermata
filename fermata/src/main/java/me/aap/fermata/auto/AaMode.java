package me.aap.fermata.auto;

import static android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
import static android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
import static android.content.pm.PackageManager.DONT_KILL_APP;
import static me.aap.fermata.ui.activity.MainActivityPrefs.AA_LAUNCH_MODE;
import static me.aap.fermata.ui.activity.MainActivityPrefs.AA_MODE_MEDIA;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.utils.log.Log;

/**
 * Switches Android Auto launcher components for the next connection.
 */
public final class AaMode {
	private AaMode() {
	}

	public static void apply(Context ctx) {
		MainActivityPrefs p = MainActivityPrefs.get();
		if (p == null || AA_LAUNCH_MODE == null) return;
		apply(ctx, p.getIntPref(AA_LAUNCH_MODE));
	}

	public static void apply(Context ctx, int mode) {
		boolean fs = mode != AA_MODE_MEDIA;
		setEnabled(ctx, "me.aap.fermata.auto.FullscreenService", fs);
		setEnabled(ctx, "me.aap.fermata.auto.DesktopService", fs);
		setEnabled(ctx, "me.aap.fermata.auto.MirrorServiceFS", fs);
		Log.i("AA launch mode applied: ", fs ? "fullscreen" : "media");
	}

	private static void setEnabled(Context ctx, String cls, boolean enabled) {
		PackageManager pm = ctx.getPackageManager();
		ComponentName cn = new ComponentName(ctx, cls);
		int state = enabled ? COMPONENT_ENABLED_STATE_ENABLED : COMPONENT_ENABLED_STATE_DISABLED;
		try {
			if (pm.getComponentEnabledSetting(cn) != state) {
				pm.setComponentEnabledSetting(cn, state, DONT_KILL_APP);
			}
		} catch (Throwable ex) {
			Log.e(ex, "Failed to set component state: ", cn);
		}
	}
}
