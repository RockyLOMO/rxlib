package org.rx.net;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.rx.bean.NEnum;

@RequiredArgsConstructor
@Getter
public enum TransportFlags implements NEnum<TransportFlags> {
    NONE(0),

    COMPRESS_READ(1),
    COMPRESS_WRITE(1 << 1),
    COMPRESS_BOTH(COMPRESS_READ.value | COMPRESS_WRITE.value),

    CIPHER_READ(1 << 2),
    CIPHER_WRITE(1 << 3),
    CIPHER_BOTH(CIPHER_READ.value | CIPHER_WRITE.value),

    TLS(1 << 12),
    // Bit 14 (1 << 14 = 0x4000) was retired when TransportFlags.GFW was removed; never reuse this bit.
    RSS_PSK_AES(1 << 15);

    /** Retired legacy GFW bit (0x4000); numeric configs carrying this bit are explicitly rejected. */
    public static final int RETIRED_GFW_BIT = 1 << 14;

    final int value;

    public static void validateNumericFlags(int flags) {
        if ((flags & RETIRED_GFW_BIT) != 0) {
            throw new IllegalArgumentException(
                    "TransportFlags.GFW (0x4000) has been removed; configure EgressConfig/EgressCodec instead");
        }
    }
}
