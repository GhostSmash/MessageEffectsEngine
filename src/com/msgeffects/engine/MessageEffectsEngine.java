package com.msgeffects.engine;

import android.animation.ValueAnimator;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MessageEffectsEngine — движок текстовых эффектов (radiuga/neon/glitch/
 * typewriter/ghost) и детекции спама для плагина Advanced Message Styling.
 *
 * ФОРМАТ КОДИРОВАНИЯ ЭФФЕКТОВ В ТЕКСТЕ СООБЩЕНИЯ:
 *
 * Эффект кодируется через невидимые unicode zero-width символы, добавленные
 * ДО основного текста сообщения. Обычный человек без плагина видит только
 * основной текст (невидимые символы не рендерятся визуально ни в одном
 * шрифте), а плагин у другого человека их распознаёт и извлекает.
 *
 * Формат маркера: [ZWSP][effect_id как zero-width последовательность][ZWNJ][текст]
 *
 * Zero-width символы, используемые как биты:
 *   U+200B (ZERO WIDTH SPACE)      = бит 0
 *   U+200C (ZERO WIDTH NON-JOINER) = бит 1
 *   U+200D (ZERO WIDTH JOINER)     = разделитель конца маркера
 *
 * Это позволяет закодировать effect_id (0-255, 8 бит) плюс цвет (24 бита
 * RGB, опционально) в невидимой префиксной последовательности перед видимым
 * текстом сообщения — сообщение остаётся полностью читаемым как обычный
 * текст у любого клиента Telegram, только клиенты с этим движком увидят
 * и применят эффект.
 */
public class MessageEffectsEngine {

    public static final String VERSION = "1.0.1";

    private static final char ZW_ZERO = '\u200B'; // zero width space -> bit 0
    private static final char ZW_ONE = '\u200C';  // zero width non-joiner -> bit 1
    private static final char ZW_END = '\u200D';  // zero width joiner -> marker terminator

    // Идентификаторы эффектов — стабильные числа, не переименовывать порядок,
    // т.к. они уже могут быть закодированы в отправленных сообщениях.
    public static final int EFFECT_NONE = 0;
    public static final int EFFECT_RAINBOW = 1;
    public static final int EFFECT_NEON = 2;
    public static final int EFFECT_GLITCH = 3;
    public static final int EFFECT_WAVE = 4;
    public static final int EFFECT_TYPEWRITER = 5;
    public static final int EFFECT_GHOST_TYPEWRITER = 6;
    public static final int EFFECT_CUSTOM_COLOR = 7;

    /**
     * Результат декодирования эффекта из текста сообщения.
     */
    public static class DecodedEffect {
        public int effectId;
        public int colorRgb;
        public String displayText;
    }

    /**
     * Кодирует эффект в невидимый префикс перед текстом сообщения.
     *
     * @param text     исходный текст сообщения
     * @param effectId один из EFFECT_* констант
     * @param colorRgb RGB-цвет как 0xRRGGBB (используется для NEON и CUSTOM_COLOR,
     *                 игнорируется для эффектов без цвета — передавай 0)
     * @return текст с невидимым префиксом-маркером
     */
    public static String encodeEffect(String text, int effectId, int colorRgb) {
        if (text == null) text = "";
        StringBuilder marker = new StringBuilder();

        // 8 бит effect_id
        for (int i = 7; i >= 0; i--) {
            boolean bit = ((effectId >> i) & 1) == 1;
            marker.append(bit ? ZW_ONE : ZW_ZERO);
        }

        // 24 бита цвета (только если эффект использует цвет)
        boolean hasColor = (effectId == EFFECT_NEON || effectId == EFFECT_CUSTOM_COLOR);
        marker.append(hasColor ? ZW_ONE : ZW_ZERO); // флаг "есть цвет"
        if (hasColor) {
            for (int i = 23; i >= 0; i--) {
                boolean bit = ((colorRgb >> i) & 1) == 1;
                marker.append(bit ? ZW_ONE : ZW_ZERO);
            }
        }

        marker.append(ZW_END);
        return marker.toString() + text;
    }

    /**
     * Декодирует эффект из текста сообщения, если невидимый маркер присутствует.
     *
     * @return DecodedEffect с effectId=EFFECT_NONE и исходным текстом, если
     *         маркер не найден (обычное сообщение без эффекта)
     */
    public static DecodedEffect decodeEffect(String text) {
        DecodedEffect result = new DecodedEffect();
        result.effectId = EFFECT_NONE;
        result.colorRgb = 0;
        result.displayText = text;

        if (text == null || text.isEmpty()) return result;

        int endIdx = text.indexOf(ZW_END);
        if (endIdx < 0 || endIdx > 40) {
            // Нет маркера, либо он подозрительно длинный (не наш формат) —
            // считаем обычным текстом без эффекта.
            return result;
        }

        String marker = text.substring(0, endIdx);
        String rest = text.substring(endIdx + 1);

        // Маркер должен состоять только из наших трёх zero-width символов
        for (int i = 0; i < marker.length(); i++) {
            char c = marker.charAt(i);
            if (c != ZW_ZERO && c != ZW_ONE) {
                return result; // не наш формат, не трогаем текст
            }
        }

        if (marker.length() < 9) return result; // минимум 8 бит effect_id + 1 бит color flag

        int effectId = 0;
        for (int i = 0; i < 8; i++) {
            effectId = (effectId << 1) | (marker.charAt(i) == ZW_ONE ? 1 : 0);
        }

        boolean hasColor = marker.charAt(8) == ZW_ONE;
        int colorRgb = 0;
        if (hasColor) {
            if (marker.length() < 9 + 24) return result; // повреждённый маркер
            for (int i = 0; i < 24; i++) {
                colorRgb = (colorRgb << 1) | (marker.charAt(9 + i) == ZW_ONE ? 1 : 0);
            }
        }

        result.effectId = effectId;
        result.colorRgb = colorRgb;
        result.displayText = rest;
        return result;
    }

    /**
     * Строковая обёртка над decodeEffect() для вызова через Python/Chaquopy
     * reflection — возвращает "effectId|colorRgb|displayText" одной строкой
     * вместо кастомного объекта DecodedEffect.
     *
     * ПРИЧИНА: Chaquopy не может автоматически создать Python-обёртку для
     * объекта кастомного класса, возвращённого через сырой Method.invoke()
     * reflection (особенно для классов, загруженных динамически через
     * InMemoryDexClassLoader — Chaquopy не знает о них заранее). Наблюдалась
     * ошибка "cannot create ...$DecodedEffect proxy from ... instance".
     * String, напротив, конвертируется Chaquopy надёжно и без исключений в
     * любом случае — это самый простой достоверно рабочий формат обмена
     * данными между Java (загруженным через DEX) и Python-стороной.
     *
     * Разделитель "|" безопасен, т.к. displayText идёт последним полем и
     * может содержать "|" сам по себе — сплит по первым двум "|" делается
     * на Python-стороне через split("|", 2), а не split("|") без лимита.
     */
    public static String decodeEffectAsString(String text) {
        DecodedEffect d = decodeEffect(text);
        return d.effectId + "|" + d.colorRgb + "|" + d.displayText;
    }

    /**
     * Строит статично раскрашенный Spannable для эффектов, которые не
     * требуют анимации кадр-в-кадр (RAINBOW как статичный градиент по
     * буквам, NEON как статичный яркий цвет без пульсации, CUSTOM_COLOR).
     * Это MVP-путь, применимый напрямую к MessageObject.messageText через
     * Spannable — работает даже там, где текст сообщения рисуется через
     * Canvas/StaticLayout в ChatMessageCell.onDraw(), а не через отдельный
     * TextView (что типично для Telegram-based клиентов).
     *
     * Полноценные покадровые анимации (пульсирующий неон, глитч-мерцание,
     * посимвольный тайпрайтер) для рендера НАПРЯМУЮ в ChatMessageCell
     * требуют хука на сам onDraw ячейки с периодическим invalidate() —
     * это отдельная, более сложная задача, запланированная на v1.5.
     * Метод applyEffect (с ValueAnimator) остаётся рабочим для случаев,
     * когда есть доступ к настоящему TextView (например, поле ввода текста
     * при наборе сообщения — превью эффекта до отправки).
     */
    public static Spannable buildStyledSpannable(String text, int effectId, int colorRgb) {
        SpannableString spannable = new SpannableString(text);
        int len = text.length();
        if (len == 0) return spannable;

        switch (effectId) {
            case EFFECT_RAINBOW: {
                int[] colors = {
                        0xFFFF0000, 0xFFFF7F00, 0xFFFFFF00, 0xFF00FF00,
                        0xFF0000FF, 0xFF4B0082, 0xFF9400D3
                };
                for (int i = 0; i < len; i++) {
                    int colorIndex = (i * colors.length / Math.max(1, len)) % colors.length;
                    spannable.setSpan(new ForegroundColorSpan(colors[colorIndex]), i, i + 1,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                break;
            }
            case EFFECT_NEON: {
                int color = 0xFF000000 | (colorRgb == 0 ? 0x00FFFF : colorRgb);
                spannable.setSpan(new ForegroundColorSpan(color), 0, len,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                break;
            }
            case EFFECT_CUSTOM_COLOR: {
                int color = 0xFF000000 | colorRgb;
                spannable.setSpan(new ForegroundColorSpan(color), 0, len,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                break;
            }
            case EFFECT_GLITCH:
            case EFFECT_WAVE:
            case EFFECT_TYPEWRITER:
            case EFFECT_GHOST_TYPEWRITER:
            default:
                // Эти эффекты требуют анимации и в статичном Spannable-виде
                // не могут быть переданы содержательно — остаются как
                // обычный текст здесь; полноценно поддерживаются только
                // через applyEffect() при наличии настоящего TextView.
                break;
        }

        return spannable;
    }

    // ------------------------------------------------------------------
    // Рендеринг эффектов на TextView (для случаев с доступом к TextView —
    // например, превью в поле ввода сообщения)
    // ------------------------------------------------------------------

    // Держим активные аниматоры по View, чтобы не плодить их повторно при
    // переиспользовании ячеек RecyclerView и чтобы можно было их остановить.
    private static final Map<View, ValueAnimator> activeAnimators =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<View, ValueAnimator>());

    private static final Handler mainHandler = new Handler(Looper.getMainLooper());

    /**
     * Применяет декодированный эффект к TextView, содержащему это эффект.
     * Пригодно для полей ввода (превью эффекта до отправки) и для клиентов,
     * где текст сообщения действительно рендерится через дочерний TextView.
     */
    public static void applyEffect(TextView textView, String rawText, int effectId, int colorRgb) {
        stopEffect(textView); // снимаем предыдущий аниматор, если ячейка переиспользуется

        switch (effectId) {
            case EFFECT_RAINBOW:
                applyRainbow(textView, rawText);
                break;
            case EFFECT_NEON:
                applyNeon(textView, rawText, colorRgb);
                break;
            case EFFECT_GLITCH:
                applyGlitch(textView, rawText);
                break;
            case EFFECT_WAVE:
                applyWave(textView, rawText);
                break;
            case EFFECT_TYPEWRITER:
                applyTypewriter(textView, rawText, false);
                break;
            case EFFECT_GHOST_TYPEWRITER:
                applyTypewriter(textView, rawText, true);
                break;
            case EFFECT_CUSTOM_COLOR:
                applyCustomColor(textView, rawText, colorRgb);
                break;
            default:
                textView.setText(rawText);
                break;
        }
    }

    public static void stopEffect(View view) {
        ValueAnimator anim = activeAnimators.remove(view);
        if (anim != null) {
            anim.cancel();
        }
    }

    private static void applyRainbow(final TextView tv, final String text) {
        final int[] colors = {
                0xFFFF0000, 0xFFFF7F00, 0xFFFFFF00, 0xFF00FF00,
                0xFF0000FF, 0xFF4B0082, 0xFF9400D3
        };
        tv.setText(text);
        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(3000);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float phase = (Float) animation.getAnimatedValue();
                SpannableString spannable = new SpannableString(text);
                int len = text.length();
                for (int i = 0; i < len; i++) {
                    float t = ((float) i / Math.max(1, len)) + phase;
                    int colorIndex = ((int) (t * colors.length)) % colors.length;
                    if (colorIndex < 0) colorIndex += colors.length;
                    spannable.setSpan(new ForegroundColorSpan(colors[colorIndex]), i, i + 1,
                            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                tv.setText(spannable);
            }
        });
        animator.start();
        activeAnimators.put(tv, animator);
    }

    private static void applyNeon(final TextView tv, final String text, int colorRgb) {
        final int baseColor = 0xFF000000 | (colorRgb == 0 ? 0x00FFFF : colorRgb);
        tv.setText(text);
        tv.setTextColor(baseColor);
        try {
            tv.setShadowLayer(0f, 0, 0, baseColor);
        } catch (Throwable ignored) {
        }

        ValueAnimator animator = ValueAnimator.ofFloat(4f, 16f);
        animator.setDuration(1200);
        animator.setRepeatMode(ValueAnimator.REVERSE);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float radius = (Float) animation.getAnimatedValue();
                try {
                    tv.setShadowLayer(radius, 0, 0, baseColor);
                } catch (Throwable ignored) {
                }
            }
        });
        animator.start();
        activeAnimators.put(tv, animator);
    }

    private static void applyGlitch(final TextView tv, final String text) {
        final String glitchChars = "!@#$%^&*<>{}[]|\\/";
        final java.util.Random random = new java.util.Random();
        tv.setText(text);

        ValueAnimator animator = ValueAnimator.ofInt(0, 1);
        animator.setDuration(150);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (random.nextFloat() > 0.85f && text.length() > 0) {
                    char[] chars = text.toCharArray();
                    int idx = random.nextInt(chars.length);
                    if (chars[idx] != ' ') {
                        chars[idx] = glitchChars.charAt(random.nextInt(glitchChars.length()));
                    }
                    tv.setText(new String(chars));
                    mainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            tv.setText(text);
                        }
                    }, 60);
                }
            }
        });
        animator.start();
        activeAnimators.put(tv, animator);
    }

    private static void applyWave(final TextView tv, final String text) {
        // Волновой эффект реализован через периодическое лёгкое вертикальное
        // смещение (translationY) самого TextView с фазовым сдвигом —
        // полноценная посимвольная волна потребовала бы кастомный Layout,
        // здесь используется облегчённая версия на уровне всего View.
        tv.setText(text);
        ValueAnimator animator = ValueAnimator.ofFloat(0f, (float) (2 * Math.PI));
        animator.setDuration(1500);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float phase = (Float) animation.getAnimatedValue();
                float offset = (float) Math.sin(phase) * 4f;
                tv.setTranslationY(offset);
            }
        });
        animator.start();
        activeAnimators.put(tv, animator);
    }

    private static void applyTypewriter(final TextView tv, final String text, final boolean ghostMode) {
        final int totalLen = text.length();
        if (totalLen == 0) {
            tv.setText(text);
            return;
        }

        final int stepDelayMs = 40;
        ValueAnimator animator = ValueAnimator.ofInt(0, ghostMode ? totalLen * 2 : totalLen);
        animator.setDuration((long) stepDelayMs * (ghostMode ? totalLen * 2 : totalLen));
        animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                int step = (Integer) animation.getAnimatedValue();
                if (!ghostMode || step <= totalLen) {
                    int shown = Math.min(step, totalLen);
                    tv.setText(text.substring(0, shown));
                } else {
                    // Вторая фаза ghost-режима: символы исчезают с конца,
                    // затем текст появляется заново целиком.
                    int hideCount = step - totalLen;
                    int shown = Math.max(0, totalLen - hideCount);
                    tv.setText(text.substring(0, shown));
                }
            }
        });
        if (ghostMode) {
            animator.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator animation) {
                    tv.setText(text); // финальное состояние — полный текст
                }
            });
        }
        animator.start();
        activeAnimators.put(tv, animator);
    }

    private static void applyCustomColor(TextView tv, String text, int colorRgb) {
        tv.setText(text);
        tv.setTextColor(0xFF000000 | colorRgb);
    }

    // ------------------------------------------------------------------
    // Spam detection
    // ------------------------------------------------------------------

    /**
     * Простой scoring-детектор спама на основе временных промежутков между
     * сообщениями одного отправителя и текстовых паттернов. Не хранит
     * состояние сам — Python-сторона передаёт список последних N сообщений
     * от одного отправителя (timestamp + text) и получает score 0-10.
     */
    public static int computeSpamScore(long[] timestamps, String[] texts) {
        if (timestamps == null || texts == null || timestamps.length == 0) return 0;
        int score = 0;
        int n = timestamps.length;

        // Частота: 5+ сообщений за 30 сек
        if (n >= 5) {
            long span = timestamps[n - 1] - timestamps[0];
            if (span > 0 && span < 30000) {
                score += 4;
            } else if (span < 60000) {
                score += 2;
            }
        }

        int shortCount = 0;
        int duplicateCount = 0;
        int repeatedCharsCount = 0;
        Map<String, Integer> seen = new HashMap<String, Integer>();

        for (String t : texts) {
            if (t == null) continue;
            String trimmed = t.trim();
            if (trimmed.length() > 0 && trimmed.length() < 10) shortCount++;

            Integer prevCount = seen.get(trimmed);
            seen.put(trimmed, prevCount == null ? 1 : prevCount + 1);

            if (hasRepeatedChars(trimmed)) repeatedCharsCount++;
        }

        for (Integer count : seen.values()) {
            if (count >= 3) duplicateCount++;
        }

        if (shortCount >= n * 0.7) score += 2;
        if (duplicateCount > 0) score += 3;
        if (repeatedCharsCount >= n * 0.5) score += 2;

        return Math.min(10, score);
    }

    /**
     * Обёртка над computeSpamScore() для вызова через Python/Chaquopy
     * reflection — принимает java.util.List<Long>/List<String> вместо
     * примитивных массивов long[]/String[].
     *
     * ПРИЧИНА: создание примитивного Java-массива (long[]) из Python-кода
     * через сырой reflection не имеет прямого подтверждённого пути в
     * Chaquopy API (jclass("long[]") — не тот синтаксис, это не имя класса).
     * java.util.ArrayList, напротив, создаётся и заполняется из Python
     * тривиально (jclass("java.util.ArrayList")() + .add(item)), и
     * Chaquopy надёжно конвертирует Long/String элементы при добавлении.
     */
    public static int computeSpamScoreFromLists(java.util.List<Long> timestamps, java.util.List<String> texts) {
        if (timestamps == null || texts == null) return 0;
        int n = Math.min(timestamps.size(), texts.size());
        if (n == 0) return 0;

        long[] tsArray = new long[n];
        String[] txtArray = new String[n];
        for (int i = 0; i < n; i++) {
            Long ts = timestamps.get(i);
            tsArray[i] = ts != null ? ts : 0L;
            txtArray[i] = texts.get(i);
        }
        return computeSpamScore(tsArray, txtArray);
    }

    private static boolean hasRepeatedChars(String s) {
        if (s.length() < 4) return false;
        int maxRun = 1;
        int run = 1;
        for (int i = 1; i < s.length(); i++) {
            if (s.charAt(i) == s.charAt(i - 1)) {
                run++;
                maxRun = Math.max(maxRun, run);
            } else {
                run = 1;
            }
        }
        return maxRun >= 4;
    }
}
