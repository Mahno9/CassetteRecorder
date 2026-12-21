package com.cassette.recorder;

import android.service.voice.VoiceInteractionService;

/**
 * Благодаря этому сервису приложение появляется в списке
 * «Настройки → Приложения по умолчанию → Цифровой помощник».
 * Вся работа — в {@link AssistSession}.
 */
public class AssistService extends VoiceInteractionService {
}
