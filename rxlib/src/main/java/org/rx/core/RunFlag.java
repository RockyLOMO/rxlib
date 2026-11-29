package org.rx.core;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.rx.bean.NEnum;

@RequiredArgsConstructor
@Getter
public enum RunFlag implements NEnum<RunFlag> {
    NONE(0),
    SINGLE(1),
    SERIAL(1 << 1),
    // bit 2 (1 << 2) reserved (formerly TRANSFER)
    PRIORITY(1 << 3),
    // bit 4 (1 << 4) reserved (formerly INHERIT_FAST_THREAD_LOCALS)
    THREAD_TRACE(1 << 5);

    final int value;
}
