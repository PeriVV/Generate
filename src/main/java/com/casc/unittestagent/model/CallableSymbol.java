package com.casc.unittestagent.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 描述一个由 IntelliJ PSI 解析出的可调用 Java 符号。
 */
public class CallableSymbol {
    private String id = "";
    private String ownerQualifiedName = "";
    private String name = "";
    private String returnType = "";
    private List<String> parameterTypes = new ArrayList<>();
    private String visibility = "package-private";
    private boolean staticMethod;
    private boolean finalMethod;
    private boolean varArgs;
    private boolean constructor;
    private boolean resolved = true;
    /** 项目源码方法的受限源码片段；库方法保持为空。 */
    private String sourceCode = "";
    /** 是否是为构造测试 fixture 补充收集的 setter/adder/factory API。 */
    private boolean fixtureMethod;
    private String evidenceSource = "PSI";
    private boolean abstractMethod;
    private List<String> typeParameters = new ArrayList<>();
    private List<String> thrownTypes = new ArrayList<>();
    private String propertyReadField = "";
    private String propertyWriteField = "";
    public String getPropertyReadField() { return propertyReadField; }
    public void setPropertyReadField(String value) { propertyReadField = value; }
    public String getPropertyWriteField() { return propertyWriteField; }
    public void setPropertyWriteField(String value) { propertyWriteField = value; }
    public List<String> getThrownTypes() { return thrownTypes; }
    public void setThrownTypes(List<String> values) { thrownTypes = new ArrayList<>(values); }

    public String getEvidenceSource() { return evidenceSource; }
    public void setEvidenceSource(String value) { evidenceSource = value == null ? "" : value; }
    public boolean isAbstractMethod() { return abstractMethod; }
    public void setAbstractMethod(boolean value) { abstractMethod = value; }
    public List<String> getTypeParameters() { return typeParameters; }
    public void setTypeParameters(List<String> values) { typeParameters = new ArrayList<>(values); }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getOwnerQualifiedName() {
        return ownerQualifiedName;
    }

    public void setOwnerQualifiedName(String ownerQualifiedName) {
        this.ownerQualifiedName = ownerQualifiedName;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getReturnType() {
        return returnType;
    }

    public void setReturnType(String returnType) {
        this.returnType = returnType;
    }

    public List<String> getParameterTypes() {
        return parameterTypes;
    }

    public void setParameterTypes(List<String> parameterTypes) {
        this.parameterTypes = parameterTypes == null ? new ArrayList<>() : parameterTypes;
    }

    public String getVisibility() {
        return visibility;
    }

    public void setVisibility(String visibility) {
        this.visibility = visibility;
    }

    public boolean isStaticMethod() {
        return staticMethod;
    }

    public void setStaticMethod(boolean staticMethod) {
        this.staticMethod = staticMethod;
    }

    public boolean isFinalMethod() { return finalMethod; }
    public void setFinalMethod(boolean value) { finalMethod = value; }

    public boolean isVarArgs() {
        return varArgs;
    }

    public void setVarArgs(boolean varArgs) {
        this.varArgs = varArgs;
    }

    public boolean isConstructor() {
        return constructor;
    }

    public void setConstructor(boolean constructor) {
        this.constructor = constructor;
    }

    public boolean isResolved() {
        return resolved;
    }

    public void setResolved(boolean resolved) {
        this.resolved = resolved;
    }

    public String getSourceCode() { return sourceCode; }
    public void setSourceCode(String sourceCode) { this.sourceCode = sourceCode == null ? "" : sourceCode; }
    public boolean isFixtureMethod() { return fixtureMethod; }
    public void setFixtureMethod(boolean fixtureMethod) { this.fixtureMethod = fixtureMethod; }
}
