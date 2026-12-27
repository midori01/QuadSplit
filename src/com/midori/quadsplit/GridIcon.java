package com.midori.quadsplit;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** Four rounded cells, tinted by the menu like the stock icons. */
final class GridIcon extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final int size;

    GridIcon(int size) {
        this.size = size;
        paint.setColor(0xFF000000);
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float unit = Math.min(b.width(), b.height()) / 24f;
        float left = b.exactCenterX() - 12 * unit, top = b.exactCenterY() - 12 * unit;
        for (int i = 0; i < 4; i++) {
            float x = left + (i % 2 == 0 ? 3 : 13) * unit, y = top + (i < 2 ? 3 : 13) * unit;
            canvas.drawRoundRect(x, y, x + 8 * unit, y + 8 * unit, 2 * unit, 2 * unit, paint);
        }
    }

    @Override
    public int getIntrinsicWidth() {
        return size;
    }

    @Override
    public int getIntrinsicHeight() {
        return size;
    }

    @Override
    public void setAlpha(int alpha) {
        paint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
        paint.setColorFilter(filter);
        invalidateSelf();
    }

    @Override
    public void setTintList(android.content.res.ColorStateList tint) {
        paint.setColor(tint == null ? 0xFF000000 : tint.getDefaultColor());
        invalidateSelf();
    }

    @Override
    public ConstantState getConstantState() {
        return new ConstantState() {
            @Override
            public Drawable newDrawable() {
                GridIcon icon = new GridIcon(size);
                icon.paint.set(paint);
                return icon;
            }

            @Override
            public int getChangingConfigurations() {
                return 0;
            }
        };
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
