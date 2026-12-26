package org.stackanvil.packetforge.generator.emit;

import static com.github.javaparser.ast.Modifier.Keyword.*;
import static org.stackanvil.packetforge.generator.source.JavaAst.*;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.lang.model.SourceVersion;
import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;
import org.stackanvil.packetforge.generator.schema.WireShape;

/** Emits sealed cases with typed codecs. No discriminator can be paired with the wrong value type. */
final class PayloadJavaEmitter {
    private static final String KEY = "net.kyori.adventure.key.Key";
    private final Map<String, Model> models;

    PayloadJavaEmitter(List<Model> models) {
        this.models = models.stream().collect(Collectors.toMap(Model::generatedName, model -> model));
    }

    CompilationUnit emit(Dispatch table, PayloadApi api) {
        String name = api.type(table.name()), simple = name.substring(name.lastIndexOf('.') + 1);
        var unit = Emitter.unit(name.substring(0, name.lastIndexOf('.')));
        unit.addImport("io.netty.buffer.ByteBuf");
        var declaration = unit.addInterface(simple, PUBLIC, SEALED);
        String keyType = table.key().javaType().boxed();
        declaration.addExtendedType(classType("TypedPayload").setTypeArguments(type(keyType)));
        var keyCodec = table.key().codec();
        var decode = block(statement("var type=$0.decode(input);", keyCodec));
        var entries = new ArrayList<SwitchEntry>();
        for (var branch : table.cases()) {
            String full = api.caseType(table.name(), branch.key()), local = full.substring(full.lastIndexOf('.') + 1);
            Expression discriminator = CodecAst.key(table.key(), branch);
            addCase(declaration, local, branch.value(), keyType, discriminator);
            var codec = field(name(local), "CODEC");
            decode.addStatement(
                    statement("if(java.util.Objects.equals(type,$0)) return $1.decode(input);", discriminator, codec));
            entries.add(encodeCase(local, codec, name("payload")));
        }
        if (table.fallback() == null) {
            decode.addStatement(statement(
                    "throw new IllegalArgumentException($0 + type);", string("Unknown payload discriminator: ")));
        } else {
            addUnknown(declaration, table, keyType);
            var fallback = table.fallback().codec();
            decode.addStatement(statement("return new Unknown(type,$0.decode(input));", fallback));
            entries.add(encodeCase("Unknown", fallback, call(name("payload"), "data")));
        }
        var encode = statement("{ $0.encode(output,value.type()); switch(value){} }", keyCodec)
                .asBlockStmt();
        encode.getStatement(1).asSwitchStmt().getEntries().addAll(entries);
        var codec = Emitter.codec(simple, decode, encode);
        declaration.addFieldWithInitializer(Emitter.codecType(simple), "CODEC", codec);
        return unit;
    }

    private static SwitchEntry encodeCase(String local, Expression codec, Expression value) {
        return statement("switch(value){ case $0 payload -> $1.encode(output,$2); }", type(local), codec, value)
                .asSwitchStmt()
                .getEntry(0);
    }

    private static Statement requireValue(String value) {
        return statement("java.util.Objects.requireNonNull($0);", name(value));
    }

    private void addCase(
            ClassOrInterfaceDeclaration owner, String local, Wire value, String keyType, Expression discriminator) {
        var record = new RecordDeclaration().setName(local).addImplementedType(owner.getNameAsString());
        owner.addMember(record);
        boolean unit = value.type().equals("org.stackanvil.packetforge.commons.Unit");
        if (!unit) {
            Type parameter = qualifiedType(value.type());
            record.addParameter(parameter, "value");
            if (!parameter.isPrimitiveType() && !value.kind().is(WireShape.Kind.NULLABLE))
                record.addMember(
                        new CompactConstructorDeclaration(local).setPublic(true).setBody(block(requireValue("value"))));
        }
        record.addMember(member("public $0 type(){ return $1; }", type(keyType), discriminator));
        var lazy = CodecAst.lazy(value.codec());
        var mapped = unit
                ? expression("WireCodecs.mapped($0, ignored -> new $1(), ignored -> Unit.INSTANCE)", lazy, type(local))
                : expression("WireCodecs.mapped($0,$1::new,$1::value)", lazy, type(local));
        record.addFieldWithInitializer(Emitter.codecType(local), "CODEC", mapped, PUBLIC, STATIC, FINAL);
        construction(owner, record, local, value, unit);
    }

    private static void addUnknown(ClassOrInterfaceDeclaration owner, Dispatch table, String keyType) {
        var record = new RecordDeclaration().setName("Unknown").addImplementedType(owner.getNameAsString());
        record.addParameter(type(keyType), "type")
                .addParameter(type(table.fallback().type()), "data");
        var checks = block(requireValue("type"), requireValue("data"));
        Expression normalized =
                keyType.equals(KEY) ? staticCall(KEY, "key", call(name("type"), "asString")) : name("type");
        for (var branch : table.cases())
            checks.addStatement(statement(
                    "if(java.util.Objects.equals($0,$1)) throw new IllegalArgumentException($2 + type);",
                    normalized,
                    CodecAst.key(table.key(), branch),
                    string("Known payload channel: ")));
        record.addMember(
                new CompactConstructorDeclaration("Unknown").setPublic(true).setBody(checks));
        owner.addMember(record);
        factory(owner, "Unknown", record.getParameters(), name("type"), name("data"));
    }

    private void construction(
            ClassOrInterfaceDeclaration owner, RecordDeclaration record, String name, Wire value, boolean unit) {
        Model model = models.get(value.type());
        boolean flattened = false;
        if (model != null && model.constants().isEmpty()) {
            for (var fields : RecordConstruction.parameterSets(model)) {
                if (RecordConstruction.matchesCanonicalPayload(fields, value.type())) continue;
                var constructor = record.addConstructor(PUBLIC);
                for (var field : fields)
                    constructor.addParameter(qualifiedType(field.read().type()), field.name());
                var nested = object(
                        value.type(),
                        RecordConstruction.arguments(model, fields).toArray(Expression[]::new));
                constructor.setBody(block(thisInvocation(nested)));
                factory(owner, name, constructor.getParameters(), nested);
                flattened = true;
            }
        }
        if (!flattened)
            factory(owner, name, record.getParameters(), unit ? new Expression[0] : new Expression[] {name("value")});
    }

    private static void factory(
            ClassOrInterfaceDeclaration owner, String name, List<Parameter> parameters, Expression... arguments) {
        String method = Character.toLowerCase(name.charAt(0)) + name.substring(1);
        if (SourceVersion.isKeyword(method)
                || Set.of("type", "getClass", "wait", "notify", "notifyAll", "equals", "hashCode", "toString")
                        .contains(method)) method += "Value";
        var factory = owner.addMethod(method, STATIC).setType(type(name));
        for (var parameter : parameters) factory.addParameter(parameter.clone());
        factory.setBody(block(returnValue(object(name, arguments))));
    }

    private static Type qualifiedType(String source) {
        var type = type(source);
        for (var name : type.findAll(ClassOrInterfaceType.class))
            if (name.getScope().isEmpty()
                    && Set.of("String", "Integer", "Byte", "Short", "Long", "Float", "Double", "Boolean", "Character")
                            .contains(name.getNameAsString())) name.setScope(classType("java.lang"));
        return type;
    }
}
