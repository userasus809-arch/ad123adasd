// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class AmbientLevelTest {
    public static void main(String[] args) {
        for (float bad : new float[]{-1, Float.NaN, Float.POSITIVE_INFINITY}) {
            if (AmbientLevel.next(bad, -1) != -1 || AmbientLevel.next(bad, 44) != 44)
                throw new AssertionError("invalid reading");
        }
        int dim = AmbientLevel.next(0, -1);
        int room = AmbientLevel.next(100, dim);
        if (dim != 8 || room <= dim || AmbientLevel.next(120, room) != room
                || AmbientLevel.next(90, room) != room || AmbientLevel.next(100000, room) != 100
                || AmbientLevel.next(0, 100) != dim) throw new AssertionError("ambient response");
    }
}
