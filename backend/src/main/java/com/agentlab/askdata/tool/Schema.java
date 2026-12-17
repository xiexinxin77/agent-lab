package com.agentlab.askdata.tool;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 拼 JSON Schema 的小帮手 */
public final class Schema {
    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private final ObjectNode root = F.objectNode();
    private final ObjectNode props;
    private final ArrayNode required;

    private Schema() {
        root.put("type", "object");
        props = root.putObject("properties");
        required = root.putArray("required");
    }

    public static Schema object() { return new Schema(); }

    public Schema string(String name, String description, boolean isRequired) {
        props.putObject(name).put("type", "string").put("description", description);
        if (isRequired) required.add(name);
        return this;
    }

    public Schema stringEnum(String name, String description, boolean isRequired, String... values) {
        ObjectNode p = props.putObject(name).put("type", "string").put("description", description);
        ArrayNode e = p.putArray("enum");
        for (String v : values) e.add(v);
        if (isRequired) required.add(name);
        return this;
    }

    public Schema stringArray(String name, String description, boolean isRequired) {
        ObjectNode p = props.putObject(name).put("type", "array").put("description", description);
        p.putObject("items").put("type", "string");
        if (isRequired) required.add(name);
        return this;
    }

    public Schema bool(String name, String description, boolean isRequired) {
        props.putObject(name).put("type", "boolean").put("description", description);
        if (isRequired) required.add(name);
        return this;
    }

    public ObjectNode build() { return root; }
}
