package me.aap.fermata.addon.web.yt;

import static me.aap.fermata.media.pref.MediaPrefs.MEDIA_ENG_YT;
import static me.aap.fermata.util.Utils.dynCtx;
import static me.aap.utils.async.Completed.completed;

import android.content.Context;
import android.content.res.Resources;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.support.v4.media.MediaMetadataCompat;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;
import androidx.media.AudioFocusRequestCompat;

import com.google.android.play.core.splitcompat.SplitCompat;

import me.aap.fermata.BuildConfig;
import me.aap.fermata.addon.web.R;
import me.aap.fermata.addon.web.yt.YoutubeAddon.VideoScale;
import me.aap.fermata.media.engine.MediaEngine;
import me.aap.fermata.media.lib.ExtPlayable;
import me.aap.fermata.media.lib.ExtRoot;
import me.aap.fermata.media.lib.MediaLib;
import me.aap.fermata.media.lib.MediaLib.BrowsableItem;
import me.aap.fermata.media.lib.MediaLib.PlayableItem;
import me.aap.fermata.media.service.MediaSessionCallback;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.fermata.ui.view.VideoView;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.log.Log;
import me.aap.utils.text.SharedTextBuilder;
import me.aap.utils.ui.UiUtils;
import me.aap.utils.ui.menu.OverlayMenu;
import me.aap.utils.ui.menu.OverlayMenuItem;
import me.aap.utils.vfs.VirtualResource;
import me.aap.utils.vfs.generic.GenericFileSystem;

/**
 * @author Andrey Pavlenko
 */
class YoutubeMediaEngine implements MediaEngine, OverlayMenu.SelectionHandler {
	private static final int VIDEO_QUALITY_MASK = 1 << 31;
	private static final String ID = "youtube";
	private static final String CURRENT_ID = ID + ":current";
	private static final String NEXT_ID = ID + ":next";
	private static final String PREV_ID = ID + ":prev";
	private static final String END_ID = ID + ":end";
	private final YoutubeWebView web;
	private final MediaSessionCallback cb;
	private final ExtRoot mediaRoot;
	private final YoutubeItem next;
	private final YoutubeItem prev;
	private final YoutubeItem end;
	private YoutubeItem current;
	private String qualityUrl;
	private boolean ignorePause;
	private volatile String lastGoodTitle;
	private Runnable pendingPause;
	private Runnable pendingEnded;

	public YoutubeMediaEngine(YoutubeWebView web, MediaSessionCallback cb, MediaLib lib) {
		this.web = web;
		this.cb = cb;
		mediaRoot = new ExtRoot("youtube", lib);
		next = new YoutubeItem(NEXT_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/next")) {
			@Override
			public FutureSupplier<Long> getDuration() { return completed(0L); }
		};
		prev = new YoutubeItem(PREV_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/prev")) {
			@Override
			public FutureSupplier<Long> getDuration() { return completed(0L); }
		};
		end = new YoutubeItem(END_ID, mediaRoot, GenericFileSystem.getInstance().create("http://youtube.com/end")) {
			@NonNull
			@Override
			public FutureSupplier<PlayableItem> getNextPlayable() {
				return completed(next);
			}
		};
	}

	void playing(String url) {
		Log.i("[YT-BG-HANDOFF] engine.playing() eng=", System.identityHashCode(this), " web=", System.identityHashCode(web), " cbEngine=", System.identityHashCode(cb.getEngine()), " cbPlaying=", cb.isPlaying(), " dataUrl=", url, " pageUrl=", web == null ? null : web.getUrl(), " reopeningPaused=", web != null && web.isReopeningPaused());
		cancelPendingPause("playing");
		cancelPendingEnded("playing");
		// During handoff this webview is kept alive as muted backup; ignore its playback events so it
		// cannot steal the active engine back from the UI webview.
		if ((web != null) && web.isDeferStop()) {
			Log.i("[YT-BG-HANDOFF] engine.playing() ignored: web is deferred handoff backup eng=", System.identityHashCode(this), " web=", System.identityHashCode(web), " cbEngine=", System.identityHashCode(cb.getEngine()));
			return;
		}
		if (url != null) {
			int dbg = url.indexOf("|dbg=");
			if (dbg >= 0) url = url.substring(0, dbg);
		}
		web.post(() -> {
			try {
				MainActivityDelegate a = MainActivityDelegate.get(web.getContext());
				if (a != null) a.setContentLoading(me.aap.utils.async.Completed.completedVoid());
			} catch (Throwable ignore) {}
		});

		// A video reopened paused while something else is playing (e.g. music in Fermata): leave that
		// playback alone and only pause the video, which then plays when it's started from the page
		if (web.isReopeningPaused() && cb.isPlaying() && (cb.getEngine() != this)) {
			Log.i("[YT-BG-HANDOFF] engine.playing() ignored because reopeningPaused and another engine is playing");
			web.videoPlaying();
			return;
		}

		if (BuildConfig.AUTO && web.getAddon().skipAd()) {
			web.loadUrl("javascript:(function(){" +
					"if(window.__fermataSkipAd) return;" +
					"window.__fermataSkipAd=true;" +
					"var tries=0;" +
					"function restore(v){if(window.__fermataAdFast){try{if(v){v.playbackRate=(window.__fermataAdRate||1);}}catch(e){}window.__fermataAdFast=false;window.__fermataAdRate=undefined;}}" +
					"var t=setInterval(function(){" +
					"var ad=document.querySelector('.ad-showing,.ad-interrupting');" +
					"var v=document.querySelector('video');" +
					"if(!ad){restore(v);if(++tries>20){clearInterval(t);window.__fermataSkipAd=false;}return;}" +
					"tries=0;if(!window.__fermataAdFast){window.__fermataAdRate=(v&&typeof v.playbackRate==='number')?v.playbackRate:1;}window.__fermataAdFast=true;" +
					"var skip=ad.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.videoAdUiSkipButton,button[id^=\"skip-button\"]')||document.querySelector('.ytp-ad-skip-button,.ytp-ad-skip-button-modern,.ytp-skip-ad-button,.videoAdUiSkipButton,button[id^=\"skip-button\"]');" +
					"if(skip){try{skip.click();}catch(e){}}" +
					"if(!v) v=ad.querySelector('video');" +
					"if(v&&isFinite(v.duration)&&v.duration>0&&v.currentTime<v.duration-0.5){try{v.playbackRate=16;v.currentTime=Math.max(v.currentTime,v.duration-0.5);}catch(e){}}" +
					"},500);" +
					"setTimeout(function(){restore(document.querySelector('video'));clearInterval(t);window.__fermataSkipAd=false;},60000);" +
					"})();");
		}

		// PoC option 2: UI warmup webview started playing -> keep muted, sync, then swap.
		YoutubeWebView bg = (web != null) ? web.getWarmupBgSource() : null;
		if (bg != null) {
			Log.i("[YT-BG-HANDOFF] warmup UI playing (muted) bgWv=", System.identityHashCode(bg), " uiWv=", System.identityHashCode(web));
			// Start sync once; keep returning to avoid normal engine activation (which would stop bg).
			if (!web.isWarmupSyncScheduled()) {
				web.setWarmupSyncScheduled(true);
				scheduleWarmupSwap(bg, 0);
			}
			return;
		}

		// Recovery: BG is playing but UI warmup webview may be stuck (poor network / missed playing event).
		YoutubeWebView uiTarget = (web != null) ? web.getHandoffUiTarget() : null;
		if (uiTarget != null && uiTarget.getWarmupBgSource() == web && uiTarget != web) {
			long now = android.os.SystemClock.elapsedRealtime();
			if (web.shouldNudgeHandoffUi(now)) {
				Log.i("[YT-BG-HANDOFF] BG playing but UI warmup pending, nudging UI uiWv=", System.identityHashCode(uiTarget), " bgWv=", System.identityHashCode(web), " uiUrl=", uiTarget.getUrl());
				final YoutubeWebView uiWv = uiTarget;
				final YoutubeWebView bgWv = web;
				bgWv.getPosition().onSuccess(bgPos -> uiWv.post(() -> {
					try {
						if (uiWv.getWarmupBgSource() != bgWv) return;
						long p = (bgPos == null) ? 0 : bgPos;
						String bgUrl = bgWv.getUrl();
						String uiUrl = uiWv.getUrl();
						Log.i("[YT-BG-HANDOFF] nudging UI warmup uiUrl=", uiUrl, " bgUrl=", bgUrl, " pos=", p);
						// If UI is on wrong/stuck page, reopen to BG url; otherwise just try to play.
						if (bgUrl != null && (uiUrl == null || !uiUrl.contains(YoutubeUrls.videoId(bgUrl) == null ? "" : YoutubeUrls.videoId(bgUrl)))) {
							uiWv.setSuppressUnmute(true);
							uiWv.reopen(new YoutubeWebView.Video(bgUrl, p, true));
						} else {
							uiWv.loadUrl("javascript:(function(){var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');try{if(p&&p.playVideo)p.playVideo();}catch(e){}var v=document.querySelector('video');if(v){try{v.muted=true;v.play();}catch(e){}}})();");
						}
					} catch (Throwable ex) {
						Log.e(ex, "[YT-BG-HANDOFF] failed to nudge UI warmup");
					}
				}));
			}
		}

		// Adaptive handoff: stop BG only after UI reports playing post-commit (with fallback timeout).
		YoutubeWebView pendingBgStop = (web != null) ? web.getPendingHandoffBgToStop() : null;
		if (pendingBgStop != null && web.isHandoffAwaitingUiPlaying()) {
			long delta = android.os.SystemClock.elapsedRealtime() - web.getHandoffCommitMs();
			Log.i("[YT-BG-HANDOFF] handoff UI playing after commit deltaMs=", delta, " uiWv=", System.identityHashCode(web), " bgWv=", System.identityHashCode(pendingBgStop), " url=", url);
			web.clearHandoffAwaitingUiPlaying();
			final long d = delta;
			final YoutubeWebView bgToStop = pendingBgStop;
			web.getPosition().onSuccess(uiNow -> bgToStop.getPosition().onSuccess(bgNow -> web.post(() -> {
				long uiN = (uiNow == null) ? -1 : uiNow;
				long bgN = (bgNow == null) ? -1 : bgNow;
				long drift = (uiN > 0 && bgN > 0) ? (bgN - uiN) : 0;
				Log.i("[YT-BG-HANDOFF] handoff final resync uiPos=", uiN, " bgPos=", bgN, " driftMs=", drift, " src=playing");
				boolean doResync = drift > 700 && drift < 30000;
				if (doResync) {
					try { web.loadUrl("javascript:(function(){var t=" + ((bgN + 250) / 1000.0) + ";var v=document.querySelector('video');if(v&&isFinite(v.duration)&&v.duration>0){var d=v.duration;var cur=v.currentTime||0;if(t>2&&t<d-2&&Math.abs(cur-t)>0.20){try{v.currentTime=t;}catch(e){}}} if(v){try{v.muted=false;v.volume=0.5;v.play();}catch(e){}}})();"); } catch (Throwable ignore) {}
				} else {
					Log.i("[YT-BG-HANDOFF] handoff final resync skipped driftMs=", drift);
				}
				web.postDelayed(() -> {
					YoutubeWebView cur = web.getPendingHandoffBgToStop();
					if (cur != bgToStop) return;
					web.clearPendingHandoffBgToStop();
					try { bgToStop.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignore) {}
					try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore) {}
					try { bgToStop.setDeferStop(false); } catch (Throwable ignore) {}
					try { bgToStop.pause(); } catch (Throwable ignore) {}
					try { bgToStop.stop(); } catch (Throwable ignore) {}
					try { bgToStop.destroy(); } catch (Throwable ignore) {}
					Log.i("[YT-BG-HANDOFF] handoff bg stopped after ui-playing deltaMs=", d, " graceMs=30 bgWv=", System.identityHashCode(bgToStop));
				}, doResync ? 120 : 30);
			})));
		}


		if (url == null) url = "";
		if (url.startsWith("blob:")) url = url.substring(5);
		String watch = web.getLastKnownUrl();
		if ((watch != null) && YoutubeUrls.isVideoUrl(watch)) url = watch;
		String newId = YoutubeUrls.videoId(url);
		String oldId = (current instanceof Current c) ? YoutubeUrls.videoId(c.watchUrl) : null;
		if ((newId != null) && !newId.equals(oldId)) lastGoodTitle = null;
		current = new Current(url);
		if (!web.getAddon().autoHighestQuality()) {
			qualityUrl = null;
		} else if (!url.isEmpty() && !url.equals(qualityUrl)) {
			qualityUrl = url;
			web.setHighestVideoQuality();
		}
		cb.setEngine(this);
		cb.onEngineStarted(this);
		web.videoPlaying();
	}

	void ended() {
		cancelPendingPause("ended");
		if ((web != null) && web.isDeferStop()) {
			Log.i("[YT-BG-HANDOFF] engine.ended() ignored: web is deferred handoff backup eng=", System.identityHashCode(this));
			return;
		}
		if (pendingEnded != null) return;
		Log.i("[YT-BG-HANDOFF] engine.ended() received, deferring confirm eng=", System.identityHashCode(this), " web=", System.identityHashCode(web), " url=", web == null ? null : web.getUrl());
		Runnable r = () -> {
			pendingEnded = null;
			if (web == null) return;
			web.getPosition().onSuccess(pos -> web.getDuration().onSuccess(dur -> web.post(() -> {
				long p = (pos == null) ? -1 : pos;
				long d = (dur == null) ? -1 : dur;
				boolean nearEnd = (d > 0) ? (p < 0 || p >= d - 10000) : (p < 0 || p < 30000);
				Log.i("[YT-BG-HANDOFF] engine.ended() confirm pos=", p, " dur=", d, " nearEnd=", nearEnd, " eng=", System.identityHashCode(YoutubeMediaEngine.this));
				if (!nearEnd) {
					Log.i("[YT-BG-HANDOFF] engine.ended() ignored as spurious");
					return;
				}
				current = end;
				qualityUrl = null;
				cb.onEngineEnded(YoutubeMediaEngine.this);
			}))).onFailure(err -> web.post(() -> {
				Log.w(err, "[YT-BG-HANDOFF] engine.ended() confirm failed, treating as ended");
				current = end;
				qualityUrl = null;
				cb.onEngineEnded(YoutubeMediaEngine.this);
			}));
		};
		pendingEnded = r;
		me.aap.utils.app.App.get().getHandler().postDelayed(r, 400);
	}

	private void scheduleHandoffStopPoll(YoutubeWebView bg, long lastUiPos, int attempts) {
		if (web == null || bg == null) return;
		me.aap.utils.app.App.get().getHandler().postDelayed(() -> {
			try {
				YoutubeWebView cur = web.getPendingHandoffBgToStop();
				if (cur != bg) return;
				if (!web.isHandoffAwaitingUiPlaying()) return;
				web.getPosition().onSuccess(uiPos -> web.post(() -> {
					YoutubeWebView cur2 = web.getPendingHandoffBgToStop();
					if (cur2 != bg || !web.isHandoffAwaitingUiPlaying()) return;
					long ui = (uiPos == null) ? -1 : uiPos;
					long adv = (lastUiPos > 0 && ui > lastUiPos) ? (ui - lastUiPos) : 0;
					Log.i("[YT-BG-HANDOFF] handoff poll uiPos=", ui, " lastUiPos=", lastUiPos, " advMs=", adv, " attempts=", attempts);
					if (adv >= 250) {
						long delta = android.os.SystemClock.elapsedRealtime() - web.getHandoffCommitMs();
						Log.i("[YT-BG-HANDOFF] handoff UI progress after commit deltaMs=", delta, " uiPos=", ui, " advMs=", adv, " bgWv=", System.identityHashCode(bg));
						web.clearHandoffAwaitingUiPlaying();
						final long d = delta;
						bg.getPosition().onSuccess(bgNow -> web.post(() -> {
							long uiN = ui;
							long bgN = (bgNow == null) ? -1 : bgNow;
							long drift = (uiN > 0 && bgN > 0) ? (bgN - uiN) : 0;
							Log.i("[YT-BG-HANDOFF] handoff final resync uiPos=", uiN, " bgPos=", bgN, " driftMs=", drift, " src=poll");
							boolean doResync = drift > 700 && drift < 30000;
							if (doResync) {
								try { web.loadUrl("javascript:(function(){var t=" + ((bgN + 250) / 1000.0) + ";var v=document.querySelector('video');if(v&&isFinite(v.duration)&&v.duration>0){var d=v.duration;var cur=v.currentTime||0;if(t>2&&t<d-2&&Math.abs(cur-t)>0.20){try{v.currentTime=t;}catch(e){}}} if(v){try{v.muted=false;v.volume=0.5;v.play();}catch(e){}}})();"); } catch (Throwable ignore) {}
							} else {
								Log.i("[YT-BG-HANDOFF] handoff final resync skipped driftMs=", drift);
							}
							web.postDelayed(() -> {
								YoutubeWebView cur3 = web.getPendingHandoffBgToStop();
								if (cur3 != bg) return;
								web.clearPendingHandoffBgToStop();
								try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { bg.setDeferStop(false); } catch (Throwable ignore) {}
								try { bg.pause(); } catch (Throwable ignore) {}
								try { bg.stop(); } catch (Throwable ignore) {}
								try { bg.destroy(); } catch (Throwable ignore) {}
								Log.i("[YT-BG-HANDOFF] handoff bg stopped after ui-progress deltaMs=", d, " graceMs=30 bgWv=", System.identityHashCode(bg));
							}, doResync ? 120 : 30);
						})).onFailure(err -> web.post(() -> {
							YoutubeWebView cur3 = web.getPendingHandoffBgToStop();
							if (cur3 != bg) return;
							web.clearPendingHandoffBgToStop();
							try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { bg.setDeferStop(false); } catch (Throwable ignore) {}
							try { bg.pause(); } catch (Throwable ignore) {}
							try { bg.stop(); } catch (Throwable ignore) {}
							try { bg.destroy(); } catch (Throwable ignore) {}
							Log.i("[YT-BG-HANDOFF] handoff bg stopped after ui-progress (resync failed) deltaMs=", d, " bgWv=", System.identityHashCode(bg));
						}));
						return;
					}
					if (attempts < 60) scheduleHandoffStopPoll(bg, Math.max(lastUiPos, ui), attempts + 1);
				}));
			} catch (Throwable ex) {
				Log.e(ex, "[YT-BG-HANDOFF] handoff poll failed");
			}
		}, 500);
	}

	private void scheduleWarmupSwap(YoutubeWebView bg, int attempt) {
		if (web == null || bg == null) return;
		Log.i("[YT-BG-HANDOFF] scheduleWarmupSwap posted attempt=", attempt);
		me.aap.utils.app.App.get().getHandler().postDelayed(() -> {
			try {
				// If warmup was already cleared/committed, nothing to do.
				YoutubeWebView bgNow = web.getWarmupBgSource();
				if (bgNow == null) return;
				if (bgNow != bg) return;
				if (web.getWindowToken() == null && !web.isAttachedToWindow()) {
					Log.i("[YT-BG-HANDOFF] warmup swap: UI webview detached, aborting attempt=", attempt);
					return;
				}
				web.getPosition().onSuccess(uiPos -> bg.getPosition().onSuccess(bgPos -> web.post(() -> {
					long ui = (uiPos == null) ? -1 : uiPos;
					long bp = (bgPos == null) ? -1 : bgPos;
					long target = bp;
					if (target <= 0) target = web.getWarmupTargetPos();
					long delta = (ui > 0 && target > 0) ? Math.abs(ui - target) : Long.MAX_VALUE;
					Log.i("[YT-BG-HANDOFF] warmup swap attempt=", attempt, " uiPos=", ui, " bgPos=", bp, " target=", target, " delta=", delta);
					boolean validTarget = target > 0;
					boolean synced = validTarget && ui > 0 && delta <= 500;
					// Fast path for small delta; for big seek wait until UI catches up (avoid silent gap).
					boolean ready = synced || (validTarget && attempt >= 2 && delta <= 1500) || (validTarget && attempt >= 8);
					if (!validTarget && attempt < 3) {
						Log.i("[YT-BG-HANDOFF] warmup swap: waiting for valid bg position attempt=", attempt);
						scheduleWarmupSwap(bg, attempt + 1);
						return;
					}
					if (validTarget && !ready && attempt < 8) {
						Log.i("[YT-BG-HANDOFF] warmup swap: waiting for sync (big delta) attempt=", attempt, " delta=", delta);
					}
					if (validTarget && !ready) {
						// keep UI muted, seek toward target, then commit on next pass
						try {
							web.loadUrl("javascript:(function(){" +
									"var t=" + ((target + 150) / 1000.0) + ";" +
									"var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');" +
									"var v=document.querySelector('video');" +
									"if(v&&isFinite(v.duration)&&v.duration>0){" +
									"  var d=v.duration; var cur=v.currentTime||0;" +
									"  if(t>2 && t<d-2 && Math.abs(cur-t)>1.5){ try{v.currentTime=t;}catch(e){} }" +
									"}" +
									"try{if(p&&p.mute)p.mute();}catch(e){}" +
									"if(v!=null){try{v.muted=true;v.play();}catch(e){}}" +
									"})();");
						} catch (Throwable ignore) {}
						scheduleWarmupSwap(bg, attempt + 1);
						return;
					}
					// swap now (ready or no valid target after retries / gave up)
					Log.i("[YT-BG-HANDOFF] warmup swap: committing swap ready=", ready, " attempt=", attempt, " uiPos=", ui, " bgPos=", bp, " target=", target);
					try { bg.setDeferStop(true); } catch (Throwable ignore) {}
					// Half-volume BG during handoff to avoid double-audio shock.
					try { bg.loadUrl("javascript:(function(){try{var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');if(p&&p.unMute)p.unMute();}catch(e){}var v=document.querySelector('video');if(v){try{v.muted=false;v.volume=0.5;}catch(e){}}})();"); } catch (Throwable ignore) {}
					web.clearWarmupBgSource();
					web.setSuppressUnmute(false);
					try {
						web.loadUrl("javascript:(function(){" +
								"var t=" + ((target > 0 ? (target + 150) : 0) / 1000.0) + ";" +
								"var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');" +
								"var v=document.querySelector('video');" +
								"if(v&&isFinite(v.duration)&&v.duration>0){" +
								"  var d=v.duration; var cur=v.currentTime||0;" +
								"  if(t>2 && t<d-2 && Math.abs(cur-t)>1.5){ try{v.currentTime=t;}catch(e){} }" +
								"}" +
								"try{if(p&&p.unMute)p.unMute();}catch(e){}" +
								"if(v!=null){try{v.muted=false;v.volume=0.5;v.play();}catch(e){}}" +
								"})();");
					} catch (Throwable ignore) {}
					// Activate UI engine now (bg.stop is deferred) so state stays consistent.
					try { YoutubeMediaEngine.this.playing(web.getUrl()); } catch (Throwable ignore) {}
					// Mark after activation so the manual playing() call above doesn't trigger early bg stop.
					web.markHandoffCommitted(bg);
					scheduleHandoffStopPoll(bg, -1, 0);
					// Fallback: if UI playing event is not observed, stop BG anyway to avoid leaked playback.
					try {
						web.postDelayed(() -> {
							YoutubeWebView cur = web.getPendingHandoffBgToStop();
							if (cur != bg) return;
							long handoffDeltaMs = android.os.SystemClock.elapsedRealtime() - web.getHandoffCommitMs();
							Log.i("[YT-BG-HANDOFF] handoff fallback stop bg (no ui playing event) deltaMs=", handoffDeltaMs, " bgWv=", System.identityHashCode(bg));
							web.clearPendingHandoffBgToStop();
							try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { bg.setDeferStop(false); } catch (Throwable ignore) {}
							try { bg.pause(); } catch (Throwable ignore) {}
							try { bg.stop(); } catch (Throwable ignore) {}
							try { bg.destroy(); } catch (Throwable ignore) {}
						}, 30000);
					} catch (Throwable ignore) {
						try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignoreMute) {}
						try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore2) {}
						try { bg.setDeferStop(false); } catch (Throwable ignore2) {}
						try { bg.pause(); } catch (Throwable ignore3) {}
						try { bg.stop(); } catch (Throwable ignore4) {}
						try { bg.destroy(); } catch (Throwable ignore5) {}
						try { web.clearPendingHandoffBgToStop(); } catch (Throwable ignore6) {}
					}
				})).onFailure(ex -> web.post(() -> {
					Log.e(ex, "[YT-BG-HANDOFF] warmup swap: bg pos failed, committing");
					try { bg.setDeferStop(true); } catch (Throwable ignore) {}
					// Half-volume BG during handoff to avoid double-audio shock.
					try { bg.loadUrl("javascript:(function(){try{var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');if(p&&p.unMute)p.unMute();}catch(e){}var v=document.querySelector('video');if(v){try{v.muted=false;v.volume=0.5;}catch(e){}}})();"); } catch (Throwable ignore) {}
					web.clearWarmupBgSource();
					web.setSuppressUnmute(false);
					try {
						web.loadUrl("javascript:(function(){" +
								"var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');" +
								"try{if(p&&p.unMute)p.unMute();}catch(e){}" +
								"var v=document.querySelector('video'); if(v!=null){try{v.muted=false;v.volume=0.5;v.play();}catch(e){}}" +
								"})();");
					} catch (Throwable ignore) {}
					try { YoutubeMediaEngine.this.playing(web.getUrl()); } catch (Throwable ignore) {}
					// Mark after activation so the manual playing() call above doesn't trigger early bg stop.
					web.markHandoffCommitted(bg);
					scheduleHandoffStopPoll(bg, -1, 0);
					try {
						web.postDelayed(() -> {
							YoutubeWebView cur = web.getPendingHandoffBgToStop();
							if (cur != bg) return;
							long handoffDeltaMs = android.os.SystemClock.elapsedRealtime() - web.getHandoffCommitMs();
							Log.i("[YT-BG-HANDOFF] handoff fallback stop bg (no ui playing event) deltaMs=", handoffDeltaMs, " bgWv=", System.identityHashCode(bg));
							web.clearPendingHandoffBgToStop();
							try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore) {}
							try { bg.setDeferStop(false); } catch (Throwable ignore) {}
							try { bg.pause(); } catch (Throwable ignore) {}
							try { bg.stop(); } catch (Throwable ignore) {}
							try { bg.destroy(); } catch (Throwable ignore) {}
						}, 30000);
					} catch (Throwable ignore) {
						try { bg.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.muted=true;v.volume=0;}catch(e){}}})();"); } catch (Throwable ignoreMute) {}
						try { web.loadUrl("javascript:(function(){var v=document.querySelector('video');if(v){try{v.volume=1;}catch(e){}}})();"); } catch (Throwable ignore2) {}
						try { bg.setDeferStop(false); } catch (Throwable ignore2) {}
						try { bg.pause(); } catch (Throwable ignore3) {}
						try { bg.stop(); } catch (Throwable ignore4) {}
						try { bg.destroy(); } catch (Throwable ignore5) {}
						try { web.clearPendingHandoffBgToStop(); } catch (Throwable ignore6) {}
					}
				}))).onFailure(ex -> web.post(() -> {
					Log.e(ex, "[YT-BG-HANDOFF] warmup swap: ui pos failed, retrying");
					if (attempt < 10) scheduleWarmupSwap(bg, attempt + 1);
				}));
			} catch (Throwable ex) {
				Log.e(ex, "[YT-BG-HANDOFF] warmup swap failed");
			}
		}, (attempt == 0) ? 250 : 350);
	}

	YoutubeWebView getWebView() {
		return web;
	}

	void pageRemoved() {
		Log.i("[YT-BG-HANDOFF] engine.pageRemoved eng=", System.identityHashCode(this), " web=", System.identityHashCode(web), " isCurrentEngine=", cb.getEngine() == this, " url=", web == null ? null : web.getUrl());
		if (cb.getEngine() == this) cb.onStop();
	}

	private void cancelPendingPause(String reason) {
		Runnable r = pendingPause;
		if (r == null) return;
		pendingPause = null;
		try { me.aap.utils.app.App.get().getHandler().removeCallbacks(r); } catch (Throwable ignore) {}
		Log.i("[YT-BG-HANDOFF] engine.paused() cancelled deferred pause reason=", reason, " eng=", System.identityHashCode(this));
	}

	private void cancelPendingEnded(String reason) {
		Runnable r = pendingEnded;
		if (r == null) return;
		pendingEnded = null;
		try { me.aap.utils.app.App.get().getHandler().removeCallbacks(r); } catch (Throwable ignore) {}
		Log.i("[YT-BG-HANDOFF] engine.ended() cancelled deferred ended reason=", reason, " eng=", System.identityHashCode(this));
	}

	void paused() {
		// Only this page's playback: the video may be paused while another engine is playing
		Log.i("[YT-BG-HANDOFF] engine.paused() eng=", System.identityHashCode(this), " web=", System.identityHashCode(web), " isCurrentEngine=", cb.getEngine() == this, " ignorePause=", ignorePause, " cbPlaying=", cb.isPlaying(), " source=", getSource(), " url=", web == null ? null : web.getUrl());
		if (cb.getEngine() != this) return;
		if (pendingPause != null) return; // already scheduled
		Runnable r = () -> {
			pendingPause = null;
			if (cb.getEngine() != YoutubeMediaEngine.this) return;
			if (ignorePause) return;
			Log.i("[YT-BG-HANDOFF] engine.paused() applying deferred pause eng=", System.identityHashCode(YoutubeMediaEngine.this));
			ignorePause = true;
			cb.onPause();
			ignorePause = false;
		};
		pendingPause = r;
		me.aap.utils.app.App.get().getHandler().postDelayed(r, 350);
	}

	@Override
	public int getId() {
		return MEDIA_ENG_YT;
	}

	@Override
	public void prepare(PlayableItem source) {
		if (source == next) {
			cb.onEngineBuffering(this, -1);
			web.next();
		} else if (source == prev) {
			if (web.isPreviousDisabledAfterResume()) {
				cb.onEnginePrepared(this);
				return;
			}
			cb.onEngineBuffering(this, -1);
			web.prev();
		} else {
			cb.onEnginePrepared(this);
		}
	}

	@Override
	public void start() {
		// If UI warmup is pending (BG playing but UI stuck), nudge UI instead of confusing BG state.
		YoutubeWebView uiTarget = (web != null) ? web.getHandoffUiTarget() : null;
		if (uiTarget != null && uiTarget.getWarmupBgSource() == web && uiTarget != web) {
			Log.i("[YT-BG-HANDOFF] start() with pending UI warmup, nudging UI");
			long now = android.os.SystemClock.elapsedRealtime();
			web.shouldNudgeHandoffUi(now); // reset throttle so manual action is responsive
			uiTarget.post(() -> {
				try {
					uiTarget.loadUrl("javascript:(function(){var p=document.querySelector('#movie_player')||document.querySelector('.html5-video-player');try{if(p&&p.playVideo)p.playVideo();}catch(e){}var v=document.querySelector('video');if(v){try{v.muted=true;v.play();}catch(e){}}})();");
				} catch (Throwable ignore) {}
			});
		}
		web.play();
	}

	@Override
	public void stop() {
		cancelPendingPause("stop");
		cancelPendingEnded("stop");
		if ((current == null) || (current == end)) return;
		current = null;
		qualityUrl = null;
		web.stop();
	}

	@Override
	public void pause() {
		if (!ignorePause) web.pause();
	}

	@Override
	public PlayableItem getSource() {
		return current;
	}

	@Override
	public FutureSupplier<Long> getDuration() {
		return web.getDuration();
	}

	@Override
	public FutureSupplier<Long> getPosition() {
		return web.getPosition();
	}

	@Override
	public void setPosition(long position) {
		web.setPosition(position);
	}

	@Override
	public FutureSupplier<Float> getSpeed() {
		return web.getSpeed();
	}

	@Override
	public void setSpeed(float speed) {
		web.setSpeed(speed);
	}

	@Override
	public void setVideoView(VideoView view) {
	}

	@Override
	public float getVideoWidth() {
		return 0;
	}

	@Override
	public float getVideoHeight() {
		return 0;
	}

	@Override
	public void close() {
	}

	@Override
	public boolean requestAudioFocus(@Nullable AudioManager audioManager, @Nullable AudioFocusRequestCompat audioFocusReq) {
		return true;
	}

	@Override
	public void releaseAudioFocus(@Nullable AudioManager audioManager, @Nullable AudioFocusRequestCompat audioFocusReq) {
	}

	@Override
	public boolean hasVideoMenu() {
		return true;
	}

	@Override
	public void contributeToMenu(OverlayMenu.Builder b) {
		Context ctx = dynCtx(web.getContext());
		Resources r = ctx.getResources();
		SplitCompat.install(ctx);
		b.addItem(R.id.video_quality,
				ResourcesCompat.getDrawable(r, R.drawable.video_quality, ctx.getTheme()),
				r.getString(R.string.video_quality)).setFutureSubmenu(this::videoQualityMenu);
		b.addItem(me.aap.fermata.R.id.video_scaling,
				ResourcesCompat.getDrawable(r, R.drawable.video_scaling, ctx.getTheme()),
				r.getString(me.aap.fermata.R.string.video_scaling)).setSubmenu(this::videoScalingMenu);
	}

	private FutureSupplier<Void> videoQualityMenu(OverlayMenu.Builder b) {
		b.setSelectionHandler(this);
		return web.getVideoQualities().timeout(1100).main()
				.onFailure(err -> Log.e(err, "Failed to load video qualities"))
				.map(qualities -> {
					if ((qualities == null) || (qualities.isEmpty())) {
						b.addItem(me.aap.fermata.R.id.auto, null, me.aap.fermata.R.string.auto)
								.setChecked(true, true);
						return null;
					}

					String[] all = qualities.split(";");
					for (int i = 0; i < all.length; i++) {
						String q = all[i];
						if (q.startsWith("*")) q = q.substring(1);
						//noinspection StringEquality
						b.addItem(UiUtils.getArrayItemId(i), null, q).setChecked(q != all[i], true)
								.setData(i | VIDEO_QUALITY_MASK);
					}
					return null;
				});
	}

	private void videoScalingMenu(OverlayMenu.Builder b) {
		VideoScale scale = web.getAddon().getScale();
		b.addItem(me.aap.fermata.R.id.video_scaling_best, null, me.aap.fermata.R.string.video_scaling_best)
				.setChecked(scale == VideoScale.CONTAIN, true);
		b.addItem(me.aap.fermata.R.id.video_scaling_fill, null, me.aap.fermata.R.string.video_scaling_fill)
				.setChecked(scale == VideoScale.FILL, true);
		b.addItem(R.id.video_scaling_fill_proportional, null, R.string.video_scaling_fill_proportional)
				.setChecked(scale == VideoScale.COVER, true);
		b.addItem(me.aap.fermata.R.id.video_scaling_orig, null, me.aap.fermata.R.string.video_scaling_orig)
				.setChecked(scale == VideoScale.NONE, true);
		b.setSelectionHandler(this);
	}

	@Override
	public boolean menuItemSelected(OverlayMenuItem item) {
		int itemId = item.getItemId();
		if (itemId == me.aap.fermata.R.id.video_scaling_best) {
			web.setScale(VideoScale.CONTAIN);
			return true;
		} else if (itemId == me.aap.fermata.R.id.video_scaling_fill) {
			web.setScale(VideoScale.FILL);
			return true;
		} else if (itemId == R.id.video_scaling_fill_proportional) {
			web.setScale(VideoScale.COVER);
			return true;
		} else if (itemId == me.aap.fermata.R.id.video_scaling_orig) {
			web.setScale(VideoScale.NONE);
			return true;
		} else if (item.getData() instanceof Integer) {
			int d = item.getData();
			if ((d & VIDEO_QUALITY_MASK) != 0) web.setVideoQuality(d & ~VIDEO_QUALITY_MASK);
		}
		return false;
	}

	@Override
	public boolean isSplitModeSupported() {
		return false;
	}

	static boolean isYoutubeItem(MediaLib.Item i) {
		return (i instanceof YoutubeItem);
	}

	private static class YoutubeItem extends ExtPlayable {
		public YoutubeItem(String id, @NonNull BrowsableItem parent, @NonNull VirtualResource resource) {
			super(id, parent, resource);
		}

		@Override
		@NonNull
		public String getName() {
			String n = super.getName();
			if (n == null) return "YouTube";
			String t = n.trim();
			if (t.startsWith("http://") || t.startsWith("https://") || t.startsWith("m.youtube.") || t.startsWith("www.youtube.")
					|| t.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) return "YouTube";
			return n;
		}

		@Override
		public boolean isSeekable() {
			return true;
		}

		@Override
		public boolean isVideo() {
			return true;
		}

		@Override
		public int getVideoEnginePref() {
			return MEDIA_ENG_YT;
		}

		@Override
		public boolean equals(@Nullable Object obj) {
			return obj == this;
		}

		@Override
		protected String buildSubtitle(MediaMetadataCompat md, SharedTextBuilder tb) {
			return null;
		}
	}

	private final class Current extends YoutubeItem {
		private final String watchUrl;
		public Current(String url) {
			super(CURRENT_ID, mediaRoot, GenericFileSystem.getInstance().create(url));
			this.watchUrl = url;
		}

		private static boolean isBadTitle(String t) {
			if (t == null) return true;
			String s = t.trim();
			return s.isEmpty() || s.startsWith("http://") || s.startsWith("https://")
					|| s.startsWith("m.youtube.") || s.startsWith("www.youtube.")
					|| "YouTube".equals(s) || "- YouTube".equals(s)
					|| s.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
		}

		private FutureSupplier<String> resolveTitle(boolean fallbackToYoutube) {
			return web.getVideoTitle().then(t -> {
				Log.d("YT resolveTitle: title=", t, " lastGood=", lastGoodTitle, " watchUrl=", watchUrl);
				if (!isBadTitle(t)) {
					lastGoodTitle = t.trim();
					return completed(lastGoodTitle);
				}
				if (lastGoodTitle != null) return completed(lastGoodTitle);
				return completed(fallbackToYoutube ? "YouTube" : null);
			});
		}

		@Override
		protected FutureSupplier<String> buildTitle() {
			return resolveTitle(true);
		}

		@NonNull
		@Override
		public FutureSupplier<PlayableItem> getNextPlayable() {
			return completed(next);
		}

		@NonNull
		@Override
		public FutureSupplier<PlayableItem> getPrevPlayable() {
			return completed(web.isPreviousDisabledAfterResume() ? null : prev);
		}

		@NonNull
		@Override
		protected FutureSupplier<MediaMetadataCompat> loadMeta() {
			String vid = YoutubeUrls.videoId(watchUrl);
			if (!isValidVideoId(vid)) vid = YoutubeUrls.videoId(web.getUrl());
			if (!isValidVideoId(vid)) vid = null;
			final String id = vid;
			final String thumbUri = (id == null) ? null : "https://i.ytimg.com/vi/" + id + "/hqdefault.jpg";
			FutureSupplier<String> getTitle = resolveTitle(false);
			FutureSupplier<android.graphics.Bitmap> getThumb = loadThumb(thumbUri);
			return web.getDuration().then(dur -> getTitle.then(title -> getThumb.map(bmp -> {
				Log.d("YT loadMeta: title=", title, " dur=", dur, " id=", id, " watchUrl=", watchUrl);
				MediaMetadataCompat.Builder b = new MediaMetadataCompat.Builder();
				b.putString(MediaMetadataCompat.METADATA_KEY_TITLE, title);
				b.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
				if (thumbUri != null) b.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI, thumbUri);
				if (bmp != null) {
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp);
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, bmp);
					b.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, bmp);
				}
				Log.d("YouTube thumb meta: id=", id, " bmp=", (bmp != null), " uri=", thumbUri, " watchUrl=", watchUrl);
				return b.build();
			})));
		}

		private static boolean isValidVideoId(String id) {
			if ((id == null) || (id.length() != 11)) return false;
			for (int i = 0; i < id.length(); i++) {
				char c = id.charAt(i);
				if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-'))
					return false;
			}
			return true;
		}

		private static final java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap> THUMB_CACHE =
				new java.util.concurrent.ConcurrentHashMap<>();

		private static FutureSupplier<android.graphics.Bitmap> loadThumb(String thumbUri) {
			if ((thumbUri == null) || thumbUri.isEmpty()) return completed((android.graphics.Bitmap) null);
			android.graphics.Bitmap cached = THUMB_CACHE.get(thumbUri);
			if (cached != null) return completed(cached);
			me.aap.utils.async.Promise<android.graphics.Bitmap> p = new me.aap.utils.async.Promise<>();
			new Thread(() -> {
				try {
					java.net.URL url = new java.net.URL(thumbUri);
					java.net.HttpURLConnection c = (java.net.HttpURLConnection) url.openConnection();
					c.setConnectTimeout(5000);
					c.setReadTimeout(5000);
					try (java.io.InputStream in = c.getInputStream()) {
						android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeStream(in);
						Log.d("YouTube thumb loaded: ", thumbUri, " bmp=", (bmp != null));
						if (bmp != null) THUMB_CACHE.put(thumbUri, bmp);
						p.complete(bmp);
					} finally {
						c.disconnect();
					}
				} catch (Throwable ex) {
					Log.d(ex, "YouTube thumb load failed: ", thumbUri);
					p.complete(null);
				}
			}, "yt-thumb").start();
			return p;
		}
	}
}
