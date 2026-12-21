package com.cassette.recorder;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.TextView;

/** Клавиша деки: иконка + подпись по центру лицевой грани и утапливаются вместе с ней. */
public class KeyView extends TextView {
    public KeyView(Context c, AttributeSet a) { super(c, a); }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        place();
    }

    @Override protected void drawableStateChanged() {
        super.drawableStateChanged();
        place();
    }

    private void place() {
        int h = getHeight();
        if (h == 0) return;
        float d = getResources().getDisplayMetrics().density;
        // Отступы грани как в key_up/key_disabled (0 сверху, 7dp снизу) и key_down (5dp / 2dp).
        boolean down = isEnabled() && (isPressed() || isActivated());
        int faceTop = Math.round((down ? 5 : 0) * d), faceBottom = h - Math.round((down ? 2 : 7) * d);
        int icon = getCompoundDrawables()[1] != null ? getCompoundDrawables()[1].getBounds().height() : 0;
        int block = icon + getCompoundDrawablePadding() + getLineHeight();
        int top = faceTop + (faceBottom - faceTop - block) / 2;
        int bottom = h - top - block;
        if (top != getPaddingTop() || bottom != getPaddingBottom())
            setPadding(getPaddingLeft(), top, getPaddingRight(), bottom);
    }
}
