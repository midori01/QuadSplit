package com.midori.quadsplit;

import android.graphics.PointF;
import android.graphics.Rect;

/**
 * Places for 2 to 4 apps around one vertical and one horizontal line.
 * With 3 apps the first one gets a whole side.
 */
final class Layout {
    final Rect[] cells;
    /** Gaps between the cells, null if there is no such line. */
    final Rect vertical;
    final Rect horizontal;

    Layout(Rect area, int count, int gap, PointF split) {
        boolean wide = area.width() * 10 >= area.height() * 9;
        int x = area.left + Math.round(area.width() * split.x);
        int y = area.top + Math.round(area.height() * split.y);
        int g = gap / 2;
        Rect left = new Rect(area.left, area.top, x - g, area.bottom);
        Rect right = new Rect(x + g, area.top, area.right, area.bottom);
        Rect top = new Rect(area.left, area.top, area.right, y - g);
        Rect bottom = new Rect(area.left, y + g, area.right, area.bottom);
        Rect column = new Rect(x - g, area.top, x + g, area.bottom);
        Rect row = new Rect(area.left, y - g, area.right, y + g);
        switch (count) {
            case 2 -> {
                cells = wide ? new Rect[] {left, right} : new Rect[] {top, bottom};
                vertical = wide ? column : null;
                horizontal = wide ? null : row;
            }
            case 3 -> {
                cells = wide
                        ? new Rect[] {left, cross(right, top), cross(right, bottom)}
                        : new Rect[] {top, cross(left, bottom), cross(right, bottom)};
                vertical = wide ? column : cross(column, bottom);
                horizontal = wide ? cross(right, row) : row;
            }
            case 4 -> {
                cells = new Rect[] {cross(left, top), cross(right, top), cross(left, bottom), cross(right, bottom)};
                vertical = column;
                horizontal = row;
            }
            default -> throw new IllegalArgumentException("count " + count);
        }
    }

    private static Rect cross(Rect column, Rect row) {
        return new Rect(column.left, row.top, column.right, row.bottom);
    }
}
