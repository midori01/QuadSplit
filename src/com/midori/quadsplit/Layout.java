package com.midori.quadsplit;

import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.Rect;

import java.util.List;

/**
 * Places for 2 to 4 apps around one vertical and one horizontal line.
 * With 3 apps the first one gets a whole side, the second side if mirrored.
 */
final class Layout {
    enum Grip { VERTICAL, HORIZONTAL, CROSSING }

    /** A place to grab the lines, with the two cells it lies between, -1 at the crossing. */
    record Handle(Grip grip, Point center, int first, int second) {}

    final Rect[] cells;
    final List<Handle> handles;
    private final Rect area;

    Layout(Rect area, int count, int gap, PointF split, boolean mirrored) {
        this.area = area;
        boolean wide = isWide(area);
        int x = area.left + Math.round(area.width() * split.x);
        int y = area.top + Math.round(area.height() * split.y);
        int g = gap / 2;
        Rect left = new Rect(area.left, area.top, x - g, area.bottom);
        Rect right = new Rect(x + g, area.top, area.right, area.bottom);
        Rect top = new Rect(area.left, area.top, area.right, y - g);
        Rect bottom = new Rect(area.left, y + g, area.right, area.bottom);
        Handle crossing = new Handle(Grip.CROSSING, new Point(x, y), -1, -1);
        switch (count) {
            case 2 -> {
                cells = wide ? new Rect[] {left, right} : new Rect[] {top, bottom};
                handles = List.of(wide ? vertical(x, area, 0, 1) : horizontal(y, area, 0, 1));
            }
            case 3 -> {
                if (wide) {
                    Rect big = mirrored ? right : left, side = mirrored ? left : right;
                    cells = new Rect[] {big, cross(side, top), cross(side, bottom)};
                    handles = List.of(vertical(x, top, 0, 1), vertical(x, bottom, 0, 2), horizontal(y, side, 1, 2), crossing);
                } else {
                    Rect big = mirrored ? bottom : top, side = mirrored ? top : bottom;
                    cells = new Rect[] {big, cross(left, side), cross(right, side)};
                    handles = List.of(horizontal(y, left, 0, 1), horizontal(y, right, 0, 2), vertical(x, side, 1, 2), crossing);
                }
            }
            case 4 -> {
                cells = new Rect[] {cross(left, top), cross(right, top), cross(left, bottom), cross(right, bottom)};
                handles = List.of(vertical(x, top, 0, 1), vertical(x, bottom, 2, 3),
                        horizontal(y, left, 0, 2), horizontal(y, right, 1, 3), crossing);
            }
            default -> throw new IllegalArgumentException("count " + count);
        }
    }

    static boolean isWide(Rect area) {
        return area.width() * 10 >= area.height() * 9;
    }

    /** Cells in a lower or upper row can move up for the keyboard, full-height ones stay. */
    boolean isInRow(int cell) {
        return cells[cell].height() < area.height();
    }

    /** How far the rows may move up so that some of the upper one stays in view. */
    int maxLift(int cell) {
        if (!isInRow(cell) || cells[cell].top == area.top) return 0;
        int above = cells[cell].top - area.top;
        return Math.round(above * 0.7f);
    }

    private static Handle vertical(int x, Rect along, int first, int second) {
        return new Handle(Grip.VERTICAL, new Point(x, along.centerY()), first, second);
    }

    private static Handle horizontal(int y, Rect along, int first, int second) {
        return new Handle(Grip.HORIZONTAL, new Point(along.centerX(), y), first, second);
    }

    private static Rect cross(Rect column, Rect row) {
        return new Rect(column.left, row.top, column.right, row.bottom);
    }
}
