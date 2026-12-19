package com.casc.unittestagent.service.batch;

import org.json.*;
import java.lang.reflect.*;
import java.util.*;

/** Local data-only checkpoints. Never accepts platform objects or arbitrary serialized classes. */
final class ReviewDraftCodec {
    private static final String MODELS = "com.casc.unittestagent.model.";
    static Object encode(Object value) throws ReflectiveOperationException { return encode(value, 0); }
    private static Object encode(Object value, int depth) throws ReflectiveOperationException {
        if (depth > 100) throw new IllegalArgumentException("草稿结构过深");
        if (value == null) return JSONObject.NULL;
        if (value instanceof String || value instanceof Boolean) return value;
        if (value instanceof Number || value instanceof Character)
            return new JSONObject().put("scalar", value.getClass().getSimpleName()).put("value", value.toString());
        if (value instanceof Enum<?> e) return new JSONObject().put("enum", e.getDeclaringClass().getName()).put("value", e.name());
        if (value instanceof Collection<?> items) {
            var list = new JSONArray(); for (var item : items) list.put(encode(item, depth + 1));
            return new JSONObject().put(value instanceof Set<?> ? "set" : "list", list);
        }
        if (value instanceof Map<?, ?> items) {
            var list = new JSONArray();
            for (var item : items.entrySet()) list.put(new JSONArray().put(encode(item.getKey(), depth + 1)).put(encode(item.getValue(), depth + 1)));
            return new JSONObject().put("map", list);
        }
        Class<?> type = value.getClass(); requireModel(type.getName());
        var fields = new JSONObject();
        for (Class<?> current = type; current != Object.class; current = current.getSuperclass())
            for (var f : current.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers())) {
                f.setAccessible(true); fields.put(f.getName(), encode(f.get(value), depth + 1));
            }
        return new JSONObject().put("model", type.getName()).put("fields", fields);
    }
    static Object decode(Object value) throws ReflectiveOperationException { return decode(value, 0); }
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object decode(Object value, int depth) throws ReflectiveOperationException {
        if (depth > 100) throw new IllegalArgumentException("草稿结构过深");
        if (value == JSONObject.NULL) return null;
        if (!(value instanceof JSONObject node)) return value;
        if (node.has("scalar")) {
            String raw = node.getString("value");
            return switch (node.getString("scalar")) {
                case "Byte" -> Byte.valueOf(raw); case "Short" -> Short.valueOf(raw); case "Integer" -> Integer.valueOf(raw);
                case "Long" -> Long.valueOf(raw); case "Float" -> Float.valueOf(raw); case "Double" -> Double.valueOf(raw);
                case "BigInteger" -> new java.math.BigInteger(raw); case "BigDecimal" -> new java.math.BigDecimal(raw);
                case "Character" -> raw.charAt(0); default -> throw new IllegalArgumentException("不支持的草稿数据");
            };
        }
        if (node.has("enum")) {
            String name = node.getString("enum"); requireModel(name);
            return Enum.valueOf((Class)Class.forName(name), node.getString("value"));
        }
        if (node.has("list") || node.has("set")) {
            boolean set = node.has("set"); Collection<Object> items = set ? new LinkedHashSet<>() : new ArrayList<>();
            for (var item : node.getJSONArray(set ? "set" : "list")) items.add(decode(item, depth + 1)); return items;
        }
        if (node.has("map")) {
            var items = new LinkedHashMap<>();
            for (var item : node.getJSONArray("map")) { var pair = (JSONArray)item; items.put(decode(pair.get(0), depth + 1), decode(pair.get(1), depth + 1)); }
            return items;
        }
        String name = node.getString("model"); requireModel(name);
        Class<?> type = Class.forName(name); var fields = node.getJSONObject("fields");
        if (type.isRecord()) {
            var components = type.getRecordComponents(); var types = new Class<?>[components.length]; var values = new Object[components.length];
            for (int i = 0; i < components.length; i++) { types[i] = components[i].getType(); values[i] = decode(fields.get(components[i].getName()), depth + 1); }
            return type.getDeclaredConstructor(types).newInstance(values);
        }
        Object result = type.getDeclaredConstructor().newInstance();
        for (Class<?> current = type; current != Object.class; current = current.getSuperclass())
            for (var f : current.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers()) && fields.has(f.getName())) {
                f.setAccessible(true); f.set(result, decode(fields.get(f.getName()), depth + 1));
            }
        return result;
    }
    private static void requireModel(String name) {
        if (!name.startsWith(MODELS) || name.contains("[")) throw new IllegalArgumentException("草稿只能包含模型数据");
    }
}
