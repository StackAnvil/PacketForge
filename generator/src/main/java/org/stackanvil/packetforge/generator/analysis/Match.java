package org.stackanvil.packetforge.generator.analysis;

import java.util.function.Supplier;
import org.stackanvil.packetforge.generator.source.SourceIndex;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Only an absent rule permits the next interpretation. Invalid layouts are terminal. */
sealed interface Match<T> {
    record Success<T>(T value) implements Match<T> {}

    record Invalid<T>(String reason) implements Match<T> {}

    record Absent<T>(String reason) implements Match<T> {}

    static <T> Match<T> probe(Supplier<T> rule) {
        try {
            return new Success<>(rule.get());
        } catch (SourceIndex.InvalidLayout invalid) {
            return new Invalid<>(invalid.getMessage());
        } catch (Unsupported unsupported) {
            return new Absent<>(unsupported.getMessage());
        }
    }

    default T require() {
        return switch (this) {
            case Success<T>(var value) -> value;
            case Invalid<T>(var reason) -> throw new SourceIndex.InvalidLayout(reason);
            case Absent<T>(var reason) -> throw new Unsupported(reason);
        };
    }
}
