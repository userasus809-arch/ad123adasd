// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Map lux to a window percentage. Keep the last applied level through small fluctuations. */
final class AmbientLevel {
    static int next(float lux, int current) {
        if (!Float.isFinite(lux) || lux < 0) return current;
        int target = Math.min(100, 8 + (int) Math.round(10 * Math.log1p(lux)));
        return Math.abs(target - current) < 4 ? current : target;
    }
}
