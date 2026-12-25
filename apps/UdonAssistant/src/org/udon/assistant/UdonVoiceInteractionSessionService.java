package org.udon.assistant;

import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/** Factory service creating non-intrusive Zixiao Assistant overlay sessions. */
public final class UdonVoiceInteractionSessionService extends VoiceInteractionSessionService {
    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new UdonAssistSession(this);
    }
}
