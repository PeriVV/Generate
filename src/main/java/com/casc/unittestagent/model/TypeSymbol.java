package com.casc.unittestagent.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 描述测试生成所需的一个项目类型及其可调用成员。
 */
public class TypeSymbol {
    /** Read a bounded prefix in declaration order, without loading an enum class. */
    public static final int ENUM_SAMPLE_LIMIT = 64;
    private List<String> enumConstants = List.of();
    private List<String> compiledEnumConstants = List.of();
    public List<String> getEnumConstants() {
        return enumConstants.isEmpty() ? compiledEnumConstants : enumConstants;
    }
    public void setEnumConstants(List<String> names) { enumConstants = List.copyOf(names); }
    public void setCompiledEnumConstants(List<String> names) { compiledEnumConstants = List.copyOf(names); }
    private String qualifiedName = "";
    private String kind = "class";
    private boolean finalType;
    private boolean abstractType;
    private boolean sealedType;
    private List<String> permittedSubtypes = new ArrayList<>();
    private List<String> concreteSubtypes = new ArrayList<>();
    private List<CallableSymbol> constructors = new ArrayList<>();
    private List<CallableSymbol> methods = new ArrayList<>();
    private List<String> apiEvidence = new ArrayList<>();
    private boolean apiTruncated;
    private boolean apiComplete;
    private List<String> superTypes = new ArrayList<>();
    private boolean compiledSignatureOnly;
    private List<String> typeParameters = new ArrayList<>();
    public List<String> getTypeParameters() { return typeParameters; }
    public void setTypeParameters(List<String> values) { typeParameters = new ArrayList<>(values); }
    public boolean isCompiledSignatureOnly() { return compiledSignatureOnly; }
    public void setCompiledSignatureOnly(boolean value) { compiledSignatureOnly = value; }

    public List<String> getApiEvidence() { return apiEvidence; }
    public boolean isApiTruncated() { return apiTruncated; }
    public void setApiTruncated(boolean value) { apiTruncated = value; }
    public boolean isApiComplete() { return apiComplete && !apiTruncated; }
    public void setApiComplete(boolean value) { apiComplete = value; }
    public List<String> getSuperTypes() { return superTypes; }
    public void setSuperTypes(List<String> values) { superTypes = new ArrayList<>(values); }

    public String getQualifiedName() {
        return qualifiedName;
    }

    public void setQualifiedName(String qualifiedName) {
        this.qualifiedName = qualifiedName;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public boolean isFinalType() {
        return finalType;
    }

    public void setFinalType(boolean finalType) {
        this.finalType = finalType;
    }

    public boolean isAbstractType() { return abstractType; }
    public void setAbstractType(boolean abstractType) { this.abstractType = abstractType; }
    public boolean isSealedType() { return sealedType; }
    public void setSealedType(boolean sealedType) { this.sealedType = sealedType; }
    public List<String> getPermittedSubtypes() { return permittedSubtypes; }
    public void setPermittedSubtypes(List<String> values) {
        permittedSubtypes = values == null ? new ArrayList<>() : new ArrayList<>(values);
    }
    public List<String> getConcreteSubtypes() { return concreteSubtypes; }
    public void setConcreteSubtypes(List<String> values) {
        concreteSubtypes = values == null ? new ArrayList<>() : new ArrayList<>(values);
    }

    public List<CallableSymbol> getConstructors() {
        return constructors;
    }

    public void setConstructors(List<CallableSymbol> constructors) {
        this.constructors = constructors == null ? new ArrayList<>() : constructors;
    }

    public List<CallableSymbol> getMethods() {
        return methods;
    }

    public void setMethods(List<CallableSymbol> methods) {
        this.methods = methods == null ? new ArrayList<>() : methods;
    }
}
