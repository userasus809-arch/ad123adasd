// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Regression tests for PanelOutbox priority ordering and wire-order TIME framing. */
public final class PanelOutboxTest {
    private static final int TOUCH = 0x43544449, SENSOR = 0x4E534449, MOTION = 0x4D444449;
    private static final int KEY = 0x594B4449, POINTER = 0x54504449;

    private static ByteBuffer drain(PanelOutbox out) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        out.next().removeFirst().writeTo(bytes);
        return ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void time(ByteBuffer b, long nanos) {
        if (b.getInt() != 0x4D544449 || b.getLong() != nanos || b.getLong() != 0)
            throw new AssertionError("wrong wire timestamp, expected " + nanos);
    }

    private static void packet(ByteBuffer b, int magic, int value) {
        if (b.getInt() != magic || b.getInt() != value) throw new AssertionError("wrong packet or order");
        b.position(b.position() + 12);
    }

    public static void main(String[] args) throws IOException {
        PanelOutbox out = new PanelOutbox();
        out.sensor(100, SENSOR).put(new byte[16]);
        for (int f = 0; f < 2; ++f) out.input.sample(100, TOUCH).putInt(f).put(new byte[12]);
        ByteBuffer input = drain(out);
        time(input, 100);
        packet(input, TOUCH, 0);
        packet(input, TOUCH, 1);
        ByteBuffer sensors = drain(out);
        time(sensors, 100);
        packet(sensors, SENSOR, 0);

        out.sensor(200, SENSOR).put(new byte[16]);
        out.input.sample(205, TOUCH).put(new byte[16]);
        out.sensor(205, MOTION).put(new byte[44]);
        input = drain(out);
        time(input, 205);
        packet(input, TOUCH, 0);
        sensors = drain(out);
        time(sensors, 200);
        packet(sensors, SENSOR, 0);
        time(sensors, 205);
        if (sensors.getInt() != MOTION || sensors.remaining() != 44) throw new AssertionError("motion");

        out.input.sample(205, TOUCH).put(new byte[16]);
        out.input.packet(KEY).put(new byte[16]);
        out.input.sample(205, POINTER).put(new byte[16]);
        input = drain(out);
        time(input, 205);
        packet(input, TOUCH, 0);
        packet(input, KEY, 0);
        packet(input, POINTER, 0);
        out.reset();
        out.input.sample(205, TOUCH).put(new byte[16]);
        out.input.sample(0, TOUCH).put(new byte[16]);
        input = drain(out);
        time(input, 205);
        packet(input, TOUCH, 0);
        time(input, 0);
        packet(input, TOUCH, 0);

        for (int i = 0; i < 9; ++i) {
            if (out.full()) throw new AssertionError("early backpressure");
            out.sensor(300 + i, MOTION).put(new byte[44]);
        }
        if (!out.full()) throw new AssertionError("unbounded sensors");
        for (int i = 0; i < 100; ++i) out.input.sample(400 + i, TOUCH).putInt(i).put(new byte[12]);
        for (int i = 0; i < 100;) {
            input = drain(out);
            while (input.hasRemaining()) {
                time(input, 400 + i);
                packet(input, TOUCH, i++);
            }
        }
        if (drain(out).remaining() != 9 * 68 || !out.isEmpty()) throw new AssertionError("lost samples");
        System.out.println("PanelOutboxTest: passed");
    }
}
