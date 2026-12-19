package com.casc.unittestagent.parser;

import com.casc.unittestagent.model.*;
import com.casc.unittestagent.util.CodeFingerprint;
import com.casc.unittestagent.util.ClasspathBytecode;
import com.casc.unittestagent.util.ClasspathBytecode.Binary;
import com.casc.unittestagent.util.OperationContext;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import org.objectweb.asm.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/** Reads member evidence without loading or initializing any project class. */
public final class CompiledApiSnapshotEnricher {
    public record SourceState(Path path, boolean unsaved, Map<String, String> callableSources) {
        public SourceState(Path path, boolean unsaved) { this(path, unsaved, Map.of()); }
    }
    private static final int MAX_MEMBERS = 120;
    private CompiledApiSnapshotEnricher() { }

    public static void enrich(Project project, ProjectSymbolSnapshot snapshot, List<File> classpath,
                              BooleanSupplier cancelled) {
        enrich(snapshot, classpath, name -> project == null ? null : ReadAction.compute(() -> {
            var type = JavaPsiFacade.getInstance(project).findClass(name, GlobalSearchScope.allScope(project));
            var file = type == null ? null : type.getContainingFile();
            if (file == null || file instanceof PsiCompiledFile || file.getVirtualFile() == null) return null;
            var document = FileDocumentManager.getInstance().getCachedDocument(file.getVirtualFile());
            Map<String, String> members = new HashMap<>();
            for (PsiMethod method : type.getMethods()) {
                if (method.getBody() == null) continue;
                var parameters = Arrays.stream(method.getParameterList().getParameters()).map(p -> p.getType().getCanonicalText().replaceAll("<.*>", "").replace("...", "[]")).toList();
                String text = method.getText(); members.put(method.getName() + "(" + String.join(",", parameters) + ")", text.substring(0, Math.min(2400, text.length())));
            }
            return new SourceState(Path.of(file.getVirtualFile().getPath()), document != null
                    && FileDocumentManager.getInstance().isDocumentUnsaved(document), Map.copyOf(members));
        }), cancelled);
    }

    public static void enrich(ProjectSymbolSnapshot snapshot, List<File> classpath,
                              Function<String, SourceState> sourceState, BooleanSupplier cancelled) {
        if (snapshot == null || !snapshot.isUsable() || classpath == null) return;
        var operation = OperationContext.capture(cancelled);
        snapshot.setTypes(new ArrayList<>(snapshot.getTypes().stream().filter(t -> !t.isCompiledSignatureOnly()).toList()));
        // A reused UI result must not retain members from a previous classpath or saved version.
        for (TypeSymbol type : snapshot.getTypes()) {
            type.setCompiledEnumConstants(List.of());
            type.setMethods(new ArrayList<>(type.getMethods()));
            type.setConstructors(new ArrayList<>(type.getConstructors()));
            type.getMethods().removeIf(m -> m.getEvidenceSource().equals("COMPILED_CLASS"));
            type.getConstructors().removeIf(m -> m.getEvidenceSource().equals("COMPILED_CLASS"));
            type.getMethods().stream().filter(m -> m.getSourceCode().isBlank()).forEach(m -> {
                m.setPropertyReadField(""); m.setPropertyWriteField("");
            });
            type.getApiEvidence().removeIf(note -> note.startsWith("COMPILED_"));
        }
        // Keep source/PSI type budgets. Only add a few nested DTO return types of proven members.
        int initialTypes = snapshot.getTypes().size();
        for (int index = 0; index < snapshot.getTypes().size() && index < initialTypes + 12; index++) {
            operation.checkCancelled();
            TypeSymbol type = snapshot.getTypes().get(index);
            String owner = type.getQualifiedName();
            if (owner.startsWith("java.") || owner.startsWith("javax.")) continue;
            try {
                Binary binary = read(classpath, owner, operation);
                if (binary == null) continue;
                SourceState source = sourceState.apply(owner);
                if (source != null && (source.unsaved() || !Files.isRegularFile(source.path())
                        || Files.getLastModifiedTime(source.path()).toMillis() > binary.modified())) {
                    note(type, "COMPILED_API_REJECTED: 源码未保存或晚于编译产物，请重新编译后确认生成 API。");
                    continue;
                }
                ClassReader reader = new ClassReader(binary.bytes());
                if (!reader.getClassName().replace('/', '.').replace('$', '.').equals(owner.replace('$', '.'))) continue;
                if (source != null && !sourceShapeMatches(owner, source.path(), reader)) {
                    note(type, "COMPILED_API_REJECTED: 源码字段签名与编译产物不一致，请重新编译。"); continue;
                }
                if (!ClasspathBytecode.isPublic(reader, classpath, 8, operation)) {
                    note(type, "COMPILED_API_TYPE_NOT_PUBLIC: 类型或其外层类型不是公开 API，不补充其成员。"); continue;
                }
                // Fresh bytecode supersedes annotation inference, including private/staticName constructors.
                type.getConstructors().removeIf(m -> m.getEvidenceSource().equals("LOMBOK_ANNOTATION"));
                Set<String> present = new HashSet<>();
                type.getConstructors().forEach(m -> present.add(key(m)));
                type.getMethods().forEach(m -> present.add(key(m)));
                var constants = new ArrayList<String>();
                reader.accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override public FieldVisitor visitField(int access, String name, String descriptor,
                                                              String signature, Object value) {
                        if ((access & Opcodes.ACC_ENUM) != 0 && (access & Opcodes.ACC_PUBLIC) != 0
                                && constants.size() < TypeSymbol.ENUM_SAMPLE_LIMIT) constants.add(name);
                        return null;
                    }
                    @Override public void visit(int version, int access, String name, String signature,
                                                String superName, String[] interfaces) {
                        type.setKind((access & Opcodes.ACC_INTERFACE) != 0 ? "interface" : (access & Opcodes.ACC_ENUM) != 0 ? "enum"
                                : (access & Opcodes.ACC_RECORD) != 0 ? "record" : "class");
                        type.setFinalType((access & Opcodes.ACC_FINAL) != 0);
                        type.setAbstractType((access & Opcodes.ACC_ABSTRACT) != 0);
                        type.setTypeParameters(signature == null ? List.of() : new GenericSignature(signature).formals());
                        if (type.getSuperTypes().isEmpty()) {
                            List<String> bases = new ArrayList<>();
                            if (superName != null && !superName.equals("java/lang/Object")) bases.add(superName.replace('/', '.').replace('$', '.'));
                            if (interfaces != null) Arrays.stream(interfaces).map(n -> n.replace('/', '.').replace('$', '.')).forEach(bases::add);
                            type.setSuperTypes(bases);
                        }
                    }
                    @Override public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                              String signature, String[] exceptions) {
                        operation.checkCancelled();
                        if ((access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0
                                || name.equals("<clinit>")) return null;
                        // PSI already handles package/protected access. Binary supplementation
                        // is public-only; nested class naming is not evidence of package access.
                        if ((access & Opcodes.ACC_PUBLIC) == 0) return null;
                        CallableSymbol member = member(owner, access, name, descriptor, signature);
                        if (source != null) member.setSourceCode(source.callableSources().getOrDefault(key(member), ""));
                        member.setThrownTypes(exceptions == null ? List.of() : Arrays.stream(exceptions).map(e -> e.replace('/', '.').replace('$', '.')).toList());
                        if (!present.add(key(member))) {
                            CallableSymbol existing = type.getMethods().stream().filter(m -> key(m).equals(key(member))).findFirst().orElse(null);
                            return callVisitor(snapshot, owner, descriptor, member, existing != null && existing.getSourceCode().isBlank() ? propertyVisitor(existing, access) : null);
                        }
                        if (type.getMethods().size() + type.getConstructors().size() >= MAX_MEMBERS) {
                            type.setApiTruncated(true); return null;
                        }
                        (member.isConstructor() ? type.getConstructors() : type.getMethods()).add(member);
                        // Follow proven DTO signatures, including List<XmlTable>, without expanding
                        // arbitrary library graphs. Missing generated nested PSI still has binary evidence.
                        List<String> signatures = new ArrayList<>(member.getParameterTypes()); signatures.add(member.getReturnType());
                        for (String text : signatures) {
                            var references = java.util.regex.Pattern.compile("[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)+").matcher(text);
                            while (references.find() && snapshot.getTypes().size() < initialTypes + 12) {
                                String referenced = references.group();
                                if (referenced.startsWith("java.") || referenced.startsWith("javax.")
                                        || snapshot.getTypes().stream().anyMatch(t -> t.getQualifiedName().equals(referenced))) continue;
                                if (sourceState.apply(referenced) == null && !referenced.startsWith(owner + ".")) continue;
                                TypeSymbol dependency = new TypeSymbol(); dependency.setQualifiedName(referenced); dependency.setCompiledSignatureOnly(true); snapshot.getTypes().add(dependency);
                            }
                        }
                        return callVisitor(snapshot, owner, descriptor, member, member.getSourceCode().isBlank() ? propertyVisitor(member, access) : null);
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                if ("enum".equals(type.getKind())) type.setCompiledEnumConstants(constants);
                inherit(type, reader, Map.of(), classpath, sourceState, operation, present, new HashSet<>(), 0);
                note(type, "COMPILED_CLASS: " + binary.location() + "; contentFingerprint="
                        + CodeFingerprint.sha256(Base64.getEncoder().encodeToString(binary.bytes())));
            } catch (IOException | IllegalArgumentException unavailable) {
                note(type, "COMPILED_API_UNAVAILABLE: " + unavailable.getClass().getSimpleName());
            }
        }
    }

    private static MethodVisitor callVisitor(ProjectSymbolSnapshot snapshot, String owner, String descriptor, CallableSymbol caller, MethodVisitor delegate) {
        if (!owner.equals(snapshot.getTargetType()) || !caller.getName().equals(snapshot.getTargetMethod().getName())) return delegate;
        List<String> arguments = Arrays.stream(Type.getArgumentTypes(descriptor)).map(t -> t.getClassName().replace('$', '.')).toList();
        if (!arguments.equals(snapshot.getTargetMethod().getParameterTypes().stream().map(p -> raw(p).replace("...", "[]")).toList())) return delegate;
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override public void visitMethodInsn(int opcode, String target, String name, String callDescriptor, boolean isInterface) {
                if (!name.startsWith("<") && snapshot.getResolvedCalls().size() < 80) {
                    String fact = "COMPILED_CALL " + owner + "#" + caller.getName() + "(" + String.join(",", arguments) + ") -> "
                            + target.replace('/', '.').replace('$', '.') + "#" + name + "(" + String.join(",", Arrays.stream(Type.getArgumentTypes(callDescriptor)).map(t -> t.getClassName().replace('$', '.')).toList()) + ")";
                    if (!snapshot.getResolvedCalls().contains(fact)) snapshot.getResolvedCalls().add(fact);
                }
                super.visitMethodInsn(opcode, target, name, callDescriptor, isInterface);
            }
        };
    }

    private static MethodVisitor propertyVisitor(CallableSymbol member, int access) {
        if ((access & Opcodes.ACC_STATIC) != 0 || member.isConstructor()
                || !(member.getName().startsWith("get") || member.getName().startsWith("is") || member.getName().startsWith("set"))) return null;
        return new MethodVisitor(Opcodes.ASM9) {
            final List<String> instructions = new ArrayList<>(); String field = "";
            @Override public void visitVarInsn(int opcode, int variable) { instructions.add("V:" + opcode + ":" + variable); }
            @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) { instructions.add("F:" + opcode); field = owner.replace('/', '.').replace('$', '.') + "#" + name; }
            @Override public void visitInsn(int opcode) { if (opcode != Opcodes.NOP) instructions.add("I:" + opcode); }
            @Override public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) { instructions.add("CALL"); }
            @Override public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... args) { instructions.add("CALL"); }
            @Override public void visitJumpInsn(int opcode, Label label) { instructions.add("JUMP"); }
            @Override public void visitTypeInsn(int opcode, String type) { instructions.add("TYPE"); }
            @Override public void visitLdcInsn(Object value) { instructions.add("LDC"); }
            @Override public void visitIntInsn(int opcode, int operand) { instructions.add("INT"); }
            @Override public void visitIincInsn(int variable, int increment) { instructions.add("INC"); }
            @Override public void visitEnd() {
                if (field.isBlank()) return;
                if (member.getParameterTypes().isEmpty() && instructions.size() == 3
                        && instructions.get(0).equals("V:" + Opcodes.ALOAD + ":0") && instructions.get(1).equals("F:" + Opcodes.GETFIELD)
                        && Set.of("I:" + Opcodes.ARETURN, "I:" + Opcodes.IRETURN, "I:" + Opcodes.LRETURN, "I:" + Opcodes.FRETURN, "I:" + Opcodes.DRETURN).contains(instructions.get(2)))
                    member.setPropertyReadField(field);
                if (member.getParameterTypes().size() == 1 && instructions.size() == 4
                        && instructions.get(0).equals("V:" + Opcodes.ALOAD + ":0")
                        && Set.of("V:" + Opcodes.ALOAD + ":1", "V:" + Opcodes.ILOAD + ":1", "V:" + Opcodes.LLOAD + ":1", "V:" + Opcodes.FLOAD + ":1", "V:" + Opcodes.DLOAD + ":1").contains(instructions.get(1))
                        && instructions.get(2).equals("F:" + Opcodes.PUTFIELD) && instructions.get(3).equals("I:" + Opcodes.RETURN))
                    member.setPropertyWriteField(field);
            }
        };
    }

    private static void inherit(TypeSymbol type, ClassReader child, Map<String, String> substitutions,
                                List<File> classpath, Function<String, SourceState> sources, OperationContext operation,
                                Set<String> present, Set<String> seen, int depth) throws IOException {
        if (depth >= 6) { type.setApiTruncated(true); return; }
        for (String reference : parents(child)) {
            String resolved = substitute(reference, substitutions); String parentName = raw(resolved);
            if (parentName.startsWith("java.") || !seen.add(resolved)) continue;
            operation.checkCancelled(); Binary binary = read(classpath, parentName, operation); if (binary == null) continue;
            SourceState source = sources.apply(parentName);
            if (source != null && (source.unsaved() || !Files.isRegularFile(source.path())
                    || Files.getLastModifiedTime(source.path()).toMillis() > binary.modified())) {
                note(type, "COMPILED_API_PARENT_REJECTED: " + parentName + " 的源码未保存或晚于产物。"); continue;
            }
            ClassReader parent = new ClassReader(binary.bytes());
            if (source != null && !sourceShapeMatches(parentName, source.path(), parent)) continue;
            if (!ClasspathBytecode.isPublic(parent, classpath, 8, operation)) continue;
            Map<String, String> bindings = new LinkedHashMap<>(); List<String> formal = formals(parent); List<String> arguments = arguments(resolved);
            for (int i = 0; i < formal.size(); i++) {
                String declaration = formal.get(i); String erased = declaration.contains(" extends ")
                        ? raw(declaration.substring(declaration.indexOf(" extends ") + 9).split(" & ")[0]) : "java.lang.Object";
                bindings.put(declaration.split(" ")[0], i < arguments.size() ? arguments.get(i) : erased);
            }
            parent.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                    if ((access & Opcodes.ACC_PUBLIC) == 0 || (access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0
                            || name.startsWith("<") || (parent.getAccess() & Opcodes.ACC_INTERFACE) != 0 && (access & Opcodes.ACC_STATIC) != 0) return null;
                    CallableSymbol inherited = member(parentName, access, name, descriptor, signature);
                    Map<String, String> effective = new LinkedHashMap<>(bindings);
                    inherited.getTypeParameters().forEach(p -> effective.remove(p.split(" ")[0]));
                    inherited.setReturnType(substitute(inherited.getReturnType(), effective));
                    inherited.setParameterTypes(inherited.getParameterTypes().stream().map(p -> substitute(p, effective)).toList());
                    inherited.setTypeParameters(inherited.getTypeParameters().stream().map(p -> substitute(p, effective)).toList());
                    inherited.setThrownTypes(exceptions == null ? List.of() : Arrays.stream(exceptions).map(e -> e.replace('/', '.').replace('$', '.')).toList());
                    if (arguments.isEmpty() && !formal.isEmpty() && (access & Opcodes.ACC_STATIC) == 0) {
                        inherited.setReturnType(Type.getReturnType(descriptor).getClassName().replace('$', '.'));
                        inherited.setParameterTypes(Arrays.stream(Type.getArgumentTypes(descriptor)).map(t -> t.getClassName().replace('$', '.')).toList());
                        inherited.setTypeParameters(List.of());
                    }
                    inherited.setId(parentName + "#" + name + "(" + String.join(",", inherited.getParameterTypes()) + ")");
                    if (!present.add(key(inherited))) return null;
                    if (type.getMethods().size() + type.getConstructors().size() >= MAX_MEMBERS) { type.setApiTruncated(true); return null; }
                    type.getMethods().add(inherited); return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            inherit(type, parent, bindings, classpath, sources, operation, present, seen, depth + 1);
        }
    }

    private static boolean sourceShapeMatches(String owner, Path source, ClassReader reader) throws IOException {
        if (Files.size(source) > 2_000_000) return false;
        var parsed = new com.github.javaparser.JavaParser(new com.github.javaparser.ParserConfiguration()
                .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.BLEEDING_EDGE)).parse(Files.readString(source));
        if (!parsed.isSuccessful() || parsed.getResult().isEmpty()) return false;
        var declaration = parsed.getResult().get().findAll(com.github.javaparser.ast.body.TypeDeclaration.class).stream()
                .map(t -> (com.github.javaparser.ast.body.TypeDeclaration<?>) t)
                .filter(t -> t.getFullyQualifiedName().orElse("").equals(owner.replace('$', '.'))).findFirst().orElse(null);
        if (declaration == null) return false;
        Map<String, String> fields = new HashMap<>(); List<CallableSymbol> methods = new ArrayList<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                fields.put(name, Type.getType(descriptor).getClassName().replace('$', '.')); return null;
            }
            @Override public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.startsWith("<")) methods.add(member(owner, access, name, descriptor, null)); return null;
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Set<String> ownerVariables = new HashSet<>();
        if (declaration instanceof com.github.javaparser.ast.nodeTypes.NodeWithTypeParameters<?> genericOwner)
            genericOwner.getTypeParameters().forEach(p -> ownerVariables.add(p.getNameAsString()));
        for (var member : declaration.getMembers()) {
            if (member.isMethodDeclaration()) {
                var method = member.asMethodDeclaration();
                Set<String> variables = new HashSet<>(ownerVariables);
                method.getTypeParameters().forEach(p -> variables.add(p.getNameAsString()));
                boolean found = methods.stream().anyMatch(m -> m.getName().equals(method.getNameAsString())
                        && m.getParameterTypes().size() == method.getParameters().size()
                        && (!method.isPublic() || m.getVisibility().equals("public"))
                        && m.isStaticMethod() == method.isStatic()
                        && shapeTypeMatches(method.getTypeAsString(), m.getReturnType(), parsed.getResult().get(), variables)
                        && java.util.stream.IntStream.range(0, method.getParameters().size()).allMatch(i -> shapeTypeMatches(
                        method.getParameter(i).getTypeAsString() + (method.getParameter(i).isVarArgs() ? "[]" : ""),
                        m.getParameterTypes().get(i), parsed.getResult().get(), variables)));
                if (!found) return false;
            }
            if (!member.isFieldDeclaration()) continue;
            for (var variable : member.asFieldDeclaration().getVariables()) {
                String expected = raw(variable.getTypeAsString()); String bare = expected.replace("[]", "");
                if (bare.length() == 1 && Character.isUpperCase(bare.charAt(0))) continue;
                String actual = fields.get(variable.getNameAsString());
                if (actual == null || !shapeTypeMatches(expected, actual, parsed.getResult().get(), ownerVariables)) return false;
            }
        }
        return true;
    }
    private static boolean shapeTypeMatches(String source, String actual, com.github.javaparser.ast.CompilationUnit unit, Set<String> variables) {
        String expected = raw(source).replace("...", "[]"); String bare = expected.replace("[]", "");
        if (variables.contains(bare) || bare.length() == 1 && Character.isUpperCase(bare.charAt(0))) return true;
        if (expected.equals(actual)) return true;
        String suffix = expected.substring(bare.length());
        if (bare.contains(".") && Character.isLowerCase(bare.charAt(0))) return false;
        String root = bare.split("\\.")[0];
        var explicit = unit.getImports().stream().filter(i -> !i.isStatic() && !i.isAsterisk() && i.getName().getIdentifier().equals(root)).toList();
        if (!explicit.isEmpty()) return explicit.size() == 1 && (explicit.get(0).getNameAsString() + bare.substring(root.length()) + suffix).equals(actual);
        var local = unit.findAll(com.github.javaparser.ast.body.TypeDeclaration.class).stream()
                .filter(t -> t.getNameAsString().equals(root)).toList();
        if (!local.isEmpty()) return local.stream().anyMatch(t -> (t.getFullyQualifiedName().orElse("") + bare.substring(root.length()) + suffix).equals(actual));
        // The descriptor itself supplies the fully qualified class. Respect local and
        // explicit imports first, then match implicit java.lang imports (e.g. ClassLoader).
        if (!bare.contains(".") && ("java.lang." + expected).equals(actual)) return true;
        if (unit.getPackageDeclaration().map(p -> p.getNameAsString() + "." + expected).orElse(expected).equals(actual)) return true;
        return unit.getImports().stream().filter(i -> !i.isStatic() && i.isAsterisk()).anyMatch(i -> (i.getNameAsString() + "." + expected).equals(actual));
    }

    private static String signature(ClassReader reader) {
        String[] result = {null};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public void visit(int version, int access, String name, String signature, String parent, String[] interfaces) { result[0] = signature; }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES); return result[0];
    }
    private static List<String> formals(ClassReader reader) {
        String signature = signature(reader); return signature == null ? List.of() : new GenericSignature(signature).formals();
    }
    private static List<String> parents(ClassReader reader) {
        String signature = signature(reader);
        if (signature != null) {
            var generic = new GenericSignature(signature); generic.formals(); List<String> parents = new ArrayList<>();
            while (generic.offset < signature.length()) parents.add(generic.type()); return parents;
        }
        List<String> result = new ArrayList<>(); if (reader.getSuperName() != null) result.add(reader.getSuperName().replace('/', '.').replace('$', '.'));
        Arrays.stream(reader.getInterfaces()).map(i -> i.replace('/', '.').replace('$', '.')).forEach(result::add); return result;
    }
    private static List<String> arguments(String reference) {
        int open = reference.indexOf('<'); if (open < 0 || !reference.endsWith(">")) return List.of();
        List<String> result = new ArrayList<>(); int depth = 0, start = open + 1;
        for (int i = start; i < reference.length() - 1; i++) {
            char c = reference.charAt(i); if (c == '<') depth++; else if (c == '>') depth--;
            else if (c == ',' && depth == 0) { result.add(reference.substring(start, i).trim()); start = i + 1; }
        }
        result.add(reference.substring(start, reference.length() - 1).trim()); return result;
    }
    private static String raw(String reference) {
        StringBuilder result = new StringBuilder(); int depth = 0;
        for (char c : reference.toCharArray()) { if (c == '<') depth++; else if (c == '>') depth--; else if (depth == 0) result.append(c); } return result.toString();
    }
    private static String substitute(String type, Map<String, String> bindings) {
        for (var binding : bindings.entrySet()) type = type.replaceAll("(?<![\\w$.])" + java.util.regex.Pattern.quote(binding.getKey()) + "(?![\\w$])",
                java.util.regex.Matcher.quoteReplacement(binding.getValue())); return type;
    }

    private static CallableSymbol member(String owner, int access, String name, String descriptor, String signature) {
        CallableSymbol symbol = new CallableSymbol();
        symbol.setOwnerQualifiedName(owner); symbol.setConstructor(name.equals("<init>"));
        symbol.setName(symbol.isConstructor() ? owner.substring(owner.lastIndexOf('.') + 1) : name);
        symbol.setParameterTypes(Arrays.stream(Type.getArgumentTypes(descriptor)).map(t -> t.getClassName().replace('$', '.')).toList());
        symbol.setReturnType(symbol.isConstructor() ? "" : Type.getReturnType(descriptor).getClassName().replace('$', '.'));
        if (signature != null) try {
            GenericSignature generic = new GenericSignature(signature);
            symbol.setTypeParameters(generic.formals()); generic.expect('(');
            List<String> parameters = new ArrayList<>();
            while (generic.peek() != ')') parameters.add(generic.type());
            generic.expect(')'); symbol.setParameterTypes(parameters);
            String returned = generic.type(); if (!symbol.isConstructor()) symbol.setReturnType(returned);
        } catch (IllegalArgumentException unknownSignature) { /* Descriptors remain factual erased APIs. */ }
        symbol.setVisibility((access & Opcodes.ACC_PUBLIC) != 0 ? "public" : (access & Opcodes.ACC_PROTECTED) != 0 ? "protected" : "package-private");
        symbol.setStaticMethod((access & Opcodes.ACC_STATIC) != 0);
        symbol.setFinalMethod((access & Opcodes.ACC_FINAL) != 0);
        symbol.setAbstractMethod((access & Opcodes.ACC_ABSTRACT) != 0);
        symbol.setVarArgs((access & Opcodes.ACC_VARARGS) != 0);
        symbol.setEvidenceSource("COMPILED_CLASS");
        symbol.setId(owner + "#" + name + "(" + String.join(",", symbol.getParameterTypes()) + ")");
        symbol.setFixtureMethod(!symbol.isConstructor() && (name.startsWith("set") || name.startsWith("with") || name.startsWith("init")));
        return symbol;
    }

    private static String key(CallableSymbol member) {
        return (member.isConstructor() ? "<init>" : member.getName()) + "(" + String.join(",", member.getParameterTypes().stream()
                .map(t -> t.replaceAll("<.*>", "").replace("...", "[]")).toList()) + ")";
    }

    private static Binary read(List<File> classpath, String owner, OperationContext operation) throws IOException {
        return ClasspathBytecode.find(classpath, owner, 8, operation);
    }

    private static void note(TypeSymbol type, String note) { if (!type.getApiEvidence().contains(note)) type.getApiEvidence().add(note); }
    /** JVM generic signatures, including nested types, bounds, arrays and wildcards. */
    private static final class GenericSignature {
        final String value; int offset;
        GenericSignature(String value) { this.value = value; }
        char peek() { if (offset >= value.length()) throw new IllegalArgumentException("signature"); return value.charAt(offset); }
        void expect(char expected) { if (peek() != expected) throw new IllegalArgumentException("signature"); offset++; }
        List<String> formals() {
            List<String> result = new ArrayList<>(); if (peek() != '<') return result; offset++;
            while (peek() != '>') {
                int start = offset; while (peek() != ':') offset++; String name = value.substring(start, offset); offset++;
                List<String> bounds = new ArrayList<>(); if (peek() != ':') bounds.add(type());
                while (peek() == ':') { offset++; bounds.add(type()); }
                bounds.remove("java.lang.Object"); result.add(name + (bounds.isEmpty() ? "" : " extends " + String.join(" & ", bounds)));
            }
            offset++; return result;
        }
        String type() {
            char code = peek(); offset++;
            if (code == '[') return type() + "[]";
            if (code == '*') return "?";
            if (code == '+') return "? extends " + type();
            if (code == '-') return "? super " + type();
            if (code == 'T') { int end = value.indexOf(';', offset); if (end < 0) throw new IllegalArgumentException("signature"); String result = value.substring(offset, end); offset = end + 1; return result; }
            if (code != 'L') return switch (code) { case 'V' -> "void"; case 'Z' -> "boolean"; case 'B' -> "byte"; case 'C' -> "char"; case 'S' -> "short"; case 'I' -> "int"; case 'J' -> "long"; case 'F' -> "float"; case 'D' -> "double"; default -> throw new IllegalArgumentException("signature"); };
            StringBuilder result = new StringBuilder();
            while (peek() != ';') {
                if (peek() == '<') { offset++; List<String> arguments = new ArrayList<>(); while (peek() != '>') arguments.add(type()); offset++; result.append('<').append(String.join(", ", arguments)).append('>'); }
                else { char c = peek(); offset++; result.append(c == '/' || c == '$' ? '.' : c); }
            }
            offset++; return result.toString();
        }
    }
}
