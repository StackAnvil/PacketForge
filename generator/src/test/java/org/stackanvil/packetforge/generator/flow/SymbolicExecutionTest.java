package org.stackanvil.packetforge.generator.flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.stackanvil.packetforge.generator.flow.CodecFlow.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class SymbolicExecutionTest {
    private static final Port BOOL = new Port("BOOL");
    private static final Port INT = new Port("INT");
    private static final Variable FLAG = new Variable("flag", true);
    private static final Variable NUMBER = new Variable("number", true);
    private static final Read FLAG_READ = new Read(FLAG, BOOL);
    private static final Read NUMBER_READ = new Read(NUMBER, INT);
    private static final Write NUMBER_WRITE = new Write(INT, NUMBER);

    @Test
    void exploresOnlyFeasiblePathsAndKeepsValuesAcrossLocalAliases() {
        var alias = new Variable("local", false);
        var flow = new CodecFlow(
                List.of(FLAG_READ, new Branch(FLAG, List.of(NUMBER_READ), List.of())),
                List.of(
                        new Assign(alias, FLAG),
                        new Write(BOOL, alias),
                        new Branch(new Not(alias), List.of(), List.of(NUMBER_WRITE))));
        assertEquals(2, SymbolicExecution.verify(flow));
    }

    @Test
    void countsLoopIterationsAndRejectsAnOmittedWrite() {
        var loop = new Repeat("i", 3, List.of(new Assign(NUMBER, new Variable("i", false))));
        var flow = new CodecFlow(
                List.of(
                        FLAG_READ,
                        loop,
                        new Branch(new Binary(Operator.EQ, NUMBER, new Constant(2)), List.of(NUMBER_READ), List.of())),
                List.of(new Write(BOOL, FLAG), NUMBER_WRITE));
        assertEquals(1, SymbolicExecution.verify(flow));
        assertThrows(
                SymbolicExecution.Mismatch.class,
                () -> SymbolicExecution.verify(new CodecFlow(flow.reader(), List.of(new Write(BOOL, FLAG)))));
    }

    @Test
    void boundsWorkEvenForAnEmptyLoop() {
        var flow = new CodecFlow(List.of(new Repeat("i", Integer.MAX_VALUE, List.of())), List.of());
        assertThrows(SymbolicExecution.Mismatch.class, () -> SymbolicExecution.verify(flow));
    }

    @Test
    void boundsIndependentDecisions() {
        var reads = new java.util.ArrayList<Step>();
        var writes = new java.util.ArrayList<Step>();
        for (int i = 0; i < 9; i++) {
            var flag = new Variable("flag" + i, true);
            reads.add(new Read(flag, BOOL));
            reads.add(new Branch(flag, List.of(), List.of()));
            writes.add(new Write(BOOL, flag));
        }
        var flow = new CodecFlow(reads, writes);
        var error = assertThrows(SymbolicExecution.Mismatch.class, () -> SymbolicExecution.verify(flow));
        assertTrue(error.getMessage().contains("limit"), error::getMessage);
    }

    @Test
    void conversionsPreserveOriginButCannotJustifyAnUnchangedBranch() {
        for (Value value : List.of(new Cast("byte", NUMBER), new Clamp(NUMBER, 0, 10))) {
            var read = List.<Step>of(NUMBER_READ, new Assign(NUMBER, value));
            SymbolicExecution.verify(new CodecFlow(read, List.of(NUMBER_WRITE)));
            var branch = new Branch(new Binary(Operator.EQ, NUMBER, new Constant(0)), List.of(), List.of());
            assertThrows(
                    SymbolicExecution.OutsideSubset.class,
                    () -> SymbolicExecution.verify(new CodecFlow(read, List.of(branch, NUMBER_WRITE))));
        }
    }

    @Test
    void rejectsInvertedClampBounds() {
        var flow = new CodecFlow(List.of(NUMBER_READ), List.of(new Write(INT, new Clamp(NUMBER, 10, 0))));
        assertThrows(SymbolicExecution.Mismatch.class, () -> SymbolicExecution.verify(flow));
    }
}
