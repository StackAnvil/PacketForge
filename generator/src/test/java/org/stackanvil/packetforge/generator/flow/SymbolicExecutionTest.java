package org.stackanvil.packetforge.generator.flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SymbolicExecutionTest {
    private static final Port BOOL = new Port("BOOL");
    private static final Port INT = new Port("INT");

    @Test
    void exploresOnlyFeasiblePathsAndKeepsValuesAcrossLocalAliases() {
        var layout = SymbolicExecution.trace(wire -> {
            var flag = wire.read(BOOL);
            Object number = wire.test(flag) ? wire.read(INT) : null;
            var alias = flag;
            wire.write(BOOL, alias);
            if (wire.test(alias)) wire.write(INT, number);
        });
        assertEquals(2, layout.paths().size());
        for (var path : layout.paths()) {
            assertEquals(1, path.when().size());
            boolean present = path.when().get(new Bit(new Input(0, BOOL), 1));
            assertEquals(
                    present ? List.of(new Field(BOOL, BOOL), new Field(INT, INT)) : List.of(new Field(BOOL, BOOL)),
                    path.sequence());
        }
    }

    @Test
    void countsLoopIterationsAndRejectsAnOmittedWrite() {
        assertThrows(
                SymbolicExecution.Mismatch.class,
                () -> SymbolicExecution.trace(wire -> {
                    var numbers = java.util.stream.IntStream.range(0, 3)
                            .mapToObj(i -> wire.read(INT))
                            .toList();
                    wire.write(INT, numbers.getFirst());
                    wire.write(INT, numbers.get(1));
                }));
    }

    @Test
    void boundsWorkEvenForAnEmptyLoop() {
        assertThrows(
                SymbolicExecution.Mismatch.class,
                () -> SymbolicExecution.trace(wire -> {
                    for (int i = 0; i < Integer.MAX_VALUE; i++) wire.charge();
                }));
    }

    @Test
    void boundsIndependentDecisions() {
        var error = assertThrows(
                SymbolicExecution.Mismatch.class,
                () -> SymbolicExecution.trace(wire -> {
                    for (int i = 0; i < 9; i++) {
                        var flag = wire.read(BOOL);
                        wire.test(flag);
                        wire.write(BOOL, flag);
                    }
                }));
        assertTrue(error.getMessage().contains("limit"), error::getMessage);
    }

    @Test
    void conversionsPreserveOriginButCannotJustifyAnUnchangedBranch() {
        for (boolean cast : List.of(false, true)) {
            for (boolean branch : List.of(false, true)) {
                Runnable run = () -> SymbolicExecution.trace(wire -> {
                    var input = wire.read(INT);
                    var value = cast ? wire.cast("byte", input) : wire.clamp(input, 0, 10);
                    if (branch) wire.binary(value, Operator.EQ, 0);
                    wire.write(INT, value);
                });
                if (branch) assertThrows(SymbolicExecution.OutsideSubset.class, run::run);
                else run.run();
            }
        }
    }

    @Test
    void rejectsInvertedClampBounds() {
        assertThrows(
                SymbolicExecution.Mismatch.class,
                () -> SymbolicExecution.trace(wire -> wire.write(INT, wire.clamp(wire.read(INT), 10, 0))));
    }

    @Test
    void preservesDistinctSitesForTheSamePhysicalType() {
        var first = new Port("INT", 0);
        var second = new Port("INT", 1);
        var writer = new Port("INT", 2);
        var layout = SymbolicExecution.trace(wire -> {
            var flag = wire.read(BOOL);
            var n = wire.read(wire.test(flag) ? first : second);
            wire.write(BOOL, flag);
            wire.write(writer, n);
        });
        assertEquals(
                java.util.Set.of(new Field(first, writer), new Field(second, writer)),
                layout.paths().stream().map(p -> p.sequence().getLast()).collect(java.util.stream.Collectors.toSet()));
    }
}
