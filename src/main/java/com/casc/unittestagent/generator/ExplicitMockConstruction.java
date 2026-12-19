package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.DependencyModel;
import com.casc.unittestagent.model.MethodModel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Optional;
import java.util.function.Predicate;

/** Bypass type-only Mockito injection when a constructor needs distinct peers or scalar values. */
final class ExplicitMockConstruction {
    private ExplicitMockConstruction() { }

    static Optional<String> expression(MethodModel method, Predicate<DependencyModel> generatedFieldMock) {
        if (method.isStaticMethod() || method.isOwnerInterface() || method.isOwnerAbstract()
                || method.getConstructorBindings().isEmpty()) return Optional.empty();

        var mocks = new HashMap<String, DependencyModel>();
        for (var dependency : method.getDependencies()) {
            if (dependency.isMethodParameter() || dependency.isInternallyOwned()
                    || !generatedFieldMock.test(dependency)) continue;
            if (mocks.put(dependency.getFieldName(), dependency) != null) return Optional.empty();
        }
        if (mocks.isEmpty()) return Optional.empty();

        var arguments = new ArrayList<String>();
        var erasedTypes = new HashSet<String>();
        // A subtype can satisfy both constructor slots during failover, even with different type names.
        boolean needsExplicitBinding = mocks.size() > 1
                && RetryPattern.parse(method.getMethodBodyText(), "void".equals(method.getReturnType())) != null;
        for (var slot : method.getConstructorBindings()) {
            String literal = scalar(slot.type(), arguments.size() + 1);
            if (literal != null) {
                arguments.add(literal);
                needsExplicitBinding = true;
                continue;
            }
            var mock = mocks.remove(slot.fieldName());
            if (mock == null || !slot.type().equals(mock.getFieldType())) return Optional.empty();
            arguments.add(slot.fieldName());
            if (!erasedTypes.add(slot.type().replaceAll("<.*>", ""))) needsExplicitBinding = true;
        }
        // An explicit constructor would silently omit any remaining field/setter-injected mock.
        if (!mocks.isEmpty() || !needsExplicitBinding) return Optional.empty();
        return Optional.of("new " + method.getClassName() + "(" + String.join(", ", arguments) + ")");
    }

    static Optional<String> stringValue(MethodModel method, String field) {
        var bindings = method.getConstructorBindings();
        for (int i = 0; i < bindings.size(); i++) {
            var slot = bindings.get(i);
            if (!slot.fieldName().equals(field)) continue;
            if (!slot.type().equals("String") && !slot.type().equals("java.lang.String")) return Optional.empty();
            return Optional.of(stringExample(i + 1));
        }
        return Optional.empty();
    }

    private static String stringExample(int position) {
        return "value" + position;
    }

    /** Stable non-null examples for plain configuration slots. Different strings can act as delimiters. */
    private static String scalar(String type, int position) {
        String name = type.startsWith("java.lang.") ? type.substring("java.lang.".length()) : type;
        return switch (name) {
            case "String", "CharSequence" -> "\"" + stringExample(position) + "\"";
            case "boolean", "Boolean" -> "true";
            case "char", "Character" -> "'a'";
            case "byte", "Byte" -> "(byte) 1";
            case "short", "Short" -> "(short) 1";
            case "int", "Integer" -> "1";
            case "long", "Long" -> "1L";
            case "float", "Float" -> "1.0f";
            case "double", "Double" -> "1.0d";
            default -> null;
        };
    }
}
