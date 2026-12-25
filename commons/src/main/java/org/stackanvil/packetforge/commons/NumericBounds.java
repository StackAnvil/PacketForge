package org.stackanvil.packetforge.commons;

import java.util.Optional;

public record NumericBounds<T>(Optional<T> min, Optional<T> max) {
    public static <T> PacketCodec<NumericBounds<T>> codec(PacketCodec<T> element) {
        return WireCodecs.of(
                input -> {
                    int flags = input.readUnsignedByte();
                    return new NumericBounds<>(
                            (flags & 1) != 0 ? Optional.of(element.decode(input)) : Optional.empty(),
                            (flags & 2) != 0 ? Optional.of(element.decode(input)) : Optional.empty());
                },
                (output, bounds) -> {
                    output.writeByte((bounds.min.isPresent() ? 1 : 0) | (bounds.max.isPresent() ? 2 : 0));
                    bounds.min.ifPresent(v -> element.encode(output, v));
                    bounds.max.ifPresent(v -> element.encode(output, v));
                });
    }
}
