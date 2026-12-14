// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.nio.ByteBuffer;

/** PanelLink holds its lock through selection and removal of a batch. */
final class PanelOutbox {
    final PanelOutput input = new PanelOutput();
    private final PanelOutput motion = new PanelOutput();
    private int samples;

    boolean full() { return samples >= 9; }
    boolean isEmpty() { return input.size() == 0 && samples == 0; }

    ByteBuffer sensor(long nanos, int magic) {
        // Input can overtake this batch, so its first sample needs its own TIME.
        if (samples++ == 0) motion.requireTime();
        return motion.sample(nanos, magic);
    }

    PanelOutput next() {
        if (input.size() != 0) return input;
        // Nine samples including their TIME records fit in one 1024-byte batch.
        samples = 0;
        input.requireTime();
        return motion;
    }

    void reset() {
        input.clear();
        motion.clear();
        samples = 0;
    }
}
