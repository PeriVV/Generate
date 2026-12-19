package com.casc.unittestagent.batch;

import com.casc.unittestagent.model.GenerationResult;
import java.lang.reflect.Modifier;
import java.util.*;

/** Copies only the plugin's data-only model graph, including reports and source/symbol snapshots.
 * Unlike a new generation candidate this preserves all existing validation evidence. */
public final class BatchResultCopies {
    private BatchResultCopies() { }
    public static GenerationResult copy(GenerationResult result) {
        try { return (GenerationResult)copy(result, new IdentityHashMap<>()); }
        catch (ReflectiveOperationException error) { throw new IllegalStateException("无法复制批量生成结果。", error); }
    }
    private static Object copy(Object value, IdentityHashMap<Object, Object> visited) throws ReflectiveOperationException {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Character || value instanceof Enum<?>
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double || value instanceof java.math.BigInteger || value instanceof java.math.BigDecimal
                || value instanceof UUID || value instanceof java.time.Instant || value instanceof java.time.Duration) return value;
        if (visited.containsKey(value)) return visited.get(value);
        if (value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            Object result = java.lang.reflect.Array.newInstance(value.getClass().getComponentType(), length); visited.put(value, result);
            for (int i = 0; i < length; i++) java.lang.reflect.Array.set(result, i, copy(java.lang.reflect.Array.get(value, i), visited));
            return result;
        }
        if (value instanceof Map<?, ?> map) {
            var result = new LinkedHashMap<>(); visited.put(value, result);
            for (var entry : map.entrySet()) result.put(copy(entry.getKey(), visited), copy(entry.getValue(), visited));
            return result;
        }
        if (value instanceof Collection<?> collection) {
            Collection<Object> result = value instanceof Set<?> ? new LinkedHashSet<>() : new ArrayList<>();
            visited.put(value, result); for (var item : collection) result.add(copy(item, visited)); return result;
        }
        var type = value.getClass();
        if (!type.getName().startsWith("com.casc.unittestagent.model."))
            throw new IllegalArgumentException("批量结果不能持有平台对象：" + type.getName());
        if (type.isRecord()) {
            var components = type.getRecordComponents(); var types = new Class<?>[components.length]; var values = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                types[i] = components[i].getType(); values[i] = copy(components[i].getAccessor().invoke(value), visited);
            }
            var result = type.getDeclaredConstructor(types).newInstance(values); visited.put(value, result); return result;
        }
        Object result = type.getDeclaredConstructor().newInstance(); visited.put(value, result);
        for (Class<?> current = type; current != Object.class; current = current.getSuperclass())
            for (var field : current.getDeclaredFields()) if (!Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true); field.set(result, copy(field.get(value), visited));
            }
        return result;
    }
}
