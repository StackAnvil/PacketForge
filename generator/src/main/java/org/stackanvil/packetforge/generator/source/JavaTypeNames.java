package org.stackanvil.packetforge.generator.source;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import java.util.Map;
import org.stackanvil.packetforge.generator.source.SourceIndex.Unsupported;

/** Renames Java symbols in parsed fragments, leaving string literals and source metadata intact. */
public final class JavaTypeNames {
    private final Map<String, String> names;

    public JavaTypeNames(Map<String, String> names) {
        this.names = Map.copyOf(names);
    }

    public String type(String source) {
        return rename(JavaAst.type(source)).toString();
    }

    public Expression expression(Expression source) {
        return source == null ? null : rename(source);
    }

    public BlockStmt block(BlockStmt block) {
        return rename(block.clone());
    }

    public Statement statement(Statement statement) {
        return rename(statement.clone());
    }

    public MethodDeclaration method(MethodDeclaration method) {
        return rename(method.clone());
    }

    private <T extends Node> T rename(T root) {
        for (var type : root.findAll(ClassOrInterfaceType.class)) {
            if (type.getParentNode().orElse(null) instanceof ClassOrInterfaceType parent
                    && parent.getScope().orElse(null) == type) continue;
            String replacement = replacement(type.getNameWithScope());
            if (replacement == null) continue;
            int split = replacement.lastIndexOf('.');
            type.setName(replacement.substring(split + 1));
            if (split < 0) type.removeScope();
            else type.setScope(JavaAst.classType(replacement.substring(0, split)));
        }
        for (var field : root.findAll(FieldAccessExpr.class)) {
            if (field.getParentNode().orElse(null) instanceof FieldAccessExpr parent && parent.getScope() == field)
                continue;
            String qualified = qualified(field);
            String replacement = qualified == null ? null : replacement(qualified);
            if (replacement == null) continue;
            int split = replacement.lastIndexOf('.');
            if (split < 0) throw new Unsupported("Qualified Java symbol lost its owner: " + qualified);
            field.setScope(JavaAst.qualified(replacement.substring(0, split)));
            field.setName(replacement.substring(split + 1));
        }
        for (var name : root.findAll(NameExpr.class)) {
            if (name.getParentNode().orElse(null) instanceof FieldAccessExpr) continue;
            String replacement = names.get(name.getNameAsString());
            if (replacement != null) name.setName(replacement);
        }
        return root;
    }

    private String replacement(String source) {
        String candidate = source;
        while (true) {
            String target = names.get(candidate);
            if (target != null) return target + source.substring(candidate.length());
            int split = candidate.lastIndexOf('.');
            if (split < 0) return null;
            candidate = candidate.substring(0, split);
        }
    }

    public static String qualified(Expression expression) {
        if (expression instanceof NameExpr name) return name.getNameAsString();
        if (expression instanceof FieldAccessExpr field) {
            String owner = qualified(field.getScope());
            return owner == null ? null : owner + "." + field.getNameAsString();
        }
        return null;
    }
}
