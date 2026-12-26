package org.stackanvil.packetforge.generator.analysis;

import static org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import java.util.*;
import org.stackanvil.packetforge.generator.flow.CodecFlow.Operator;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Evaluates constant integer expressions without loading source classes. */
final class ConstantEvaluator {
    private final Analyzer analyzer;
    private final SourceIndex index;

    ConstantEvaluator(Analyzer analyzer) {
        this.analyzer = analyzer;
        this.index = analyzer.index;
    }

    String integer(Expression expression, SourceIndex.Source source) {
        if (expression instanceof EnclosedExpr enclosed) return integer(enclosed.getInner(), source);
        if (expression instanceof BinaryExpr binary) {
            int left = Integer.parseInt(integer(binary.getLeft(), source)),
                    right = Integer.parseInt(integer(binary.getRight(), source));
            Operator op = operator(binary.getOperator());
            if (op != Operator.LOGICAL_AND
                    && op != Operator.LOGICAL_OR
                    && op.evaluate(left, right) instanceof Integer result) return Integer.toString(result);
            throw new Unsupported("Unsupported integer operation: " + binary);
        }
        if (expression instanceof IntegerLiteralExpr literal)
            return Integer.toString(literal.asNumber().intValue());
        if (expression instanceof LongLiteralExpr literal)
            return Integer.toString(Math.toIntExact(literal.asNumber().longValue()));
        if (expression instanceof NameExpr name) {
            Expression initializer = source.initializer(name.getNameAsString());
            return integer(initializer, source);
        }
        if (expression instanceof FieldAccessExpr access) {
            if (access.toString().equals("Integer.MAX_VALUE")) return "Integer.MAX_VALUE";
            if (access.getScope() instanceof FieldAccessExpr constant) {
                var owner = index.source(index.resolve(constant.getScope().toString(), source));
                if (owner.declaration() instanceof EnumDeclaration enumeration) {
                    var entry = enumeration.getEntries().stream()
                            .filter(e -> e.getNameAsString().equals(constant.getNameAsString()))
                            .findFirst()
                            .orElseThrow(() -> new Unsupported("Unknown enum constant: " + constant));
                    var constructors = enumeration.getMembers().stream()
                            .filter(m -> m instanceof ConstructorDeclaration)
                            .map(m -> (ConstructorDeclaration) m)
                            .toList();
                    return integer(
                            new EnumCodecAnalyzer(analyzer)
                                    .constructorField(
                                            constructors,
                                            entry.getArguments(),
                                            access.getNameAsString(),
                                            new HashSet<>()),
                            owner);
                }
            }
            var owner = index.source(index.resolve(access.getScope().toString(), source));
            return integer(owner.initializer(access.getNameAsString()), owner);
        }
        throw new Unsupported("Non-literal codec limit: " + expression);
    }

    static Operator operator(BinaryExpr.Operator op) {
        return switch (op) {
            case MULTIPLY -> Operator.MUL;
            case SIGNED_RIGHT_SHIFT -> Operator.SHR;
            case XOR -> Operator.XOR;
            case PLUS -> Operator.ADD;
            case MINUS -> Operator.SUB;
            case LEFT_SHIFT -> Operator.SHL;
            case UNSIGNED_RIGHT_SHIFT -> Operator.USHR;
            case BINARY_AND -> Operator.AND;
            case BINARY_OR -> Operator.OR;
            case EQUALS -> Operator.EQ;
            case NOT_EQUALS -> Operator.NE;
            case GREATER -> Operator.GT;
            case LESS -> Operator.LT;
            case AND -> Operator.LOGICAL_AND;
            case OR -> Operator.LOGICAL_OR;
            default -> throw new Unsupported("Unsupported operator: " + op);
        };
    }
}
