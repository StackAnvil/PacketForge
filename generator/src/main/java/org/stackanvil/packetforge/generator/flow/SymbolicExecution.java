package org.stackanvil.packetforge.generator.flow;

import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import java.util.*;

/** Executes a reader and its writer on the same symbolic stream. Only tested flag bits
 * are significant. A reader may discard reserved bits when rebuilding a flag byte. */
public final class SymbolicExecution {
    private static final int MAX_PATHS = 256;
    private static final int MAX_STEPS = 65536;

    private record Converted(Input source, String operation) {}

    private record Offset(Input input, int amount) {}

    private record HighBits(Input input, int shift, boolean restored) {}

    private record Masked(Bit bit) {}

    private static final class Split extends RuntimeException {
        final Decision decision;

        Split(Decision decision) {
            super(null, null, false, false);
            this.decision = decision;
        }
    }

    public static final class OutsideSubset extends RuntimeException {}

    public static final class Mismatch extends RuntimeException {
        Mismatch(String message) {
            super(message);
        }
    }

    private final Set<Input> splitWords = new HashSet<>();
    private final List<Input> stream = new ArrayList<>();
    private final List<Field> sequence = new ArrayList<>();
    private final List<Object> written = new ArrayList<>();
    private Map<Decision, Boolean> facts;
    private int remaining = MAX_STEPS;

    // Replay from the start on each new decision. This keeps local mutations isolated
    // and lets conditions in the writer reuse all decisions made by the reader.
    public static CodecFlow trace(java.util.function.Consumer<SymbolicExecution> codec) {
        var machine = new SymbolicExecution();
        Deque<Map<Decision, Boolean>> pending = new ArrayDeque<>();
        pending.push(Map.of());
        var paths = new ArrayList<Path>();
        while (!pending.isEmpty()) {
            machine.facts = pending.pop();
            try {
                paths.add(machine.run(codec));
            } catch (Split split) {
                if (paths.size() + pending.size() + 2 > MAX_PATHS)
                    throw new Mismatch("Symbolic codec path limit exceeded");
                for (boolean flag : new boolean[] {false, true}) {
                    var next = new LinkedHashMap<>(machine.facts);
                    next.put(split.decision, flag);
                    pending.push(next);
                }
            }
        }
        return new CodecFlow(paths);
    }

    public Input read(Port port) {
        var input = new Input(stream.size(), port);
        stream.add(input);
        return input;
    }

    public void write(Port port, Object value) {
        int position = sequence.size();
        if (position >= stream.size() || !stream.get(position).shape().equals(port.shape()))
            throw mismatch("unexpected " + port.shape() + " write at position " + position);
        sequence.add(new Field(stream.get(position).port(), port));
        written.add(value);
    }

    private Path run(java.util.function.Consumer<SymbolicExecution> codec) {
        stream.clear();
        sequence.clear();
        splitWords.clear();
        written.clear();
        codec.accept(this);
        if (written.size() != stream.size())
            throw mismatch("expected " + stream.size() + " writes, got " + written.size());
        for (Input input : stream) {
            Object output = written.get(input.position());
            if (input.equals(output)
                    || output instanceof Converted conversion
                            && conversion.source().equals(input)) continue;
            if (output instanceof Integer number && !splitWords.contains(input) && preservesDecisions(input, number))
                continue;
            if (output instanceof Boolean flag
                    && input.shape().equals("BOOL")
                    && flag.equals(facts.get(new Bit(input, 1)))) continue;
            throw mismatch("expected input " + input.position() + " (" + input.shape() + "), got " + output);
        }
        return new Path(facts, sequence);
    }

    private boolean preservesDecisions(Input input, int number) {
        boolean tested = false;
        for (var entry : facts.entrySet()) {
            if (!input.equals(entry.getKey().input())) continue;
            switch (entry.getKey()) {
                case Tag tag -> {
                    if (entry.getValue()) return Objects.equals(number, tag.value());
                }
                case Bit bit -> {
                    tested = true;
                    if (((number & bit.mask()) != 0) != entry.getValue())
                        throw mismatch("incorrect flag " + bit.mask() + " at position " + input.position());
                }
            }
        }
        return tested;
    }

    public Mismatch mismatch(String detail) {
        return new Mismatch("Symbolic wire mismatch: " + detail + " under " + facts);
    }

    public void charge() {
        if (--remaining < 0) throw new Mismatch("Symbolic codec step limit exceeded");
    }

    public boolean test(Object condition) {
        if (condition instanceof Boolean b) return b;
        if (condition instanceof Input input && input.shape().equals("BOOL")) return decide(new Bit(input, 1));
        throw new OutsideSubset();
    }

    public boolean matches(Object selector, int tag) {
        if (selector instanceof Integer literal) return literal == tag;
        if (!(selector instanceof Input input)) throw new OutsideSubset();
        return decide(new Tag(input, tag));
    }

    private boolean decide(Decision question) {
        var known = facts.get(question);
        if (known != null) return known;
        for (var entry : facts.entrySet()) {
            Decision prior = entry.getKey();
            if (!prior.input().equals(question.input())) continue;
            if (prior.getClass() != question.getClass()) throw new OutsideSubset();
            // The same discriminator cannot match two distinct case labels.
            if (prior instanceof Tag && entry.getValue()) return false;
        }
        throw new Split(question);
    }

    public Object clamp(Object raw, Number min, Number max) {
        if (min.doubleValue() > max.doubleValue()) throw mismatch("inverted clamp bounds");
        if (raw instanceof Input input) return new Converted(input, "clamp");
        if (raw instanceof Integer n) return Math.clamp(n.longValue(), min.intValue(), max.intValue());
        throw new OutsideSubset();
    }

    public Object cast(String type, Object raw) {
        if (raw instanceof Input input && !lossless(input.shape(), type)) return new Converted(input, type);
        if (!(raw instanceof Integer number)) return raw;
        return switch (type) {
            case "byte" -> (int) number.byteValue();
            case "short" -> (int) number.shortValue();
            default -> number;
        };
    }

    private static boolean lossless(String shape, String target) {
        return switch (target) {
            case "byte" -> shape.equals("BYTE");
            case "short" -> Set.of("BYTE", "SHORT").contains(shape);
            case "int" -> !Set.of("LONG", "VAR_LONG", "DOUBLE", "FLOAT").contains(shape);
            case "long" -> !Set.of("DOUBLE", "FLOAT").contains(shape);
            case "float" -> shape.equals("FLOAT");
            case "double" -> shape.equals("FLOAT") || shape.equals("DOUBLE");
            case "boolean" -> shape.equals("BOOL");
            default -> false;
        };
    }

    private Object offset(Input input, int amount) {
        return amount == 0 ? input : new Offset(input, amount);
    }

    public Object binary(Object left, Operator op, Object right) {
        if (right instanceof Integer n) {
            if (op == Operator.ADD || op == Operator.SUB) {
                int delta = op == Operator.ADD ? n : -n;
                if (left instanceof Integer literal) return literal + delta;
                if (left instanceof Input input) return offset(input, delta);
                if (left instanceof Offset prior) return offset(prior.input(), prior.amount() + delta);
            }
            if (left instanceof Offset offset && (op == Operator.EQ || op == Operator.NE))
                return matches(offset.input(), n - offset.amount()) == (op == Operator.EQ);
            if (left instanceof Input input && op == Operator.USHR && n > 0 && n < 32) {
                splitWords.add(input);
                return new HighBits(input, n, false);
            }
            if (left instanceof HighBits bits && !bits.restored() && op == Operator.SHL && n == bits.shift())
                return new HighBits(bits.input(), n, true);
        }
        if (op == Operator.OR && left instanceof Integer low && right instanceof HighBits high && high.restored())
            return repack(high, low);
        if (left instanceof Input input
                && right instanceof Integer mask
                && op == Operator.AND
                && mask > 0
                && Integer.bitCount(mask) == 1) return new Masked(new Bit(input, mask));
        if (left instanceof Masked masked && Objects.equals(right, 0)) {
            return switch (op) {
                case GT, NE -> decide(masked.bit());
                case EQ -> !decide(masked.bit());
                default -> throw new OutsideSubset();
            };
        }
        if (op == Operator.EQ || op == Operator.NE) return equal(left, right) == (op == Operator.EQ);
        if (left instanceof Integer a && right instanceof Integer b) return op.evaluate(a, b);
        throw new OutsideSubset();
    }

    private boolean equal(Object left, Object right) {
        if (left instanceof Converted || right instanceof Converted) throw new OutsideSubset();
        if (left instanceof Masked || right instanceof Masked || left instanceof HighBits || right instanceof HighBits)
            throw new OutsideSubset();
        if (left instanceof Input input) return equalsInput(input, right);
        if (right instanceof Input input) return equalsInput(input, left);
        if (left instanceof Offset || right instanceof Offset) throw new OutsideSubset();
        return Objects.equals(left, right);
    }

    private boolean equalsInput(Input input, Object literal) {
        if (literal instanceof String || literal instanceof Integer) return decide(new Tag(input, literal));
        if (literal instanceof Boolean flag) return test(input) == flag;
        if (literal == null && !input.shape().startsWith("nullable")) return false;
        throw new OutsideSubset();
    }

    // A shifted payload must return to the same position, with each low bit restored.
    private Input repack(HighBits high, int low) {
        int mask = (1 << high.shift()) - 1;
        if ((low & ~mask) != 0) throw mismatch("overlapping packed fields");
        for (int bit = 1; bit <= mask && bit > 0; bit <<= 1) {
            var expected = facts.get(new Bit(high.input(), bit));
            if (expected == null || expected != ((low & bit) != 0)) throw mismatch("incorrect packed flag " + bit);
        }
        return high.input();
    }
}
