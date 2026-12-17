// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class SessionAudioOutputTest {
    private static final int DEFAULT = SessionAudioOutput.Selection.DEFAULT;

    private static void check(int expected, SessionAudioOutput.Selection selection) {
        if (selection.get() != expected) throw new AssertionError("expected " + expected);
    }

    public static void main(String[] args) {
        SessionAudioOutput state = new SessionAudioOutput();
        SessionAudioOutput.Selection first = state.forBoot(4);
        check(DEFAULT, first);
        first.set(31);
        check(31, state.forBoot(4));
        state.removed(7);
        check(31, state.forBoot(4));
        state.removed(31);
        check(DEFAULT, state.forBoot(4));
        first.set(3);
        first.set(DEFAULT);
        check(DEFAULT, state.forBoot(4));
        first.set(31);
        SessionAudioOutput.Selection next = state.forBoot(5);
        check(DEFAULT, next);
        first.set(19);
        check(DEFAULT, next);
        next.set(3);
        state.removed(19);
        check(3, next);
        check(DEFAULT, state.forBoot(6));
    }
}
