package me.aap.fermata.ui.activity;

import me.aap.utils.log.Log;

public final class VoiceCue {
	private static android.media.SoundPool pool;
	private static int startId;
	private static int successId;
	private static int failId;
	private static boolean ready;
	private static final java.util.Set<Integer> loaded = new java.util.HashSet<>();
	private static int pendingId;

	private static synchronized void ensureLoaded() {
		if (ready) return;
		try {
			android.media.AudioAttributes attrs = new android.media.AudioAttributes.Builder()
					.setUsage(android.media.AudioAttributes.USAGE_MEDIA)
					.setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
					.build();
			pool = new android.media.SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attrs).build();
			pool.setOnLoadCompleteListener((p, sampleId, status) -> {
				synchronized (VoiceCue.class) {
					if (status == 0) {
						loaded.add(sampleId);
						if (pendingId == sampleId) {
							pendingId = 0;
							p.play(sampleId, 1f, 1f, 1, 0, 1f);
						}
					}
				}
			});
			android.content.Context ctx = me.aap.utils.app.App.get();
			startId = pool.load(ctx, me.aap.fermata.R.raw.voice_start, 1);
			successId = pool.load(ctx, me.aap.fermata.R.raw.voice_success, 1);
			failId = pool.load(ctx, me.aap.fermata.R.raw.voice_fail, 1);
			ready = true;
		} catch (Throwable ignore) {
		}
	}

	public static void preload() { ensureLoaded(); }
	public static void playStart() { play(startId); }
	public static void playSuccess() { play(successId); }
	public static void playFail() { play(failId); }

	private static synchronized void play(int id) {
		try {
			ensureLoaded();
			if ((pool == null) || (id == 0)) return;
			if (!loaded.contains(id)) {
				pendingId = id;
				return;
			}
			int r = pool.play(id, 1f, 1f, 1, 0, 1f);
			Log.d("VoiceCue play id=", id, " r=", r);
		} catch (Throwable ignore) {
			Log.d(ignore, "VoiceCue play failed");
		}
	}
}
