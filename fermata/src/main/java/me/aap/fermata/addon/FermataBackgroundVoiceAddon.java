package me.aap.fermata.addon;

import me.aap.fermata.media.service.MediaSessionCallback;
import me.aap.fermata.ui.activity.VoiceCommand;

/**
 * Addon hook for handling voice commands when no UI/activity is available.
 */
public interface FermataBackgroundVoiceAddon extends FermataAddon {

	boolean handleBackgroundVoiceCommand(MediaSessionCallback cb, VoiceCommand cmd);
}
