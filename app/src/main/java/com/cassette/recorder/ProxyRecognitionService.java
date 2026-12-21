package com.cassette.recorder;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.RemoteException;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;

import java.util.List;

/**
 * Android требует, чтобы у «Цифрового помощника» был свой сервис распознавания речи,
 * и при выборе ассистента делает его системным по умолчанию. Чтобы не сломать голосовой
 * ввод в других приложениях, этот сервис просто пересылает запросы настоящему
 * распознавателю на устройстве (обычно Google).
 */
public class ProxyRecognitionService extends RecognitionService {

    private static final String[] PREFERRED = {
            "com.google.android.as",
            "com.google.android.googlequicksearchbox",
            "com.google.android.tts",
            "com.samsung.android.bixby.agent",
    };

    private SpeechRecognizer delegate;

    @Override
    protected void onStartListening(Intent intent, Callback cb) {
        release();
        ComponentName target = findDelegate();
        if (target == null) {
            safeError(cb, SpeechRecognizer.ERROR_CLIENT);
            return;
        }
        delegate = SpeechRecognizer.createSpeechRecognizer(this, target);
        delegate.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {
                try { cb.readyForSpeech(params); } catch (RemoteException ignored) { }
            }
            @Override public void onBeginningOfSpeech() {
                try { cb.beginningOfSpeech(); } catch (RemoteException ignored) { }
            }
            @Override public void onRmsChanged(float rmsdB) {
                try { cb.rmsChanged(rmsdB); } catch (RemoteException ignored) { }
            }
            @Override public void onBufferReceived(byte[] buffer) {
                try { cb.bufferReceived(buffer); } catch (RemoteException ignored) { }
            }
            @Override public void onEndOfSpeech() {
                try { cb.endOfSpeech(); } catch (RemoteException ignored) { }
            }
            @Override public void onError(int error) {
                safeError(cb, error);
                release();
            }
            @Override public void onResults(Bundle results) {
                try { cb.results(results); } catch (RemoteException ignored) { }
                release();
            }
            @Override public void onPartialResults(Bundle partialResults) {
                try { cb.partialResults(partialResults); } catch (RemoteException ignored) { }
            }
            @Override public void onEvent(int eventType, Bundle params) {
            }
        });
        delegate.startListening(intent);
    }

    @Override
    protected void onStopListening(Callback cb) {
        if (delegate != null) delegate.stopListening();
    }

    @Override
    protected void onCancel(Callback cb) {
        if (delegate != null) delegate.cancel();
        release();
    }

    @Override
    public void onDestroy() {
        release();
        super.onDestroy();
    }

    private void release() {
        if (delegate != null) {
            delegate.destroy();
            delegate = null;
        }
    }

    private static void safeError(Callback cb, int code) {
        try {
            cb.error(code);
        } catch (RemoteException ignored) {
        }
    }

    private ComponentName findDelegate() {
        List<ResolveInfo> services = getPackageManager()
                .queryIntentServices(new Intent(RecognitionService.SERVICE_INTERFACE), 0);
        ComponentName fallback = null;
        for (String pkg : PREFERRED) {
            for (ResolveInfo ri : services) {
                if (ri.serviceInfo != null && pkg.equals(ri.serviceInfo.packageName)) {
                    return new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
                }
            }
        }
        for (ResolveInfo ri : services) {
            if (ri.serviceInfo != null && !getPackageName().equals(ri.serviceInfo.packageName)) {
                fallback = new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
                break;
            }
        }
        return fallback;
    }
}
