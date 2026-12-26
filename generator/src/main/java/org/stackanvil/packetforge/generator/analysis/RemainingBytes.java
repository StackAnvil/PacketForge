package org.stackanvil.packetforge.generator.analysis;

import org.stackanvil.packetforge.generator.schema.CodecAst;
import org.stackanvil.packetforge.generator.schema.Schema.*;

/** A bounded remaining-byte payload shared by query fallbacks and custom payload codecs. */
record RemainingBytes(String limit, String projection) {
    Wire readWire() {
        return new Wire(
                "byte[]",
                CodecAst.factory("remainingBytes", CodecAst.number(limit)),
                "remainingBytes(" + limit + ")",
                projection);
    }

    Wire writeWire() {
        return new Wire(
                "byte[]",
                CodecAst.factory("remainingBytes", CodecAst.unbounded()),
                "remainingBytes(2147483647)",
                projection);
    }

    Field field(String name) {
        return new Field(name, "byte[]", readWire(), writeWire());
    }
}
