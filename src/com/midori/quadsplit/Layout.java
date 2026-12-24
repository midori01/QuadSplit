package com.midori.quadsplit;

import android.graphics.Rect;

final class Layout {
    private Layout() {}

    /** Cell bounds for 2 to 4 apps. With 3 apps the first one gets a whole half. */
    static Rect[] cells(Rect area, int count, int gap) {
        boolean wide = area.width() * 10 >= area.height() * 9;
        int cx = area.centerX(), cy = area.centerY(), g = gap / 2;
        Rect left = new Rect(area.left, area.top, cx - g, area.bottom);
        Rect right = new Rect(cx + g, area.top, area.right, area.bottom);
        Rect top = new Rect(area.left, area.top, area.right, cy - g);
        Rect bottom = new Rect(area.left, cy + g, area.right, area.bottom);
        return switch (count) {
            case 2 -> wide ? new Rect[] {left, right} : new Rect[] {top, bottom};
            case 3 -> wide
                    ? new Rect[] {left, cross(right, top), cross(right, bottom)}
                    : new Rect[] {top, cross(left, bottom), cross(right, bottom)};
            case 4 -> new Rect[] {cross(left, top), cross(right, top), cross(left, bottom), cross(right, bottom)};
            default -> throw new IllegalArgumentException("count " + count);
        };
    }

    private static Rect cross(Rect column, Rect row) {
        return new Rect(column.left, row.top, column.right, row.bottom);
    }
}
