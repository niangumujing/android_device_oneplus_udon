package org.udon.assistant;

import android.os.Bundle;
import android.service.voice.VoiceInteractionService;
import android.service.voice.VoiceInteractionSession;
import android.util.Log;

/**
 * System-level VoiceInteractionService for Zixiao Assistant.
 * Triggered natively by long-pressing the Power button or bottom-corner assist gesture
 * without pausing the foreground activity.
 */
public final class UdonVoiceInteractionService extends VoiceInteractionService {
    private static final String TAG = "UdonVoiceInteraction";
    private static volatile UdonVoiceInteractionService sInstance;

    static boolean isServiceReady() {
        return sInstance != null;
    }

    /** Programmatically summon the overlay from MainActivity or quick actions when active. */
    static boolean showOverlayNow(String initialMode) {
        UdonVoiceInteractionService svc = sInstance;
        if (svc == null) return false;
        Bundle args = new Bundle();
        if (initialMode != null && !initialMode.isEmpty()) {
            args.putString(UdonAssistSession.EXTRA_INITIAL_MODE, initialMode);
        }
        svc.showSession(args, VoiceInteractionSession.SHOW_WITH_ASSIST
                | VoiceInteractionSession.SHOW_WITH_SCREENSHOT);
        return true;
    }

    @Override
    public void onReady() {
        super.onReady();
        sInstance = this;
        // Enable both AssistStructure and Screenshot delivery on assist invocation.
        setDisabledShowContext(0);
        Log.i(TAG, "UdonVoiceInteractionService ready");
    }

    @Override
    public void onShutdown() {
        if (sInstance == this) {
            sInstance = null;
        }
        Log.i(TAG, "UdonVoiceInteractionService shutdown");
        super.onShutdown();
    }
}
