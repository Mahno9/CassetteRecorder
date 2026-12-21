package com.cassette.recorder;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/** Создаёт сессию ассистента при долгом нажатии кнопки питания / жесте ассистента. */
public class AssistSessionService extends VoiceInteractionSessionService {

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new AssistSession(this);
    }

    static final class AssistSession extends VoiceInteractionSession {

        AssistSession(Context context) {
            super(context);
        }

        @Override
        public void onShow(Bundle args, int showFlags) {
            super.onShow(args, showFlags);
            Intent i = new Intent(getContext(), DeckActivity.class)
                    .putExtra(DeckActivity.EXTRA_AUTOSTART, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                startAssistantActivity(i);
            } catch (RuntimeException e) {
                getContext().startActivity(i);
            }
            hide(); // своего оверлея у нас нет — сразу открываем деку
        }
    }
}
