package org.stackanvil.packetforge.generator;

import static org.stackanvil.packetforge.generator.CodecFlow.*;

import java.util.*;

/** Executes a reader and its writer on the same symbolic stream. Only tested flag bits
 * are significant. A reader may discard reserved bits when rebuilding a flag byte. */
final class SymbolicExecution {
    private static final int MAX_PATHS = 256;
    private static final int MAX_STEPS = 65536;

    private record Input(int position, String shape) {}

    private sealed interface Decision permits Bit, Tag {
        Input input();
    }

    private record Bit(Input input, int mask) implements Decision {}

    private record Tag(Input input, int value) implements Decision {}

    private record Masked(Bit bit) {}

    private static final class Split extends RuntimeException {
        final Decision decision;

        Split(Decision decision) {
            super(null, null, false, false);
            this.decision = decision;
        }
    }

    static final class OutsideSubset extends RuntimeException {}

    static final class Mismatch extends RuntimeException {
        Mismatch(String message) {
            super(message);
        }
    }

    private final Map<Variable, Object> values = new HashMap<>();
    private final List<Input> stream = new ArrayList<>();
    private final List<Object> written = new ArrayList<>();
    private Map<Decision, Boolean> facts;
    private int remaining = MAX_STEPS;

    // Replay from the start on each new decision. This keeps local mutations isolated
    // and lets conditions in the writer reuse all decisions made by the reader.
    static int verify(CodecFlow flow) {
        var machine = new SymbolicExecution();
        Deque<Map<Decision, Boolean>> pending = new ArrayDeque<>();
        pending.push(Map.of());
        int paths = 0;
        while (!pending.isEmpty()) {
            machine.facts = pending.pop();
            try {
                machine.run(flow);
                paths++;
            } catch (Split split) {
                if (paths + pending.size() + 2 > MAX_PATHS) throw new Mismatch("Symbolic codec path limit exceeded");
                for (boolean flag : new boolean[] {false, true}) {
                    var next = new LinkedHashMap<>(machine.facts);
                    next.put(split.decision, flag);
                    pending.push(next);
                }
            }
        }
        return paths;
    }

    private void run(CodecFlow flow) {
        values.clear();
        stream.clear();
        written.clear();
        execute(flow.reader());
        values.keySet().removeIf(key -> !key.field());
        execute(flow.writer());
        if (written.size() != stream.size())
            throw mismatch("expected " + stream.size() + " writes, got " + written.size());
        for (Input input : stream) {
            Object output = written.get(input.position());
            if (input.equals(output)) continue;
            if (output instanceof Integer number && preservesDecisions(input, number)) continue;
            if (output instanceof Boolean flag
                    && input.shape().equals("BOOL")
                    && flag.equals(facts.get(new Bit(input, 1)))) continue;
            throw mismatch("expected input " + input.position() + " (" + input.shape() + "), got " + output);
        }
    }

    private boolean preservesDecisions(Input input, int number) {
        boolean tested = false;
        for (var entry : facts.entrySet()) {
            if (!input.equals(entry.getKey().input())) continue;
            switch (entry.getKey()) {
                case Tag tag -> {
                    if (entry.getValue()) return number == tag.value();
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

    private Mismatch mismatch(String detail) {
        return new Mismatch("Symbolic wire mismatch: " + detail + " under " + facts);
    }

    private void charge() {
        if (--remaining < 0) throw new Mismatch("Symbolic codec step limit exceeded");
    }

    private void execute(List<Step> steps) {
        for (var step : steps) {
            charge();
            switch (step) {
                case SetBits bits -> {
                    if (!(evaluate(bits.variable()) instanceof Integer number)) throw new OutsideSubset();
                    values.put(bits.variable(), number | bits.mask());
                }
                case Dispatch dispatch -> {
                    Object selector = evaluate(dispatch.selector());
                    var selected = dispatch.fallback();
                    for (var arm : dispatch.arms()) {
                        if (matches(selector, arm.tag())) {
                            selected = arm.body();
                            break;
                        }
                    }
                    execute(selected);
                }
                case Construct construct -> {
                    var arguments =
                            construct.arguments().stream().map(this::evaluate).toList();
                    for (int i = 0; i < arguments.size(); i++)
                        values.put(new Variable(construct.fields().get(i), true), arguments.get(i));
                }
                case Read read -> {
                    var input = new Input(stream.size(), read.port().shape());
                    stream.add(input);
                    values.put(read.target().variable(), input);
                }
                case Assign assign -> values.put(assign.target().variable(), evaluate(assign.value()));
                case Write write -> {
                    int position = written.size();
                    if (position >= stream.size()
                            || !stream.get(position).shape().equals(write.port().shape()))
                        throw mismatch("unexpected " + write.port().shape() + " write at position " + position);
                    written.add(evaluate(write.value()));
                }
                case Branch branch -> execute(test(evaluate(branch.condition())) ? branch.yes() : branch.no());
                case Repeat loop -> {
                    var index = new Variable(loop.index(), false);
                    for (int i = 0; i < loop.count(); i++) {
                        charge();
                        values.put(index, i);
                        execute(loop.body());
                    }
                    values.remove(index);
                }
            }
        }
    }

    private boolean test(Object condition) {
        if (condition instanceof Boolean b) return b;
        if (condition instanceof Input input && input.shape().equals("BOOL")) return decide(new Bit(input, 1));
        throw new OutsideSubset();
    }

    private boolean matches(Object selector, int tag) {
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

    private Object evaluate(Value value) {
        charge();
        return switch (value) {
            case Variable variable -> {
                if (!values.containsKey(variable)) throw new OutsideSubset();
                yield values.get(variable);
            }
            case Constant c -> c.value();
            case Group group -> evaluate(group.value());
            case Not not -> !test(evaluate(not.value()));
            case Choice choice -> evaluate(test(evaluate(choice.condition())) ? choice.yes() : choice.no());
            case Cast cast -> {
                if (!(evaluate(cast.value()) instanceof Integer number)) throw new OutsideSubset();
                yield switch (cast.type()) {
                    case "byte" -> (int) number.byteValue();
                    case "short" -> (int) number.shortValue();
                    default -> number;
                };
            }
            case Binary binary -> binary(binary);
        };
    }

    private Object binary(Binary expr) {
        Object left = evaluate(expr.left());
        Operator op = expr.operator();
        if (op == Operator.LOGICAL_AND) return test(left) && test(evaluate(expr.right()));
        if (op == Operator.LOGICAL_OR) return test(left) || test(evaluate(expr.right()));
        Object right = evaluate(expr.right());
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
        if (op == Operator.EQ || op == Operator.NE) {
            if (left instanceof Input || right instanceof Input) {
                if (left instanceof Integer tag) return matches(right, tag) == (op == Operator.EQ);
                if (right instanceof Integer tag) return matches(left, tag) == (op == Operator.EQ);
                if (left instanceof Boolean || right instanceof Boolean)
                    return (test(left) == test(right)) == (op == Operator.EQ);
                if (left != null && right != null) throw new OutsideSubset();
                if ((left == null ? right : left) instanceof Input input
                        && input.shape().startsWith("nullable")) throw new OutsideSubset();
            }
            if (left instanceof Masked || right instanceof Masked) throw new OutsideSubset();
            return Objects.equals(left, right) == (op == Operator.EQ);
        }
        if (left instanceof Integer a && right instanceof Integer b)
            return switch (op) {
                case AND -> a & b;
                case OR -> a | b;
                case GT -> a > b;
                case LT -> a < b;
                default -> throw new OutsideSubset();
            };
        throw new OutsideSubset();
    }
}
