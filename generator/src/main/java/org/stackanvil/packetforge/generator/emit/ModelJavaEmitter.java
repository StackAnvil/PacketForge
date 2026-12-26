package org.stackanvil.packetforge.generator.emit;

import static com.github.javaparser.ast.Modifier.Keyword.FINAL;
import static com.github.javaparser.ast.Modifier.Keyword.PRIVATE;
import static com.github.javaparser.ast.Modifier.Keyword.PUBLIC;
import static com.github.javaparser.ast.Modifier.Keyword.STATIC;

import com.github.javaparser.ParseProblemException;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.type.VoidType;
import java.io.IOException;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.Model;
import org.stackanvil.packetforge.generator.schema.Wires;
import org.stackanvil.packetforge.generator.source.JavaAst;
import org.stackanvil.packetforge.generator.source.SourceIndex;

/** Builds model declarations and codec methods without mixing Java structure with file output. */
final class ModelJavaEmitter {
    CompilationUnit emit(Model model) throws IOException {
        try {
            return declaration(model);
        } catch (ParseProblemException failure) {
            throw new IOException("Cannot emit generated Java " + model.generatedName(), failure);
        }
    }

    private CompilationUnit declaration(Model model) {
        String fullName = model.generatedName();
        String simple = fullName.substring(fullName.lastIndexOf('.') + 1);
        var unit = Emitter.unit(fullName.substring(0, fullName.lastIndexOf('.')));
        if (!model.constants().isEmpty()) {
            var declaration = unit.addEnum(simple, PUBLIC);
            model.constants().forEach(declaration::addEnumConstant);
        } else {
            unit.addImport("io.netty.buffer.ByteBuf");
            unit.addType(record(model, simple));
        }
        return unit;
    }

    private RecordDeclaration record(Model model, String simple) {
        var declaration = new RecordDeclaration().setName(simple).setPublic(true);
        for (var field : model.fields())
            declaration.addParameter(JavaAst.type(field.read().type()), field.name());
        if (model.packet()) declaration.addImplementedType(JavaAst.classType("Packet"));
        if (!model.validations().isEmpty()) {
            declaration.addMember(new CompactConstructorDeclaration(simple)
                    .setPublic(true)
                    .setBody(JavaAst.block(model.validations())));
        }
        var required = RecordConstruction.required(model.fields());
        if (required.size() != model.fields().size()) {
            var constructor = declaration.addConstructor(PUBLIC);
            for (var field : required)
                constructor.addParameter(JavaAst.type(field.read().type()), field.name());
            var arguments = RecordConstruction.arguments(model, required);
            constructor.setBody(JavaAst.block(JavaAst.thisInvocation(arguments.toArray(Expression[]::new))));
        }
        if (model.program() == null) addFieldCodecs(declaration, model);
        declaration.addFieldWithInitializer(
                Emitter.codecType(simple), "CODEC", codec(model, simple), PUBLIC, STATIC, FINAL);
        if (model.program() != null)
            for (MethodDeclaration helper : model.program().helpers()) declaration.addMember(helper.clone());
        if (model.packet()) {
            var body = JavaAst.block(JavaAst.expressionStatement(
                    JavaAst.call(JavaAst.name("CODEC"), "encode", JavaAst.name("output"), JavaAst.thisValue())));
            declaration
                    .addMethod("serialize", PUBLIC)
                    .setType(new VoidType())
                    .addMarkerAnnotation("Override")
                    .addParameter(JavaAst.type("ByteBuf"), "output")
                    .setBody(body);
        }
        return declaration;
    }

    private void addFieldCodecs(RecordDeclaration declaration, Model model) {
        for (int i = 0; i < model.fields().size(); i++) {
            var field = model.fields().get(i);
            Expression reader = field.read().codec();
            Expression writer = field.write().codec();
            if (reader == null || writer == null)
                throw new SourceIndex.Unsupported(
                        "Missing field codec for " + model.generatedName() + "." + field.name());
            declaration.addFieldWithInitializer(
                    Emitter.codecType(Wires.boxed(field.read().type())), "READ_" + i, reader, PRIVATE, STATIC, FINAL);
            if (writer.equals(reader)) writer = JavaAst.name("READ_" + i);
            declaration.addFieldWithInitializer(
                    Emitter.codecType(Wires.boxed(field.write().type())), "WRITE_" + i, writer, PRIVATE, STATIC, FINAL);
        }
    }

    private Expression codec(Model model, String simple) {
        var codec = Emitter.codec(simple, decode(model, simple), encode(model));
        return model.decodeFailure().isEmpty() ? codec : JavaAst.staticCall("WireCodecs", "skipDecodeFailures", codec);
    }

    private BlockStmt decode(Model model, String simple) {
        if (model.program() != null) return model.program().decode().clone();
        var body = new BlockStmt();
        var arguments = new NodeList<Expression>();
        for (int i = 0; i < model.fields().size(); i++) {
            var field = model.fields().get(i);
            String local = "$field_" + field.name();
            body.addStatement(CodecAst.readLocal(field.read().type(), local, JavaAst.name("READ_" + i)));
            arguments.add(JavaAst.name(local));
        }
        body.addStatement(JavaAst.returnValue(JavaAst.object(simple, arguments.toArray(Expression[]::new))));
        return body;
    }

    private BlockStmt encode(Model model) {
        if (model.program() != null) return model.program().encode().clone();
        var body = new BlockStmt();
        for (int i = 0; i < model.fields().size(); i++) {
            var value =
                    JavaAst.call(JavaAst.name("value"), model.fields().get(i).name());
            body.addStatement(CodecAst.write(JavaAst.name("WRITE_" + i), value));
        }
        return body;
    }
}
