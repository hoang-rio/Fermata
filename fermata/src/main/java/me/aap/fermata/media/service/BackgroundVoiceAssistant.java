package me.aap.fermata.media.service;

import static android.Manifest.permission.RECORD_AUDIO;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.core.content.ContextCompat;

import java.util.List;

import me.aap.fermata.ui.activity.MainActivityPrefs;
import me.aap.fermata.ui.activity.VoiceCommandHandler;
import me.aap.fermata.ui.activity.VoiceCue;
import me.aap.utils.app.App;
import me.aap.utils.log.Log;

final class BackgroundVoiceAssistant {
	private static final long NO_SPEECH_TIMEOUT_MS = 8000;
	private static final long END_OF_SPEECH_TIMEOUT_MS = 4000;
	private static final long STOP_LISTENING_GRACE_MS = 1500;

	private final MediaSessionCallback cb;
	private Session session;

	BackgroundVoiceAssistant(MediaSessionCallback cb) {
		this.cb = cb;
	}

	synchronized void start() {
		Context ctx = cb.getContext();
		if (!MainActivityPrefs.get().getVoiceControlEnabledPref()) {
			Log.d("Background voice: disabled");
			return;
		}
		if (ContextCompat.checkSelfPermission(ctx, RECORD_AUDIO) != PERMISSION_GRANTED) {
			Log.w("Background voice: RECORD_AUDIO not granted");
			VoiceCue.playFail();
			return;
		}
		if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
			Log.w("Background voice: SpeechRecognizer not available");
			VoiceCue.playFail();
			return;
		}
		if (session != null) {
			Log.d("Background voice: session already active, restarting");
			session.destroy();
			session = null;
		}

		VoiceCue.preload();
		String lang = MainActivityPrefs.get().getStringPref(MainActivityPrefs.VOICE_CONTROL_LANG);
		Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
		i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
		i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
		i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
		i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L);
		i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang);
		i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);

		session = new Session(i);
		session.start();
	}

	synchronized void close() {
		if (session != null) {
			session.destroy();
			session = null;
		}
	}

	private final class Session implements RecognitionListener {
		private final Intent intent;
		private final SpeechRecognizer recognizer;
		private PlaybackStateCompat playbackState;
		private List<String> lastResults;
		private boolean done;
		private boolean commandHandled;

		private final Runnable noSpeechTimeout = () -> {
			Log.d("Background voice: no speech timeout");
			requestStopListening();
			scheduleFinalize();
		};
		private final Runnable finalizeTimeout = () -> {
			Log.d("Background voice: finalize timeout, hasPartial=", (lastResults != null));
			finishWithLastResult();
		};

		Session(Intent intent) {
			this.intent = intent;
			recognizer = SpeechRecognizer.createSpeechRecognizer(cb.getContext());
			recognizer.setRecognitionListener(this);
		}

		void start() {
			App.get().getHandler().post(() -> {
				try {
					cb.service.setVoiceMicActive(true);
					if (cb.isPlaying()) {
						var eng = cb.getEngine();
						if ((eng != null) && eng.canPause()) {
							cb.onPause();
							playbackState = cb.getPlaybackState();
						}
					}
					cb.showVoiceListeningStatus();
					recognizer.startListening(intent);
					scheduleNoSpeechTimeout();
				} catch (Throwable ex) {
					Log.e(ex, "Background voice: failed to start");
					finishFailure();
				}
			});
		}

		void destroy() {
			clearTimeouts();
			try {
				cb.service.setVoiceMicActive(false);
			} catch (Throwable ignore) {
			}
			try {
				if (!commandHandled) {
					cb.restoreVoiceListeningStatus();
					MediaSessionCallback c = cb;
					PlaybackStateCompat state = c.getPlaybackState();
					if ((playbackState != null) && (state.getState() == PlaybackStateCompat.STATE_PAUSED)) {
						if ((state == playbackState) || (state.getPosition() != playbackState.getPosition())) {
							c.onPlay();
						}
					}
				} else if (!cb.voiceSearchStatusPending) {
					cb.restoreVoiceListeningStatus();
				}
			} catch (Throwable ignore) {
			}
			playbackState = null;
			try { recognizer.cancel(); } catch (Throwable ignore) {}
			try { recognizer.destroy(); } catch (Throwable ignore) {}
			synchronized (BackgroundVoiceAssistant.this) {
				if (session == this) session = null;
			}
		}

		@Override
		public void onReadyForSpeech(Bundle params) {
			VoiceCue.playStart();
		}

		@Override
		public void onBeginningOfSpeech() {
			scheduleNoSpeechTimeout();
		}

		@Override
		public void onRmsChanged(float rmsdB) {
		}

		@Override
		public void onBufferReceived(byte[] buffer) {
		}

		@Override
		public void onEndOfSpeech() {
			Log.d("Background voice: end of speech");
			scheduleEndOfSpeechTimeout();
		}

		@Override
		public void onError(int error) {
			if (done) return;
			Log.e("Background voice: recognition error " + error);
			if (shouldUsePartialResult(error) && (lastResults != null) && !lastResults.isEmpty()) {
				Log.d("Background voice: using partial result after error ", error);
				done = true;
				clearTimeouts();
				VoiceCue.playSuccess();
				dispatch(lastResults);
				destroy();
				return;
			}
			finishFailure();
		}

		@Override
		public void onResults(Bundle results) {
			if (done) return;
			List<String> r = (results == null) ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
			boolean ok = (r != null) && !r.isEmpty();
			if (ok) lastResults = r;
			else r = lastResults;
			ok = (r != null) && !r.isEmpty();
			done = true;
			clearTimeouts();
			if (ok) {
				VoiceCue.playSuccess();
				dispatch(r);
			} else {
				VoiceCue.playFail();
			}
			destroy();
		}

		@Override
		public void onPartialResults(Bundle partialResults) {
			if (done) return;
			List<String> r = (partialResults == null) ? null : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
			if ((r != null) && !r.isEmpty()) {
				lastResults = r;
				cb.updateVoiceListeningText(r.get(0));
				scheduleNoSpeechTimeout();
			}
		}

		@Override
		public void onEvent(int eventType, Bundle params) {
		}

		private void dispatch(List<String> r) {
			try {
				boolean handled = new VoiceCommandHandler(cb).handle(r);
				commandHandled = handled;
				if (!handled) Log.d("Background voice: command not handled: ", r.get(0));
			} catch (Throwable ex) {
				Log.e(ex, "Background voice: command dispatch failed");
			}
		}

		private void scheduleNoSpeechTimeout() {
			App.get().getHandler().removeCallbacks(noSpeechTimeout);
			App.get().getHandler().removeCallbacks(finalizeTimeout);
			App.get().getHandler().postDelayed(noSpeechTimeout, NO_SPEECH_TIMEOUT_MS);
		}

		private void scheduleEndOfSpeechTimeout() {
			App.get().getHandler().removeCallbacks(noSpeechTimeout);
			App.get().getHandler().removeCallbacks(finalizeTimeout);
			App.get().getHandler().postDelayed(finalizeTimeout, END_OF_SPEECH_TIMEOUT_MS);
		}

		private void scheduleFinalize() {
			App.get().getHandler().removeCallbacks(finalizeTimeout);
			App.get().getHandler().postDelayed(finalizeTimeout, STOP_LISTENING_GRACE_MS);
		}

		private void requestStopListening() {
			try {
				recognizer.stopListening();
			} catch (Throwable ex) {
				Log.d(ex, "Background voice: stopListening failed");
				finishWithLastResult();
			}
		}

		private void finishWithLastResult() {
			if (done) return;
			if ((lastResults != null) && !lastResults.isEmpty()) {
				done = true;
				clearTimeouts();
				VoiceCue.playSuccess();
				dispatch(lastResults);
				destroy();
				return;
			}
			finishFailure();
		}

		private void finishFailure() {
			if (done) return;
			done = true;
			clearTimeouts();
			VoiceCue.playFail();
			destroy();
		}

		private void clearTimeouts() {
			App.get().getHandler().removeCallbacks(noSpeechTimeout);
			App.get().getHandler().removeCallbacks(finalizeTimeout);
		}

		private boolean shouldUsePartialResult(int error) {
			return (error == SpeechRecognizer.ERROR_NO_MATCH)
					|| (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
					|| (error == SpeechRecognizer.ERROR_NETWORK)
					|| (error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT)
					|| (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY);
		}
	}
}
